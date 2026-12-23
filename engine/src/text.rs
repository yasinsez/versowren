use crate::{book::*, util::*};
use std::path::Path;

fn is_heading(l: &str) -> bool {
    let l = l.trim();
    if l.is_empty() || l.chars().count() > 70 { return false }
    let first = l.split(|c: char| !c.is_alphanumeric()).find(|w| !w.is_empty()).unwrap_or("").to_lowercase();
    const W: &[&str] = &["chapter", "part", "book", "prologue", "epilogue", "introduction", "preface", "contents", "глава", "часть", "пролог", "эпилог", "bölüm", "kısım", "önsöz", "kapitel", "teil", "chapitre", "partie", "capítulo", "capitulo", "parte", "capitolo", "rozdział"];
    let numbered = l.split_whitespace().nth(1).is_some_and(|w| w.starts_with(|c: char| c.is_ascii_digit() || "IVXLC".contains(c)));
    (W.contains(&first.as_str()) && !l.ends_with([',', ';']) && (numbered || l.split_whitespace().count() <= 2))
        || (l.split_whitespace().nth(1).is_some_and(|w| ["bölüm", "kısım"].contains(&w.to_lowercase().trim_matches('.'))) && l.starts_with(|c: char| c.is_ascii_digit()))
}

/// Turn plain text into paragraphs, undoing hard line wrapping when the file uses it.
pub fn plain(out: &mut Out, t: &str) -> Res<()> {
    let t = t.replace("\r\n", "\n").replace('\r', "\n");
    let lines: Vec<&str> = t.lines().collect();
    let non: Vec<usize> = lines.iter().map(|l| l.trim_end().chars().count()).filter(|&n| n > 0).collect();
    let max = { let mut v = non.clone(); v.sort_unstable(); v.get(v.len() * 95 / 100).copied().unwrap_or(0) };
    let wrapped = max > 40 && max < 100 && non.iter().filter(|&&n| n * 10 > max * 7).count() * 2 > non.len();
    let mut para = String::new();
    let emit = |out: &mut Out, p: &mut String| -> Res<()> {
        let s = std::mem::take(p);
        if s.trim().is_empty() { return Ok(()) }
        if is_heading(&s) { out.heading(2, &esc(s.trim())) } else { out.block(&format!("<p>{}</p>", esc(s.trim()))) }
    };
    for l in lines {
        let blank = l.trim().is_empty();
        let indented = l.starts_with("  ") || l.starts_with('\t');
        if !wrapped || blank || indented || is_heading(l) { emit(out, &mut para)? }
        if blank { continue }
        if para.ends_with('-') && para.chars().rev().nth(1).is_some_and(char::is_alphabetic) { para.pop(); } else if !para.is_empty() { para.push(' ') }
        para.push_str(l.trim());
        if !wrapped || is_heading(l) { emit(out, &mut para)? }
    }
    emit(out, &mut para)
}

pub fn convert_txt(p: &Path, dir: &Path) -> Res<Book> {
    let b = std::fs::read(p).map_err(err("open"))?;
    let mut out = Out::new(dir, "txt")?;
    plain(&mut out, &decode_text(&b))?;
    out.finish("html")
}

pub fn convert_md(p: &Path, dir: &Path) -> Res<Book> {
    use pulldown_cmark::{html, Event, Options, Parser, Tag, TagEnd};
    let s = decode_text(&std::fs::read(p).map_err(err("open"))?);
    let mut out = Out::new(dir, "md")?;
    let mut buf: Vec<Event> = vec![];
    let mut depth = 0;
    for e in Parser::new_ext(&s, Options::all()) {
        match &e {
            Event::Start(Tag::Heading { .. }) => { depth += 1; continue }
            Event::End(TagEnd::Heading(l)) => {
                let mut h = String::new();
                html::push_html(&mut h, buf.drain(..));
                out.heading(*l as usize, h.trim())?;
                depth -= 1;
                continue;
            }
            Event::Start(_) => depth += 1,
            Event::End(_) => depth -= 1,
            _ => {}
        }
        buf.push(e);
        if depth == 0 {
            let mut h = String::new();
            html::push_html(&mut h, buf.drain(..));
            out.block(&h)?;
        }
    }
    out.finish("html")
}

pub fn convert_html(p: &Path, dir: &Path) -> Res<Book> {
    let s = decode_text(&std::fs::read(p).map_err(err("open"))?);
    let mut out = Out::new(dir, "html")?;
    out.meta.title = html_title(&s);
    out.html_chapter("index.html", "", &fix_xhtml(&s))?;
    out.finish("html")
}

pub fn html_title(s: &str) -> String {
    let low = s.to_ascii_lowercase();
    low.find("<title").and_then(|i| {
        let a = tag_end(s.as_bytes(), i);
        low[a..].find("</title").map(|e| squash(&unescape(&s[a..a + e])))
    }).unwrap_or_default()
}
