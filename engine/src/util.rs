use encoding_rs::Encoding;

pub type Res<T> = Result<T, String>;

pub fn err<E: std::fmt::Display>(ctx: &str) -> impl Fn(E) -> String + '_ {
    move |e| format!("{ctx}: {e}")
}

pub fn u16be(b: &[u8], o: usize) -> Option<usize> {
    Some(u16::from_be_bytes(b.get(o..o + 2)?.try_into().ok()?) as usize)
}
pub fn u32be(b: &[u8], o: usize) -> Option<usize> {
    Some(u32::from_be_bytes(b.get(o..o + 4)?.try_into().ok()?) as usize)
}
pub fn u16le(b: &[u8], o: usize) -> Option<usize> {
    Some(u16::from_le_bytes(b.get(o..o + 2)?.try_into().ok()?) as usize)
}
pub fn u32le(b: &[u8], o: usize) -> Option<usize> {
    Some(u32::from_le_bytes(b.get(o..o + 4)?.try_into().ok()?) as usize)
}
pub fn u64le(b: &[u8], o: usize) -> Option<usize> {
    usize::try_from(u64::from_le_bytes(b.get(o..o + 8)?.try_into().ok()?)).ok()
}

pub fn esc(s: &str) -> String {
    let mut o = String::with_capacity(s.len() + 8);
    for c in s.chars() {
        match c {
            '&' => o.push_str("&amp;"),
            '<' => o.push_str("&lt;"),
            '>' => o.push_str("&gt;"),
            '"' => o.push_str("&quot;"),
            c if (c as u32) < 32 && c != '\n' && c != '\t' => {}
            c => o.push(c),
        }
    }
    o
}

fn declared_encoding(b: &[u8]) -> Option<&'static Encoding> {
    let head: String = b[..b.len().min(2048)].iter().map(|&c| (c as char).to_ascii_lowercase()).collect();
    for key in ["encoding=", "charset="] {
        if let Some(i) = head.find(key) {
            let label: String = head[i + key.len()..]
                .trim_start_matches(['"', '\'', ' '])
                .chars()
                .take_while(|c| c.is_ascii_alphanumeric() || "-_:".contains(*c))
                .collect();
            if let Some(e) = Encoding::for_label(label.as_bytes()) {
                return Some(e);
            }
        }
    }
    None
}

/// Decode text of unknown encoding: BOM, then valid UTF-8, then a declaration, then detection.
pub fn decode_text(b: &[u8]) -> String {
    if let Some((e, n)) = Encoding::for_bom(b) {
        return e.decode_without_bom_handling(&b[n..]).0.into_owned();
    }
    if let Ok(s) = std::str::from_utf8(b) {
        return s.to_string();
    }
    // A few damaged bytes in what is otherwise UTF-8. Older encodings hardly ever form valid sequences.
    let (mut good, mut bad) = (0, 0);
    for c in b.utf8_chunks() {
        good += c.valid().chars().filter(|c| !c.is_ascii()).count();
        bad += usize::from(!c.invalid().is_empty());
    }
    if good > bad * 10 { return String::from_utf8_lossy(b).into_owned() }
    if let Some(e) = declared_encoding(b) {
        if e != encoding_rs::UTF_8 && e != encoding_rs::UTF_16LE && e != encoding_rs::UTF_16BE {
            return e.decode(b).0.into_owned();
        }
    }
    let mut d = chardetng::EncodingDetector::new();
    d.feed(&b[..b.len().min(1 << 18)], true);
    d.guess(None, true).decode(b).0.into_owned()
}

pub fn pct_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut o = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            if let Some(v) = b
                .get(i + 1..i + 3)
                .filter(|h| h.iter().all(u8::is_ascii_hexdigit))
                .and_then(|h| std::str::from_utf8(h).ok())
                .and_then(|h| u8::from_str_radix(h, 16).ok())
            {
                o.push(v);
                i += 3;
                continue;
            }
        }
        o.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&o).into_owned()
}

/// Resolve `rel` against directory `base`, refusing anything that climbs out of the root.
pub fn norm_path(base: &str, rel: &str) -> Option<String> {
    let rel = rel.replace('\\', "/");
    let mut parts: Vec<&str> = if rel.starts_with('/') { vec![] } else { base.split('/').filter(|p| !p.is_empty()).collect() };
    for p in rel.split('/') {
        match p {
            "" | "." => {}
            ".." => {
                parts.pop()?;
            }
            p if p.contains('\0') => return None,
            p => parts.push(p),
        }
    }
    if parts.is_empty() { None } else { Some(parts.join("/")) }
}

pub fn dir_of(p: &str) -> &str {
    p.rfind('/').map(|i| &p[..i]).unwrap_or("")
}

