use crate::{djvu::Djvu, util::Res};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jint, jlong};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;

fn s(env: &mut JNIEnv, v: &JString) -> String { env.get_string(v).map(|x| x.into()).unwrap_or_default() }

/// Every call answers with JSON: {"ok": value} or {"error": message}. A parser panic is reported, not fatal.
fn reply<'a>(env: JNIEnv<'a>, f: impl FnOnce() -> Res<serde_json::Value>) -> JString<'a> {
    let r = catch_unwind(AssertUnwindSafe(f)).unwrap_or_else(|_| Err("this file is damaged".into()));
    let v = match r { Ok(v) => serde_json::json!({ "ok": v }), Err(e) => serde_json::json!({ "error": e }) };
    env.new_string(v.to_string()).unwrap_or_default()
}
fn js<T: serde::Serialize>(v: T) -> Res<serde_json::Value> { serde_json::to_value(v).map_err(|e| e.to_string()) }

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nProbe<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>, cover: JString<'a>) -> JString<'a> {
    let (p, c) = (s(&mut env, &path), s(&mut env, &cover));
    reply(env, || {
        let (m, img) = crate::probe(Path::new(&p))?;
        let has = img.is_some_and(|b| std::fs::write(&c, b).is_ok());
        let mut v = js(m)?;
        v["cover"] = has.into();
        Ok(v)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nConvert<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>, dir: JString<'a>) -> JString<'a> {
    let (p, d) = (s(&mut env, &path), s(&mut env, &dir));
    reply(env, || js(crate::convert(Path::new(&p), Path::new(&d))?))
}

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nSearch<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, dir: JString<'a>, q: JString<'a>) -> JString<'a> {
    let (d, q) = (s(&mut env, &dir), s(&mut env, &q));
    reply(env, || js(crate::search::search(Path::new(&d), &q, 500)?))
}

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nFingerprint<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>) -> JString<'a> {
    let p = s(&mut env, &path);
    reply(env, || js(crate::fingerprint(Path::new(&p))?))
}

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nPdfToc<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>) -> JString<'a> {
    let p = s(&mut env, &path);
    reply(env, || js(crate::pdf::info(Path::new(&p))?.1))
}

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nDjvuOpen<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>) -> jlong {
    let p = s(&mut env, &path);
    match catch_unwind(|| Djvu::open(Path::new(&p))) { Ok(Ok(d)) => Box::into_raw(Box::new(d)) as jlong, _ => 0 }
}

// SAFETY for the functions below: the handle comes from nDjvuOpen, and the Kotlin
// wrapper serialises calls and never uses it after nDjvuClose.
#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nDjvuClose<'a>(_: JNIEnv<'a>, _: JClass<'a>, h: jlong) {
    if h != 0 { drop(unsafe { Box::from_raw(h as *mut Djvu) }) }
}

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nDjvuInfo<'a>(env: JNIEnv<'a>, _: JClass<'a>, h: jlong) -> JString<'a> {
    let d = unsafe { &*(h as *const Djvu) };
    reply(env, || {
        let sizes: Vec<(u32, u32)> = (0..d.pages()).map(|i| d.size(i).unwrap_or((1000, 1400))).collect();
        Ok(serde_json::json!({ "sizes": sizes, "toc": js(d.toc())? }))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nDjvuText<'a>(env: JNIEnv<'a>, _: JClass<'a>, h: jlong, page: jint) -> JString<'a> {
    let d = unsafe { &*(h as *const Djvu) };
    reply(env, || Ok(d.text(page.max(0) as usize).into()))
}

/// Eight bytes of size (little endian width, height), then RGBA.
#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nDjvuRender<'a>(env: JNIEnv<'a>, _: JClass<'a>, h: jlong, page: jint, width: jint) -> JByteArray<'a> {
    let d = unsafe { &*(h as *const Djvu) };
    let r = catch_unwind(AssertUnwindSafe(|| d.render(page.max(0) as usize, width.max(16) as u32)));
    let mut b = vec![];
    if let Ok(Ok((w, hh, px))) = r {
        b.reserve(px.len() + 8);
        b.extend_from_slice(&w.to_le_bytes());
        b.extend_from_slice(&hh.to_le_bytes());
        b.extend_from_slice(&px);
    }
    env.byte_array_from_slice(&b).unwrap_or_default()
}

/// General JSON entry point; see api.rs.
#[no_mangle]
pub extern "system" fn Java_com_leafmark_reader_core_Engine_nCall<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, request: JString<'a>) -> JString<'a> {
    let r = s(&mut env, &request);
    env.new_string(crate::api::call(&r)).unwrap_or_default()
}
