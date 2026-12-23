use crate::util::*;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Default, Clone, Debug, Serialize, Deserialize)]
pub struct Meta {
    pub format: String,
    pub title: String,
    pub author: String,
    pub series: String,
    pub series_index: f32,
    pub language: String,
    pub description: String,
    pub publisher: String,
    pub year: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Chapter {
    pub href: String,
    pub title: String,
    pub chars: usize,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Toc {
    pub title: String,
    pub href: String,
    pub depth: usize,
}

/// "html" books are reflowable chapters; "images" books are a list of page pictures.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Book {
    pub kind: String,
    pub meta: Meta,
    pub chapters: Vec<Chapter>,
    pub toc: Vec<Toc>,
}

pub const MAX_TOTAL: usize = 1 << 30;
const SPLIT_AT: usize = 90_000;

/// Writes a converted book: resources below `dir/r`, then `dir/book.json`.
pub struct Out {
    pub dir: PathBuf,
    pub meta: Meta,
    pub chapters: Vec<Chapter>,
    pub toc: Vec<Toc>,
    written: usize,
    cur: String,
    cur_title: String,
    ids: usize,
}

impl Out {
    pub fn new(dir: &Path, format: &str) -> Res<Out> {
        fs::create_dir_all(dir.join("r")).map_err(err("cache folder"))?;
        Ok(Out {
            dir: dir.into(),
            meta: Meta { format: format.into(), ..Default::default() },
            chapters: vec![],
            toc: vec![],
            written: 0,
            cur: String::new(),
            cur_title: String::new(),
            ids: 0,
        })
    }

    pub fn write(&mut self, rel: &str, data: &[u8]) -> Res<()> {
        let rel = norm_path("", rel).ok_or("unsafe path in book")?;
        self.written += data.len();
        if self.written > MAX_TOTAL {
            return Err("book is too large when unpacked".into());
        }
        let p = self.dir.join("r").join(rel);
        if let Some(d) = p.parent() {
            fs::create_dir_all(d).map_err(err("cache folder"))?;
        }
        fs::write(p, data).map_err(err("write cache"))
    }

    /// Register an HTML document as a chapter, keeping its path.
    pub fn html_chapter(&mut self, rel: &str, title: &str, html: &str) -> Res<()> {
        let chars = squash(&strip_tags(html)).chars().count();
        // Without a doctype the page would fall into quirks mode and measure differently.
        let has = html.trim_start_matches('\u{feff}').trim_start().get(..9).is_some_and(|d| d.eq_ignore_ascii_case("<!doctype"));
        if has { self.write(rel, html.as_bytes())? } else { self.write(rel, format!("<!DOCTYPE html>{html}").as_bytes())? }
        self.chapters.push(Chapter { href: rel.into(), title: title.into(), chars });
        Ok(())
    }

    fn cur_href(&self) -> String {
        format!("c{:04}.html", self.chapters.len())
    }

    pub fn flush(&mut self) -> Res<()> {
        if self.cur.trim().is_empty() {
            return Ok(());
        }
        let body = std::mem::take(&mut self.cur);
        let title = std::mem::take(&mut self.cur_title);
        let href = self.cur_href();
        let html = format!("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>{}</title></head><body>{}</body></html>", esc(&title), body);
        self.html_chapter(&href, &title, &html)
    }

    /// Append one block of flowing content, starting a new chapter file when the current one is long.
    pub fn block(&mut self, html: &str) -> Res<()> {
        if self.cur.len() > SPLIT_AT {
            self.flush()?;
        }
        self.cur.push_str(html);
        self.cur.push('\n');
        Ok(())
    }

    pub fn heading(&mut self, level: usize, html: &str) -> Res<()> {
        let level = level.clamp(1, 6);
        let title = squash(&strip_tags(html));
        if level <= 2 {
            self.flush()?;
        }
        if title.is_empty() {
            return self.block(html);
        }
        self.ids += 1;
        let id = format!("lm{}", self.ids);
        if self.cur.is_empty() {
            self.cur_title = title.clone();
        }
        self.toc.push(Toc { title, href: format!("{}#{}", self.cur_href(), id), depth: level - 1 });
        self.cur.push_str(&format!("<h{level} id=\"{id}\">{html}</h{level}>\n"));
        Ok(())
    }

    pub fn finish(mut self, kind: &str) -> Res<Book> {
        self.flush()?;
        if self.chapters.is_empty() {
            return Err("no readable content found".into());
        }
        let min = self.toc.iter().map(|t| t.depth).min().unwrap_or(0);
        for t in &mut self.toc {
            t.depth -= min;
        }
        let b = Book { kind: kind.into(), meta: self.meta, chapters: self.chapters, toc: self.toc };
        let js = serde_json::to_vec(&b).map_err(err("json"))?;
        fs::write(self.dir.join("book.json"), js).map_err(err("write cache"))?;
        Ok(b)
    }
}