pub fn ext_of(p: &str) -> String {
    let name = p.rsplit('/').next().unwrap_or(p);
    name.rfind('.').map(|i| name[i + 1..].to_lowercase()).unwrap_or_default()
}

const VOID: &[&str] = &["area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"];

/// End index (exclusive) of the tag starting at `i` (which points at '<'), honouring quotes.
pub fn tag_end(b: &[u8], i: usize) -> usize {
    let mut q = 0u8;
    let mut j = i + 1;
    while j < b.len() {
        let c = b[j];
        if q != 0 {
            if c == q { q = 0 }
        } else if c == b'"' || c == b'\'' {
            q = c
        } else if c == b'>' {
            return j + 1;
        }
        j += 1;
    }
    // Unbalanced quote: fall back to the first '>'.
    b[i..].iter().position(|&c| c == b'>').map(|p| i + p + 1).unwrap_or(b.len())
}

pub fn tag_name(tag: &str) -> String {
    tag.trim_start_matches('<')
        .trim_start_matches('/')
        .chars()
        .take_while(|c| c.is_alphanumeric() || *c == ':' || *c == '-')
        .collect::<String>()
        .to_ascii_lowercase()
}

/// Whether the '<' at `i` begins markup. Before anything else, such as a space or a digit, it is text.
fn is_markup(b: &[u8], i: usize) -> bool {
    b.get(i + 1).is_some_and(|c| c.is_ascii_alphabetic() || matches!(c, b'/' | b'!' | b'?'))
}

/// Make XHTML safe to serve as text/html: expand self-closing non-void tags, drop scripts and the XML prolog.
pub fn fix_xhtml(s: &str) -> String {
    let b = s.as_bytes();
    let mut o = String::with_capacity(s.len() + 64);
    let (mut i, mut foreign, mut style) = (0, 0i32, false);
    while i < b.len() {
        if b[i] != b'<' {
            let n = s[i..].find('<').map(|p| i + p).unwrap_or(b.len());
            o.push_str(&s[i..n]);
            i = n;
            continue;
        }
        if !is_markup(b, i) {
            o.push_str(if style { "<" } else { "&lt;" });
            i += 1;
            continue;
        }
        let rest = &s[i..];
        if rest.starts_with("<!--") {
            i = rest.find("-->").map(|p| i + p + 3).unwrap_or(b.len());
            continue;
        }
        if rest.starts_with("<![CDATA[") {
            let e = rest.find("]]>").map(|p| i + p).unwrap_or(b.len());
            let t = &s[i + 9..e.max(i + 9).min(b.len())];
            // Text, except in a stylesheet, where it only must not close the element.
            o.push_str(&if style { t.replace("</", "") } else { esc(t) });
            i = (e + 3).min(b.len());
            continue;
        }
        if rest.starts_with("<?") {
            i = rest.find('>').map(|p| i + p + 1).unwrap_or(b.len());
            continue;
        }
        let e = tag_end(b, i);
        let tag = &s[i..e];
        let name = tag_name(tag);
        let closing = tag.starts_with("</");
        let selfc = tag.ends_with("/>");
        if name == "script" {
            if !closing && !selfc {
                let low = s[e..].to_ascii_lowercase();
                i = low.find("</script").map(|p| tag_end(b, e + p)).unwrap_or(b.len());
            } else {
                i = e;
            }
            continue;
        }
        if name == "style" { style = !closing && !selfc }
        if name == "svg" || name == "math" {
            if closing { foreign -= 1 } else if !selfc { foreign += 1 }
        }
        if selfc && !name.is_empty() && foreign <= 0 && !VOID.contains(&name.as_str()) {
            o.push_str(tag[..tag.len() - 2].trim_end());
            o.push_str("></");
            o.push_str(&name);
            o.push('>');
        } else {
            o.push_str(tag);
        }
        i = e;
    }
    o
}

pub fn attr(tag: &str, name: &str) -> Option<String> {
    let low = tag.to_ascii_lowercase();
    let mut from = 0;
    while let Some(p) = low[from..].find(name) {
        let at = from + p;
        from = at + name.len();
        let before = low[..at].chars().last().unwrap_or(' ');
        if !(before.is_whitespace() || before == '"' || before == '\'') {
            continue;
        }
        let r = tag[from..].trim_start();
        if !r.starts_with('=') {
            continue;
        }
        let r = r[1..].trim_start();
        let v = match r.chars().next() {
            Some(q @ ('"' | '\'')) => r[1..].split(q).next().unwrap_or(""),
            _ => r.split(|c: char| c.is_whitespace() || c == '>').next().unwrap_or(""),
        };
        return Some(unescape(v));
    }
    None
}

