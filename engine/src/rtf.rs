use crate::{book::*, util::*};
use std::path::Path;

#[derive(Clone, Default)]
struct St { skip: bool, b: bool, i: bool, sup: bool, sub: bool, hidden: bool, uc: usize, pict: bool, info: bool, fonts: bool, font: Option<i32> }

/// The encoding for a Windows code page number.
fn code_page(n: i32) -> Option<&'static encoding_rs::Encoding> {
    use encoding_rs::*;
    Some(match n { 932 => SHIFT_JIS, 936 => GBK, 949 => EUC_KR, 950 => BIG5, 10000 => MACINTOSH, 65001 => UTF_8, _ => return Encoding::for_label(format!("windows-{n}").as_bytes()) })
}

/// The code page of a font's character set. None for Western and default fonts, which use the document's.
fn charset(n: i32) -> Option<i32> {
    Some(match n { 77 => 10000, 128 => 932, 129 => 949, 134 => 936, 136 => 950, 161 => 1253, 162 => 1254, 163 => 1258, 177 => 1255, 178 => 1256, 186 => 1257, 204 => 1251, 222 => 874, 238 => 1250, _ => return None })
}

pub fn convert(p: &Path, dir: &Path) -> Res<Book> {
    let b = std::fs::read(p).map_err(err("open"))?;
    if !b.starts_with(b"{\\rtf") { return Err("not an RTF file".into()) }
    let mut out = Out::new(dir, "rtf")?;
    let mut enc = encoding_rs::WINDOWS_1252;
    let (mut fonts, mut deff) = (std::collections::HashMap::<i32, &'static encoding_rs::Encoding>::new(), 0);
    let mut st = St { uc: 1, ..Default::default() };
    let mut stack: Vec<St> = vec![];
    let mut para = String::new();
    let mut raw: Vec<u8> = vec![];
    let (mut pict, mut npict, mut skipc) = (String::new(), 0, 0usize);
    let (mut outline, mut hi): (Option<usize>, Option<u16>) = (None, None);
    let mut open: Vec<&'static str> = vec![];

    fn sync(st: &St, open: &mut Vec<&'static str>, para: &mut String) {
        let want: Vec<&'static str> = [(st.b, "b"), (st.i, "i"), (st.sup, "sup"), (st.sub, "sub")].iter().filter(|x| x.0).map(|x| x.1).collect();
        if *open != want {
            for t in open.iter().rev() { para.push_str(&format!("</{t}>")) }
            for t in &want { para.push_str(&format!("<{t}>")) }
            *open = want;
        }
    }
    macro_rules! flush_raw { () => { if !raw.is_empty() {
        if !st.skip && !st.hidden && !st.pict { sync(&st, &mut open, &mut para); let enc = fonts.get(&st.font.unwrap_or(deff)).copied().unwrap_or(enc); para.push_str(&esc(&enc.decode_without_bom_handling(&raw).0)); }
        raw.clear();
    } } }
    macro_rules! end_para { () => {{
        for t in open.drain(..).rev() { para.push_str(&format!("</{t}>")) }
        let s = std::mem::take(&mut para);
        if let (Some(l), false) = (outline, strip_tags(&s).trim().is_empty()) { out.heading(l + 1, &s)? } else if !s.trim().is_empty() { out.block(&format!("<p>{s}</p>"))? }
    }} }

    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'{' => { flush_raw!(); if stack.len() > 5000 { return Err("RTF is nested too deeply".into()) } stack.push(st.clone()); skipc = 0; i += 1 }
            b'}' => {
                flush_raw!();
                if st.pict && !pict.is_empty() {
                    let d: Vec<u8> = pict.as_bytes().chunks(2).filter_map(|c| u8::from_str_radix(std::str::from_utf8(c).ok()?, 16).ok()).collect();
                    if let Some(e) = image_ext(&d) { npict += 1; let n = format!("img{npict}.{e}"); out.write(&n, &d)?; para.push_str(&format!("<img src=\"{n}\">")) }
                    pict.clear();
                }
                st = stack.pop().unwrap_or_default();
                skipc = 0; // the replacement for \u never reaches past its group
                i += 1;
            }
            b'\\' => {
                let Some(&c) = b.get(i + 1) else { break };
                if !c.is_ascii_alphabetic() {
                    i += 2;
                    match c {
                        b'\'' => {
                            let v = b.get(i..i + 2).and_then(|h| std::str::from_utf8(h).ok()).and_then(|h| u8::from_str_radix(h, 16).ok());
                            i += 2;
                            if skipc > 0 { skipc -= 1 } else if let Some(v) = v { raw.push(v) }
                        }
                        b'*' => st.skip = true,
                        b'~' => { flush_raw!(); if !st.skip && !st.hidden { para.push('\u{a0}') } }
                        b'_' => { flush_raw!(); if !st.skip && !st.hidden { para.push('\u{2011}') } }
                        b'\\' | b'{' | b'}' => raw.push(c),
                        b'\n' | b'\r' => { flush_raw!(); if !st.skip { end_para!() } }
                        _ => {}
                    }
                    continue;
                }
                let s = i + 1;
                let mut e = s;
                while e < b.len() && b[e].is_ascii_alphabetic() { e += 1 }
                let w = std::str::from_utf8(&b[s..e]).unwrap_or("");
                let ns = e;
                if b.get(e) == Some(&b'-') { e += 1 }
                while e < b.len() && b[e].is_ascii_digit() { e += 1 }
                let num: Option<i32> = std::str::from_utf8(&b[ns..e]).ok().and_then(|x| x.parse().ok());
                if b.get(e) == Some(&b' ') { e += 1 }
                i = e;
                flush_raw!();
                let flag = num != Some(0);
                match w {
                    "bin" => i = i.saturating_add(num.unwrap_or(0).max(0) as usize),
                    "ansicpg" => if let Some(x) = num.and_then(code_page) { enc = x },
                    "fonttbl" => { st.skip = true; st.fonts = true }
                    "deff" => deff = num.unwrap_or(0),
                    "f" => st.font = num,
                    "fcharset" if st.fonts => if let (Some(f), Some(e)) = (st.font, num.and_then(charset).and_then(code_page)) { fonts.insert(f, e); },
                    "colortbl" | "stylesheet" | "header" | "footer" | "headerl" | "headerr" | "headerf" | "footerl" | "footerr" | "footerf" | "generator" | "listtable" | "listoverridetable" | "fldinst" | "nonshppict" | "themedata" | "datastore" | "xmlnstbl" => st.skip = true,
                    "info" => { st.skip = true; st.info = true }
                    "shppict" => st.skip = false,
                    "pict" => if !st.skip { st.pict = true },
                    "uc" => st.uc = num.unwrap_or(1).max(0) as usize,
                    "u" => {
                        let v = num.unwrap_or(63) as u16;
                        let ch = match (hi.take(), v) {
                            (_, 0xd800..=0xdbff) => { hi = Some(v); None }
                            (Some(h), 0xdc00..=0xdfff) => char::decode_utf16([h, v]).next().and_then(|r| r.ok()),
                            _ => char::from_u32(v as u32),
                        };
                        if let (Some(c), false, false) = (ch, st.skip, st.hidden) { sync(&st, &mut open, &mut para); para.push_str(&esc(&c.to_string())) }
                        skipc = st.uc;
                    }
                    "par" | "sect" | "row" => if !st.skip { end_para!() },
                    "page" => if !st.skip { end_para!() },
                    "pard" => outline = None,
                    "outlinelevel" => outline = num.map(|n| n.max(0) as usize).filter(|n| *n < 6),
                    "line" => if !st.skip && !st.hidden { para.push_str("<br>") },
                    "tab" | "cell" => if !st.skip && !st.hidden { para.push_str("&emsp;") },
                    "b" => st.b = flag,
                    "i" => st.i = flag,
                    "super" => st.sup = flag,
                    "sub" => st.sub = flag,
                    "nosupersub" => { st.sup = false; st.sub = false }
                    "v" => st.hidden = flag,
                    "plain" => { st.b = false; st.i = false; st.sup = false; st.sub = false; st.hidden = false; st.font = None }
                    "emdash" | "endash" | "lquote" | "rquote" | "ldblquote" | "rdblquote" | "bullet" => if !st.skip && !st.hidden {
                        sync(&st, &mut open, &mut para);
                        para.push(match w { "emdash" => '—', "endash" => '–', "lquote" => '‘', "rquote" => '’', "ldblquote" => '“', "rdblquote" => '”', _ => '•' })
                    },
                    _ => {}
                }
            }
            b'\r' | b'\n' => i += 1,
            c => {
                if st.pict && !st.skip { if c.is_ascii_hexdigit() { pict.push(c as char) } }
                else if skipc > 0 { skipc -= 1 }
                else { raw.push(c) }
                i += 1;
            }
        }
    }
    flush_raw!();
    end_para!();
    out.finish("html")
}
