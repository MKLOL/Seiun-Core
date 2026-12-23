mod conflicts;
mod dictionary;
mod goals;
mod manga;
mod statistics_merge;
mod streak;
mod subtitles;
mod sync;
mod text;
mod translations;
mod videos;

use serde::Deserialize;
use serde_json::{Value, json};
use std::ffi::{CStr, CString, c_char};
use std::ptr;

#[derive(Deserialize)]
struct Request {
    operation: String,
    payload: Value,
}

/// Always answers with `{"value": …}` or `{"error": "…"}`, even where a rule fails unexpectedly.
pub fn call(request: &str) -> String {
    // Requests are plain text and nothing is kept between them, so a failed one leaves nothing broken behind.
    let result = std::panic::catch_unwind(|| answer(request))
        .unwrap_or_else(|_| Err("Shared core operation failed".into()));
    match result {
        Ok(value) => format!("{{\"value\":{value}}}"),
        Err(error) => json!({ "error": error }).to_string(),
    }
}

fn answer(request: &str) -> Result<String, String> {
    let Request { operation, payload } = serde_json::from_str(request)
        .map_err(|error| format!("Invalid shared core request: {error}"))?;
    let value = match operation.split_once('.') {
        Some(("dictionary", _)) => dictionary::handle(&operation, payload),
        Some(("conflicts", _)) => conflicts::handle(&operation, payload),
        Some(("manga", _)) => manga::handle(&operation, payload),
        Some(("statistics-merge", _)) => statistics_merge::handle(&operation, payload),
        Some(("streak", _)) => streak::handle(&operation, payload),
        Some(("subtitles", _)) => return subtitles::handle(&operation, payload),
        Some(("sync", _)) => sync::handle(&operation, payload),
        Some(("videos", _)) => videos::handle(&operation, payload),
        _ => Err("Unknown shared core operation".into()),
    }?;
    Ok(value.to_string())
}

/// # Safety
/// A non-null request must be a valid NUL-terminated string for this call.
/// The returned pointer belongs to the caller and must be freed with `hoshi_core_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hoshi_core_call(request: *const c_char) -> *mut c_char {
    if request.is_null() {
        return ptr::null_mut();
    }
    let response = std::panic::catch_unwind(|| {
        let request = unsafe { CStr::from_ptr(request) };
        match request.to_str() {
            Ok(input) => call(input),
            Err(_) => json!({ "error": "Invalid shared core request encoding" }).to_string(),
        }
    })
    .unwrap_or_else(|_| json!({ "error": "Shared core operation failed" }).to_string());
    CString::new(response).map_or(ptr::null_mut(), CString::into_raw)
}

/// # Safety
/// A non-null response must be a live result of `hoshi_core_call`. Free it once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hoshi_core_free(response: *mut c_char) {
    if !response.is_null() {
        drop(unsafe { CString::from_raw(response) });
    }
}
