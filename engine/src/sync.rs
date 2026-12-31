//! End-to-end encrypted sync, shared by every Versowren app.
//!
//! The server stores sealed records under opaque ids. Each device keeps the last version it
//! agreed on with the server, so merges are three-way: an unchanged field takes the other
//! side's value, which lets removals travel as well as additions.
//!
//! The apps only do transport: call [`step`] with no response to get the first request, send
//! it, and pass each response back until no request is returned. Records in `apply` must be
//! written to the library before `state` is saved.

use crate::util::{err, Res};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use chacha20poly1305::{aead::{Aead, KeyInit, Payload}, XChaCha20Poly1305, XNonce};
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::collections::{BTreeMap, BTreeSet};

const ALPHABET: &[u8; 32] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const PUSH: usize = 200;
const PUSH_BYTES: usize = 700_000;
/// MAX_DATA in sync/src/index.js. The server refuses the whole request if one record is longer.
const MAX_DATA: usize = 100_000;

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "k")]
pub enum Record {
    #[serde(rename = "book")]
    Book(BookState),
    #[serde(rename = "mark")]
    Mark(MarkState),
}

#[derive(Clone, Debug, PartialEq, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct BookState {
    pub hash: String,
    pub title: String,
    pub author: String,
    pub series: String,
    pub series_index: f32,
    pub chapter: i64,
    pub offset: i64,
    pub progress: f32,
    pub opened: i64,
    pub status: i64,
    pub favorite: bool,
    pub rating: i64,
    pub review: String,
    pub shelves: BTreeSet<String>,
}

#[derive(Clone, Debug, PartialEq, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct MarkState {
    pub uid: String,
    pub hash: String,
    pub kind: i64,
    pub chapter: i64,
    pub start: i64,
    pub end: i64,
    pub text: String,
    pub note: String,
    pub color: i64,
    pub created: i64,
    pub updated: i64,
    pub deleted: bool,
}

impl Record {
    fn key(&self) -> String {
        match self { Record::Book(b) => format!("book:{}", b.hash), Record::Mark(m) => format!("mark:{}", m.uid) }
    }
}

// ---- keys ----

struct Keys { auth: [u8; 32], ids: [u8; 32], seal: XChaCha20Poly1305 }

/// A new 160-bit sync code. Whoever holds it can read the vault, and it cannot be recovered.
pub fn new_code() -> Res<String> {
    let mut b = [0u8; 32];
    getrandom::getrandom(&mut b).map_err(err("random"))?;
    let s: Vec<u8> = b.iter().map(|x| ALPHABET[(x & 31) as usize]).collect();
    Ok(s.chunks(4).map(|c| std::str::from_utf8(c).unwrap()).collect::<Vec<_>>().join("-"))
}

fn keys(code: &str) -> Res<Keys> {
    let c: String = code.chars().filter(|c| c.is_ascii_alphanumeric()).map(|c| c.to_ascii_uppercase()).collect();
    if c.len() != 32 || !c.bytes().all(|b| ALPHABET.contains(&b)) { return Err("That sync code is not complete or has a typing mistake.".into()) }
    let h = hkdf::Hkdf::<Sha256>::new(Some(b"leafmark-sync-v1"), c.as_bytes());
    let k = |info: &[u8]| { let mut o = [0u8; 32]; h.expand(info, &mut o).unwrap(); o };
    Ok(Keys { auth: k(b"auth"), ids: k(b"ids"), seal: XChaCha20Poly1305::new((&k(b"seal")).into()) })
}

fn hex(b: &[u8]) -> String { b.iter().map(|x| format!("{x:02x}")).collect() }

/// Bearer token for the server. It reveals nothing about the encryption key.
pub fn token(code: &str) -> Res<String> { Ok(hex(&keys(code)?.auth)) }

impl Keys {
    fn id(&self, key: &str) -> String {
        let mut m = <Hmac<Sha256> as Mac>::new_from_slice(&self.ids).unwrap();
        m.update(key.as_bytes());
        hex(&m.finalize().into_bytes()[..16])
    }
    fn seal(&self, id: &str, r: &Record) -> Res<String> {
        let mut p = serde_json::to_vec(r).map_err(err("json"))?;
        p.resize(p.len().div_ceil(256) * 256, b' '); // hide the exact length
        let mut n = [0u8; 24];
        getrandom::getrandom(&mut n).map_err(err("random"))?;
        let c = self.seal.encrypt(XNonce::from_slice(&n), Payload { msg: &p, aad: id.as_bytes() }).map_err(|_| "encryption failed")?;
        Ok(B64.encode([&n[..], &c].concat()))
    }
    fn open(&self, id: &str, data: &str) -> Option<Record> {
        let b = B64.decode(data).ok()?;
        let (n, c) = (b.get(..24)?, b.get(24..)?);
        let p = self.seal.decrypt(XNonce::from_slice(n), Payload { msg: c, aad: id.as_bytes() }).ok()?;
        let r: Record = serde_json::from_slice(&p).ok()?;
        // The id is authenticated, so a server cannot swap one record for another.
        (self.id(&r.key()) == id).then_some(r)
    }
}

