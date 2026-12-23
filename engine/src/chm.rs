use crate::{book::*, lzx, util::*};
use std::collections::{HashMap, HashSet};
use std::path::Path;

struct Chm { data: Vec<u8>, base: usize, files: Vec<(String, usize, usize, usize)>, lz: Vec<u8> }

fn enc(b: &[u8], i: &mut usize) -> Option<usize> {
    let mut v = 0usize;
    loop {
        let c = *b.get(*i)?;
        *i += 1;
        v = v.checked_mul(128)? | (c & 0x7f) as usize;
        if c & 0x80 == 0 { return Some(v) }
    }
}

impl Chm {
    fn open(p: &Path) -> Res<Chm> {
        let data = std::fs::read(p).map_err(err("open"))?;
        if !data.starts_with(b"ITSF") { return Err("not a CHM file".into()) }
        Self::parse(data).ok_or_else(|| "damaged CHM file".into())
    }
    fn parse(data: Vec<u8>) -> Option<Chm> {
        let (dir, dlen) = (u64le(&data, 0x48)?, u64le(&data, 0x50)?);
        let base = if u32le(&data, 4)? >= 3 { u64le(&data, 0x58)? } else { dir + dlen };
        let sp = data.get(dir..)?;
        if !sp.starts_with(b"ITSP") { return None }
        let (hl, bl, n) = (u32le(sp, 8)?, u32le(sp, 0x10)?, u32le(sp, 0x2c)?);
        let mut files = vec![];
        for k in 0..n {
            let Some(b) = sp.get(hl + k * bl..hl + (k + 1) * bl) else { break };
            if !b.starts_with(b"PMGL") { continue }
            let end = bl.saturating_sub(u32le(b, 4)?);
            let mut i = 0x14;
            while i < end {
                let l = enc(b, &mut i)?;
                let name = String::from_utf8_lossy(b.get(i..i + l)?).into_owned();
                i += l;
                files.push((name, enc(b, &mut i)?, enc(b, &mut i)?, enc(b, &mut i)?));
            }
        }
        let mut c = Chm { data, base, files, lz: vec![] };
        c.inflate();
        Some(c)
    }
    fn inflate(&mut self) -> Option<()> {
        const P: &str = "::DataSpace/Storage/MSCompressed/";
        let ctl = self.get(&format!("{P}ControlData"))?;
        let v2 = u32le(&ctl, 8)? >= 2;
        let mul = if v2 { 0x8000 } else { 1 };
        let (interval, window, per) = (u32le(&ctl, 12)? * mul, u32le(&ctl, 16)? * mul, u32le(&ctl, 20)?);
        if !window.is_power_of_two() { return None }
        let step = (interval / (window / 2).max(1) * per).max(1);
        let content = self.get(&format!("{P}Content"))?;
        let rt = self.get(&format!("{P}Transform/{{7FC28940-9D31-11D0-9B27-00A0C91E9C7C}}/InstanceData/ResetTable"))?;
        let (n, tab, total) = (u32le(&rt, 4)?, u32le(&rt, 12)?, u64le(&rt, 16)?);
        if total > MAX_TOTAL { return None }
        let mut o: Vec<u8> = Vec::with_capacity(total.min(64 << 20));
        for g in (0..n).step_by(step) {
            let at = u64le(&rt, tab + g * 8)?;
            let end = if g + step < n { u64le(&rt, tab + (g + step) * 8)? } else { content.len() };
            let start = g * 0x8000;
            let want = total.saturating_sub(start).min(step * 0x8000);
            // A damaged group loses only its own frames.
            if content.get(at..end).and_then(|s| lzx::decode(s, window.trailing_zeros(), want, &mut o)).is_none() { o.resize(start + want, 0) }
        }
        self.lz = o;
        Some(())
    }
    fn slice(&self, f: &(String, usize, usize, usize)) -> Option<Vec<u8>> {
        if f.1 == 0 { self.data.get(self.base.checked_add(f.2)?..(self.base + f.2).checked_add(f.3)?).map(Into::into) } else { self.lz.get(f.2..f.2.checked_add(f.3)?).map(Into::into) }
    }
    fn get(&self, name: &str) -> Option<Vec<u8>> {
        self.files.iter().find(|f| f.0.eq_ignore_ascii_case(name)).and_then(|f| self.slice(f))
    }
    /// Entries of the #SYSTEM file: title, contents file, default page.
    fn system(&self) -> HashMap<usize, String> {
        let mut m = HashMap::new();
        let s = self.get("/#SYSTEM").unwrap_or_default();
        let mut i = 4;
        while let (Some(c), Some(l)) = (u16le(&s, i), u16le(&s, i + 2)) {
            if let Some(v) = s.get(i + 4..i + 4 + l) { if [0, 2, 3].contains(&c) { m.insert(c, decode_text(v.split(|x| *x == 0).next().unwrap_or(&[]))); } }
            i += 4 + l;
        }
        m
    }
}

