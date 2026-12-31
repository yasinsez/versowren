use crate::{book::*, epub::{paras_of, text_of}, util::*, zipx::Zip};
use roxmltree::{Document, Node};
use std::collections::HashMap;
use std::path::Path;

fn at<'a>(n: Node<'a, '_>, name: &str) -> Option<&'a str> {
    n.attributes().find(|a| a.name() == name).map(|a| a.value())
}
fn kid<'a, 'b>(n: Node<'a, 'b>, name: &str) -> Option<Node<'a, 'b>> {
    n.children().find(|c| c.tag_name().name() == name)
}

pub fn probe_zip(p: &Path, format: &str) -> Res<(Meta, Option<Vec<u8>>)> {
    let mut z = Zip::open(p)?;
    let mut m = Meta { format: format.into(), ..Default::default() };
    let mut first = String::new();
    if let Some(b) = z.get(if format == "docx" { "docProps/core.xml" } else { "meta.xml" }) {
        let x = clean_xml(&b);
        if let Ok(d) = Document::parse(&x) {
            for n in d.descendants() {
                match n.tag_name().name() {
                    "title" => m.title = text_of(n),
                    "creator" => m.author = text_of(n),
                    "initial-creator" => first = text_of(n),
                    "description" => m.description = text_of(n),
                    _ => {}
                }
            }
        }
    }
    // In ODF the plain creator is whoever saved the file last.
    if !first.is_empty() { m.author = first }
    let cover = z.get("Thumbnails/thumbnail.png").or_else(|| z.get("docProps/thumbnail.jpeg"));
    Ok((m, cover.filter(|b| image_ext(b).is_some())))
}

/// Children called `name`, also those inside content controls and other wrappers.
fn within<'a, 'b>(n: Node<'a, 'b>, name: &str) -> Vec<Node<'a, 'b>> {
    n.children().flat_map(|c| match c.tag_name().name() {
        x if x == name => vec![c],
        "sdt" | "sdtContent" | "customXml" => within(c, name),
        _ => vec![],
    }).collect()
}

struct Docx { rels: HashMap<String, String>, levels: HashMap<String, usize> }

fn on(rpr: Option<Node>, k: &str) -> bool {
    rpr.and_then(|r| kid(r, k)).is_some_and(|n| !matches!(at(n, "val"), Some("0" | "false" | "none")))
}

impl Docx {
    fn pictures(&self, n: Node, o: &mut String) {
        for b in n.descendants() {
            let id = match b.tag_name().name() { "blip" => at(b, "embed"), "imagedata" => at(b, "id"), _ => None };
            if let Some(t) = id.and_then(|i| self.rels.get(i)) { o.push_str(&format!("<img src=\"{}\">", esc(t))) }
        }
    }

    fn run(&self, r: Node, o: &mut String) {
        let pr = kid(r, "rPr");
        let mut close = vec![];
        for (k, t) in [("b", "b"), ("i", "i"), ("u", "u"), ("strike", "s")] {
            if on(pr, k) { o.push_str(&format!("<{t}>")); close.push(t) }
        }
        match pr.and_then(|p| kid(p, "vertAlign")).and_then(|n| at(n, "val")) {
            Some("superscript") => { o.push_str("<sup>"); close.push("sup") }
            Some("subscript") => { o.push_str("<sub>"); close.push("sub") }
            _ => {}
        }
        for c in r.children() {
            match c.tag_name().name() {
                "t" => o.push_str(&esc(c.text().unwrap_or(""))),
                "tab" => o.push_str("&emsp;"),
                "br" | "cr" => o.push_str("<br>"),
                "noBreakHyphen" => o.push('\u{2011}'),
                "footnoteReference" | "endnoteReference" => if let Some(i) = at(c, "id") {
                    let k = if c.tag_name().name().starts_with('f') { "fn" } else { "en" };
                    o.push_str(&format!("<a epub:type=\"noteref\" href=\"#{k}{i}\"><sup>[{i}]</sup></a>"));
                },
                "drawing" | "pict" | "object" => self.pictures(c, o),
                // The same thing in several forms: use the first that has a picture.
                "AlternateContent" => for x in c.children() {
                    let n = o.len();
                    self.pictures(x, o);
                    if o.len() > n { break }
                },
                _ => {}
            }
        }
        while let Some(t) = close.pop() { o.push_str(&format!("</{t}>")) }
    }

