//! Built-in English dictionary, packed by tools/make-dict.py.
use crate::util::{err, Res};
use serde::Serialize;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::sync::Mutex;

#[derive(Serialize, Debug)]
pub struct Sense { pub pos: String, pub text: String, pub example: String, pub synonyms: Vec<String> }
#[derive(Serialize, Debug)]
pub struct Entry { pub word: String, pub ipa: String, pub senses: Vec<Sense> }

struct Dict { path: String, base: u64, data: u64, index: Vec<(String, u32, u32)>, file: File }
static OPEN: Mutex<Option<Dict>> = Mutex::new(None);

impl Dict {
    /// `base` is where the dictionary starts, so it can be read from inside an APK.
    fn open(path: &str, base: u64) -> Res<Dict> {
        let mut file = File::open(path).map_err(err("dictionary"))?;
        file.seek(SeekFrom::Start(base)).map_err(err("dictionary"))?;
        let mut h = [0u8; 12];
        file.read_exact(&mut h).map_err(err("dictionary"))?;
        if &h[..4] != b"LMD1" { return Err("the dictionary is damaged".into()) }
        let n = |b: &[u8]| u32::from_le_bytes(b.try_into().unwrap());
        let (count, len) = (n(&h[4..8]), n(&h[8..12]));
        let mut raw = vec![];
        (&mut file).take(len as u64).read_to_end(&mut raw).map_err(err("dictionary"))?;
        let (mut index, mut i) = (vec![], 0);
        for _ in 0..count {
            let r = raw.get(i..i + 10).ok_or("the dictionary is damaged")?;
            let k = u16::from_le_bytes([r[0], r[1]]) as usize;
            let key = raw.get(i + 10..i + 10 + k).ok_or("the dictionary is damaged")?;
            index.push((String::from_utf8_lossy(key).into_owned(), n(&r[2..6]), n(&r[6..10])));
            i += 10 + k;
        }
        Ok(Dict { path: path.into(), base, data: base + 12 + len as u64, index, file })
    }

    /// Full entries for `key`, and the base forms it points to.
    fn find(&mut self, key: &str) -> Res<(Vec<Entry>, Vec<String>)> {
        let i = self.index.partition_point(|x| x.0.as_str() <= key);
        let (mut out, mut to) = (vec![], vec![]);
        if i == 0 { return Ok((out, to)) }
        let (_, at, len) = self.index[i - 1];
        self.file.seek(SeekFrom::Start(self.data + at as u64)).map_err(err("dictionary"))?;
        let mut t = String::new();
        flate2::read::DeflateDecoder::new((&mut self.file).take(len as u64)).read_to_string(&mut t).map_err(err("dictionary"))?;
        for l in t.lines() {
            let Some(rest) = l.strip_prefix(key).and_then(|r| r.strip_prefix('\t')) else { continue };
            if let Some(b) = rest.strip_prefix('=') { to.push(b.to_string()); continue }
            let mut f = rest.splitn(3, '\t');
            let (word, ipa, s) = (f.next().unwrap_or(""), f.next().unwrap_or(""), f.next().unwrap_or(""));
            let senses = s.split('\x1e').map(|x| {
                let mut p = x.split('\x1f').map(String::from);
                let mut g = || p.next().unwrap_or_default();
                Sense { pos: g(), text: g(), example: g(), synonyms: g().split('|').filter(|x| !x.is_empty()).map(String::from).collect() }
            }).collect();
            out.push(Entry { word: word.into(), ipa: ipa.into(), senses });
        }
        Ok((out, to))
    }
}

/// Regular English endings undone. Wrong guesses are harmless: they are simply not in the dictionary.
fn stems(w: &str) -> Vec<(String, &'static [&'static str])> {
    const N: &[&str] = &["noun", "verb"];
    const V: &[&str] = &["verb"];
    const A: &[&str] = &["adjective", "adverb"];
    let mut out = vec![];
    let mut cut = |end: &str, add: &[&str], pos| if let Some(s) = w.strip_suffix(end) { if s.chars().count() >= 2 {
        for a in add { out.push((format!("{s}{a}"), pos)) }
        let c: Vec<char> = s.chars().collect();
        if end != "s" && end != "es" && c.len() > 2 && c[c.len() - 1] == c[c.len() - 2] { out.push((c[..c.len() - 1].iter().collect(), pos)) }
    } };
    cut("men", &["man"], N);
    cut("ies", &["y"], N); cut("es", &[""], N); if !w.ends_with("ss") { cut("s", &[""], N) }
    cut("ied", &["y"], V); cut("ed", &["", "e"], V); cut("ing", &["", "e"], V);
    cut("ier", &["y"], A); cut("iest", &["y"], A); cut("er", &["", "e"], A); cut("est", &["", "e"], A);
    out
}

