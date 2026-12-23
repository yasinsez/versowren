use std::path::Path;
fn main() {
    let a: Vec<String> = std::env::args().collect();
    let p = |i: usize| Path::new(a.get(i).map(String::as_str).unwrap_or("."));
    let r = match a.get(1).map(String::as_str) {
        Some("probe") => leafmark::probe(p(2)).map(|(m, c)| println!("{m:?}\ncover: {:?} bytes", c.map(|c| c.len()))),
        Some("convert") => leafmark::convert(p(2), p(3)).map(|b| {
            println!("{} | {} | {} chapters | {} toc | {} chars", b.meta.format, b.meta.title, b.chapters.len(), b.toc.len(), b.chapters.iter().map(|c| c.chars).sum::<usize>());
        }),
        Some("djvu") => leafmark::djvu::Djvu::open(p(2)).and_then(|d| { println!("{} pages {:?} toc {}", d.pages(), d.size(0)?, d.toc().len()); d.render(0, 600).map(|r| println!("rendered {}x{}", r.0, r.1)) }),
        Some("pdf") => leafmark::pdf::info(p(2)).map(|(m, t)| println!("{m:?} toc {}", t.len())),
        Some("search") => leafmark::search::search(p(2), &a[3], 20).map(|h| println!("{}", serde_json::to_string_pretty(&h).unwrap())),
        // One JSON request per line on stdin, one answer per line on stdout.
        Some("api") => { for l in std::io::stdin().lines().map_while(Result::ok) { println!("{}", leafmark::api::call(&l)) } Ok(()) }
        _ => Err("usage: probe|convert|djvu|pdf|search|api".into()),
    };
    if let Err(e) = r { eprintln!("error: {e}"); std::process::exit(1) }
}