    fn inline(&self, n: Node, o: &mut String) {
        for c in n.children() {
            match c.tag_name().name() {
                "r" => self.run(c, o),
                "hyperlink" => {
                    let h = at(c, "anchor").map(|a| format!("#{a}")).or_else(|| at(c, "id").and_then(|i| self.rels.get(i).cloned())).unwrap_or_default();
                    o.push_str(&format!("<a href=\"{}\">", esc(&h)));
                    self.inline(c, o);
                    o.push_str("</a>");
                }
                "bookmarkStart" => if let Some(n) = at(c, "name") { o.push_str(&format!("<a id=\"{}\"></a>", esc(n))) },
                "ins" | "moveTo" | "smartTag" | "sdt" | "sdtContent" | "customXml" | "fldSimple" => self.inline(c, o),
                _ => {}
            }
        }
    }

    fn para(&self, p: Node, o: &mut String) -> (usize, &'static str) {
        let pr = kid(p, "pPr");
        let style = pr.and_then(|x| kid(x, "pStyle")).and_then(|x| at(x, "val")).unwrap_or("");
        let lvl = pr.and_then(|x| kid(x, "outlineLvl")).and_then(|x| at(x, "val")).and_then(|v| v.parse::<usize>().ok()).map(|v| v + 1)
            .or_else(|| self.levels.get(style).copied()).filter(|l| *l <= 6).unwrap_or(0);
        if pr.and_then(|x| kid(x, "numPr")).is_some() && lvl == 0 { o.push_str("•&ensp;") }
        self.inline(p, o);
        let align = match pr.and_then(|x| kid(x, "jc")).and_then(|x| at(x, "val")) { Some("center") => "center", Some("right" | "end") => "right", _ => "" };
        (lvl, align)
    }

    fn flat(&self, n: Node, o: &mut String) {
        for c in n.children() {
            match c.tag_name().name() {
                "p" => { o.push_str("<p>"); self.para(c, o); o.push_str("</p>") }
                "tbl" => self.table(c, o),
                "sdt" | "sdtContent" | "customXml" => self.flat(c, o),
                _ => {}
            }
        }
    }

    fn table(&self, t: Node, o: &mut String) {
        o.push_str("<table>");
        for tr in within(t, "tr") {
            o.push_str("<tr>");
            for tc in within(tr, "tc") { o.push_str("<td>"); self.flat(tc, o); o.push_str("</td>") }
            o.push_str("</tr>");
        }
        o.push_str("</table>");
    }

    fn body(&self, n: Node, out: &mut Out) -> Res<()> {
        for c in n.children() {
            match c.tag_name().name() {
                "p" => {
                    let mut s = String::new();
                    let (l, a) = self.para(c, &mut s);
                    if l > 0 { out.heading(l, &s)? }
                    else if s.is_empty() { out.block("<p>&nbsp;</p>")? }
                    else if a.is_empty() { out.block(&format!("<p>{s}</p>"))? }
                    else { out.block(&format!("<p style=\"text-align:{a}\">{s}</p>"))? }
                }
                "tbl" => { let mut s = String::new(); self.table(c, &mut s); out.block(&s)? }
                "sdt" | "sdtContent" | "customXml" => self.body(c, out)?,
                _ => {}
            }
        }
        Ok(())
    }
}