// ---- merging ----

/// Merge what this device has with what the server has, given what they last agreed on.
pub fn merge(base: Option<&Record>, mine: &Record, theirs: &Record) -> Record {
    match (mine, theirs) {
        (Record::Book(m), Record::Book(t)) => {
            let b = match base { Some(Record::Book(b)) => Some(b), _ => None };
            Record::Book(merge_book(b, m, t))
        }
        (Record::Mark(m), Record::Mark(t)) => {
            // Newest edit wins; ties resolve the same way on every device.
            let rank = |x: &MarkState| (x.updated, x.deleted, serde_json::to_string(x).unwrap_or_default());
            Record::Mark(if rank(m) >= rank(t) { m.clone() } else { t.clone() })
        }
        _ => theirs.clone(),
    }
}

fn merge_book(b: Option<&BookState>, m: &BookState, t: &BookState) -> BookState {
    fn pick<T: PartialEq + Clone>(b: Option<&T>, m: &T, t: &T, conflict: impl Fn() -> T) -> T {
        if m == t || b == Some(t) { m.clone() } else if b == Some(m) { t.clone() } else { conflict() }
    }
    // Compare the whole place, so that both devices settle a tie the same way.
    let place = |x: &BookState| (x.opened, x.progress, x.chapter, x.offset);
    let newer = if place(m) >= place(t) { m } else { t };
    macro_rules! text { ($f:ident) => { pick(b.map(|x| &x.$f), &m.$f, &t.$f, || if b.is_none() || newer.$f.is_empty() { if t.$f.is_empty() { m.$f.clone() } else { t.$f.clone() } } else { newer.$f.clone() }) } }
    let empty = BTreeSet::new();
    let old = b.map(|x| &x.shelves).unwrap_or(&empty);
    BookState {
        hash: m.hash.clone(),
        title: text!(title), author: text!(author), series: text!(series), review: text!(review),
        series_index: pick(b.map(|x| &x.series_index), &m.series_index, &t.series_index, || if t.series_index != 0.0 { t.series_index } else { m.series_index }),
        // The place in the book travels as one unit.
        chapter: newer.chapter, offset: newer.offset, progress: newer.progress, opened: newer.opened,
        status: pick(b.map(|x| &x.status), &m.status, &t.status, || if newer.status != 0 { newer.status } else { m.status.max(t.status) }),
        favorite: pick(b.map(|x| &x.favorite), &m.favorite, &t.favorite, || m.favorite || t.favorite),
        rating: pick(b.map(|x| &x.rating), &m.rating, &t.rating, || if newer.rating != 0 { newer.rating } else { m.rating.max(t.rating) }),
        shelves: m.shelves.union(&t.shelves).filter(|s| !old.contains(*s) || (m.shelves.contains(*s) && t.shelves.contains(*s))).cloned().collect(),
    }
}

// ---- protocol ----

