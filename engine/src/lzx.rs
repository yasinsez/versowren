//! LZX as used by CHM: 32 KiB frames, a decoder reset every few frames, no E8 translation.

const FRAME: usize = 0x8000;

struct Bits<'a> { b: &'a [u8], pos: usize, buf: u64, n: u32 }

impl<'a> Bits<'a> {
    fn new(b: &'a [u8]) -> Self { Bits { b, pos: 0, buf: 0, n: 0 } }
    fn fill(&mut self) {
        while self.n <= 32 {
            let lo = *self.b.get(self.pos).unwrap_or(&0) as u64;
            let hi = *self.b.get(self.pos + 1).unwrap_or(&0) as u64;
            self.pos += 2;
            self.buf |= (hi << 8 | lo) << (48 - self.n);
            self.n += 16;
        }
    }
    fn peek(&mut self, k: u32) -> u32 { if k == 0 { return 0 } self.fill(); (self.buf >> (64 - k)) as u32 }
    fn skip(&mut self, k: u32) { self.buf <<= k; self.n -= k }
    fn get(&mut self, k: u32) -> u32 { let v = self.peek(k); if k > 0 { self.skip(k) } v }
    /// Bytes really consumed, rounded up to the 16-bit word.
    fn byte_pos(&self) -> usize { self.pos - (self.n / 16 * 2) as usize }
    fn seek(&mut self, p: usize) { self.pos = p; self.buf = 0; self.n = 0 }
    fn over(&self) -> bool { self.byte_pos() > self.b.len() + 2 }
}

/// Canonical Huffman table with a 16-bit direct lookup.
struct Tree { t: Vec<u16>, len: Vec<u8> }

impl Tree {
    fn new(len: &[u8]) -> Option<Tree> {
        let mut t = vec![u16::MAX; 1 << 16];
        let mut p = 0usize;
        for l in 1..=16u32 {
            for (s, _) in len.iter().enumerate().filter(|x| *x.1 as u32 == l) {
                let n = 1usize << (16 - l);
                t.get_mut(p..p + n)?.fill(s as u16);
                p += n;
            }
        }
        Some(Tree { t, len: len.to_vec() })
    }
    fn read(&self, b: &mut Bits) -> Option<usize> {
        let s = self.t[b.peek(16) as usize];
        if s == u16::MAX { return None }
        b.skip(self.len[s as usize] as u32);
        Some(s as usize)
    }
}

fn lens(b: &mut Bits, l: &mut [u8]) -> Option<()> {
    let pre: Vec<u8> = (0..20).map(|_| b.get(4) as u8).collect();
    let t = Tree::new(&pre)?;
    let mut i = 0;
    while i < l.len() {
        let run = |l: &mut [u8], n: usize, v: u8| { let e = (i + n).min(l.len()); l[i..e].fill(v); e };
        match t.read(b)? {
            17 => { let n = b.get(4) as usize + 4; i = run(l, n, 0) }
            18 => { let n = b.get(5) as usize + 20; i = run(l, n, 0) }
            19 => {
                let n = b.get(1) as usize + 4;
                let z = t.read(b)?;
                if z > 16 { return None }
                let v = ((l[i] as usize + 17 - z) % 17) as u8;
                i = run(l, n, v)
            }
            z => { let v = ((l[i] as usize + 17 - z) % 17) as u8; i = run(l, 1, v) }
        }
        if b.over() { return None }
    }
    Some(())
}

/// Decompress `frames` consecutive frames that start at a reset point, appending `want` bytes at most.
pub fn decode(src: &[u8], window_bits: u32, want: usize, out: &mut Vec<u8>) -> Option<()> {
    let slots = match window_bits { 15 => 30, 16 => 32, 17 => 34, 18 => 36, 19 => 38, 20 => 42, 21 => 50, _ => return None };
    let mut b = Bits::new(src);
    let (mut main, mut lenl) = (vec![0u8; 256 + slots * 8], vec![0u8; 249]);
    let (mut mt, mut lt, mut at): (Option<Tree>, Option<Tree>, Option<Tree>) = (None, None, None);
    let mut r = [1usize; 3];
    let start = out.len();
    let end = start + want;
    if b.get(1) == 1 { b.get(16); b.get(16); }
    let (mut kind, mut left, mut odd) = (0, 0usize, false);
    let mut frame_end = start + FRAME;
    while out.len() < end {
        if left == 0 {
            if kind == 3 && odd { let p = b.byte_pos(); b.seek(p + 1) }
            kind = b.get(3);
            left = ((b.get(16) as usize) << 8) | b.get(8) as usize;
            odd = left & 1 == 1;
            match kind {
                1 | 2 => {
                    if kind == 2 { let a: Vec<u8> = (0..8).map(|_| b.get(3) as u8).collect(); at = Tree::new(&a) }
                    let (lit, m) = main.split_at_mut(256);
                    lens(&mut b, lit)?;
                    lens(&mut b, m)?;
                    lens(&mut b, &mut lenl)?;
                    mt = Tree::new(&main);
                    lt = Tree::new(&lenl);
                }
                3 => {
                    // Align to the next word; a full word is skipped when already aligned.
                    let k = b.n % 16;
                    if k == 0 { b.get(16); } else { b.get(k); }
                    let p = b.byte_pos();
                    for (i, x) in r.iter_mut().enumerate() { *x = u32::from_le_bytes(src.get(p + i * 4..p + i * 4 + 4)?.try_into().ok()?) as usize }
                    b.seek(p + 12);
                }
                _ => return None,
            }
        }
        let stop = frame_end.min(end).min(out.len() + left);
        if kind == 3 {
            let (p, n) = (b.byte_pos(), stop - out.len());
            out.extend_from_slice(src.get(p..p + n)?);
            left -= n;
            b.seek(p + n);
        } else {
            let t = mt.as_ref()?;
            while out.len() < stop {
                let s = t.read(&mut b)?;
                if s < 256 { out.push(s as u8); left -= 1; continue }
                let s = s - 256;
                let mut len = s & 7;
                if len == 7 { len += lt.as_ref()?.read(&mut b)? }
                len += 2;
                let slot = s >> 3;
                let off = match slot {
                    0 => r[0],
                    1 => { r.swap(0, 1); r[0] }
                    2 => { r.swap(0, 2); r[0] }
                    _ => {
                        let extra = if slot < 4 { 0 } else if slot < 36 { (slot as u32 - 2) / 2 } else { 17 };
                        let base = if slot < 4 { slot } else if slot < 36 { (2 + (slot & 1)) << extra } else { (slot - 34) << 17 };
                        let v = if kind == 2 && extra >= 3 { ((b.get(extra - 3) as usize) << 3) + at.as_ref()?.read(&mut b)? } else { b.get(extra) as usize };
                        let o = base + v - 2;
                        r = [o, r[0], r[1]];
                        o
                    }
                };
                if off == 0 || off > out.len() - start || len > left { return None }
                for _ in 0..len { out.push(out[out.len() - off]) }
                left -= len;
            }
        }
        if b.over() { return None }
        while out.len() >= frame_end {
            if out.len() == frame_end && kind != 3 { let k = b.n % 16; b.get(k); }
            frame_end += FRAME;
        }
    }
    out.truncate(end);
    Some(())
}
