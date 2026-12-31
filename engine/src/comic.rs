use crate::{book::*, util::*, zipx::Zip};
use std::path::Path;

fn is_img(n: &str) -> bool {
    ["jpg", "jpeg", "png", "gif", "webp", "bmp"].contains(&ext_of(n).as_str()) && !n.contains("__MACOSX") && !n.rsplit('/').next().unwrap_or("").starts_with('.')
}

/// Visit every image in the archive; the callback gets the name and bytes.
fn rar_each(p: &Path, stop_after: Option<&str>, f: &mut dyn FnMut(&str, Vec<u8>) -> Res<()>) -> Res<Vec<String>> { crate::rar::each(p, stop_after, f) }

fn info(b: &[u8]) -> Meta {
    let x = clean_xml(b);
    let mut m = Meta::default();
    if let Ok(d) = roxmltree::Document::parse(&x) {
        for n in d.descendants().filter(|n| n.is_element()) {
            let t = || crate::epub::text_of(n);
            match n.tag_name().name() { "Title" => m.title = t(), "Writer" => m.author = t(), "Series" => m.series = t(), "Number" => m.series_index = series_number(&t()), "Year" => m.year = t(), "Summary" => m.description = t(), "Publisher" => m.publisher = t(), "LanguageISO" => m.language = t(), _ => {} }
        }
    }
    m
}

fn is_rar(p: &Path) -> bool {
    let mut b = [0u8; 4];
    std::fs::File::open(p).and_then(|mut f| std::io::Read::read_exact(&mut f, &mut b)).is_ok() && &b == b"Rar!"
}

pub fn probe(p: &Path) -> Res<(Meta, Option<Vec<u8>>)> {
    if is_rar(p) {
        let mut names: Vec<String> = crate::rar::names(p)?.into_iter().filter(|n| is_img(n)).collect();
        names.sort_by(|a, b| natural_cmp(a, b));
        let mut c = None;
        if let Some(first) = names.first() { rar_each(p, Some(first), &mut |n, b| { if n == first { c = Some(b) } Ok(()) })?; }
        c = c.filter(|b| image_ext(b).is_some());
        if c.is_none() {
            // The first file is damaged or not a picture, so look for the first real one.
            let mut best: Option<(String, Vec<u8>)> = None;
            rar_each(p, None, &mut |n, b| {
                if is_img(n) && image_ext(&b).is_some() && best.as_ref().is_none_or(|x| natural_cmp(n, &x.0).is_lt()) { best = Some((n.into(), b)) }
                Ok(())
            })?;
            c = best.map(|x| x.1);
        }
        return Ok((Meta { format: "cbr".into(), ..Default::default() }, c));
    }
    let mut z = Zip::open(p)?;
    let mut m = z.get("ComicInfo.xml").map(|b| info(&b)).unwrap_or_default();
    m.format = "cbz".into();
    let mut names: Vec<String> = z.names().into_iter().filter(|n| is_img(n)).collect();
    if names.is_empty() { return Err("no pictures in archive".into()) }
    names.sort_by(|a, b| natural_cmp(a, b));
    Ok((m, names.iter().find_map(|n| z.get(n).filter(|b| image_ext(b).is_some()))))
}

pub fn convert(p: &Path, dir: &Path) -> Res<Book> {
    let rar = is_rar(p);
    let mut out = Out::new(dir, if rar { "cbr" } else { "cbz" })?;
    let mut pages: Vec<(String, String)> = vec![];
    let mut save = |out: &mut Out, n: &str, b: Vec<u8>| -> Res<()> {
        if let Some(e) = image_ext(&b) { let f = format!("p{:05}.{e}", pages.len()); out.write(&f, &b)?; pages.push((n.into(), f)) }
        Ok(())
    };
    if rar { rar_each(p, None, &mut |n, b| if is_img(n) { save(&mut out, n, b) } else { Ok(()) })?; } else {
        let mut z = Zip::open(p)?;
        if let Some(b) = z.get("ComicInfo.xml") { out.meta = info(&b); out.meta.format = "cbz".into() }
        for n in z.names().into_iter().filter(|n| is_img(n)) { if let Some(b) = z.get(&n) { save(&mut out, &n, b)? } }
    }
    pages.sort_by(|a, b| natural_cmp(&a.0, &b.0));
    let mut folder = String::new();
    for (i, (n, f)) in pages.into_iter().enumerate() {
        let d = dir_of(&n).to_string();
        if d != folder && !d.is_empty() { out.toc.push(Toc { title: d.rsplit('/').next().unwrap_or("").into(), href: i.to_string(), depth: 0 }); folder = d }
        out.chapters.push(Chapter { href: f, title: String::new(), chars: 0 });
    }
    out.finish("images")
}
