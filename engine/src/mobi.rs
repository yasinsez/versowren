use crate::{book::*, util::*};
use std::collections::{BTreeMap, HashMap};
use std::io::Read;
use std::path::Path;

struct Pdb { data: Vec<u8>, offs: Vec<usize>, name: String }

impl Pdb {
    fn open(p: &Path) -> Res<Pdb> {
        let data = std::fs::read(p).map_err(err("open"))?;
        let n = u16be(&data, 76).ok_or("not a MOBI file")?;
        let mut offs: Vec<usize> = (0..n).map_while(|i| u32be(&data, 78 + i * 8)).collect();
        if offs.is_empty() { return Err("not a MOBI file".into()) }
        offs.push(data.len());
        let name = decode_text(data[..32].split(|&c| c == 0).next().unwrap_or(&[]));
        Ok(Pdb { data, offs, name })
    }
    fn count(&self) -> usize { self.offs.len() - 1 }
    fn rec(&self, i: usize) -> &[u8] {
        match (self.offs.get(i), self.offs.get(i.wrapping_add(1))) {
            (Some(&a), Some(&b)) if a <= b && b <= self.data.len() => &self.data[a..b],
            _ => &[],
        }
    }
}

struct Head { base: usize, comp: usize, text_recs: usize, enc: usize, utf8: bool, version: usize, extra: usize, first_img: usize, huff: (usize, usize), ncx: usize, frag: usize, skel: usize, fdst: usize, exth: Vec<(usize, Vec<u8>)>, title: String }

const NONE: usize = 0xffff_ffff;

fn head(p: &Pdb, base: usize) -> Res<Head> {
    let r = p.rec(base);
    let comp = u16be(r, 0).ok_or("damaged MOBI header")?;
    let is_mobi = r.get(16..20) == Some(b"MOBI");
    let hl = if is_mobi { u32be(r, 20).unwrap_or(0) } else { 0 };
    let f = |o: usize| if is_mobi && o + 4 <= hl + 16 { u32be(r, o).unwrap_or(NONE) } else { NONE };
    let utf8 = f(28) == 65001;
    let dec = |b: &[u8]| if utf8 { String::from_utf8_lossy(b).into_owned() } else { encoding_rs::WINDOWS_1252.decode(b).0.into_owned() };
    let mut exth = vec![];
    if is_mobi && f(128) & 0x40 != 0 && f(128) != NONE {
        let x = r.get(16 + hl..).unwrap_or(&[]);
        if x.starts_with(b"EXTH") {
            let mut o = 12;
            for _ in 0..u32be(x, 8).unwrap_or(0).min(4096) {
                let (Some(t), Some(l)) = (u32be(x, o), u32be(x, o + 4)) else { break };
                let Some(v) = x.get(o + 8..(o + l).max(o + 8)) else { break };
                exth.push((t, v.to_vec()));
                o += l.max(8);
            }
        }
    }
    let title = if is_mobi { r.get(f(84)..f(84).saturating_add(f(88))).map(dec).unwrap_or_default() } else { p.name.replace('_', " ") };
    let version = match f(36) { NONE => 1, v => v };
    Ok(Head {
        base, comp, text_recs: u16be(r, 8).unwrap_or(0), enc: u16be(r, 12).unwrap_or(0), utf8, version,
        extra: if is_mobi && hl >= 228 { u16be(r, 242).unwrap_or(0) } else { 0 },
        first_img: f(108), huff: (f(112), f(116)), ncx: f(244),
        frag: if version >= 8 { f(248) } else { NONE }, skel: if version >= 8 { f(252) } else { NONE }, fdst: if version >= 8 { f(192) } else { NONE },
        exth, title,
    })
}

