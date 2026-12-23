use leafmark::{book::Book, *};
use std::path::{Path, PathBuf};

fn data(n: &str) -> PathBuf { Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data").join(n) }
fn tmp(n: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("leafmark-test-{}-{n}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    d
}
fn conv(p: &Path, tag: &str) -> (Book, String, PathBuf) {
    let d = tmp(tag);
    let b = convert(p, &d).unwrap();
    let t = b.chapters.iter().filter(|_| b.kind == "html").map(|c| util::strip_tags(&std::fs::read_to_string(d.join("r").join(&c.href)).unwrap())).collect();
    (b, t, d)
}

#[test]
fn office_formats_keep_text() {
    for f in ["s.doc", "s.docx", "s.odt", "s.rtf"] {
        let (_, t, _) = conv(&data(f), f);
        assert!(t.contains("First bold and italic paragraph — with dashes."), "{f}: {t}");
        assert!(t.contains("Second chapter text çğıöşü."), "{f}: {t}");
    }
}

#[test]
fn fb2_metadata_notes_and_legacy_encoding() {
    let (b, t, d) = conv(&data("t.fb2"), "fb2");
    assert_eq!((b.meta.title.as_str(), b.meta.author.as_str(), b.meta.series.as_str()), ("Проба", "Иван Тестов", "Серия"));
    assert!(t.contains("& ещё."));
    let all: String = b.chapters.iter().map(|c| std::fs::read_to_string(d.join("r").join(&c.href)).unwrap()).collect();
    assert!(all.contains("c0003.html#n1"), "note link must point at the notes chapter");
    assert!(probe(&data("t.fb2")).unwrap().1.is_some());
}

#[test]
fn comics_sort_naturally_and_have_covers() {
    let first = |p: &Path, tag: &str| { let (b, _, d) = conv(p, tag); assert_eq!(b.chapters.len(), 3); std::fs::read(d.join("r").join(&b.chapters[0].href)).unwrap() };
    let want = first(&data("c.cbz"), "cbz");
    for f in ["r4s.cbr", "r5.cbr", "r5s.cbr"] {
        assert_eq!(first(&data(f), f), want, "{f}");
        assert_eq!(probe(&data(f)).unwrap().1.unwrap(), want, "{f} cover");
    }
}

fn epub(name: &str, files: &[(&str, &str)]) -> PathBuf {
    use std::io::Write;
    let p = std::env::temp_dir().join(format!("leafmark-{}-{name}.epub", std::process::id()));
    let mut z = zip::ZipWriter::new(std::fs::File::create(&p).unwrap());
    for (n, c) in files { z.start_file(*n, zip::write::SimpleFileOptions::default()).unwrap(); z.write_all(c.as_bytes()).unwrap(); }
    z.finish().unwrap();
    p
}
const CONTAINER: &str = r#"<container><rootfiles><rootfile full-path="O/p.opf"/></rootfiles></container>"#;

#[test]
fn epub_is_sanitised_and_confined() {
    let opf = r#"<package><metadata><dc:title xmlns:dc="x">T &nbsp; U</dc:title></metadata><manifest><item id="a" href="a%20b.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="a"/></spine></package>"#;
    let p = epub("safe", &[("META-INF/container.xml", CONTAINER), ("O/p.opf", opf), ("O/a b.xhtml", "<html><body><script>evil()</script><a id=\"x\"/><p>Hi</p></body></html>"), ("../../escape.txt", "no")]);
    let (b, t, d) = conv(&p, "safe");
    assert_eq!(b.chapters[0].href, "O/a b.xhtml");
    let h = std::fs::read_to_string(d.join("r/O/a b.xhtml")).unwrap();
    assert!(!h.contains("evil") && h.contains("<a id=\"x\"></a>") && t.contains("Hi"));
    assert!(!d.join("../escape.txt").exists() && !d.parent().unwrap().join("../escape.txt").exists());
}

#[test]
fn drm_is_reported_not_garbled() {
    let enc = r#"<encryption><EncryptedData><EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/></EncryptedData></encryption>"#;
    let p = epub("drm", &[("META-INF/container.xml", CONTAINER), ("META-INF/encryption.xml", enc), ("O/p.opf", "<package/>")]);
    assert!(convert(&p, &tmp("drm")).unwrap_err().contains("DRM"));
}

#[test]
fn damaged_files_error_without_panicking() {
    for f in ["s.doc", "s.docx", "s.odt", "s.rtf", "t.fb2", "c.cbz", "r5.cbr", "r4s.cbr"] {
        let b = std::fs::read(data(f)).unwrap();
        for k in 0..24usize {
            let mut m = b.clone();
            if k % 3 == 0 { m.truncate(b.len() * k / 24) } else { for j in 0..8 { let i = (k * 7919 + j * 104_729) % m.len(); m[i] ^= (k * 37 + j) as u8 | 1 } }
            let p = std::env::temp_dir().join(format!("leafmark-{}-fz{k}-{f}", std::process::id()));
            std::fs::write(&p, &m).unwrap();
            let d = tmp(&format!("fz{k}{f}"));
            let _ = probe(&p);
            let _ = convert(&p, &d);
            let _ = std::fs::remove_file(&p);
            let _ = std::fs::remove_dir_all(&d);
        }
    }
}

#[test]
fn search_counts_matches_in_order() {
    let mut h = vec![];
    search::find_in("The cat.\n A CAT and a  cat", "cat", 3, 10, &mut h);
    assert_eq!(h.iter().map(|x| x.nth).collect::<Vec<_>>(), [0, 1, 2]);
    assert_eq!(h[1].text, "CAT");
}
