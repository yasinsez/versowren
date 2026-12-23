//! One JSON-in, JSON-out entry point, so each app needs only a single native binding.
use crate::{sync, util::Res};
use serde::Deserialize;
use serde_json::{json, to_value, Value};
use std::path::Path;

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
enum Request {
    Probe { path: String, cover: String },
    Convert { path: String, dir: String },
    Search { dir: String, query: String },
    Fingerprint { path: String },
    PdfInfo { path: String },
    Define { dict: String, #[serde(default)] base: u64, word: String },
    SyncCode,
    SyncToken { code: String },
    SyncStep { code: String, state: String, local: Vec<sync::Record>, response: Option<String> },
}

fn run(r: Request) -> Res<Value> {
    let v = |x: Result<Value, serde_json::Error>| x.map_err(|e| e.to_string());
    match r {
        Request::Probe { path, cover } => {
            let (m, img) = crate::probe(Path::new(&path))?;
            let has = img.is_some_and(|b| std::fs::write(&cover, b).is_ok());
            let mut o = v(to_value(m))?;
            o["cover"] = has.into();
            Ok(o)
        }
        Request::Convert { path, dir } => v(to_value(crate::convert(Path::new(&path), Path::new(&dir))?)),
        Request::Search { dir, query } => v(to_value(crate::search::search(Path::new(&dir), &query, 500)?)),
        Request::Fingerprint { path } => Ok(crate::fingerprint(Path::new(&path))?.into()),
        Request::PdfInfo { path } => { let (m, t) = crate::pdf::info(Path::new(&path))?; Ok(json!({ "meta": v(to_value(m))?, "toc": v(to_value(t))? })) }
        Request::Define { dict, base, word } => v(to_value(crate::dict::define(&dict, base, &word)?)),
        Request::SyncCode => Ok(sync::new_code()?.into()),
        Request::SyncToken { code } => Ok(sync::token(&code)?.into()),
        Request::SyncStep { code, state, local, response } => v(to_value(sync::step(&code, &state, local, response.as_deref())?)),
    }
}

/// Answers {"ok": value} or {"error": message}. A panic in a parser becomes an error.
pub fn call(request: &str) -> String {
    let r = std::panic::catch_unwind(|| serde_json::from_str(request).map_err(|e| format!("bad request: {e}")).and_then(run)).unwrap_or_else(|_| Err("this file is damaged".into()));
    match r { Ok(v) => json!({ "ok": v }), Err(e) => json!({ "error": e }) }.to_string()
}
