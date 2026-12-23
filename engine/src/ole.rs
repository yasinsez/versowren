//! Minimal, forgiving reader for OLE compound files (old Office documents).
use crate::util::*;

const END: usize = 0xffff_fff0;

pub struct Ole<'a> { b: &'a [u8], ss: usize, fat: Vec<u32>, mini_fat: Vec<u32>, mini: Vec<u8>, dir: Vec<u8> }

impl<'a> Ole<'a> {
    pub fn open(b: &'a [u8]) -> Option<Ole<'a>> {
        if !b.starts_with(&[0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1]) { return None }
        let shift = u16le(b, 30)?;
        if shift != 9 && shift != 12 { return None }
        let mut o = Ole { b, ss: 1 << shift, fat: vec![], mini_fat: vec![], mini: vec![], dir: vec![] };
        let mut difat: Vec<usize> = (0..109).filter_map(|i| u32le(b, 76 + i * 4)).collect();
        let (mut next, mut guard) = (u32le(b, 68)?, 0);
        while next < END && guard < 4096 {
            let s = o.sector(next)?;
            let n = o.ss / 4 - 1;
            difat.extend((0..n).filter_map(|i| u32le(s, i * 4)));
            next = u32le(s, n * 4)?;
            guard += 1;
        }
        for s in difat.into_iter().filter(|s| *s < END) {
            if let Some(d) = o.sector(s) { let v: Vec<u32> = d.chunks_exact(4).map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]])).collect(); o.fat.extend(v) }
        }
        o.dir = o.chain(u32le(b, 48)?);
        o.mini_fat = o.chain(u32le(b, 60)?).chunks_exact(4).map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]])).collect();
        o.mini = o.chain(u32le(&o.dir, 116)?);
        Some(o)
    }
    /// The last sector of a file may be cut short.
    fn sector(&self, i: usize) -> Option<&'a [u8]> {
        let a = i.checked_add(1)?.checked_mul(self.ss)?;
        self.b.get(a..(a + self.ss).min(self.b.len()))
    }
    fn chain(&self, start: usize) -> Vec<u8> {
        let (mut o, mut s, mut n) = (vec![], start, 0);
        while s < END && n <= self.fat.len() {
            let Some(d) = self.sector(s) else { break };
            o.extend_from_slice(d);
            s = self.fat.get(s).map(|x| *x as usize).unwrap_or(END);
            n += 1;
        }
        o
    }
    pub fn stream(&self, name: &str) -> Option<Vec<u8>> {
        for e in self.dir.chunks_exact(128) {
            let l = u16le(e, 64)?.saturating_sub(2).min(62);
            if e[66] != 2 || encoding_rs::UTF_16LE.decode_without_bom_handling(&e[..l]).0 != name { continue }
            let (start, size) = (u32le(e, 116)?, u32le(e, 120)?);
            let mut d = if size < 4096 {
                let (mut o, mut s, mut n) = (vec![], start, 0);
                while s < END && n <= self.mini_fat.len() {
                    let Some(x) = self.mini.get(s * 64..(s * 64 + 64).min(self.mini.len())) else { break };
                    o.extend_from_slice(x);
                    s = self.mini_fat.get(s).map(|x| *x as usize).unwrap_or(END);
                    n += 1;
                }
                o
            } else { self.chain(start) };
            d.truncate(size);
            return Some(d);
        }
        None
    }
}
