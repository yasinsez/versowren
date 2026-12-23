//! C interface used by the Mac app.
use crate::djvu::Djvu;
use std::ffi::{c_char, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;

unsafe fn text(p: *const c_char) -> String { if p.is_null() { String::new() } else { CStr::from_ptr(p).to_string_lossy().into_owned() } }
fn give(s: String) -> *mut c_char { CString::new(s.replace('\0', "")).unwrap_or_default().into_raw() }

/// # Safety
/// `request` must be a NUL-terminated string. Free the answer with `leafmark_free`.
#[no_mangle]
pub unsafe extern "C" fn leafmark_call(request: *const c_char) -> *mut c_char { give(crate::api::call(&text(request))) }

/// # Safety
/// `s` must come from this library and be freed once.
#[no_mangle]
pub unsafe extern "C" fn leafmark_free(s: *mut c_char) { if !s.is_null() { drop(CString::from_raw(s)) } }

/// # Safety
/// `path` must be a NUL-terminated string. Returns null if the file cannot be opened.
#[no_mangle]
pub unsafe extern "C" fn leafmark_djvu_open(path: *const c_char) -> *mut Djvu {
    let p = text(path);
    match catch_unwind(|| Djvu::open(Path::new(&p))) { Ok(Ok(d)) => Box::into_raw(Box::new(d)), _ => std::ptr::null_mut() }
}

/// # Safety
/// `d` must come from `leafmark_djvu_open` and must not be used afterwards.
#[no_mangle]
pub unsafe extern "C" fn leafmark_djvu_close(d: *mut Djvu) { if !d.is_null() { drop(Box::from_raw(d)) } }

/// Page sizes and contents as JSON.
/// # Safety
/// `d` must be an open document.
#[no_mangle]
pub unsafe extern "C" fn leafmark_djvu_info(d: *const Djvu) -> *mut c_char {
    let d = &*d;
    give(catch_unwind(AssertUnwindSafe(|| {
        let sizes: Vec<(u32, u32)> = (0..d.pages()).map(|i| d.size(i).unwrap_or((1000, 1400))).collect();
        serde_json::json!({ "sizes": sizes, "toc": d.toc() }).to_string()
    })).unwrap_or_else(|_| "{\"sizes\":[],\"toc\":[]}".into()))
}

/// # Safety
/// `d` must be an open document.
#[no_mangle]
pub unsafe extern "C" fn leafmark_djvu_text(d: *const Djvu, page: usize) -> *mut c_char {
    let d = &*d;
    give(catch_unwind(AssertUnwindSafe(|| d.text(page))).unwrap_or_default())
}

/// RGBA pixels, `w * h * 4` bytes, or null. Free with `leafmark_pixels_free`.
/// # Safety
/// `d` must be an open document; `w` and `h` must be writable.
#[no_mangle]
pub unsafe extern "C" fn leafmark_djvu_render(d: *const Djvu, page: usize, width: u32, w: *mut u32, h: *mut u32) -> *mut u8 {
    let d = &*d;
    match catch_unwind(AssertUnwindSafe(|| d.render(page, width))) {
        Ok(Ok((pw, ph, px))) if px.len() == pw as usize * ph as usize * 4 => { *w = pw; *h = ph; Box::into_raw(px.into_boxed_slice()) as *mut u8 }
        _ => std::ptr::null_mut(),
    }
}

/// # Safety
/// `p` and `len` must describe a buffer returned by `leafmark_djvu_render`.
#[no_mangle]
pub unsafe extern "C" fn leafmark_pixels_free(p: *mut u8, len: usize) { if !p.is_null() { drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(p, len))) } }
