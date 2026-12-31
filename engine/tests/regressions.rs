//! Bugs that were found and fixed, one test each, and checks that the fixes do not go too far.
use leafmark::{book::Book, sync::{BookState, MarkState, Record}, *};
use std::io::Write;
use std::path::{Path, PathBuf};

fn data(n: &str) -> PathBuf { Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data").join(n) }
fn tmp(n: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("leafmark-bugs-{}-{n}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    let _ = std::fs::remove_file(&d);
    d
}
fn file(name: &str, b: &[u8]) -> PathBuf { let p = tmp(name); std::fs::write(&p, b).unwrap(); p }
fn zip(name: &str, files: &[(&str, &[u8])]) -> PathBuf {
    let p = tmp(name);
    let mut z = zip::ZipWriter::new(std::fs::File::create(&p).unwrap());
    for (n, c) in files { z.start_file(*n, zip::write::SimpleFileOptions::default()).unwrap(); z.write_all(c).unwrap(); }
    z.finish().unwrap();
    p
}

/// A converted book, the markup of all its chapters, and their visible text.
struct Done { book: Book, html: String, text: String, dir: PathBuf }
fn conv(p: &Path) -> Done {
    let dir = tmp(&format!("{}-out", p.file_name().unwrap().to_str().unwrap()));
    let book = convert(p, &dir).unwrap();
    let html: String = book.chapters.iter().map(|c| std::fs::read_to_string(dir.join("r").join(&c.href)).unwrap()).collect();
    let text = util::squash(&util::strip_tags(&html));
    Done { book, html, text, dir }
}
fn hits(d: &Done, q: &str) -> usize { search::search(&d.dir, q, 100).unwrap().len() }

const CONTAINER: &str = r#"<container><rootfiles><rootfile full-path="O/p.opf"/></rootfiles></container>"#;
/// An EPUB with one page. `meta` goes in the package metadata.
fn epub(name: &str, meta: &str, page: &str, extra: &[(&str, &str)]) -> PathBuf {
    let opf = format!(r#"<package xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf"><metadata>{meta}</metadata><manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/><item id="n" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="a"/></spine></package>"#);
    let page = format!("<html><body>{page}</body></html>");
    let mut f: Vec<(&str, &[u8])> = vec![("META-INF/container.xml", CONTAINER.as_bytes()), ("O/p.opf", opf.as_bytes()), ("O/a.xhtml", page.as_bytes())];
    f.extend(extra.iter().map(|(n, c)| (*n, c.as_bytes())));
    zip(&format!("{name}.epub"), &f)
}
fn fb2(name: &str, info: &str, body: &str) -> PathBuf {
    file(&format!("{name}.fb2"), format!(r##"<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns:l="http://www.w3.org/1999/xlink"><description><title-info><book-title>T</book-title>{info}</title-info></description><body>{body}</body></FictionBook>"##).as_bytes())
}
fn docx(name: &str, body: &str, extra: &[(&str, &[u8])]) -> PathBuf {
    let x = format!(r#"<w:document xmlns:w="w" xmlns:r="r" xmlns:a="a" xmlns:mc="mc"><w:body>{body}</w:body></w:document>"#);
    let mut f: Vec<(&str, &[u8])> = vec![("word/document.xml", x.as_bytes())];
    f.extend(extra);
    zip(&format!("{name}.docx"), &f)
}
fn odt(name: &str, body: &str, meta: &str) -> PathBuf {
    let x = format!(r#"<office:document-content xmlns:office="o" xmlns:text="t" xmlns:table="tb"><office:body><office:text>{body}</office:text></office:body></office:document-content>"#);
    let m = format!(r#"<office:document-meta xmlns:office="o" xmlns:meta="m" xmlns:dc="d"><office:meta>{meta}</office:meta></office:document-meta>"#);
    zip(&format!("{name}.odt"), &[("mimetype", b"application/vnd.oasis.opendocument.text"), ("content.xml", x.as_bytes()), ("meta.xml", m.as_bytes())])
}

// ---- text and markup helpers ----

/// One damaged byte must not turn every accented letter in a UTF-8 book into two wrong ones.
#[test]
fn one_bad_byte_does_not_garble_a_utf8_book() {
    let mut b = "Çocuğun gözleri ışıl ışıldı. ".repeat(50).into_bytes();
    b.extend(b"\xff");
    b.extend(" Şimdi öğle oldu.".as_bytes());
    let t = util::decode_text(&b);
    assert!(t.contains("Çocuğun gözleri") && t.contains("Şimdi öğle"), "{}", t.chars().take(60).collect::<String>());
}

/// In HTML a "<" that is not followed by a letter, "/", "!" or "?" is ordinary text.
#[test]
fn a_less_than_sign_in_html_is_text() {
    let t = util::squash(&util::strip_tags("<p>If 3 < 5 then stop.</p><p>Next.</p>"));
    assert_eq!(t, "If 3 < 5 then stop. Next.");
}

/// The text of elements that a browser shows on separate lines must not run together for search.
#[test]
fn block_elements_separate_words() {
    let tags = ["figcaption", "header", "footer", "main", "aside", "nav", "address", "caption"];
    let bad: Vec<_> = tags.iter().filter(|t| util::squash(&util::strip_tags(&format!("<{t}>one</{t}><{t}>two</{t}>"))) != "one two").collect();
    assert!(bad.is_empty(), "words run together in {bad:?}");
}

/// These are HTML 4 entities like the ones already handled, and common in Spanish and French books.
#[test]
fn accented_capital_entities_are_decoded() {
    assert_eq!(util::unescape("&Aacute;ngel &Oacute;scar &Egrave;ve &Ntilde;u &Iacute;ndice"), "Ángel Óscar Ève Ñu Índice");
}

/// HTML maps numeric references 128-159 to Windows-1252, and old books rely on it.
#[test]
fn numeric_references_use_windows_1252() {
    assert_eq!(util::unescape("it&#146;s 1914&#150;1918"), "it’s 1914–1918");
}

/// "%+5" is not a percent escape.
#[test]
fn percent_decoding_needs_two_hex_digits() {
    assert_eq!(util::pct_decode("50%+5.html"), "50%+5.html");
}

/// Entities are not expanded inside CDATA, so a cleaned "&" there must stay as it is.
#[test]
fn cdata_keeps_its_ampersand() {
    let p = epub("cdata", "<dc:title><![CDATA[Tom & Jerry]]></dc:title>", "<p>x</p>", &[]);
    assert_eq!(probe(&p).unwrap().0.title, "Tom & Jerry");
}

/// Whitespace between "]" and ">" at the end of a DOCTYPE is legal XML.
#[test]
fn doctype_with_space_before_the_end_is_accepted() {
    let p = file("doctype.fb2", b"<?xml version=\"1.0\"?><!DOCTYPE FictionBook [\n<!ENTITY nbsp \"&#160;\">\n]\n><FictionBook><body><section><p>Hello.</p></section></body></FictionBook>");
    let r = convert(&p, &tmp("doctype-out"));
    assert!(r.is_ok(), "{:?}", r.err());
}

/// CDATA holds text. Writing it out unescaped turns it into markup and lets scripts through.
#[test]
fn cdata_in_a_page_stays_text() {
    let d = conv(&epub("cdatapage", "", "<p>Type <![CDATA[<script>evil()</script>]]> here</p>", &[]));
    assert!(!d.html.contains("<script"), "{}", d.html);
}

// ---- search ----

/// Text copied from a book may hold soft hyphens. They are removed from the text, so also from the query.
#[test]
fn search_ignores_soft_hyphens_in_the_query() {
    let mut h = vec![];
    search::find_in("a wonderful day", "won\u{ad}der\u{ad}ful", 0, 10, &mut h);
    assert_eq!(h.len(), 1);
}

// ---- plain text and Markdown ----

/// A sentence that begins with "Book" or "Part" is not a chapter heading.
#[test]
fn ordinary_sentences_are_not_headings() {
    let d = conv(&file("sentences.txt", "Chapter 1\n\nIt rained.\n\nBook Club night was moved to Friday.\n\nPart Labrador, part poodle, he ran.\n".as_bytes()));
    assert_eq!(d.book.toc.iter().map(|t| t.title.as_str()).collect::<Vec<_>>(), ["Chapter 1"]);
}

/// A left margin on every line does not make every line a paragraph.
#[test]
fn wrapped_text_with_a_margin_is_joined() {
    let l = "    The road went on for many miles between the hills and the sea, and no\n    one was on it but the two of them, walking slowly with their heads down\n    against the wind, which had been blowing from the west since that noon.\n";
    let d = conv(&file("margin.txt", format!("{l}\n{l}").as_bytes()));
    assert_eq!(d.html.matches("<p>").count(), 2);
}

/// Word marks the end of each paragraph, so paragraphs of similar length must not be joined as wrapped lines.
#[test]
fn doc_paragraphs_stay_separate() {
    let d = conv(&data("dialogue.doc"));
    assert_eq!(d.html.matches("<p>").count(), 4, "{}", d.html);
}

/// A heading inside a quotation must leave balanced markup.
#[test]
fn markdown_heading_in_a_quote_is_well_formed() {
    let d = conv(&file("quote.md", b"> # Notice\n> Read this.\n\nAfter.\n"));
    let body = d.html.split("<body>").nth(1).unwrap().split("</body>").next().unwrap();
    let r = roxmltree::Document::parse(&format!("<b>{body}</b>")).map(|_| ());
    assert!(r.is_ok(), "{r:?}: {body}");
}

/// Footnotes are numbered through the document, not from 1 in every paragraph.
#[test]
fn markdown_footnotes_have_different_numbers() {
    let d = conv(&file("foot.md", b"One.[^a]\n\nTwo.[^b]\n\n[^a]: First.\n\n[^b]: Second.\n"));
    let n: Vec<&str> = d.html.split("footnote-reference\">").skip(1).map(|x| util::strip_tags(x.split("</sup>").next().unwrap()).leak() as &str).collect();
    assert_eq!(n, ["1", "2"], "{}", d.html);
}

/// A heading's own id is the target of links in the document.
#[test]
fn markdown_heading_ids_are_kept() {
    let d = conv(&file("ids.md", b"[Go](#intro)\n\n### Introduction {#intro}\n\nText.\n"));
    assert!(d.html.contains("id=\"intro\""), "{}", d.html);
}

/// There is no maths in "US$20 to US$30".
#[test]
fn markdown_prices_are_not_maths() {
    let d = conv(&file("price.md", b"It costs US$20 to US$30 a night.\n"));
    assert!(d.text.contains("US$20 to US$30"), "{}", d.html);
}

// ---- detection ----

/// Two letters are not enough to call a file a zip archive.
#[test]
fn a_text_file_beginning_with_pk_is_text() {
    assert_eq!(detect(&file("pk.txt", b"PK was late again.")), Ok("txt"));
}

/// A document that mentions the PDF signature is not a PDF.
#[test]
fn a_document_about_pdf_is_not_a_pdf() {
    assert_eq!(detect(&file("about.md", b"# File types\n\nA PDF file begins with %PDF-1.7 and a newline.\n")), Ok("md"));
}

const GIF: &[u8] = b"GIF89a\x01\x00\x01\x00\x00\x00\x00;";

/// The comic reader accepts GIF and BMP pages, so an archive of them must be recognised.
#[test]
fn comics_with_gif_pages_open() {
    let r = convert(&zip("gif.cbz", &[("1.gif", GIF), ("2.gif", GIF)]), &tmp("gif-out"));
    assert_eq!(r.map(|b| b.chapters.len()), Ok(2));
}

/// Pages that are not pictures are left out of the book, so they must not become its cover.
#[test]
fn comic_cover_is_a_real_picture() {
    let c = probe(&zip("cover.cbz", &[("0.jpg", b""), ("1.jpg", b"\xff\xd8\xff\xe0page")])).unwrap().1;
    assert_eq!(c.as_deref(), Some(&b"\xff\xd8\xff\xe0page"[..]));
}

// ---- EPUB ----

/// Many shops obfuscate fonts and encrypt the text in the same book.
#[test]
fn drm_is_found_next_to_obfuscated_fonts() {
    let enc = r#"<encryption><EncryptedData><EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/></EncryptedData><EncryptedData><EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/></EncryptedData></encryption>"#;
    let r = convert(&epub("drmfont", "", "<p>x</p>", &[("META-INF/encryption.xml", enc)]), &tmp("drmfont-out"));
    assert!(r.as_ref().is_err_and(|e| e.contains("DRM")), "{:?}", r.map(|b| b.chapters));
}

/// EPUB 2 says what each date means. The year of a book is when it was published.
#[test]
fn epub_year_is_the_publication_year() {
    let p = epub("year", r#"<dc:date opf:event="modification">2020-01-05</dc:date><dc:date opf:event="publication">1925</dc:date>"#, "<p>x</p>", &[]);
    assert_eq!(probe(&p).unwrap().0.year, "1925");
}

/// EPUB 3 lets a contents entry be a plain label over nested links. The label must not vanish.
#[test]
fn epub_contents_keep_unlinked_part_titles() {
    let nav = r#"<html xmlns:epub="e"><body><nav epub:type="toc"><ol><li><span>Part One</span><ol><li><a href="a.xhtml">Chapter 1</a></li></ol></li></ol></nav></body></html>"#;
    let d = conv(&epub("nav", "", "<p>x</p>", &[("O/nav.xhtml", nav)]));
    assert_eq!(d.book.toc.iter().map(|t| t.title.as_str()).collect::<Vec<_>>(), ["Part One", "Chapter 1"]);
}

// ---- FB2 ----

/// A section with both an id and a title must not produce an empty page before it.
#[test]
fn fb2_sections_with_ids_make_no_blank_chapters() {
    let d = conv(&fb2("blank", "", r#"<section id="s1"><title><p>One</p></title><p>Text one.</p></section><section id="s2"><title><p>Two</p></title><p>Text two.</p></section>"#));
    assert_eq!(d.book.chapters.iter().map(|c| c.chars > 0).collect::<Vec<_>>(), [true, true]);
}

/// FB2 allows a table in a quotation.
#[test]
fn fb2_table_in_a_quotation_is_kept() {
    let d = conv(&fb2("citetable", "", "<section><cite><p>Prices:</p><table><tr><td>Apples</td></tr></table></cite></section>"));
    assert!(d.text.contains("Apples"), "{}", d.html);
}

/// The machine-readable date is in `value`; the text may be written in any way.
#[test]
fn fb2_year_comes_from_the_date_value() {
    assert_eq!(probe(&fb2("date", r#"<date value="2001-05-01">1 мая 2001</date>"#, "<section><p>x</p></section>")).unwrap().0.year, "2001");
}

#[test]
fn fb2_annotation_paragraphs_do_not_run_together() {
    let m = probe(&fb2("annot", "<annotation><p>First.</p><p>Second.</p></annotation>", "<section><p>x</p></section>")).unwrap().0;
    assert_eq!(util::squash(&m.description), "First. Second.");
}

// ---- RTF ----

/// Word on a Chinese or Japanese system writes \ansicpg936 or \ansicpg932.
#[test]
fn rtf_east_asian_code_pages() {
    let mut bad = vec![];
    for (cp, hex, want) in [(936, r"\'c4\'e3\'ba\'c3", "你好"), (932, r"\'93\'fa\'96\'7b", "日本"), (950, r"\'a4\'a4\'a4\'e5", "中文")] {
        let d = conv(&file(&format!("cp{cp}.rtf"), format!(r"{{\rtf1\ansi\ansicpg{cp} {hex}\par}}").as_bytes()));
        if d.text != want { bad.push((cp, d.text)) }
    }
    assert!(bad.is_empty(), "{bad:?}");
}

/// The character set of the current font decides what bytes above 127 mean.
#[test]
fn rtf_font_charset_is_used() {
    let d = conv(&file("charset.rtf", br"{\rtf1\ansi\ansicpg1252\deff0{\fonttbl{\f0\fcharset0 Times;}{\f1\fcharset204 Times Cyr;}}\f1 \'cc\'e8\'f0\par}"));
    assert_eq!(d.text, "Мир");
}

/// A fallback for \u ends with its group at the latest, so the letter after the group is real text.
#[test]
fn rtf_unicode_fallback_stops_at_the_group_end() {
    let d = conv(&file("uc.rtf", br"{\rtf1\ansi Two {\i caf\u233}s here.\par}"));
    assert_eq!(d.text, "Two cafés here.");
}

/// Hidden text stays hidden, whatever kind of character it is.
#[test]
fn rtf_hidden_punctuation_is_hidden() {
    let d = conv(&file("hidden.rtf", br"{\rtf1\ansi Seen{\v not\emdash seen\rquote}.\par}"));
    assert_eq!(d.text, "Seen.");
}

// ---- DOCX ----

/// Content controls inside table cells are usual in forms and templates.
#[test]
fn docx_content_control_in_a_table_cell() {
    let d = conv(&docx("sdt", "<w:tbl><w:tr><w:tc><w:p><w:r><w:t>Name</w:t></w:r></w:p></w:tc><w:tc><w:sdt><w:sdtContent><w:p><w:r><w:t>Ada Lovelace</w:t></w:r></w:p></w:sdtContent></w:sdt></w:tc></w:tr></w:tbl>", &[]));
    assert!(d.text.contains("Ada Lovelace"), "{}", d.html);
}

/// With change tracking on, moved text lives in moveTo at its new place.
#[test]
fn docx_moved_text_is_kept_once() {
    let d = conv(&docx("move", "<w:p><w:r><w:t>Start. </w:t></w:r><w:moveFrom><w:r><w:t>Moved.</w:t></w:r></w:moveFrom></w:p><w:p><w:moveTo><w:r><w:t>Moved.</w:t></w:r></w:moveTo></w:p>", &[]));
    assert_eq!(d.text.matches("Moved.").count(), 1, "{}", d.html);
}

/// Newer versions of Word wrap many drawings in AlternateContent.
#[test]
fn docx_picture_in_alternate_content() {
    let rels = br#"<Relationships><Relationship Id="r1" Target="media/i.gif"/></Relationships>"#;
    let d = conv(&docx("alt", r#"<w:p><w:r><w:t>See</w:t></w:r><w:r><mc:AlternateContent><mc:Choice Requires="wpg"><w:drawing><a:blip r:embed="r1"/></w:drawing></mc:Choice></mc:AlternateContent></w:r></w:p>"#, &[("word/_rels/document.xml.rels", rels), ("word/media/i.gif", GIF)]));
    assert_eq!(d.html.matches("<img").count(), 1, "{}", d.html);
}

// ---- ODT ----

/// In ODF, dc:creator is whoever saved the file last. The author is meta:initial-creator.
#[test]
fn odt_author_is_who_wrote_it() {
    let p = odt("author", "<text:p>x</text:p>", "<meta:initial-creator>Ada Writer</meta:initial-creator><dc:creator>Bob Editor</dc:creator>");
    assert_eq!(probe(&p).unwrap().0.author, "Ada Writer");
}

/// LibreOffice stores numbered headings inside lists.
#[test]
fn odt_numbered_headings_are_kept() {
    let d = conv(&odt("listhead", r#"<text:list><text:list-item><text:h text:outline-level="1">Chapter One</text:h></text:list-item></text:list><text:p>Text.</text:p>"#, ""));
    assert!(d.text.contains("Chapter One") && d.book.toc.len() == 1, "{}", d.html);
}

#[test]
fn odt_cell_paragraphs_do_not_run_together() {
    let d = conv(&odt("cell", "<table:table><table:table-row><table:table-cell><text:p>First</text:p><text:p>Second</text:p></table:table-cell></table:table-row></table:table>", ""));
    assert!(hits(&d, "First Second") == 1, "{}", d.html);
}

/// A footnote in a list item belongs to its mark, and is not an item of the list.
#[test]
fn odt_footnote_in_a_list_is_not_an_item() {
    let d = conv(&odt("listnote", "<text:list><text:list-item><text:p>Milk<text:note><text:note-citation>1</text:note-citation><text:note-body><text:p>Fresh.</text:p></text:note-body></text:note></text:p></text:list-item></text:list>", ""));
    assert_eq!(d.html.matches("<li>").count(), 1, "{}", d.html);
}

#[test]
fn odt_nested_table_text_appears_once() {
    let d = conv(&odt("nested", "<table:table><table:table-row><table:table-cell><table:table><table:table-row><table:table-cell><text:p>Inner</text:p></table:table-cell></table:table-row></table:table></table:table-cell></table:table-row></table:table>", ""));
    assert_eq!(hits(&d, "Inner"), 1, "{}", d.html);
}

// ---- PDF ----

/// PDF strings without a byte order mark use PDFDocEncoding, where 0x90 is an apostrophe and 0x84 a dash.
#[test]
fn pdf_title_uses_pdf_doc_encoding() {
    use lopdf::{dictionary, Document, Object, StringFormat};
    let mut d = Document::with_version("1.4");
    let pages = d.new_object_id();
    let page = d.add_object(dictionary! { "Type" => "Page", "Parent" => pages, "MediaBox" => vec![0.into(), 0.into(), 9.into(), 9.into()] });
    d.objects.insert(pages, Object::Dictionary(dictionary! { "Type" => "Pages", "Kids" => vec![page.into()], "Count" => 1 }));
    let c = d.add_object(dictionary! { "Type" => "Catalog", "Pages" => pages });
    let i = d.add_object(dictionary! { "Title" => Object::String(b"The Reader\x90s Guide \x84 Part 1".to_vec(), StringFormat::Literal) });
    d.trailer.set("Root", c);
    d.trailer.set("Info", i);
    let p = tmp("enc.pdf");
    d.save(&p).unwrap();
    assert_eq!(probe(&p).unwrap().0.title, "The Reader’s Guide — Part 1");
}

// ---- dictionary ----

fn define(w: &str) -> Vec<String> { dict::define(concat!(env!("CARGO_MANIFEST_DIR"), "/../app/src/main/assets/dict.bin"), 0, w).unwrap().into_iter().map(|e| e.word).collect() }

/// The RTF, DOC and DOCX converters themselves write U+2011 for a non-breaking hyphen.
#[test]
fn dictionary_accepts_non_breaking_hyphens() {
    assert_eq!(define("well\u{2011}known"), define("well-known"));
}

/// Selected text may contain ligatures, above all in PDFs.
#[test]
fn dictionary_accepts_ligatures() {
    assert_eq!(define("\u{fb01}nd"), define("find"));
}

#[test]
fn dictionary_knows_women() {
    assert!(define("women").contains(&"woman".into()), "{:?}", define("women"));
}

#[test]
fn dictionary_finds_words_spelled_with_accents() {
    let bad: Vec<_> = [("café", "cafe"), ("naïve", "naive")].into_iter().filter(|(w, want)| !define(w).iter().any(|x| x == want || x == w)).collect();
    assert!(bad.is_empty(), "not found: {bad:?}");
}

/// "Meanings of a word or short phrase as it was selected on a page."
#[test]
fn dictionary_finds_inflected_phrases() {
    assert!(define("looked up").contains(&"look up".into()), "{:?}", define("looked up"));
}

// ---- sync ----

fn book(f: impl Fn(&mut BookState)) -> Record { let mut b = BookState { hash: "h".into(), title: "T".into(), ..Default::default() }; f(&mut b); Record::Book(b) }

/// Two devices that merge the same pair must agree, or each keeps overwriting the other for ever.
#[test]
fn merging_a_tie_gives_the_same_place_on_both_devices() {
    let a = book(|b| { b.opened = 5; b.progress = 0.5; b.chapter = 3; b.offset = 10 });
    let b = book(|b| { b.opened = 5; b.progress = 0.5; b.chapter = 3; b.offset = 90 });
    assert_eq!(sync::merge(None, &a, &b), sync::merge(None, &b, &a));
}

/// The server refuses a whole request if one record is over 100,000 characters (MAX_DATA in sync/src/index.js),
/// so one long highlight must not stop everything else from syncing.
#[test]
fn a_very_long_highlight_does_not_block_sync() {
    let code = sync::new_code().unwrap();
    let mark = Record::Mark(MarkState { uid: "u".into(), hash: "h".into(), text: "word ".repeat(18_000), updated: 1, ..Default::default() });
    let s = sync::step(&code, "", vec![book(|_| {}), mark], Some(r#"{"records":[],"more":false}"#)).unwrap();
    let q: serde_json::Value = serde_json::from_str(&s.request.unwrap()).unwrap();
    let longest = q["changes"].as_array().unwrap().iter().map(|c| c["data"].as_str().unwrap().len()).max();
    assert!(longest <= Some(100_000), "the server refuses a record of {longest:?} characters");
}

// ---- cache ----

/// A series number that is not a number must not make the cache unreadable.
#[test]
fn an_odd_series_number_does_not_break_search() {
    let d = conv(&epub("nan", r#"<meta name="calibre:series_index" content="nan"/>"#, "<p>Hello</p>", &[]));
    assert!(search::search(&d.dir, "hello", 5).is_ok_and(|h| h.len() == 1));
}

// ---- the fixes must not go too far ----

#[test]
fn real_headings_are_still_headings() {
    let want = ["Chapter One", "Part I", "Part II The Return", "Chapter IV. Home", "Part I The Sea", "Book 3: Winter", "Chapter 12", "Epilogue", "2. Bölüm"];
    let t: String = want.iter().map(|h| format!("{h}\n\nSome text here.\n\n")).collect();
    let d = conv(&file("headings.txt", t.as_bytes()));
    assert_eq!(d.book.toc.iter().map(|t| t.title.as_str()).collect::<Vec<_>>(), want);
}

#[test]
fn legacy_encodings_are_still_detected() {
    let s = "Все счастливые семьи похожи друг на друга, каждая несчастливая семья несчастлива по-своему. ".repeat(5);
    assert_eq!(util::decode_text(&encoding_rs::WINDOWS_1251.encode(&s).0), s);
    let s = "Le café était déjà fermé à cette heure, et la fenêtre aussi. ".repeat(5);
    assert_eq!(util::decode_text(&encoding_rs::WINDOWS_1252.encode(&s).0), s);
    let s = "吾輩は猫である。名前はまだ無い。どこで生れたかとんと見当がつかぬ。".repeat(5);
    assert_eq!(util::decode_text(&encoding_rs::SHIFT_JIS.encode(&s).0), s);
}

#[test]
fn obfuscated_fonts_alone_are_not_drm() {
    let enc = r#"<e:encryption xmlns:e="x"><e:EncryptedData><e:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"></e:EncryptionMethod></e:EncryptedData></e:encryption>"#;
    assert_eq!(conv(&epub("fontonly", "", "<p>Open</p>", &[("META-INF/encryption.xml", enc)])).text, "Open");
}

#[test]
fn stylesheets_survive() {
    let css = "/*<![CDATA[*/ p > b { color: red } /*]]>*/";
    let h = util::fix_xhtml(&format!("<style type=\"text/css\">{css}</style><style><![CDATA[a > b {{}}]]></style><p>1 < 2</p>"));
    assert_eq!(h, "<style type=\"text/css\">/**/ p > b { color: red } /**/</style><style>a > b {}</style><p>1 &lt; 2</p>");
}

/// Indented first lines mark paragraphs, and hard-wrapped lines are still joined.
#[test]
fn indented_paragraphs_stay_apart() {
    let p = "    The road went on for many miles between the hills and the sea, and\nno one was on it but the two of them, walking slowly with heads down in\nthe wind, which had been blowing hard from the west since that noon.\n";
    assert_eq!(conv(&file("indent.txt", p.repeat(3).as_bytes())).html.matches("<p>").count(), 3);
}

#[test]
fn rtf_fallback_letters_are_still_skipped() {
    let d = conv(&file("skip.rtf", br"{\rtf1\ansi\uc1 a\u8212\'97b \u233?t {\uc2\u20320\'c4\'e3}c\par}"));
    assert_eq!(d.text, "a—b ét 你c");
}

#[test]
fn fb2_links_reach_a_section_inside_its_title() {
    let d = conv(&fb2("links", "", r##"<section><title><p>One</p></title><p><a l:href="#s2">go</a></p></section><section id="s2"><title><p>Two</p></title><p>Text.</p></section>"##));
    assert_eq!(d.book.chapters.len(), 2);
    assert!(d.html.contains("href=\"c0001.html#s2\"") && d.html.contains("id=\"s2\""), "{}", d.html);
    assert_eq!(d.book.toc[1].title, "Two");
}

#[test]
fn odt_lists_keep_their_items() {
    let d = conv(&odt("lists", "<text:list><text:list-item><text:p>One</text:p><text:list><text:list-item><text:p>Inner</text:p></text:list-item></text:list></text:list-item><text:list-item><text:p>Two</text:p></text:list-item></text:list>", ""));
    assert_eq!(d.text, "One Inner Two");
    assert_eq!(d.html.matches("<li>").count(), 3);
}