impl Head {
    fn ex(&self, t: usize) -> Option<&[u8]> { self.exth.iter().find(|e| e.0 == t).map(|e| e.1.as_slice()) }
    fn exs(&self, t: usize) -> String {
        self.exth.iter().filter(|e| e.0 == t).map(|e| self.dec(&e.1)).collect::<Vec<_>>().join(", ")
    }
    fn dec(&self, b: &[u8]) -> String {
        if self.utf8 { String::from_utf8_lossy(b).into_owned() } else { encoding_rs::WINDOWS_1252.decode(b).0.into_owned() }
    }
    fn meta(&self) -> Meta {
        let t = self.exs(503);
        Meta {
            format: if self.version >= 8 { "azw3" } else { "mobi" }.into(),
            title: unescape(if t.is_empty() { &self.title } else { &t }), author: unescape(&self.exs(100)),
            publisher: unescape(&self.exs(101)), description: strip_tags(&unescape(&self.exs(103))).trim().into(),
            language: self.exs(524), year: self.exs(106).chars().take(4).collect(), ..Default::default()
        }
    }
}

fn palmdoc(b: &[u8], o: &mut Vec<u8>) {
    let start = o.len();
    let mut i = 0;
    while i < b.len() {
        let c = b[i];
        i += 1;
        match c {
            1..=8 => { let e = (i + c as usize).min(b.len()); o.extend_from_slice(&b[i..e]); i = e }
            0 | 9..=0x7f => o.push(c),
            0xc0..=0xff => { o.push(b' '); o.push(c ^ 0x80) }
            _ => {
                let Some(&d) = b.get(i) else { break };
                i += 1;
                let v = ((c as usize) << 8) | d as usize;
                let (dist, len) = ((v >> 3) & 0x7ff, (v & 7) + 3);
                if dist == 0 || dist > o.len() - start { continue }
                for _ in 0..len { o.push(o[o.len() - dist]) }
            }
        }
    }
}

struct Huff { d1: Vec<(u32, bool, u64)>, min: [u64; 33], max: [u64; 33], dict: Vec<(Vec<u8>, bool)> }

impl Huff {
    fn new(p: &Pdb, first: usize, n: usize) -> Option<Huff> {
        let h = p.rec(first);
        if !h.starts_with(b"HUFF") { return None }
        let (o1, o2) = (u32be(h, 8)?, u32be(h, 12)?);
        let mut d1 = vec![];
        for i in 0..256 {
            let v = u32be(h, o1 + i * 4)? as u64;
            let l = (v & 0x1f) as u32;
            if l == 0 { return None }
            d1.push((l, v & 0x80 != 0, (((v >> 8) + 1) << (32 - l)) - 1));
        }
        let (mut min, mut max) = ([0u64; 33], [0u64; 33]);
        for l in 1..33 {
            let (a, b) = (u32be(h, o2 + (l - 1) * 8)? as u64, u32be(h, o2 + (l - 1) * 8 + 4)? as u64);
            min[l] = a << (32 - l);
            max[l] = ((b + 1) << (32 - l)) - 1;
        }
        let mut dict = vec![];
        for r in 1..n {
            let c = p.rec(first + r);
            if !c.starts_with(b"CDIC") { return None }
            let (phrases, bits) = (u32be(c, 8)?, u32be(c, 12)?);
            for i in 0..(1usize << bits.min(16)).min(phrases.saturating_sub(dict.len())) {
                let off = 16 + u16be(c, 16 + i * 2)?;
                let l = u16be(c, off)?;
                dict.push((c.get(off + 2..off + 2 + (l & 0x7fff))?.to_vec(), l & 0x8000 != 0));
            }
        }
        Some(Huff { d1, min, max, dict })
    }

    fn unpack(&mut self, b: &[u8], depth: usize) -> Vec<u8> {
        let mut o = vec![];
        if depth > 32 { return o }
        let total = b.len() * 8;
        let mut pos = 0;
        while pos < total {
            let mut w = 0u64;
            for k in 0..8 { w = w << 8 | *b.get(pos / 8 + k).unwrap_or(&0) as u64 }
            let code = (w << (pos % 8)) >> 32;
            let (mut l, term, mut max) = self.d1[(code >> 24) as usize];
            if !term {
                while l < 32 && code < self.min[l as usize] { l += 1 }
                max = self.max[l as usize];
            }
            pos += l as usize;
            if pos > total || max < code { break }
            let r = ((max - code) >> (32 - l)) as usize;
            let Some((s, done)) = self.dict.get(r).cloned() else { break };
            if done { o.extend(s) } else {
                self.dict[r] = (vec![], true);
                let u = self.unpack(&s, depth + 1);
                o.extend_from_slice(&u);
                self.dict[r] = (u, true);
            }
        }
        o
    }
}

