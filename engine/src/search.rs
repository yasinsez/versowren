use crate::{book::Book, util::*};
use serde::Serialize;
use std::path::Path;

/// `nth` counts matches within the chapter so the page can find the same one.
#[derive(Serialize)]
pub struct Hit { pub chapter: usize, pub nth: usize, pub before: String, pub text: String, pub after: String }

/// Case-insensitive search that keeps character positions aligned with the original text.
pub fn find_in(text: &str, query: &str, chapter: usize, limit: usize, out: &mut Vec<Hit>) {
    let fold = |c: char| if c == 'İ' || c == 'ı' { 'i' } else { c.to_lowercase().next().unwrap_or(c) };
    let t: Vec<char> = squash(text).chars().filter(|c| *c != '\u{ad}').collect();
    let q: Vec<char> = squash(query).chars().filter(|c| *c != '\u{ad}').map(fold).collect();
    if q.is_empty() || t.len() < q.len() { return }
    let low: Vec<char> = t.iter().map(|c| fold(*c)).collect();
    let (mut i, mut nth) = (0, 0);
    while i + q.len() <= low.len() && out.len() < limit {
        if low[i..i + q.len()] == q[..] {
            let s = |a: usize, b: usize| t[a..b].iter().collect::<String>();
            let e = i + q.len();
            out.push(Hit { chapter, nth, before: s(i.saturating_sub(40), i), text: s(i, e), after: s(e, (e + 60).min(t.len())) });
            nth += 1;
            i = e;
        } else { i += 1 }
    }
}

pub fn search(dir: &Path, query: &str, limit: usize) -> Res<Vec<Hit>> {
    let b: Book = serde_json::from_slice(&std::fs::read(dir.join("book.json")).map_err(err("cache"))?).map_err(err("cache"))?;
    let mut out = vec![];
    for (i, c) in b.chapters.iter().enumerate() {
        if out.len() >= limit { break }
        if let Ok(s) = std::fs::read_to_string(dir.join("r").join(&c.href)) { find_in(&strip_tags(&s), query, i, limit, &mut out) }
    }
    Ok(out)
}
