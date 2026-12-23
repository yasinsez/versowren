use crate::util::*;
use rars::{ArchiveReadOptions, ArchiveReader, ExtractionDecision};
use std::cell::RefCell;
use std::io::Write;
use std::path::Path;
use std::rc::Rc;

struct Sink(Rc<RefCell<Vec<u8>>>);
impl Write for Sink {
    fn write(&mut self, b: &[u8]) -> std::io::Result<usize> { self.0.borrow_mut().extend_from_slice(b); Ok(b.len()) }
    fn flush(&mut self) -> std::io::Result<()> { Ok(()) }
}

fn name(m: &rars::ArchiveMember) -> String { decode_text(&m.meta.name).replace('\\', "/") }

fn options() -> ArchiveReadOptions<'static> {
    let mut o = ArchiveReadOptions::default();
    o.max_member_output_bytes = Some(200 << 20);
    o.rar50_dictionary_size_limit = Some(256 << 20);
    o
}

pub fn names(p: &Path) -> Res<Vec<String>> {
    let a = ArchiveReader::read_path(p).map_err(err("RAR"))?;
    Ok(a.members().map(|m| name(&m)).collect())
}

/// Visit members in order; stops once `last` has been delivered.
pub fn each(p: &Path, last: Option<&str>, f: &mut dyn FnMut(&str, Vec<u8>) -> Res<()>) -> Res<Vec<String>> {
    let a = ArchiveReader::read_path(p).map_err(err("RAR"))?;
    let mut cur: Option<(String, Rc<RefCell<Vec<u8>>>)> = None;
    let mut fail = None;
    let mut seen = vec![];
    let r = a.extract_with_control(options(), |m| {
        if let Some((n, b)) = cur.take() {
            if let Err(e) = f(&n, b.take()) { fail = Some(e); return Ok(ExtractionDecision::Stop) }
            if last == Some(n.as_str()) { return Ok(ExtractionDecision::Stop) }
        }
        let n = name(m);
        if m.meta.is_directory { return Ok(ExtractionDecision::Skip) }
        // A solid archive must decode earlier members to reach a later one, so discard their output.
        if last.is_some_and(|l| l != n) { return Ok(ExtractionDecision::Extract(Box::new(std::io::sink()))) }
        let b = Rc::new(RefCell::new(vec![]));
        seen.push(n.clone());
        cur = Some((n, b.clone()));
        Ok(ExtractionDecision::Extract(Box::new(Sink(b))))
    });
    if let Some(e) = fail { return Err(e) }
    r.map_err(err("RAR"))?;
    if let Some((n, b)) = cur.take() { f(&n, b.take())? }
    Ok(seen)
}