fn trim_trailing(mut b: &[u8], flags: usize) -> &[u8] {
    for bit in (1..16).rev() {
        if flags >> bit & 1 == 1 {
            let (mut v, mut sh) = (0usize, 0);
            for &c in b.iter().rev().take(4) {
                v |= ((c & 0x7f) as usize) << sh;
                sh += 7;
                if c & 0x80 != 0 { break }
            }
            b = &b[..b.len().saturating_sub(v)];
        }
    }
    if flags & 1 == 1 {
        if let Some(&c) = b.last() { b = &b[..b.len().saturating_sub((c & 3) as usize + 1)] }
    }
    b
}

fn raw_text(p: &Pdb, h: &Head) -> Res<Vec<u8>> {
    if h.enc != 0 { return Err("this book is protected by DRM".into()) }
    let mut o = vec![];
    let mut huff = if h.comp == 17480 { Some(Huff::new(p, h.base + h.huff.0, h.huff.1.min(4096)).ok_or("damaged MOBI compression tables")?) } else { None };
    for i in 1..=h.text_recs {
        let r = trim_trailing(p.rec(h.base + i), h.extra);
        match h.comp {
            1 => o.extend_from_slice(r),
            2 => palmdoc(r, &mut o),
            17480 => { let u = huff.as_mut().unwrap().unpack(r, 0); o.extend(u) }
            c => return Err(format!("unknown MOBI compression {c}")),
        }
        if o.len() > MAX_TOTAL { return Err("book is too large".into()) }
    }
    Ok(o)
}

type Tags = HashMap<u8, Vec<usize>>;

fn varint(b: &[u8], i: &mut usize) -> usize {
    let mut v = 0usize;
    while let Some(&c) = b.get(*i) {
        *i += 1;
        v = v << 7 | (c & 0x7f) as usize;
        if c & 0x80 != 0 { break }
    }
    v & 0xffff_ffff
}

/// Read an INDX table: labelled entries with tag values, plus its string pool.
fn index(p: &Pdb, rec: usize) -> Option<(Vec<(Vec<u8>, Tags)>, HashMap<usize, Vec<u8>>)> {
    let m = p.rec(rec);
    if !m.starts_with(b"INDX") { return None }
    let (hl, n, ncncx) = (u32be(m, 4)?, u32be(m, 24)?, u32be(m, 52)?);
    let tx = m.get(hl..)?;
    if !tx.starts_with(b"TAGX") { return None }
    let (tl, cbytes) = (u32be(tx, 4)?, u32be(tx, 8)?);
    let table: Vec<[u8; 4]> = tx.get(12..tl)?.chunks_exact(4).map(|c| [c[0], c[1], c[2], c[3]]).collect();
    let mut out = vec![];
    for r in 1..=n.min(65536) {
        let d = p.rec(rec + r);
        if !d.starts_with(b"INDX") { return None }
        let (idxt, cnt) = (u32be(d, 20)?, u32be(d, 24)?);
        for j in 0..cnt {
            let s = u16be(d, idxt + 4 + j * 2)?;
            let e = if j + 1 < cnt { u16be(d, idxt + 6 + j * 2)? } else { idxt };
            let d = d.get(s..e)?;
            let ll = *d.first()? as usize;
            let label = d.get(1..1 + ll)?.to_vec();
            let ctl = d.get(1 + ll..1 + ll + cbytes)?;
            let mut i = 1 + ll + cbytes;
            let mut ci = 0;
            let mut pend = vec![];
            for t in &table {
                if t[3] == 1 { ci += 1; continue }
                let v = *ctl.get(ci)? & t[2];
                if v == 0 { continue }
                if v == t[2] && t[2].count_ones() > 1 { pend.push((t[0], t[1], None, Some(varint(d, &mut i)))) }
                else { pend.push((t[0], t[1], Some((v >> t[2].trailing_zeros()) as usize), None)) }
            }
            let mut tags = Tags::new();
            for (tag, per, count, bytes) in pend {
                let mut v = vec![];
                match (count, bytes) {
                    (Some(c), _) => for _ in 0..c * per as usize { v.push(varint(d, &mut i)) },
                    (_, Some(b)) => { let e = (i + b).min(d.len()); while i < e { v.push(varint(d, &mut i)) } }
                    _ => {}
                }
                tags.insert(tag, v);
            }
            out.push((label, tags));
        }
    }
    let mut pool = HashMap::new();
    for k in 0..ncncx.min(1024) {
        let c = p.rec(rec + n + 1 + k);
        let mut i = 0;
        while i < c.len() {
            let at = i;
            let l = varint(c, &mut i);
            if l == 0 { break }
            pool.insert(k * 0x10000 + at, c.get(i..i + l).unwrap_or(&[]).to_vec());
            i += l;
        }
    }
    Some((out, pool))
}