fn entity(name: &str) -> Option<&'static str> {
    Some(match name {
        "nbsp" => "\u{a0}", "copy" => "©", "reg" => "®", "trade" => "™", "mdash" => "—", "ndash" => "–",
        "hellip" => "…", "laquo" => "«", "raquo" => "»", "ldquo" => "“", "rdquo" => "”", "lsquo" => "‘",
        "rsquo" => "’", "bdquo" => "„", "sbquo" => "‚", "bull" => "•", "middot" => "·", "shy" => "\u{ad}",
        "times" => "×", "deg" => "°", "sect" => "§", "para" => "¶", "euro" => "€", "pound" => "£",
        "eacute" => "é", "egrave" => "è", "ecirc" => "ê", "euml" => "ë", "agrave" => "à", "aacute" => "á",
        "acirc" => "â", "auml" => "ä", "aring" => "å", "atilde" => "ã", "aelig" => "æ", "ccedil" => "ç",
        "iacute" => "í", "igrave" => "ì", "icirc" => "î", "iuml" => "ï", "ntilde" => "ñ", "oacute" => "ó",
        "ograve" => "ò", "ocirc" => "ô", "ouml" => "ö", "otilde" => "õ", "oslash" => "ø", "uacute" => "ú",
        "ugrave" => "ù", "ucirc" => "û", "uuml" => "ü", "szlig" => "ß", "Eacute" => "É", "Auml" => "Ä",
        "Ouml" => "Ö", "Uuml" => "Ü", "Ccedil" => "Ç", "Agrave" => "À", "Aring" => "Å", "Oslash" => "Ø",
        "ensp" => "\u{2002}", "emsp" => "\u{2003}", "thinsp" => "\u{2009}", "zwnj" => "\u{200c}", "zwj" => "\u{200d}",
        "frac12" => "½", "frac14" => "¼", "frac34" => "¾", "iexcl" => "¡", "iquest" => "¿", "oelig" => "œ", "OElig" => "Œ",
        "Aacute" => "Á", "Acirc" => "Â", "Atilde" => "Ã", "AElig" => "Æ", "Egrave" => "È", "Ecirc" => "Ê", "Euml" => "Ë",
        "Igrave" => "Ì", "Iacute" => "Í", "Icirc" => "Î", "Iuml" => "Ï", "Ntilde" => "Ñ", "Ograve" => "Ò", "Oacute" => "Ó",
        "Ocirc" => "Ô", "Otilde" => "Õ", "Ugrave" => "Ù", "Uacute" => "Ú", "Ucirc" => "Û", "Yacute" => "Ý", "yacute" => "ý",
        "yuml" => "ÿ", "Yuml" => "Ÿ", "ETH" => "Ð", "eth" => "ð", "THORN" => "Þ", "thorn" => "þ", "Scaron" => "Š", "scaron" => "š",
        _ => return None,
    })
}

fn sub_entities(s: &str, xml: bool) -> String {
    if !s.contains('&') {
        return s.to_string();
    }
    let mut o = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(p) = rest.find('&') {
        o.push_str(&rest[..p]);
        rest = &rest[p..];
        let end = rest.char_indices().take(12).find(|(_, c)| *c == ';').map(|(i, _)| i);
        let rep: Option<String> = end.and_then(|e| {
            let n = &rest[1..e];
            if let Some(num) = n.strip_prefix('#') {
                let v = if let Some(h) = num.strip_prefix(['x', 'X']) { u32::from_str_radix(h, 16).ok()? } else { num.parse().ok()? };
                // As in HTML, 128-159 mean Windows-1252 characters.
                let c = if (128..160).contains(&v) { encoding_rs::WINDOWS_1252.decode_without_bom_handling(&[v as u8]).0.chars().next() } else { char::from_u32(v) };
                let c = c.filter(|c| *c as u32 >= 32 || *c == '\n' || *c == '\t').unwrap_or(' ');
                return Some(if xml { esc(&c.to_string()) } else { c.to_string() });
            }
            match n {
                "amp" | "lt" | "gt" | "quot" | "apos" if xml => Some(rest[..=e].to_string()),
                "amp" => Some("&".into()),
                "lt" => Some("<".into()),
                "gt" => Some(">".into()),
                "quot" => Some("\"".into()),
                "apos" => Some("'".into()),
                _ => entity(n).map(String::from),
            }
        });
        match rep {
            Some(r) => {
                o.push_str(&r);
                rest = &rest[end.unwrap() + 1..];
            }
            None => {
                o.push_str(if xml { "&amp;" } else { "&" });
                rest = &rest[1..];
            }
        }
    }
    o.push_str(rest);
    o
}

pub fn unescape(s: &str) -> String {
    sub_entities(s, false)
}

