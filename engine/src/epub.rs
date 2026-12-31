use crate::{book::*, util::*, zipx::Zip};
use roxmltree::{Document, Node};
use std::collections::{HashMap, HashSet};
use std::path::Path;

struct Item { path: String, mime: String, props: String }

struct Opf { meta: Meta, items: HashMap<String, Item>, spine: Vec<String>, ncx: Option<String>, nav: Option<String>, cover: Option<String> }

pub fn text_of(n: Node) -> String {
    squash(&n.descendants().filter_map(|d| if d.is_text() { d.text() } else { None }).collect::<String>())
}

/// Like `text_of`, but the words of separate paragraphs do not run together.
pub fn paras_of(n: Node) -> String {
    let mut o = String::new();
    for d in n.descendants() {
        if d.is_text() { o.push_str(d.text().unwrap_or("")) }
        else if ["p", "h", "v", "subtitle", "text-author", "empty-line", "tr", "td", "th", "list-item"].contains(&d.tag_name().name()) { o.push(' ') }
    }
    squash(&o)
}

/// Fonts are often scrambled in books that are otherwise open. Any other encryption is DRM.
fn has_drm(encryption: &str) -> bool {
    const FONTS: [&str; 2] = ["http://www.idpf.org/2008/embedding", "http://ns.adobe.com/pdf/enc#RC"];
    encryption.match_indices('<').any(|(i, _)| {
        let t = &encryption[i..tag_end(encryption.as_bytes(), i)];
        !t.starts_with("</") && tag_name(t).rsplit(':').next() == Some("encryptionmethod") && !FONTS.iter().any(|f| t.contains(f))
    })
}

fn read_opf(z: &mut Zip) -> Res<Opf> {
    let opf_path = z.get("META-INF/container.xml").and_then(|c| {
        let x = clean_xml(&c);
        let d = Document::parse(&x).ok()?;
        let p = d.descendants().find(|n| n.tag_name().name() == "rootfile")?.attribute("full-path").map(pct_decode);
        p
    });
    let opf_path = opf_path.or_else(|| z.names().into_iter().find(|n| n.ends_with(".opf"))).ok_or("EPUB has no package file")?;
    let x = clean_xml(&z.get(&opf_path).ok_or("EPUB package file missing")?);
    let d = Document::parse(&x).map_err(err("EPUB package"))?;
    let base = dir_of(&opf_path);
    let mut m = Meta { format: "epub".into(), ..Default::default() };
    let (mut authors, mut cover_id) = (vec![], None);
    let mut items = HashMap::new();
    let (mut spine, mut ncx_id) = (vec![], None);
    let mut dated = u8::MAX;
    for n in d.descendants().filter(|n| n.is_element()) {
        match n.tag_name().name() {
            "title" if m.title.is_empty() => m.title = text_of(n),
            "creator" => authors.push(text_of(n)),
            "language" if m.language.is_empty() => m.language = text_of(n),
            "publisher" if m.publisher.is_empty() => m.publisher = text_of(n),
            "date" => {
                // EPUB 2 names the event; a plain date is the publication.
                let rank = match n.attributes().find(|a| a.name() == "event").map(|a| a.value()) { Some("publication" | "original-publication") => 0, None => 1, _ => 2 };
                let y: String = text_of(n).chars().take(4).collect();
                if rank < dated && !y.is_empty() { dated = rank; m.year = y }
            }
            "description" if m.description.is_empty() => m.description = strip_tags(&unescape(&text_of(n))).trim().into(),
            "meta" => {
                let c = n.attribute("content").unwrap_or("");
                match n.attribute("name").unwrap_or("") {
                    "cover" => cover_id = Some(c.to_string()),
                    "calibre:series" => m.series = c.into(),
                    "calibre:series_index" => m.series_index = series_number(c),
                    _ => match n.attribute("property").unwrap_or("") {
                        "belongs-to-collection" if m.series.is_empty() => m.series = text_of(n),
                        "group-position" if m.series_index == 0.0 => m.series_index = series_number(&text_of(n)),
                        _ => {}
                    },
                }
            }
            "item" => {
                if let (Some(id), Some(h)) = (n.attribute("id"), n.attribute("href")) {
                    if let Some(path) = norm_path(base, &pct_decode(h)) {
                        items.insert(id.to_string(), Item { path, mime: n.attribute("media-type").unwrap_or("").into(), props: n.attribute("properties").unwrap_or("").into() });
                    }
                }
            }
            "spine" => ncx_id = n.attribute("toc").map(String::from),
            "itemref" => spine.extend(n.attribute("idref").map(String::from)),
            _ => {}
        }
    }
    authors.retain(|a: &String| !a.is_empty());
    m.author = authors.join(", ");
    let ncx = ncx_id.and_then(|i| items.get(&i)).or_else(|| items.values().find(|i| i.mime.contains("dtbncx"))).map(|i| i.path.clone());
    let nav = items.values().find(|i| i.props.split(' ').any(|p| p == "nav")).map(|i| i.path.clone());
    let is_img = |i: &&Item| i.mime.starts_with("image/");
    let cover = items.values().find(|i| i.props.contains("cover-image"))
        .or_else(|| cover_id.as_ref().and_then(|c| items.get(c)).filter(is_img))
        .or_else(|| items.iter().filter(|(id, i)| is_img(i) && (id.to_lowercase().contains("cover") || i.path.to_lowercase().contains("cover"))).map(|x| x.1).min_by_key(|i| i.path.len()))
        .map(|i| i.path.clone());
    Ok(Opf { meta: m, items, spine, ncx, nav, cover })
}