fn font(r: &[u8]) -> Option<Vec<u8>> {
    let (flags, start, xl, xo) = (u32be(r, 8)?, u32be(r, 12)?, u32be(r, 16)?, u32be(r, 20)?);
    let mut d = r.get(start..)?.to_vec();
    if flags & 2 != 0 {
        let key = r.get(xo..xo + xl)?;
        if key.is_empty() { return None }
        for i in 0..d.len().min(1040) { d[i] ^= key[i % key.len()] }
    }
    if flags & 1 != 0 {
        let mut o = vec![];
        flate2::read::ZlibDecoder::new(&d[..]).take(64 << 20).read_to_end(&mut o).ok()?;
        d = o;
    }
    Some(d)
}

/// Resource number (1-based, as books refer to them) to file name.
fn resources(p: &Pdb, first: usize, end: usize, out: &mut Out) -> Res<HashMap<usize, String>> {
    let mut m = HashMap::new();
    if first == NONE { return Ok(m) }
    for (n, i) in (first..end.min(p.count())).enumerate() {
        let r = p.rec(i);
        let (name, data) = if let Some(e) = image_ext(r) { (format!("res/{:05}.{e}", n + 1), r.to_vec()) }
            else if r.starts_with(b"FONT") { match font(r) { Some(d) => (format!("res/{:05}.ttf", n + 1), d), None => continue } }
            else { continue };
        out.write(&name, &data)?;
        m.insert(n + 1, name);
    }
    Ok(m)
}

fn cover(p: &Pdb, h: &Head) -> Option<Vec<u8>> {
    let first = if h.first_img == NONE { return None } else { h.first_img + h.base };
    for t in [201, 202] {
        if let Some(o) = h.ex(t).and_then(|b| u32be(b, 0)).filter(|o| *o != NONE) {
            let r = p.rec(first + o);
            if image_ext(r).is_some() { return Some(r.to_vec()) }
        }
    }
    let r = p.rec(first);
    image_ext(r).map(|_| r.to_vec())
}

pub fn probe(p: &Path) -> Res<(Meta, Option<Vec<u8>>)> {
    let p = Pdb::open(p)?;
    let h = head(&p, 0)?;
    Ok((h.meta(), cover(&p, &h)))
}

pub fn convert(path: &Path, dir: &Path) -> Res<Book> {
    let p = Pdb::open(path)?;
    let h = head(&p, 0)?;
    let boundary = h.ex(121).and_then(|b| u32be(b, 0)).filter(|b| *b != NONE && *b < p.count());
    let mut out = Out::new(dir, "mobi")?;
    out.meta = h.meta();
    if h.version >= 8 {
        let res = resources(&p, h.first_img, p.count(), &mut out)?;
        return kf8(&p, &h, res, out);
    }
    if let Some(b) = boundary {
        if let Ok(k) = head(&p, b) {
            if k.version >= 8 && k.skel != NONE {
                let res = resources(&p, h.first_img, b, &mut out)?;
                return kf8(&p, &k, res, out);
            }
        }
    }
    let res = resources(&p, h.first_img, p.count(), &mut out)?;
    mobi6(&p, &h, res, out)
}