/// Plain letters for accented ones: "naïve" is listed as "naive".
fn unaccent(w: &str) -> String {
    const FROM: &str = "àáâãäåçèéêëìíîïñòóôõöøùúûüýÿāēīōūšž";
    const TO: &str = "aaaaaaceeeeiiiinoooooouuuuyyaeiousz";
    let mut o = String::new();
    for c in w.chars() {
        match c {
            '\u{300}'..='\u{36f}' => {}
            'æ' => o.push_str("ae"),
            'œ' => o.push_str("oe"),
            c => o.push(FROM.chars().position(|x| x == c).and_then(|i| TO.chars().nth(i)).unwrap_or(c)),
        }
    }
    o
}

/// Meanings of a word or short phrase as it was selected on a page.
pub fn define(path: &str, base: u64, word: &str) -> Res<Vec<Entry>> {
    let w = word.replace('\u{ad}', "").replace(['\u{2019}', '\u{2018}'], "'").replace(['\u{2010}', '\u{2011}'], "-").to_lowercase();
    let w = [('ﬀ', "ff"), ('ﬁ', "fi"), ('ﬂ', "fl"), ('ﬃ', "ffi"), ('ﬄ', "ffl"), ('ﬅ', "st"), ('ﬆ', "st")].iter().fold(w, |w, (a, b)| w.replace(*a, b));
    let w = w.split_whitespace().collect::<Vec<_>>().join(" ");
    let w = w.trim_matches(|c: char| !c.is_alphanumeric());
    let w = w.strip_suffix("'s").unwrap_or(w);
    if w.is_empty() || w.len() > 80 { return Ok(vec![]) }
    let mut g = OPEN.lock().unwrap_or_else(|e| e.into_inner());
    if !g.as_ref().is_some_and(|d| d.path == path && d.base == base) { *g = Some(Dict::open(path, base)?) }
    let d = g.as_mut().unwrap();
    let out = lookup(d, w)?;
    let plain = unaccent(w);
    if out.is_empty() && plain != w { lookup(d, &plain) } else { Ok(out) }
}

fn lookup(d: &mut Dict, w: &str) -> Res<Vec<Entry>> {
    let (mut out, to) = d.find(w)?;
    let mut add = |d: &mut Dict, b: &str, pos: Option<&[&str]>| -> Res<()> {
        for mut e in d.find(b)?.0 {
            if let Some(p) = pos { e.senses.retain(|s| p.contains(&s.pos.as_str())) }
            if !e.senses.is_empty() && !out.iter().any(|x| x.word == e.word) { out.push(e) }
        }
        Ok(())
    };
    for b in &to { add(d, b, None)? }
    // Listed irregular forms are complete for verbs, but "leaves" is both a leaf and to leave.
    for (b, pos) in stems(w) { add(d, &b, Some(pos))? }
    // In a phrase the verb comes first: "looked up", "gave up".
    if let Some((first, rest)) = w.split_once(' ') {
        let mut bases = d.find(first)?.1;
        bases.extend(stems(first).into_iter().map(|x| x.0));
        for b in bases { add(d, &format!("{b} {rest}"), Some(&["verb"]))? }
    }
    out.truncate(5);
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn words(w: &str) -> Vec<String> { define(concat!(env!("CARGO_MANIFEST_DIR"), "/../app/src/main/assets/dict.bin"), 0, w).unwrap().into_iter().map(|e| e.word).collect() }

    #[test]
    fn finds_words_as_they_appear_in_books() {
        for (seen, want) in [("languid,", "languid"), ("went", "go"), ("Caterpillar’s", "caterpillar"), ("looked", "look"), ("running", "run"), ("happiest", "happy"), ("making", "make"), ("ladies", "lady"), ("children", "child"), ("  look\n up ", "look up"), ("saw", "see"), ("zymurgy", "zymurgy"), ("Paris", "Paris"), ("won\u{ad}der", "wonder")] {
            assert!(words(seen).iter().any(|w| w == want), "{seen}: {:?}", words(seen));
        }
        let l = words("leaves");
        assert!(l.contains(&"leaf".into()) && l.contains(&"leave".into()), "{l:?}");
        assert!(words("qzxv").is_empty() && words("…").is_empty() && words("çocuğu").is_empty());
    }
}
