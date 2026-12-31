//! Book parsing for Versowren. Every reflowable format becomes a folder of HTML chapters.
pub mod api;
pub mod book;
pub mod chm;
pub mod comic;
pub mod dict;
pub mod djvu;
pub mod epub;
pub mod fb2;
pub mod lzx;
pub mod mobi;
pub mod office;
pub mod ole;
pub mod pdf;
pub mod rar;
pub mod rtf;
pub mod search;
pub mod sync;
pub mod text;
pub mod util;
pub mod zipx;

#[cfg(target_os = "android")]
mod android;
#[cfg(not(target_os = "android"))]
mod ffi;

use book::{Book, Meta};
use sha1::{Digest, Sha1};
use std::io::Read;
use std::path::Path;
use util::*;

/// Identify a format from content first and extension second.
pub fn detect(p: &Path) -> Res<&'static str> {
    let mut head = vec![];
    std::fs::File::open(p).map_err(err("open"))?.take(4096).read_to_end(&mut head).map_err(err("read"))?;
    let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("").to_lowercase();
    let ext = ext_of(&name);
    let by_ext = match ext.as_str() { "md" | "markdown" => "md", "htm" | "html" | "xhtml" => "html", "txt" | "text" | "log" => "txt", "fb2" => "fb2", _ => "" };
    // Some PDFs have junk before the signature, but a text file may also just mention it.
    if head.starts_with(b"%PDF") || by_ext.is_empty() && head[..head.len().min(1024)].windows(5).any(|w| w == b"%PDF-") { return Ok("pdf") }
    if head.starts_with(b"AT&TFORM") { return Ok("djvu") }
    if head.starts_with(b"ITSF") { return Ok("chm") }
    if head.starts_with(b"Rar!") { return Ok("cbr") }
    if head.starts_with(b"{\\rtf") { return Ok("rtf") }
    if head.starts_with(&[0xd0, 0xcf, 0x11, 0xe0]) { return Ok("doc") }
    if head.get(60..68) == Some(b"BOOKMOBI") || head.get(60..68) == Some(b"TEXtREAd") { return Ok("mobi") }
    if [&b"PK\x03\x04"[..], b"PK\x05\x06", b"PK\x07\x08"].iter().any(|s| head.starts_with(s)) {
        if name.ends_with(".fb2.zip") || ext == "fbz" { return Ok("fb2") }
        let mut z = zipx::Zip::open(p)?;
        let names = z.names();
        let has = |n: &str| names.iter().any(|x| x == n);
        if has("META-INF/container.xml") && names.iter().any(|n| n.ends_with(".opf")) || ext == "epub" { return Ok("epub") }
        if has("word/document.xml") { return Ok("docx") }
        if z.get("mimetype").is_some_and(|m| m.starts_with(b"application/vnd.oasis.opendocument.text")) { return Ok("odt") }
        if names.iter().any(|n| n.to_lowercase().ends_with(".fb2")) { return Ok("fb2") }
        if names.iter().any(|n| ["jpg", "jpeg", "png", "webp", "gif", "bmp"].contains(&ext_of(n).as_str())) { return Ok("cbz") }
        return Err("unsupported archive".into());
    }
    if by_ext == "txt" || by_ext == "md" || by_ext == "html" { return Ok(by_ext) }
    let t = decode_text(&head).to_lowercase();
    if t.contains("<fictionbook") || by_ext == "fb2" { return Ok("fb2") }
    if t.contains("<html") || t.contains("<!doctype html") { return Ok("html") }
    Err("unsupported file type".into())
}

/// Metadata and cover picture, without unpacking the whole book.
pub fn probe(p: &Path) -> Res<(Meta, Option<Vec<u8>>)> {
    let f = detect(p)?;
    let (mut m, c) = match f {
        "epub" => epub::probe(p)?,
        "fb2" => fb2::probe(p)?,
        "mobi" => mobi::probe(p)?,
        "docx" | "odt" => office::probe_zip(p, f)?,
        "chm" => chm::probe(p)?,
        "cbz" | "cbr" => comic::probe(p)?,
        "html" => (Meta { format: f.into(), title: text::html_title(&decode_text(&std::fs::read(p).map_err(err("open"))?)), ..Default::default() }, None),
        "pdf" => (pdf::info(p).map(|x| x.0).unwrap_or(Meta { format: "pdf".into(), ..Default::default() }), None),
        _ => (Meta { format: f.into(), ..Default::default() }, None),
    };
    m.title = squash(&m.title);
    m.author = squash(&m.author);
    if m.title.is_empty() {
        let stem = p.file_name().and_then(|s| s.to_str()).unwrap_or("Untitled");
        let stem = stem.strip_suffix(".fb2.zip").unwrap_or(stem.rsplit_once('.').map(|x| x.0).unwrap_or(stem));
        m.title = squash(&stem.replace('_', " "));
    }
    Ok((m, c))
}

pub fn convert(p: &Path, dir: &Path) -> Res<Book> {
    match detect(p)? {
        "epub" => epub::convert(p, dir),
        "fb2" => fb2::convert(p, dir),
        "mobi" => mobi::convert(p, dir),
        "docx" => office::convert_docx(p, dir),
        "odt" => office::convert_odt(p, dir),
        "doc" => office::convert_doc(p, dir),
        "rtf" => rtf::convert(p, dir),
        "chm" => chm::convert(p, dir),
        "cbz" | "cbr" => comic::convert(p, dir),
        "txt" => text::convert_txt(p, dir),
        "md" => text::convert_md(p, dir),
        "html" => text::convert_html(p, dir),
        f => Err(format!("{f} files are opened page by page")),
    }
}

/// Content fingerprint used to spot duplicates and to keep progress when a file moves.
pub fn fingerprint(p: &Path) -> Res<String> {
    let mut f = std::fs::File::open(p).map_err(err("open"))?;
    let mut h = Sha1::new();
    let mut b = vec![0u8; 1 << 16];
    loop {
        let n = f.read(&mut b).map_err(err("read"))?;
        if n == 0 { break }
        h.update(&b[..n]);
    }
    Ok(h.finalize().iter().map(|x| format!("{x:02x}")).collect())
}