fn mobi6(p: &Pdb, h: &Head, res: HashMap<usize, String>, mut out: Out) -> Res<Book> {
    let raw = raw_text(p, h)?;
    if !h.utf8 && !raw.windows(5).take(4000).any(|w| w.eq_ignore_ascii_case(b"<html")) && !raw.windows(2).any(|w| w == b"<p") {
        crate::text::plain(&mut out, &decode_text(&raw), true)?;
        return out.finish("html");
    }
    // Links are byte offsets into the raw markup, so gather targets before decoding.
    let mut targets: BTreeMap<usize, ()> = BTreeMap::new();
    let mut i = 0;
    while let Some(k) = raw[i..].windows(8).position(|w| w.eq_ignore_ascii_case(b"filepos=")) {
        i += k + 8;
        let d: String = raw[i..].iter().skip_while(|c| **c == b'"' || **c == b'\'').take_while(|c| c.is_ascii_digit()).map(|c| *c as char).collect();
        if let Ok(n) = d.parse::<usize>() { targets.insert(n, ()); }
    }
    let ncx = if h.ncx != NONE { index(p, h.base + h.ncx) } else { None };
    let mut toc = vec![];
    if let Some((ents, pool)) = &ncx {
        for (_, t) in ents {
            let get = |k: u8| t.get(&k).and_then(|v| v.first()).copied();
            if let (Some(pos), Some(l)) = (get(1), get(3)) {
                targets.insert(pos, ());
                toc.push((pos, squash(&unescape(&h.dec(pool.get(&l).map(|v| v.as_slice()).unwrap_or(&[])))), get(4).unwrap_or(0)));
            }
        }
    }
    let mut cuts: Vec<(usize, usize)> = vec![]; // page-break tags: start, end
    let mut i = 0;
    while i < raw.len() {
        if raw[i] != b'<' { i += 1; continue }
        let e = tag_end(&raw, i);
        if raw[i..].len() > 14 && raw[i..i + 14].eq_ignore_ascii_case(b"<mbp:pagebreak") { cuts.push((i, e)) }
        i = e.max(i + 1);
    }
    let mut parts: Vec<(usize, usize)> = vec![];
    let mut s = 0;
    for (a, e) in cuts { if a > s { parts.push((s, a)) } s = e }
    parts.push((s, raw.len()));
    let mut merged: Vec<(usize, usize)> = vec![];
    for (a, b) in parts {
        if merged.last().is_some_and(|l| l.1 - l.0 < 600) && !merged.is_empty() { merged.last_mut().unwrap().1 = b } else { merged.push((a, b)) }
    }
    let name = |k: usize| format!("part{k:04}.html");
    let file_of = |pos: usize| name(merged.iter().rposition(|m| m.0 <= pos).unwrap_or(0));
    for (k, &(a, b)) in merged.iter().enumerate() {
        let mut bytes = Vec::with_capacity(b - a + 256);
        let mut last = a;
        for (&t, _) in targets.range(if k == 0 { 0 } else { a }..b) {
            // Never place an anchor inside a tag.
            let mut at = t.max(a);
            if let Some(lt) = raw[last.max(a)..at].iter().rposition(|&c| c == b'<') {
                let lt = last.max(a) + lt;
                if tag_end(&raw, lt) > at { at = lt }
            }
            bytes.extend_from_slice(&raw[last..at]);
            bytes.extend_from_slice(format!("<a id=\"fp{t}\"></a>").as_bytes());
            last = at;
        }
        bytes.extend_from_slice(&raw[last..b]);
        let src = h.dec(&bytes);
        let mut o = String::with_capacity(src.len());
        let sb = src.as_bytes();
        let mut i = 0;
        while i < sb.len() {
            if sb[i] != b'<' { let n = src[i..].find('<').map(|x| x + i).unwrap_or(sb.len()); o.push_str(&src[i..n]); i = n; continue }
            let e = tag_end(sb, i);
            let tag = &src[i..e];
            i = e;
            let nm = tag_name(tag);
            if ["html", "body", "head", "guide", "reference"].contains(&nm.as_str()) || nm.starts_with("mbp:") { continue }
            if let Some(f) = attr(tag, "filepos").and_then(|f| f.parse::<usize>().ok()) { o.push_str(&format!("<a href=\"{}#fp{f}\">", file_of(f))); continue }
            if nm == "img" {
                if let Some(r) = attr(tag, "recindex").and_then(|r| r.parse::<usize>().ok()).and_then(|r| res.get(&r)) { o.push_str(&format!("<img src=\"{r}\">")) }
                continue;
            }
            if (nm == "p" || nm == "div") && !tag.starts_with("</") {
                let mut st = String::new();
                if let Some(w) = attr(tag, "width") { st.push_str(&format!("text-indent:{};", w)) }
                if let Some(v) = attr(tag, "height").filter(|v| v != "0" && v != "0pt") { st.push_str(&format!("margin-top:{};", v)) }
                if let Some(v) = attr(tag, "align") { st.push_str(&format!("text-align:{};", v)) }
                let id = attr(tag, "id").map(|v| format!(" id=\"{}\"", esc(&v))).unwrap_or_default();
                o.push_str(&format!("<{nm}{id} style=\"{}\">", esc(&st)));
                continue;
            }
            o.push_str(tag);
        }
        out.html_chapter(&name(k), "", &format!("<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head><body>{}</body></html>", fix_xhtml(&o)))?;
    }
    out.toc = toc.into_iter().filter(|t| !t.1.is_empty()).map(|(pos, title, depth)| Toc { title, href: format!("{}#fp{pos}", file_of(pos)), depth }).collect();
    out.finish("html")
}

