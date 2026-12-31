use crate::{book::*, epub::{paras_of, text_of}, util::*, zipx::Zip};
use base64::Engine;
use roxmltree::{Document, Node};
use std::path::Path;

fn load(p: &Path) -> Res<String> {
    let mut b = std::fs::read(p).map_err(err("open"))?;
    if b.starts_with(b"PK") {
        let mut z = Zip::open(p)?;
        let n = z.names().into_iter().find(|n| n.to_lowercase().ends_with(".fb2")).ok_or("no FB2 file in archive")?;
        b = z.get(&n).ok_or("unreadable FB2 archive")?;
    }
    Ok(clean_xml(&b))
}

fn child<'a, 'b>(n: Node<'a, 'b>, name: &str) -> Option<Node<'a, 'b>> {
    n.children().find(|c| c.tag_name().name() == name)
}

fn href<'a>(n: Node<'a, '_>) -> Option<&'a str> {
    n.attributes().find(|a| a.name() == "href").map(|a| a.value())
}

fn meta(d: &Document) -> Meta {
    let mut m = Meta { format: "fb2".into(), ..Default::default() };
    let Some(t) = d.descendants().find(|n| n.tag_name().name() == "title-info") else { return m };
    let get = |k: &str| child(t, k).map(text_of).unwrap_or_default();
    m.title = get("book-title");
    m.language = get("lang");
    m.description = child(t, "annotation").map(paras_of).unwrap_or_default();
    m.year = child(t, "date").and_then(|d| d.attribute("value")).filter(|v| !v.trim().is_empty()).map(|v| v.trim().to_string()).unwrap_or_else(|| get("date")).chars().take(4).collect();
    m.author = t.children().filter(|c| c.tag_name().name() == "author").map(|a| {
        let v: Vec<String> = ["first-name", "middle-name", "last-name"].iter().filter_map(|k| child(a, k)).map(text_of).filter(|s| !s.is_empty()).collect();
        if v.is_empty() { child(a, "nickname").map(text_of).unwrap_or_default() } else { v.join(" ") }
    }).filter(|s| !s.is_empty()).collect::<Vec<_>>().join(", ");
    if let Some(s) = child(t, "sequence") {
        m.series = s.attribute("name").unwrap_or("").into();
        m.series_index = s.attribute("number").map(series_number).unwrap_or(0.0);
    }
    if let Some(p) = d.descendants().find(|n| n.tag_name().name() == "publish-info").and_then(|n| child(n, "publisher")) {
        m.publisher = text_of(p);
    }
    m
}

fn binary(d: &Document, id: &str) -> Option<Vec<u8>> {
    let n = d.descendants().find(|n| n.tag_name().name() == "binary" && n.attribute("id") == Some(id))?;
    let s: String = n.text()?.chars().filter(|c| !c.is_whitespace()).collect();
    base64::engine::general_purpose::STANDARD.decode(s).ok()
}

pub fn probe(p: &Path) -> Res<(Meta, Option<Vec<u8>>)> {
    let x = load(p)?;
    let d = Document::parse(&x).map_err(err("FB2"))?;
    let c = d.descendants().find(|n| n.tag_name().name() == "coverpage")
        .and_then(|c| c.descendants().find(|n| n.tag_name().name() == "image"))
        .and_then(href).and_then(|h| binary(&d, h.trim_start_matches('#')));
    Ok((meta(&d), c))
}

fn inline(n: Node, o: &mut String) {
    for c in n.children() {
        if c.is_text() { o.push_str(&esc(c.text().unwrap_or(""))); continue }
        if !c.is_element() { continue }
        let wrap = match c.tag_name().name() {
            "emphasis" => "em", "strong" => "strong", "strikethrough" => "s", "sub" => "sub", "sup" => "sup", "code" => "code",
            "a" => {
                let h = href(c).unwrap_or("");
                let note = c.attribute("type") == Some("note") || c.children().any(|x| x.tag_name().name() == "sup");
                // Note targets are rewritten once every section's chapter file is known.
                o.push_str(&format!("<a href=\"{}\"{}>", esc(h), if note { " epub:type=\"noteref\"" } else { "" }));
                inline(c, o);
                o.push_str("</a>");
                continue;
            }
            "image" => { image(c, o); continue }
            _ => { inline(c, o); continue }
        };
        o.push_str(&format!("<{wrap}>"));
        inline(c, o);
        o.push_str(&format!("</{wrap}>"));
    }
}

fn image(n: Node, o: &mut String) {
    if let Some(h) = href(n) { o.push_str(&format!("<img src=\"img/{}\">", esc(h.trim_start_matches('#')))) }
}

fn idattr(n: Node) -> String {
    n.attribute("id").map(|i| format!(" id=\"{}\"", esc(i))).unwrap_or_default()
}

fn title(n: Node, out: &mut Out, depth: usize, anchor: &str) -> Res<()> {
    let ps: Vec<String> = n.children().filter(|c| c.tag_name().name() == "p").map(|p| { let mut s = String::new(); inline(p, &mut s); s }).collect();
    out.heading(depth.max(1), &format!("{anchor}{}", ps.join("<br>")))
}