pub fn convert_docx(p: &Path, dir: &Path) -> Res<Book> {
    let mut z = Zip::open(p)?;
    let mut out = Out::new(dir, "docx")?;
    out.meta = probe_zip(p, "docx")?.0;
    let mut dx = Docx { rels: HashMap::new(), levels: HashMap::new() };
    if let Some(b) = z.get("word/_rels/document.xml.rels") {
        let x = clean_xml(&b);
        if let Ok(d) = Document::parse(&x) {
            for r in d.descendants().filter(|n| n.tag_name().name() == "Relationship") {
                if let (Some(i), Some(t)) = (r.attribute("Id"), r.attribute("Target")) {
                    let v = if r.attribute("TargetMode") == Some("External") { t.to_string() } else { norm_path("word", t).unwrap_or_default() };
                    dx.rels.insert(i.into(), v);
                }
            }
        }
    }
    if let Some(b) = z.get("word/styles.xml") {
        let x = clean_xml(&b);
        if let Ok(d) = Document::parse(&x) {
            for s in d.descendants().filter(|n| n.tag_name().name() == "style") {
                let name = kid(s, "name").and_then(|n| at(n, "val")).unwrap_or("").to_lowercase();
                let l = name.strip_prefix("heading ").and_then(|n| n.parse().ok()).or((name == "title").then_some(1))
                    .or_else(|| kid(s, "pPr").and_then(|x| kid(x, "outlineLvl")).and_then(|x| at(x, "val")).and_then(|v| v.parse::<usize>().ok()).map(|v| v + 1));
                if let (Some(l), Some(id)) = (l, at(s, "styleId")) { dx.levels.insert(id.into(), l); }
            }
        }
    }
    let x = clean_xml(&z.get("word/document.xml").ok_or("DOCX has no document body")?);
    let d = Document::parse(&x).map_err(err("DOCX"))?;
    let body = d.descendants().find(|n| n.tag_name().name() == "body").ok_or("DOCX has no body")?;
    dx.body(body, &mut out)?;
    for (f, el, k) in [("word/footnotes.xml", "footnote", "fn"), ("word/endnotes.xml", "endnote", "en")] {
        let Some(b) = z.get(f) else { continue };
        let x = clean_xml(&b);
        let Ok(d) = Document::parse(&x) else { continue };
        for n in d.descendants().filter(|n| n.tag_name().name() == el && at(*n, "type").is_none()) {
            let i = at(n, "id").unwrap_or("0");
            let mut s = String::new();
            dx.flat(n, &mut s);
            out.block(&format!("<aside epub:type=\"footnote\" id=\"{k}{i}\"><sup>[{i}]</sup> {s}</aside>"))?;
        }
    }
    for n in z.names().into_iter().filter(|n| n.starts_with("word/media/")) {
        if let Some(b) = z.get(&n) { out.write(&n, &b)? }
    }
    let b = out.finish("html")?;
    crate::fb2::relink(dir, &b)?;
    Ok(b)
}

type Styles = HashMap<String, (bool, bool)>;

fn odt_inline(n: Node, st: &Styles, o: &mut String) {
    for c in n.children() {
        if c.is_text() { o.push_str(&esc(c.text().unwrap_or(""))); continue }
        match c.tag_name().name() {
            "span" => {
                let (b, i) = at(c, "style-name").and_then(|s| st.get(s)).copied().unwrap_or_default();
                if b { o.push_str("<b>") }
                if i { o.push_str("<i>") }
                odt_inline(c, st, o);
                if i { o.push_str("</i>") }
                if b { o.push_str("</b>") }
            }
            "s" => {
                // One space must stay breakable; only the extra ones need to be kept from collapsing.
                o.push_str(&"\u{a0}".repeat(at(c, "c").and_then(|v| v.parse().ok()).unwrap_or(1usize).clamp(1, 200) - 1));
                o.push(' ');
            }
            "tab" => o.push_str("&emsp;"),
            "line-break" => o.push_str("<br>"),
            "a" => { o.push_str(&format!("<a href=\"{}\">", esc(at(c, "href").unwrap_or("")))); odt_inline(c, st, o); o.push_str("</a>") }
            "image" => if let Some(h) = at(c, "href") { o.push_str(&format!("<img src=\"{}\">", esc(h))) },
            "note" => {
                let cite = kid(c, "note-citation").map(text_of).unwrap_or_default();
                let body = kid(c, "note-body").map(paras_of).unwrap_or_default();
                o.push_str(&format!("<a epub:type=\"noteref\" href=\"#\" title=\"{}\"><sup>[{}]</sup></a>", esc(&body), esc(&cite)));
            }
            "annotation" | "tracked-changes" => {}
            "text-box" => odt_flow(c, st, o),
            _ => odt_inline(c, st, o),
        }
    }
}

