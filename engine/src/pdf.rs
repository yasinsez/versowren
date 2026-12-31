use crate::{book::{Meta, Toc}, util::*};
use lopdf::{Dictionary, Document, Object, ObjectId};
use std::collections::{HashMap, HashSet};
use std::path::Path;

/// PDFDocEncoding: Latin-1 apart from these.
fn pdf_doc(b: &[u8]) -> String {
    const HIGH: &str = "•†‡…—–ƒ⁄‹›−‰„“”‘’‚™ﬁﬂŁŒŠŸŽıłœšž\u{fffd}€";
    b.iter().map(|&c| if (0x80..=0xa0).contains(&c) { HIGH.chars().nth(c as usize - 0x80).unwrap_or('\u{fffd}') } else { c as char }).collect()
}

fn text(o: &Object) -> Option<String> {
    let b = o.as_str().ok()?;
    Some(if b.starts_with(&[0xfe, 0xff]) { encoding_rs::UTF_16BE.decode(&b[2..]).0.into_owned() }
        else if b.starts_with(&[0xff, 0xfe]) { encoding_rs::UTF_16LE.decode(&b[2..]).0.into_owned() }
        // Mostly high bytes means some other alphabet, written by a program that ignored the standard.
        else if std::str::from_utf8(b).is_err() && b.iter().filter(|c| !c.is_ascii()).count() * 3 < b.len() { pdf_doc(b) }
        else { decode_text(b) })
}

fn deref<'a>(d: &'a Document, o: &'a Object) -> &'a Object { d.dereference(o).map(|x| x.1).unwrap_or(o) }

fn named<'a>(d: &'a Document, node: &'a Dictionary, key: &[u8], depth: usize) -> Option<&'a Object> {
    if depth > 24 { return None }
    if let Ok(n) = node.get(b"Names").map(|o| deref(d, o)).and_then(|o| o.as_array()) {
        for c in n.chunks(2) { if c.len() == 2 && deref(d, &c[0]).as_str().ok() == Some(key) { return Some(deref(d, &c[1])) } }
    }
    let kids = node.get(b"Kids").map(|o| deref(d, o)).and_then(|o| o.as_array()).ok()?;
    kids.iter().find_map(|k| named(d, deref(d, k).as_dict().ok()?, key, depth + 1))
}

fn page_of(d: &Document, dest: &Object, pages: &HashMap<ObjectId, usize>, depth: usize) -> Option<usize> {
    if depth > 4 { return None }
    match deref(d, dest) {
        Object::Array(a) => match a.first()? { Object::Reference(r) => pages.get(r).copied(), Object::Integer(i) => usize::try_from(*i).ok(), _ => None },
        Object::Dictionary(x) => page_of(d, x.get(b"D").ok()?, pages, depth + 1),
        Object::Name(k) | Object::String(k, _) => {
            let c = d.catalog().ok()?;
            let old = c.get(b"Dests").ok().and_then(|o| deref(d, o).as_dict().ok()).and_then(|x| x.get(k).ok());
            let t = old.or_else(|| named(d, deref(d, deref(d, c.get(b"Names").ok()?).as_dict().ok()?.get(b"Dests").ok()?).as_dict().ok()?, k, 0))?;
            page_of(d, t, pages, depth + 1)
        }
        _ => None,
    }
}

/// Title, author and outline. Rendering is done by the platform.
pub fn info(p: &Path) -> Res<(Meta, Vec<Toc>)> {
    let mut m = Meta { format: "pdf".into(), ..Default::default() };
    if std::fs::metadata(p).map_err(err("open"))?.len() > 200 << 20 { return Ok((m, vec![])) }
    let d = Document::load(p).map_err(err("PDF"))?;
    if d.is_encrypted() { return Ok((m, vec![])) }
    if let Some(i) = d.trailer.get(b"Info").ok().and_then(|o| deref(&d, o).as_dict().ok()) {
        let g = |k: &[u8]| i.get(k).ok().and_then(|o| text(deref(&d, o))).map(|s| squash(&s)).unwrap_or_default();
        m.title = g(b"Title");
        m.author = g(b"Author");
    }
    let pages: HashMap<ObjectId, usize> = d.get_pages().into_iter().map(|(n, id)| (id, n as usize - 1)).collect();
    let mut toc = vec![];
    let mut seen = HashSet::new();
    let first = d.catalog().ok().and_then(|c| c.get(b"Outlines").ok()).and_then(|o| deref(&d, o).as_dict().ok()).and_then(|o| o.get(b"First").ok()).and_then(|o| o.as_reference().ok());
    let mut stack: Vec<(ObjectId, usize)> = first.into_iter().map(|f| (f, 0)).collect();
    while let Some((id, depth)) = stack.pop() {
        if !seen.insert(id) || toc.len() > 20_000 { continue }
        let Ok(x) = d.get_object(id).and_then(|o| o.as_dict()) else { continue };
        let dest = x.get(b"Dest").ok().or_else(|| x.get(b"A").ok().and_then(|a| deref(&d, a).as_dict().ok()).and_then(|a| a.get(b"D").ok()));
        if let (Some(t), Some(n)) = (x.get(b"Title").ok().and_then(|o| text(deref(&d, o))), dest.and_then(|o| page_of(&d, o, &pages, 0))) {
            toc.push(Toc { title: squash(&t), href: n.to_string(), depth });
        }
        if let Ok(n) = x.get(b"Next").and_then(|o| o.as_reference()) { stack.push((n, depth)) }
        if let Ok(c) = x.get(b"First").and_then(|o| o.as_reference()) { stack.push((c, depth + 1)) }
    }
    Ok((m, toc))
}