fn table(n: Node) -> String {
    let mut s = "<table>".to_string();
    for tr in n.children().filter(|c| c.tag_name().name() == "tr") {
        s.push_str("<tr>");
        for td in tr.children().filter(|c| c.is_element()) {
            let tag = if td.tag_name().name() == "th" { "th" } else { "td" };
            s.push_str(&format!("<{tag}{}>", idattr(td)));
            inline(td, &mut s);
            s.push_str(&format!("</{tag}>"));
        }
        s.push_str("</tr>");
    }
    s + "</table>"
}

fn block(n: Node, out: &mut Out, depth: usize) -> Res<()> {
    let simple = |n: Node, tag: &str, cls: &str| { let mut s = format!("<{tag}{cls}{}>", idattr(n)); inline(n, &mut s); s.push_str(&format!("</{tag}>")); s };
    match n.tag_name().name() {
        "section" => {
            let mut anchor = if n.attribute("id").is_some() { format!("<a{}></a>", idattr(n)) } else { String::new() };
            let titled = child(n, "title").is_some();
            if !anchor.is_empty() {
                if depth <= 2 && titled { out.flush()? }
                if !titled { out.block(&std::mem::take(&mut anchor))? }
            }
            for c in n.children() {
                // The anchor goes inside the title, which may start a new file.
                if c.tag_name().name() == "title" { title(c, out, depth + 1, &std::mem::take(&mut anchor))? } else { block(c, out, depth + 1)? }
            }
        }
        "title" => title(n, out, depth, "")?,
        "p" => out.block(&simple(n, "p", ""))?,
        "subtitle" => out.block(&simple(n, "h5", ""))?,
        "text-author" => out.block(&simple(n, "p", " style=\"text-align:right\""))?,
        "v" => out.block(&simple(n, "div", ""))?,
        "empty-line" => out.block("<br>")?,
        "image" => { let mut s = "<div style=\"text-align:center\">".to_string(); image(n, &mut s); s.push_str("</div>"); out.block(&s)? }
        "epigraph" | "cite" | "poem" | "annotation" => {
            // A quotation must not be split across files, so build it in one piece.
            let mut s = format!("<blockquote{}>", idattr(n));
            for c in n.descendants().filter(|c| ["p", "v", "text-author", "subtitle", "empty-line", "table"].contains(&c.tag_name().name())) {
                if c.tag_name().name() == "table" { s.push_str(&table(c)); continue }
                s.push_str(&simple(c, if c.tag_name().name() == "v" { "div" } else { "p" }, ""));
            }
            s.push_str("</blockquote>");
            out.block(&s)?;
        }
        "table" => out.block(&table(n))?,
        _ => {}
    }
    Ok(())
}

pub fn convert(p: &Path, dir: &Path) -> Res<Book> {
    let x = load(p)?;
    let d = Document::parse(&x).map_err(err("FB2"))?;
    let mut out = Out::new(dir, "fb2")?;
    out.meta = meta(&d);
    if let Some(i) = d.descendants().find(|n| n.tag_name().name() == "coverpage").and_then(|c| c.descendants().find(|n| n.tag_name().name() == "image")) {
        block(i, &mut out, 1)?;
        out.flush()?;
    }
    for b in d.descendants().filter(|n| n.tag_name().name() == "body") {
        out.flush()?;
        for c in b.children() { block(c, &mut out, 1)? }
    }
    for n in d.descendants().filter(|n| n.tag_name().name() == "binary") {
        if let Some((id, data)) = n.attribute("id").and_then(|i| binary(&d, i).map(|b| (i, b))) { out.write(&format!("img/{id}"), &data)? }
    }
    let book = out.finish("html")?;
    relink(dir, &book)?;
    Ok(book)
}

/// Point `href="#id"` links at the chapter file that actually contains the id.
pub fn relink(dir: &Path, b: &Book) -> Res<()> {
    let mut ids = std::collections::HashMap::new();
    let mut docs = vec![];
    for c in &b.chapters {
        let s = std::fs::read_to_string(dir.join("r").join(&c.href)).map_err(err("cache"))?;
        for (i, _) in s.match_indices(" id=\"") {
            let v = s[i + 5..].split('"').next().unwrap_or("");
            ids.entry(v.to_string()).or_insert_with(|| c.href.clone());
        }
        docs.push((c.href.clone(), s));
    }
    for (h, s) in docs {
        if !s.contains("href=\"#") { continue }
        let mut o = String::with_capacity(s.len());
        let mut last = 0;
        for (i, _) in s.match_indices("href=\"#") {
            let id = s[i + 7..].split('"').next().unwrap_or("");
            if let Some(f) = ids.get(id).filter(|f| **f != h) {
                o.push_str(&s[last..i + 6]);
                o.push_str(f);
                last = i + 6;
            }
        }
        o.push_str(&s[last..]);
        std::fs::write(dir.join("r").join(&h), o).map_err(err("cache"))?;
    }
    Ok(())
}