fn b32(s: &str) -> Option<usize> { usize::from_str_radix(s, 32).ok() }

fn kf8(p: &Pdb, h: &Head, res: HashMap<usize, String>, mut out: Out) -> Res<Book> {
    let raw = raw_text(p, h)?;
    let mut flows = vec![(0, raw.len())];
    if h.fdst != NONE {
        let f = p.rec(h.base + h.fdst);
        if f.starts_with(b"FDST") {
            let v: Vec<_> = (0..u32be(f, 8).unwrap_or(0).min(65536)).filter_map(|i| Some((u32be(f, 12 + i * 8)?, u32be(f, 16 + i * 8)?.min(raw.len())))).filter(|(a, b)| a <= b).collect();
            if !v.is_empty() { flows = v }
        }
    }
    let text = &raw[flows[0].0..flows[0].1];
    let num = |l: &[u8]| std::str::from_utf8(l).ok().and_then(|s| s.trim().parse::<usize>().ok());
    let skel = index(p, h.base + h.skel).ok_or("damaged AZW3 structure")?.0;
    let (frags, _) = if h.frag != NONE { index(p, h.base + h.frag).unwrap_or_default() } else { Default::default() };
    let mut parts: Vec<(usize, Vec<u8>)> = vec![];
    let mut fi = 0;
    for (_, t) in &skel {
        let n = t.get(&1).and_then(|v| v.first()).copied().unwrap_or(0);
        let Some(&[pos, len]) = t.get(&6).and_then(|v| v.get(..2)).and_then(|v| <&[usize; 2]>::try_from(v).ok()) else { continue };
        let mut base = pos + len;
        let mut b = text.get(pos..base).ok_or("damaged AZW3 structure")?.to_vec();
        for (l, ft) in frags.iter().skip(fi).take(n) {
            let flen = ft.get(&6).and_then(|v| v.get(1)).copied().unwrap_or(0);
            let ins = num(l).unwrap_or(base).saturating_sub(pos).min(b.len());
            let s = text.get(base..(base + flen).min(text.len())).unwrap_or(&[]).to_vec();
            b.splice(ins..ins, s);
            base += flen;
        }
        fi += n;
        parts.push((pos, b));
    }
    if parts.is_empty() { parts.push((0, text.to_vec())) }
    let name = |k: usize| format!("part{k:04}.html");
    let locate = |fid: usize, off: usize| -> Option<(usize, usize)> {
        let pos = num(&frags.get(fid)?.0)? + off;
        let k = parts.iter().rposition(|x| x.0 <= pos)?;
        Some((k, pos - parts[k].0))
    };
    let mut anchors: BTreeMap<(usize, usize), ()> = BTreeMap::new();
    let link = |s: &str| -> Option<(usize, usize)> { let (a, b) = s.split_once(":off:")?; locate(b32(a)?, b32(&b[..b.len().min(10)])?) };
    let docs: Vec<String> = parts.iter().map(|x| h.dec(&x.1)).collect();
    for d in &docs {
        for (i, m) in d.match_indices("kindle:pos:fid:") {
            let s: String = d[i + m.len()..].chars().take_while(|c| c.is_ascii_alphanumeric() || *c == ':').collect();
            if let Some(l) = link(&s) { anchors.insert(l, ()); }
        }
    }
    let mut toc = vec![];
    if h.ncx != NONE {
        if let Some((ents, pool)) = index(p, h.base + h.ncx) {
            for (_, t) in &ents {
                let first = |k: u8| t.get(&k).and_then(|v| v.first()).copied();
                let title = first(3).and_then(|l| pool.get(&l)).map(|b| squash(&unescape(&h.dec(b)))).unwrap_or_default();
                let at = t.get(&6).filter(|v| v.len() >= 2).and_then(|v| locate(v[0], v[1]));
                if let (Some(l), false) = (at, title.is_empty()) { anchors.insert(l, ()); toc.push((first(4).unwrap_or(0), title, l)) }
            }
        }
    }
    // Flow files (stylesheets, SVG) may reference resources and one another.
    let flow_name = |n: usize| -> String {
        let s = flows.get(n).map(|&(a, b)| &raw[a..b]).unwrap_or(&[]);
        let svg = s.windows(4).take(400).any(|w| w == b"<svg");
        format!("flow{n:04}.{}", if svg { "svg" } else { "css" })
    };
    let rewrite = |s: &str| -> String {
        let mut o = String::with_capacity(s.len());
        let mut last = 0;
        for (i, _) in s.match_indices("kindle:") {
            if i < last { continue }
            let r: String = s[i..].chars().take_while(|c| c.is_ascii_alphanumeric() || ":?=/+-.".contains(*c)).collect();
            let rep = if let Some(x) = r.strip_prefix("kindle:pos:fid:") { link(x).map(|(k, off)| format!("{}#kp{off}", name(k))) }
                else if let Some(x) = r.strip_prefix("kindle:embed:") { x.get(..4).and_then(b32).and_then(|n| res.get(&n).cloned()) }
                else if let Some(x) = r.strip_prefix("kindle:flow:") { x.get(..4).and_then(b32).map(flow_name) } else { None };
            o.push_str(&s[last..i]);
            o.push_str(rep.as_deref().unwrap_or("#"));
            last = i + r.len();
        }
        o.push_str(&s[last..]);
        o
    };
    for n in 1..flows.len() {
        let (a, b) = flows[n];
        out.write(&flow_name(n), rewrite(&h.dec(&raw[a..b])).as_bytes())?;
    }
    for (k, (_, b)) in parts.iter().enumerate() {
        let mut o = Vec::with_capacity(b.len());
        let mut last = 0;
        for (&(_, off), _) in anchors.range((k, 0)..(k + 1, 0)) {
            let mut at = off.min(b.len()).max(last);
            if let Some(lt) = b[last..at].iter().rposition(|&c| c == b'<') { if tag_end(b, last + lt) > at { at = last + lt } }
            o.extend_from_slice(&b[last..at]);
            o.extend_from_slice(format!("<a id=\"kp{off}\"></a>").as_bytes());
            last = at;
        }
        o.extend_from_slice(&b[last..]);
        out.html_chapter(&name(k), "", &fix_xhtml(&rewrite(&h.dec(&o))))?;
    }
    out.toc = toc.into_iter().map(|(depth, title, (k, off))| Toc { title, href: format!("{}#kp{off}", name(k)), depth }).collect();
    out.meta.format = "azw3".into();
    out.finish("html")
}