pub fn probe(p: &Path) -> Res<(Meta, Option<Vec<u8>>)> {
    let c = Chm::open(p)?;
    Ok((Meta { format: "chm".into(), title: c.system().remove(&3).unwrap_or_default(), ..Default::default() }, None))
}

fn sitemap(s: &str) -> Vec<(usize, String, String)> {
    let b = s.as_bytes();
    let (mut depth, mut out) = (0usize, vec![]);
    let (mut name, mut local) = (String::new(), String::new());
    let mut i = 0;
    while let Some(k) = s[i..].find('<') {
        let e = tag_end(b, i + k);
        let tag = &s[i + k..e];
        i = e;
        match (tag_name(tag).as_str(), tag.starts_with("</")) {
            ("ul", false) => depth += 1,
            ("ul", true) => depth = depth.saturating_sub(1),
            ("param", _) => match attr(tag, "name").unwrap_or_default().to_lowercase().as_str() {
                "name" if name.is_empty() => name = attr(tag, "value").unwrap_or_default(),
                "local" => local = attr(tag, "value").unwrap_or_default(),
                _ => {}
            },
            ("object", true) => { if !name.is_empty() { out.push((depth.saturating_sub(1), std::mem::take(&mut name), std::mem::take(&mut local))) } name.clear(); local.clear() }
            _ => {}
        }
    }
    out
}

pub fn convert(p: &Path, dir: &Path) -> Res<Book> {
    let c = Chm::open(p)?;
    let mut out = Out::new(dir, "chm")?;
    let sys = c.system();
    out.meta.title = sys.get(&3).cloned().unwrap_or_default();
    let mut paths: HashMap<String, String> = HashMap::new();
    for f in c.files.iter().filter(|f| f.0.starts_with('/') && !f.0.ends_with('/') && !f.0.starts_with("/#") && !f.0.starts_with("/$")) {
        if let Some(n) = norm_path("", &f.0) { paths.insert(n.to_lowercase(), n); }
    }
    let is_html = |n: &str| ["htm", "html", "xhtml"].contains(&ext_of(n).as_str());
    let mut order: Vec<String> = vec![];
    let mut seen = HashSet::new();
    if let Some(d) = sys.get(&2).and_then(|d| paths.get(&d.trim_start_matches('/').to_lowercase())) { if is_html(d) && seen.insert(d.clone()) { order.push(d.clone()) } }
    let hhc = sys.get(&0).map(|s| format!("/{}", s.trim_start_matches('/'))).and_then(|n| c.get(&n))
        .or_else(|| c.files.iter().find(|f| f.0.to_lowercase().ends_with(".hhc")).and_then(|f| c.slice(f)));
    for (depth, title, local) in hhc.map(|b| sitemap(&decode_text(&b))).unwrap_or_default() {
        let local = local.rsplit("::").next().unwrap_or("").replace('\\', "/");
        let (f, frag) = local.split_once('#').map(|(a, b)| (a, format!("#{b}"))).unwrap_or((&local, String::new()));
        let Some(real) = norm_path("", &pct_decode(f)).and_then(|n| paths.get(&n.to_lowercase())).cloned() else { continue };
        out.toc.push(Toc { title, href: format!("{real}{frag}"), depth });
        if is_html(&real) && seen.insert(real.clone()) { order.push(real) }
    }
    let mut rest: Vec<String> = paths.values().filter(|n| is_html(n) && !seen.contains(*n)).cloned().collect();
    rest.sort_by(|a, b| natural_cmp(a, b));
    order.extend(rest);
    for n in &order {
        let Some(b) = c.get(&format!("/{n}")) else { continue };
        let s = decode_text(&b);
        out.html_chapter(n, &crate::text::html_title(&s), &fix_xhtml(&s))?;
    }
    for n in paths.values().filter(|n| !is_html(n)) { if let Some(b) = c.get(&format!("/{n}")) { out.write(n, &b)? } }
    out.finish("html")
}
