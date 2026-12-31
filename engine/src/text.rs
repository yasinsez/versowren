use crate::{book::*, util::*};
use std::path::Path;

fn is_heading(l: &str) -> bool {
    let l = l.trim();
    if l.is_empty() || l.chars().count() > 70 { return false }
    let first = l.split(|c: char| !c.is_alphanumeric()).find(|w| !w.is_empty()).unwrap_or("").to_lowercase();
    const W: &[&str] = &["chapter", "part", "book", "prologue", "epilogue", "introduction", "preface", "contents", "глава", "часть", "пролог", "эпилог", "bölüm", "kısım", "önsöz", "kapitel", "teil", "chapitre", "partie", "capítulo", "capitulo", "parte", "capitolo", "rozdział"];
    let mut words = l.split_whitespace().skip(1);
    let numbered = words.next().is_some_and(|w| {
        let n = w.split(|c: char| !c.is_alphanumeric()).next().unwrap_or("");
        // "Part I had missed" is a sentence, "Part I The Sea" is not.
        let pronoun = w == "I" && words.next().is_some_and(|x| x.starts_with(char::is_lowercase));
        w.starts_with(|c: char| c.is_ascii_digit()) || (!n.is_empty() && n.chars().all(|c| "IVXLCDM".contains(c)) && !pronoun)
    });
    (W.contains(&first.as_str()) && !l.ends_with([',', ';']) && (numbered || l.split_whitespace().count() <= 2))
        || (l.split_whitespace().nth(1).is_some_and(|w| ["bölüm", "kısım"].contains(&w.to_lowercase().trim_matches('.'))) && l.starts_with(|c: char| c.is_ascii_digit()))
}

/// White space that starts every line, when paragraphs are still marked in some other way.
fn margin(lines: &[&str]) -> usize {
    let mut full = lines.iter().filter(|l| !l.trim().is_empty());
    let Some(first) = full.next() else { return 0 };
    let mut m = &first[..first.len() - first.trim_start().len()];
    for l in full {
        let n = m.char_indices().zip(l.chars()).find(|((_, a), b)| a != b).map(|((i, _), _)| i).unwrap_or(m.len().min(l.len()));
        m = &m[..n];
    }
    let marked = lines.iter().any(|l| l.trim().is_empty() || l[m.len()..].starts_with([' ', '\t']));
    if marked { m.len() } else { 0 }
}

/// Turn plain text into paragraphs. `unwrap` undoes hard line wrapping when the text uses it.
pub fn plain(out: &mut Out, t: &str, unwrap: bool) -> Res<()> {
    let t = t.replace("\r\n", "\n").replace('\r', "\n");
    let mut lines: Vec<&str> = t.lines().collect();
    let m = margin(&lines);
    for l in &mut lines { *l = l.get(m..).unwrap_or("") }
    let non: Vec<usize> = lines.iter().map(|l| l.trim_end().chars().count()).filter(|&n| n > 0).collect();
    let max = { let mut v = non.clone(); v.sort_unstable(); v.get(v.len() * 95 / 100).copied().unwrap_or(0) };
    let wrapped = unwrap && max > 40 && max < 100 && non.iter().filter(|&&n| n * 10 > max * 7).count() * 2 > non.len();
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
    plain(&mut out, &decode_text(&b), true)?;
    out.finish("html")
}

pub fn convert_md(p: &Path, dir: &Path) -> Res<Book> {
    use pulldown_cmark::{html, Event, Options, Parser, Tag, TagEnd};
    let s = decode_text(&std::fs::read(p).map_err(err("open"))?);
    let mut out = Out::new(dir, "md")?;
    let mut buf: Vec<Event> = vec![];
    let mut depth = 0;
    let mut anchor = String::new();
    // Blocks are written one at a time, so footnotes are numbered here and not by the HTML writer.
    let mut notes: Vec<String> = vec![];
    let mut number = |n: &str| notes.iter().position(|x| x == n).unwrap_or_else(|| { notes.push(n.into()); notes.len() - 1 }) + 1;
    // Nothing here can show maths, and prices look like it.
    for e in Parser::new_ext(&s, Options::all() - Options::ENABLE_MATH) {
        let e = match e {
            Event::Start(Tag::Heading { id, .. }) if depth == 0 => {
                anchor = id.map(|i| format!("<a id=\"{}\"></a>", esc(&i))).unwrap_or_default();
                depth = 1;
                continue;
            }
            // Inside a quotation or list a heading is part of that block.
            Event::End(TagEnd::Heading(l)) if depth == 1 => {
                let mut h = std::mem::take(&mut anchor);
                html::push_html(&mut h, buf.drain(..));
                out.heading(l as usize, h.trim())?;
                depth = 0;
                continue;
            }
            Event::FootnoteReference(n) => Event::InlineHtml(format!("<sup class=\"footnote-reference\"><a href=\"#{}\">{}</a></sup>", esc(&n), number(&n)).into()),
            Event::Start(Tag::FootnoteDefinition(n)) => {
                depth += 1;
                Event::Html(format!("<div class=\"footnote-definition\" id=\"{}\"><sup class=\"footnote-definition-label\">{}</sup>\n", esc(&n), number(&n)).into())
            }
            Event::End(TagEnd::FootnoteDefinition) => { depth -= 1; Event::Html("</div>\n".into()) }
            e => {
                match e { Event::Start(_) => depth += 1, Event::End(_) => depth -= 1, _ => {} }
                e
            }
        };
        buf.push(e);
        if depth == 0 {
            let mut h = String::new();
            html::push_html(&mut h, buf.drain(..));
            out.block(&h)?;
        }
    }
    let b = out.finish("html")?;
    crate::fb2::relink(dir, &b)?;
    Ok(b)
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