/// Prepare possibly sloppy XML for a strict parser: known encoding, no DTD, only standard entities.
pub fn clean_xml(b: &[u8]) -> String {
    let mut s = decode_text(b);
    if let Some(i) = s.find("<!DOCTYPE") {
        let r = &s[i..];
        let gt = r.find('>').unwrap_or(0);
        let end = match r.find('[') {
            // The internal subset ends with "]", optional space and ">".
            Some(br) if br < gt => r.match_indices(']').find_map(|(p, _)| r[p + 1..].trim_start().starts_with('>').then(|| p + 2 + r[p + 1..].find('>').unwrap_or(0))),
            _ => Some(gt + 1),
        };
        if let Some(e) = end {
            s.replace_range(i..i + e, "");
        }
    }
    if s.starts_with("<?xml") {
        if let Some(e) = s.find("?>") {
            s.replace_range(..e + 2, "");
        }
    }
    let s: String = s.chars().filter(|&c| c as u32 >= 32 || c == '\n' || c == '\t' || c == '\r').collect();
    let mut rest = s.trim_start();
    let mut o = String::with_capacity(rest.len());
    // Nothing is an entity inside CDATA.
    while let Some(i) = rest.find("<![CDATA[") {
        let e = rest[i..].find("]]>").map(|p| i + p + 3).unwrap_or(rest.len());
        o.push_str(&sub_entities(&rest[..i], true));
        o.push_str(&rest[i..e]);
        rest = &rest[e..];
    }
    o + &sub_entities(rest, true)
}

const BLOCK: &[&str] = &["p", "div", "br", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "section", "article", "td", "th", "dt", "dd", "hr", "pre", "figure", "table", "ul", "ol", "body", "figcaption", "header", "footer", "main", "aside", "nav", "address", "caption", "dl", "center", "form", "fieldset", "details", "summary"];

/// Visible text of an HTML document, block elements separated by newlines.
pub fn strip_tags(s: &str) -> String {
    let b = s.as_bytes();
    let mut o = String::with_capacity(s.len() / 2);
    let mut i = 0;
    while i < b.len() {
        if b[i] != b'<' {
            let n = s[i..].find('<').map(|p| i + p).unwrap_or(b.len());
            o.push_str(&s[i..n]);
            i = n;
            continue;
        }
        if !is_markup(b, i) {
            o.push('<');
            i += 1;
            continue;
        }
        if s[i..].starts_with("<!--") {
            i = s[i..].find("-->").map(|p| i + p + 3).unwrap_or(b.len());
            continue;
        }
        let e = tag_end(b, i);
        let tag = &s[i..e];
        let name = tag_name(tag);
        i = e;
        if !tag.starts_with("</") && !tag.ends_with("/>") && ["style", "script", "head", "title"].contains(&name.as_str()) {
            let close = format!("</{name}");
            i = s[e..].to_ascii_lowercase().find(&close).map(|p| tag_end(b, e + p)).unwrap_or(e);
        } else if BLOCK.contains(&name.as_str()) {
            o.push('\n');
        }
    }
    unescape(&o)
}

pub fn squash(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// A series number. "nan" and "inf" parse as floats but cannot be stored as JSON.
pub fn series_number(s: &str) -> f32 {
    s.trim().parse().ok().filter(|n: &f32| n.is_finite()).unwrap_or(0.0)
}

/// Natural ordering so that "page10" sorts after "page9".
pub fn natural_cmp(a: &str, b: &str) -> std::cmp::Ordering {
    use std::cmp::Ordering::*;
    let (a, b) = (a.to_lowercase(), b.to_lowercase());
    let (mut x, mut y) = (a.as_str(), b.as_str());
    loop {
        match (x.chars().next(), y.chars().next()) {
            (None, None) => return Equal,
            (None, _) => return Less,
            (_, None) => return Greater,
            (Some(c), Some(d)) if c.is_ascii_digit() && d.is_ascii_digit() => {
                let n = |s: &str| s.bytes().take_while(u8::is_ascii_digit).count();
                let (i, j) = (n(x), n(y));
                let (p, q) = (x[..i].trim_start_matches('0'), y[..j].trim_start_matches('0'));
                let o = p.len().cmp(&q.len()).then(p.cmp(q));
                if o != Equal { return o }
                x = &x[i..];
                y = &y[j..];
            }
            (Some(c), Some(d)) => {
                if c != d { return c.cmp(&d) }
                x = &x[c.len_utf8()..];
                y = &y[d.len_utf8()..];
            }
        }
    }
}

pub fn image_ext(b: &[u8]) -> Option<&'static str> {
    if b.starts_with(&[0xff, 0xd8]) { Some("jpg") }
    else if b.starts_with(b"\x89PNG") { Some("png") }
    else if b.starts_with(b"GIF8") { Some("gif") }
    else if b.starts_with(b"BM") { Some("bmp") }
    else if b.len() > 12 && &b[..4] == b"RIFF" && &b[8..12] == b"WEBP" { Some("webp") }
    else { None }
}