#[derive(Clone, Default, Serialize, Deserialize)]
struct Item {
    seq: u64,
    /// Latest version seen on the server.
    remote: Option<Record>,
    /// Version this device's library last agreed on; absent until the book is on this device.
    base: Option<Record>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
struct State { cursor: u64, items: BTreeMap<String, Item> }

#[derive(Serialize)]
struct Change { id: String, base: u64, data: String }
#[derive(Serialize)]
struct Request { since: u64, changes: Vec<Change> }
#[derive(Deserialize)]
struct Remote { id: String, seq: u64, data: String }
#[derive(Deserialize)]
struct Response { records: Vec<Remote>, more: bool }

#[derive(Serialize)]
pub struct Step {
    /// JSON body for the next POST, or none when everything is in step.
    pub request: Option<String>,
    pub state: String,
    /// Merged records that differ from what the library holds.
    pub apply: Vec<Record>,
}

/// Advance the exchange. `local` is every record in the library as it is now.
pub fn step(code: &str, state: &str, local: Vec<Record>, response: Option<&str>) -> Res<Step> {
    let k = keys(code)?;
    let mut st: State = if state.is_empty() { State::default() } else { serde_json::from_str(state).unwrap_or_default() };
    let request = |st: &State, changes| serde_json::to_string(&Request { since: st.cursor, changes }).map(Some).map_err(err("json"));
    let Some(r) = response else { return Ok(Step { request: request(&st, vec![])?, state: state.into(), apply: vec![] }) };
    let r: Response = serde_json::from_str(r).map_err(|_| "The sync server sent an answer that could not be read.")?;
    for x in &r.records {
        st.cursor = st.cursor.max(x.seq);
        // Records that fail to open are skipped: they cannot have come from this vault's devices.
        if let Some(rec) = k.open(&x.id, &x.data) {
            let it = st.items.entry(x.id.clone()).or_default();
            if x.seq > it.seq { it.seq = x.seq; it.remote = Some(rec); }
        }
    }
    let save = |st: &State| serde_json::to_string(st).map_err(err("json"));
    if r.more { return Ok(Step { request: request(&st, vec![])?, state: save(&st)?, apply: vec![] }) }

    let (mut apply, mut changes, mut bytes) = (vec![], vec![], 0);
    let mut have = BTreeSet::new();
    let books: BTreeSet<String> = local.iter().filter_map(|r| if let Record::Book(b) = r { Some(b.hash.clone()) } else { None }).collect();
    for mine in local {
        let id = k.id(&mine.key());
        if !have.insert(id.clone()) { continue } // the same file twice on one device
        let it = st.items.entry(id.clone()).or_default();
        let merged = match &it.remote { Some(t) => merge(it.base.as_ref(), &mine, t), None => mine.clone() };
        if merged != mine { apply.push(merged.clone()) }
        if it.remote.as_ref() == Some(&merged) { it.base = Some(merged); continue }
        if it.remote.is_some() { it.base = it.remote.clone() }
        if changes.len() >= PUSH || bytes >= PUSH_BYTES { continue }
        let data = k.seal(&id, &merged)?;
        // Too long for the server: it stays on this device, and the rest still syncs.
        if data.len() > MAX_DATA { continue }
        bytes += data.len();
        changes.push(Change { id, base: it.seq, data });
    }
    // Marks made elsewhere, for books that are on this device.
    for (id, it) in &mut st.items {
        if have.contains(id) { continue }
        // Forget the agreement for anything gone from this device. If the book returns with blank
        // state, it must take the server's version rather than look like a deliberate reset.
        it.base = None;
        if let Some(rec @ Record::Mark(m)) = &it.remote {
            if books.contains(&m.hash) && !m.deleted { apply.push(rec.clone()); it.base = Some(rec.clone()) }
        }
    }
    let req = if changes.is_empty() { None } else { request(&st, changes)? };
    Ok(Step { request: req, state: save(&st)?, apply })
}

#[cfg(test)]
mod tests {
    use super::*;
    fn book(f: impl Fn(&mut BookState)) -> Record { let mut b = BookState { hash: "h".into(), title: "T".into(), ..Default::default() }; f(&mut b); Record::Book(b) }
    fn b(r: Record) -> BookState { if let Record::Book(b) = r { b } else { panic!() } }

    #[test]
    fn removals_and_additions_both_travel() {
        let base = book(|x| { x.favorite = true; x.shelves = ["a".into(), "b".into()].into() });
        let mine = book(|x| { x.favorite = false; x.shelves = ["b".into()].into(); x.opened = 5; x.chapter = 1 });
        let theirs = book(|x| { x.favorite = true; x.shelves = ["a".into(), "b".into(), "c".into()].into(); x.opened = 9; x.chapter = 7; x.review = "good".into() });
        for r in [merge(Some(&base), &mine, &theirs), merge(Some(&base), &theirs, &mine)] {
            let r = b(r);
            assert!(!r.favorite);
            assert_eq!(r.shelves, ["b".to_string(), "c".into()].into());
            assert_eq!((r.chapter, r.opened, r.review.as_str()), (7, 9, "good"));
        }
    }
    #[test]
    fn first_sync_loses_nothing() {
        let r = b(merge(None, &book(|x| { x.rating = 4; x.shelves = ["x".into()].into() }), &book(|x| { x.favorite = true; x.shelves = ["y".into()].into() })));
        assert!(r.favorite && r.rating == 4 && r.shelves.len() == 2);
    }
    #[test]
    fn sealing_hides_and_authenticates() {
        let c = new_code().unwrap();
        let k = keys(&c).unwrap();
        let r = book(|x| x.review = "secret words".into());
        let id = k.id(&r.key());
        let s = k.seal(&id, &r).unwrap();
        assert!(!String::from_utf8_lossy(&B64.decode(&s).unwrap()).contains("secret"));
        assert_eq!(k.open(&id, &s), Some(r));
        assert_eq!(k.open(&k.id("book:other"), &s), None);
        assert_eq!(keys(&new_code().unwrap()).unwrap().open(&id, &s), None);
        assert!(keys(&c.to_lowercase().replace('-', " ")).is_ok() && keys("ABCD").is_err());
    }
}