/// The content of a table cell, list item or text box, one line per block.
fn odt_flow(n: Node, st: &Styles, o: &mut String) {
    let mut line = false;
    for c in n.children() {
        match c.tag_name().name() {
            "p" | "h" => { if line { o.push_str("<br>") } odt_inline(c, st, o); line = true }
            "list" => { odt_list(c, st, o); line = false }
            "table" => { odt_table(c, st, o); line = false }
            "section" => { if line { o.push_str("<br>") } odt_flow(c, st, o); line = true }
            _ => {}
        }
    }
}

fn odt_list(n: Node, st: &Styles, o: &mut String) {
    o.push_str("<ul>");
    for li in n.children().filter(|x| ["list-item", "list-header"].contains(&x.tag_name().name())) { o.push_str("<li>"); odt_flow(li, st, o); o.push_str("</li>") }
    o.push_str("</ul>");
}

fn odt_table(n: Node, st: &Styles, o: &mut String) {
    fn rows(n: Node, st: &Styles, o: &mut String) {
        for r in n.children() {
            match r.tag_name().name() {
                "table-row" => {
                    o.push_str("<tr>");
                    for t in r.children().filter(|x| x.tag_name().name() == "table-cell") { o.push_str("<td>"); odt_flow(t, st, o); o.push_str("</td>") }
                    o.push_str("</tr>");
                }
                "table-header-rows" | "table-rows" | "table-row-group" => rows(r, st, o),
                _ => {}
            }
        }
    }
    o.push_str("<table>");
    rows(n, st, o);
    o.push_str("</table>");
}

fn odt_blocks(n: Node, st: &Styles, out: &mut Out) -> Res<()> {
    for c in n.children() {
        let mut s = String::new();
        match c.tag_name().name() {
            "h" => { odt_inline(c, st, &mut s); out.heading(at(c, "outline-level").and_then(|v| v.parse().ok()).unwrap_or(1), &s)? }
            "p" => {
                odt_inline(c, st, &mut s);
                let (b, i) = at(c, "style-name").and_then(|x| st.get(x)).copied().unwrap_or_default();
                if i { s = format!("<i>{s}</i>") }
                if b { s = format!("<b>{s}</b>") }
                out.block(&format!("<p>{}</p>", if s.is_empty() { "&nbsp;" } else { &s }))?
            }
            // Numbered headings are stored in lists.
            "list" if c.descendants().any(|x| x.tag_name().name() == "h") => odt_blocks(c, st, out)?,
            "list" => { odt_list(c, st, &mut s); out.block(&s)? }
            "table" => { odt_table(c, st, &mut s); out.block(&s)? }
            "list-item" | "list-header" | "numbered-paragraph" | "section" | "index-body" | "table-of-content" => odt_blocks(c, st, out)?,
            _ => {}
        }
    }
    Ok(())
}

pub fn convert_odt(p: &Path, dir: &Path) -> Res<Book> {
    let mut z = Zip::open(p)?;
    let mut out = Out::new(dir, "odt")?;
    out.meta = probe_zip(p, "odt")?.0;
    let x = clean_xml(&z.get("content.xml").ok_or("ODT has no content")?);
    let d = Document::parse(&x).map_err(err("ODT"))?;
    let mut st = Styles::new();
    for s in d.descendants().filter(|n| n.tag_name().name() == "style") {
        if let (Some(name), Some(t)) = (at(s, "name"), kid(s, "text-properties")) {
            st.insert(name.into(), (at(t, "font-weight") == Some("bold"), at(t, "font-style") == Some("italic")));
        }
    }
    let body = d.descendants().find(|n| n.tag_name().name() == "text" && n.parent().is_some_and(|p| p.tag_name().name() == "body")).ok_or("ODT has no text body")?;
    odt_blocks(body, &st, &mut out)?;
    for n in z.names().into_iter().filter(|n| n.starts_with("Pictures/")) {
        if let Some(b) = z.get(&n) { out.write(&n, &b)? }
    }
    out.finish("html")
}