pub fn probe(p: &Path) -> Res<(Meta, Option<Vec<u8>>)> {
    let mut z = Zip::open(p)?;
    let o = read_opf(&mut z)?;
    let mut cover = o.cover.and_then(|c| z.get(&c)).filter(|b| image_ext(b).is_some());
    if cover.is_none() {
        // Fall back to the first picture on the first page.
        if let Some(it) = o.spine.first().and_then(|s| o.items.get(s)) {
            if let Some(b) = z.get(&it.path) {
                let html = decode_text(&b);
                let src = html.match_indices("<im").find_map(|(i, _)| {
                    let t = &html[i..tag_end(html.as_bytes(), i)];
                    attr(t, "src").or_else(|| attr(t, "xlink:href"))
                });
                cover = src.and_then(|s| norm_path(dir_of(&it.path), &pct_decode(&s))).and_then(|s| z.get(&s)).filter(|b| image_ext(b).is_some());
            }
        }
    }
    Ok((o.meta, cover))
}

fn ncx_points(n: Node, depth: usize, base: &str, out: &mut Vec<Toc>) {
    for c in n.children().filter(|c| c.tag_name().name() == "navPoint") {
        let title = c.children().find(|x| x.tag_name().name() == "navLabel").map(text_of).unwrap_or_default();
        let src = c.children().find(|x| x.tag_name().name() == "content").and_then(|x| x.attribute("src")).unwrap_or("");
        push_toc(out, title, base, src, depth);
        ncx_points(c, depth + 1, base, out);
    }
}

fn push_toc(out: &mut Vec<Toc>, title: String, base: &str, src: &str, depth: usize) {
    let (p, frag) = src.split_once('#').map(|(a, b)| (a, Some(b))).unwrap_or((src, None));
    if title.is_empty() || p.is_empty() { return }
    if let Some(mut h) = norm_path(base, &pct_decode(p)) {
        if let Some(f) = frag { h = format!("{h}#{}", pct_decode(f)) }
        out.push(Toc { title, href: h, depth });
    }
}

fn nav_list(ol: Node, depth: usize, base: &str, out: &mut Vec<Toc>) {
    for li in ol.children().filter(|c| c.tag_name().name() == "li") {
        for c in li.children() {
            match c.tag_name().name() {
                "a" => push_toc(out, text_of(c), base, c.attribute("href").unwrap_or(""), depth),
                // A label without a link leads to the first entry below it.
                "span" => if let Some(h) = li.descendants().filter(|x| x.tag_name().name() == "a").find_map(|x| x.attribute("href")) { push_toc(out, text_of(c), base, h, depth) },
                "ol" => nav_list(c, depth + 1, base, out),
                _ => {}
            }
        }
    }
}

pub fn convert(p: &Path, dir: &Path) -> Res<Book> {
    let mut z = Zip::open(p)?;
    if let Some(e) = z.get("META-INF/encryption.xml") {
        if has_drm(&decode_text(&e)) { return Err("this book is protected by DRM".into()) }
    }
    let o = read_opf(&mut z)?;
    let mut out = Out::new(dir, "epub")?;
    out.meta = o.meta;
    let mut seen = HashSet::new();
    for id in &o.spine {
        let Some(it) = o.items.get(id) else { continue };
        if !seen.insert(it.path.clone()) { continue }
        let Some(b) = z.get(&it.path) else { continue };
        if it.mime.starts_with("image/") && !it.mime.contains("svg") { continue }
        out.html_chapter(&it.path, "", &fix_xhtml(&decode_text(&b)))?;
    }
    for n in z.names() {
        if n.ends_with('/') || seen.contains(&n) || n.starts_with("META-INF/") || n == "mimetype" || norm_path("", &n).is_none() { continue }
        if let Some(b) = z.get(&n) {
            if ["xhtml", "html", "htm"].contains(&ext_of(&n).as_str()) {
                out.write(&n, fix_xhtml(&decode_text(&b)).as_bytes())?;
            } else {
                out.write(&n, &b)?;
            }
        }
    }
    if let Some(nav) = &o.nav {
        if let Some(b) = z.get(nav) {
            let x = clean_xml(&b);
            if let Ok(d) = Document::parse(&x) {
                let navs: Vec<Node> = d.descendants().filter(|n| n.tag_name().name() == "nav").collect();
                let toc = navs.iter().find(|n| n.attributes().any(|a| a.name() == "type" && a.value().contains("toc"))).or(navs.first());
                if let Some(ol) = toc.and_then(|n| n.descendants().find(|c| c.tag_name().name() == "ol")) {
                    nav_list(ol, 0, dir_of(nav), &mut out.toc);
                }
            }
        }
    }
    if out.toc.is_empty() {
        if let Some((ncx, b)) = o.ncx.and_then(|n| z.get(&n).map(|b| (n, b))) {
            let x = clean_xml(&b);
            if let Ok(d) = Document::parse(&x) {
                if let Some(m) = d.descendants().find(|n| n.tag_name().name() == "navMap") {
                    ncx_points(m, 0, dir_of(&ncx), &mut out.toc);
                }
            }
        }
    }
    out.finish("html")
}
