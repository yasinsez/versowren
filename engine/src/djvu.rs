use crate::{book::Toc, util::*};
use djvu_rs::djvu_document::{DjVuBookmark, DjVuDocument};
use djvu_rs::djvu_render::{render_pixmap, RenderOptions};
use std::path::Path;

pub struct Djvu(DjVuDocument);

impl Djvu {
    pub fn open(p: &Path) -> Res<Djvu> {
        let b = std::fs::read(p).map_err(err("open"))?;
        Ok(Djvu(DjVuDocument::parse(&b).map_err(err("DjVu"))?))
    }
    pub fn pages(&self) -> usize { self.0.page_count() }

    /// Displayed size of a page, after its stored rotation.
    pub fn size(&self, i: usize) -> Res<(u32, u32)> {
        let p = self.0.page(i).map_err(err("DjVu"))?;
        let (w, h) = (p.width() as u32, p.height() as u32);
        let o = RenderOptions::fit_to_width(p, w);
        // fit_to_width accepts a display width and reports native sides; equal width means no quarter turn.
        Ok(if o.width == w || w == h { (w, h) } else { (h, w) })
    }

    /// RGBA pixels at the requested width.
    pub fn render(&self, i: usize, width: u32) -> Res<(u32, u32, Vec<u8>)> {
        let p = self.0.page(i).map_err(err("DjVu"))?;
        // The DjVu crate crops or shifts pages at any size but their own, so resizing is done here.
        let (want, own) = (width.clamp(16, 6000), (p.width() as u32).clamp(16, 12000));
        let m = render_pixmap(p, &RenderOptions::fit_to_width(p, own)).map_err(err("DjVu"))?;
        if want == m.width { return Ok((m.width, m.height, m.data)) }
        let h = ((m.height as u64 * want as u64 / m.width as u64) as u32).clamp(1, 12000);
        let f = if want > m.width { enlarge } else { shrink };
        Ok((want, h, f(&m.data, m.width as usize, m.height as usize, want as usize, h as usize)))
    }
    pub fn text(&self, i: usize) -> String {
        self.0.page(i).ok().and_then(|p| p.text().ok().flatten()).unwrap_or_default()
    }
    pub fn toc(&self) -> Vec<Toc> {
        fn walk(d: &Djvu, b: &[DjVuBookmark], depth: usize, o: &mut Vec<Toc>) {
            for x in b {
                let t = x.url.trim_start_matches('#');
                if let Ok(n) = t.parse::<usize>() {
                    if n >= 1 && n <= d.pages() { o.push(Toc { title: squash(&x.title), href: (n - 1).to_string(), depth }) }
                }
                if depth < 32 { walk(d, &x.children, depth + 1, o) }
            }
        }
        let mut o = vec![];
        walk(self, self.0.bookmarks(), 0, &mut o);
        o
    }
}

/// Bilinear enlargement of RGBA pixels.
fn enlarge(src: &[u8], w: usize, h: usize, tw: usize, th: usize) -> Vec<u8> {
    let axis = |n: usize, t: usize| -> Vec<(usize, usize, u32)> {
        (0..t).map(|i| { let x = (((i as f64 + 0.5) * n as f64 / t as f64) - 0.5).max(0.0); let a = (x as usize).min(n - 1); (a, (a + 1).min(n - 1), ((x - a as f64) * 256.0) as u32) }).collect()
    };
    let (xs, ys) = (axis(w, tw), axis(h, th));
    let mut out = Vec::with_capacity(tw * th * 4);
    for &(y0, y1, fy) in &ys {
        let (a, b) = (&src[y0 * w * 4..], &src[y1 * w * 4..]);
        for &(x0, x1, fx) in &xs {
            for c in 0..4 {
                let mix = |r: &[u8]| r[x0 * 4 + c] as u32 * (256 - fx) + r[x1 * 4 + c] as u32 * fx;
                out.push(((mix(a) * (256 - fy) + mix(b) * fy) >> 16) as u8);
            }
        }
    }
    out
}

/// Each new pixel is the average of the area it replaces, which keeps small print readable.
fn shrink(src: &[u8], w: usize, h: usize, tw: usize, th: usize) -> Vec<u8> {
    // Exact fractional coverage, in 1/256 of a pixel, applied across and then down.
    let axis = |n: usize, t: usize| -> Vec<Vec<(usize, u32)>> {
        (0..t).map(|i| {
            let (a, b) = (i * n * 256 / t, ((i + 1) * n * 256 / t).max(i * n * 256 / t + 1));
            (a / 256..=(b - 1) / 256).filter(|x| *x < n).map(|x| (x, ((x + 1) * 256).min(b) as u32 - (x * 256).max(a) as u32)).collect()
        }).collect()
    };
    let (xs, ys) = (axis(w, tw), axis(h, th));
    let mut out = Vec::with_capacity(tw * th * 4);
    let mut row = vec![0u64; tw * 4];
    for y in &ys {
        row.fill(0);
        let mut tall = 0u64;
        for &(r, wy) in y {
            tall += wy as u64;
            let line = &src[r * w * 4..(r + 1) * w * 4];
            for (x, cells) in xs.iter().enumerate() {
                let (mut s, mut n) = ([0u32; 4], 0);
                for &(c, wx) in cells { n += wx; for k in 0..4 { s[k] += line[c * 4 + k] as u32 * wx } }
                for k in 0..4 { row[x * 4 + k] += (s[k] / n.max(1)) as u64 * wy as u64 }
            }
        }
        out.extend(row.iter().map(|v| (v / tall.max(1)) as u8));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    /// Every size must show the whole page, not a part of it.
    #[test]
    fn all_sizes_show_the_same_picture() {
        let Ok(files) = std::env::var("DJVU_SAMPLES") else { return };
        let mut bad = false;
        for f in files.split(':') {
            let d = Djvu::open(Path::new(f)).unwrap();
            let own = d.size(0).unwrap().0;
            let grid = |w: u32| -> Vec<f64> {
                let (w, h, p) = d.render(0, w).unwrap();
                // Bring every size to the same one first, so the cells being averaged cover the same area.
                let p = enlarge(&p, w as usize, h as usize, 1280, 1280);
                let (w, h) = (1280, 1280);
                (0..64).map(|i| { let (gx, gy) = (i % 8, i / 8); let (mut s, mut n) = (0.0, 0.0); for y in gy * h / 8..(gy + 1) * h / 8 { for x in gx * w / 8..(gx + 1) * w / 8 { s += p[(y * w + x) * 4] as f64; n += 1.0 } } s / n }).collect()
            };
            let base = grid(own); 
            for w in [own / 3, own / 2, own * 4 / 5, own + 1, own * 2, own * 5].into_iter().filter(|w| *w >= 32 && *w <= 6000) {
                let worst = grid(w).iter().zip(&base).map(|(a, b)| (a - b).abs()).fold(0.0, f64::max);
                eprintln!("{f} at {w} (own {own}): {worst:.1}"); bad |= worst > 4.0;
            }
        }
        assert!(!bad);
    }
}