/// Word 97-2003: follow the piece table to recover the text in reading order.
pub fn doc_text(p: &Path) -> Res<String> {
    let raw = std::fs::read(p).map_err(err("open"))?;
    let c = crate::ole::Ole::open(&raw).ok_or("not a Word document")?;
    let w = c.stream("WordDocument").ok_or("not a Word document")?;
    let flags = u16le(&w, 0x0a).ok_or("damaged Word document")?;
    if flags & 0x100 != 0 { return Err("this document is password protected".into()) }
    let t = c.stream(if flags & 0x200 != 0 { "1Table" } else { "0Table" }).ok_or("Word 95 and older files are not supported")?;
    let bad = || "damaged Word document".to_string();
    let main_len = u32le(&w, 0x4c).ok_or_else(bad)?;
    let (fc, lcb) = (u32le(&w, 0x1a2).ok_or_else(bad)?, u32le(&w, 0x1a6).ok_or_else(bad)?);
    let clx = t.get(fc..fc.saturating_add(lcb)).ok_or_else(bad)?;
    let mut i = 0;
    while clx.get(i) == Some(&1) { i += 3 + u16le(clx, i + 1).ok_or_else(bad)? }
    if clx.get(i) != Some(&2) { return Err(bad()) }
    let plc = &clx[(i + 5).min(clx.len())..];
    let n = plc.len().saturating_sub(4) / 12;
    let mut o = String::new();
    let mut cp = 0;
    for k in 0..n {
        let (a, b) = (u32le(plc, k * 4).ok_or_else(bad)?, u32le(plc, k * 4 + 4).ok_or_else(bad)?);
        let f = u32le(plc, (n + 1) * 4 + k * 8 + 2).ok_or_else(bad)?;
        let len = b.saturating_sub(a).min(main_len.saturating_sub(cp));
        cp += len;
        if f & 0x4000_0000 != 0 {
            let s = (f & 0x3fff_ffff) / 2;
            o.push_str(&encoding_rs::WINDOWS_1252.decode_without_bom_handling(w.get(s..s + len).unwrap_or(&[])).0);
        } else {
            o.push_str(&encoding_rs::UTF_16LE.decode_without_bom_handling(w.get(f..f + len * 2).unwrap_or(&[])).0);
        }
    }
    Ok(o)
}

pub fn convert_doc(p: &Path, dir: &Path) -> Res<Book> {
    let head = std::fs::read(p).map_err(err("open"))?;
    if head.starts_with(b"{\\rtf") { return crate::rtf::convert(p, dir) }
    if head.starts_with(b"PK") { return convert_docx(p, dir) }
    let raw = doc_text(p)?;
    let mut s = String::with_capacity(raw.len());
    let mut fields: Vec<bool> = vec![]; // true while inside a field's hidden instruction part
    for ch in raw.chars() {
        match ch {
            '\u{13}' => fields.push(true),
            '\u{14}' => if let Some(f) = fields.last_mut() { *f = false },
            '\u{15}' => { fields.pop(); }
            _ if fields.iter().any(|f| *f) => {}
            '\r' | '\u{7}' | '\u{c}' | '\u{b}' => s.push('\n'),
            '\u{1e}' => s.push('\u{2011}'),
            c if (c as u32) < 32 && c != '\t' => {}
            c => s.push(c),
        }
    }
    let mut out = Out::new(dir, "doc")?;
    crate::text::plain(&mut out, &s, false)?; // Word marks where paragraphs end
    out.finish("html")
}
