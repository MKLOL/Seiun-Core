use serde::Deserialize;
use serde_json::{Map, Value, json};

const KV_PATH: &str = "/v1/kv";
const MULTIPART_PATH: &str = "/v1/kv-multipart";
const JSON: &str = "application/json; charset=utf-8";

pub(crate) fn handle(operation: &str, input: Value) -> Result<Value, String> {
    match operation {
        "sync.request" => request(decode(input)?),
        "sync.study-access" => study_access(decode(input)?)
            .map(Value::from)
            .ok_or_else(|| "Invalid Study request".into()),
        "sync.error-message" => {
            let error: ErrorInput = decode(input)?;
            Ok(json!(error_message(error)))
        }
        "sync.content-range" => content_range(decode(input)?),
        "sync.is-payload-digest" => {
            let input: DigestInput = decode(input)?;
            Ok(json!(is_payload_digest(&input.digest)))
        }
        _ => Err(format!("Unknown sync operation: {operation}")),
    }
}

fn decode<T: serde::de::DeserializeOwned>(input: Value) -> Result<T, String> {
    serde_json::from_value(input).map_err(|error| format!("Invalid sync input: {error}"))
}

/// The reviewer is a narrower client than the native KV transport. Both mobile
/// hosts ask here before opening a request. Return the body limit in bytes.
/// Never rewrite the event – a retry must match the originally submitted bytes.
#[derive(Deserialize)]
struct StudyRequest {
    op: String,
    key: String,
    #[serde(default)]
    value: String,
}

fn study_access(input: StudyRequest) -> Option<usize> {
    let path = input.key.strip_prefix("study/v1/")?;
    let value = input.value.as_str();
    let event = path.strip_prefix("events/");
    const EVENT_BYTES: usize = 8192;
    match (input.op.as_str(), path) {
        ("get", "manifest") => Some(256 << 10),
        ("get", "new-order") => Some(512 << 10),
        ("get", "duplicates") => Some(5),
        ("get", _) if path.strip_prefix("data/").is_some_and(is_hash) => Some(1 << 20),
        ("get", _) if path.strip_prefix("notes/").is_some_and(is_hash) => Some(16 << 20),
        // Keep earlier event keys readable. New events use crypto.randomUUID().
        ("get", _)
            if event.is_some_and(|id| {
                id.len() == 36 && id.bytes().all(|b| b == b'-' || is_lower_hex(b))
            }) =>
        {
            Some(EVENT_BYTES)
        }
        ("list", "notes/" | "events/")
            if value.is_empty()
                || (value.len() <= 40 && chrono::DateTime::parse_from_rfc3339(value).is_ok()) =>
        {
            Some(0)
        }
        ("put", "duplicates") if matches!(value, "true" | "false") => Some(5),
        ("put", _) if value.len() <= EVENT_BYTES && valid_review(event?, value) => {
            Some(EVENT_BYTES)
        }
        _ => None,
    }
}

fn valid_review(id: &str, value: &str) -> bool {
    if id.len() != 36
        || !id.bytes().enumerate().all(|(i, b)| match i {
            8 | 13 | 18 | 23 => b == b'-',
            _ => is_lower_hex(b),
        })
    {
        return false;
    }
    let Ok(event) = serde_json::from_str::<Value>(value) else {
        return false;
    };
    // The web reader uses Number.isSafeInteger and refuses to advance its cursor
    // on a mismatched record. Do not let a bad immutable event strand every device.
    if event["v"] != 1
        || event["id"] != id
        || !event["time"]
            .as_i64()
            .is_some_and(|time| time.unsigned_abs() <= (1u64 << 53) - 1)
    {
        return false;
    }
    let text = |key: &str| event[key].as_str().is_some_and(|s| !s.is_empty());
    match event["type"].as_str() {
        Some("rate") => text("card") && matches!(event["rating"].as_u64(), Some(1..=4)),
        Some("undo") => text("target"),
        Some("suspend") => text("card") && event["value"].is_boolean(),
        Some("bury") => text("card") && event.get("value").is_none_or(Value::is_boolean),
        Some("settings") => event["changes"].is_object(),
        _ => false,
    }
}

fn is_lower_hex(b: u8) -> bool {
    matches!(b, b'0'..=b'9' | b'a'..=b'f')
}

fn is_hash(hex: &str) -> bool {
    hex.len() == 64 && hex.bytes().all(is_lower_hex)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RequestInput {
    base_url: String,
    bearer_token: String,
    #[serde(flatten)]
    action: Action,
}

#[derive(Deserialize)]
#[serde(
    tag = "action",
    rename_all = "kebab-case",
    rename_all_fields = "camelCase"
)]
enum Action {
    Get {
        key: String,
    },
    Put {
        key: String,
        content_type: String,
    },
    Delete {
        key: String,
    },
    List {
        prefix: Option<String>,
        since: Option<String>,
        cursor: Option<String>,
        limit: Option<i64>,
    },
    Range {
        key: String,
        start: Option<u64>,
        length: u64,
    },
    MultipartStart {
        key: String,
        content_type: String,
    },
    MultipartPart {
        upload_id: String,
        part_number: u32,
    },
    MultipartComplete {
        upload_id: String,
        parts: Vec<u32>,
    },
    MultipartAbort {
        upload_id: String,
    },
}

fn request(input: RequestInput) -> Result<Value, String> {
    let mut headers = Map::from_iter([
        (
            "Authorization".into(),
            json!(format!("Bearer {}", input.bearer_token)),
        ),
        ("Accept".into(), json!("application/json")),
    ]);
    let (method, path, content_type, body) = match input.action {
        Action::Get { key } => ("GET", key_path(&key), None, None),
        Action::Put { key, content_type } => ("PUT", key_path(&key), Some(content_type), None),
        Action::Delete { key } => ("DELETE", key_path(&key), None, None),
        Action::List {
            prefix,
            since,
            cursor,
            limit,
        } => {
            let query = [
                ("prefix", prefix),
                ("since", since),
                ("cursor", cursor),
                ("limit", limit.map(|value| value.to_string())),
            ]
            .into_iter()
            .filter_map(|(name, value)| value.map(|value| format!("{name}={}", encode(&value))))
            .collect::<Vec<_>>()
            .join("&");
            let path = if query.is_empty() {
                KV_PATH.to_owned()
            } else {
                format!("{KV_PATH}?{query}")
            };
            ("GET", path, None, None)
        }
        Action::Range { key, start, length } => {
            let length_minus_one = length
                .checked_sub(1)
                .ok_or("Range length must be positive.")?;
            let range = if let Some(start) = start {
                let last = start
                    .checked_add(length_minus_one)
                    .filter(|value| *value <= i64::MAX as u64)
                    .ok_or("Range end is out of bounds.")?;
                format!("bytes={start}-{last}")
            } else {
                format!("bytes=-{length}")
            };
            // Ranges always refer to stored bytes.
            headers.insert("Accept-Encoding".into(), json!("identity"));
            headers.insert("Range".into(), json!(range));
            ("GET", key_path(&key), None, None)
        }
        Action::MultipartStart { key, content_type } => (
            "POST",
            format!("{MULTIPART_PATH}/start"),
            Some(JSON.to_owned()),
            Some(json!({"key": key, "contentType": content_type})),
        ),
        Action::MultipartPart {
            upload_id,
            part_number,
        } => (
            "PUT",
            format!("{}/{part_number}", multipart_upload_path(&upload_id)),
            Some("application/octet-stream".to_owned()),
            None,
        ),
        Action::MultipartComplete { upload_id, parts } => (
            "POST",
            format!("{}/complete", multipart_upload_path(&upload_id)),
            Some(JSON.to_owned()),
            Some(json!({"parts": parts})),
        ),
        Action::MultipartAbort { upload_id } => {
            ("DELETE", multipart_upload_path(&upload_id), None, None)
        }
    };
    if let Some(content_type) = content_type {
        headers.insert("Content-Type".into(), json!(content_type));
    }
    Ok(json!({
        "url": format!("{}{path}", input.base_url.trim_end_matches('/')),
        "method": method,
        "headers": headers,
        "body": body.map(|body| body.to_string()),
    }))
}

fn key_path(key: &str) -> String {
    let key = key.split('/').map(encode).collect::<Vec<_>>().join("/");
    format!("{KV_PATH}/{key}")
}

fn multipart_upload_path(id: &str) -> String {
    format!("{MULTIPART_PATH}/{}", encode(id))
}

fn encode(value: &str) -> String {
    // Android's existing URLEncoder conventions, with percent-encoded spaces.
    const HEX: &[u8] = b"0123456789ABCDEF";
    let mut encoded = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'*') {
            encoded.push(char::from(byte));
        } else {
            encoded.push('%');
            encoded.push(char::from(HEX[usize::from(byte >> 4)]));
            encoded.push(char::from(HEX[usize::from(byte & 0xf)]));
        }
    }
    encoded
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ErrorInput {
    status: i32,
    raw_body: String,
}

#[derive(Deserialize)]
struct ServerError {
    error: Option<String>,
}

fn error_message(input: ErrorInput) -> String {
    let code = input.status;
    let detail = serde_json::from_str::<ServerError>(&input.raw_body)
        .ok()
        .and_then(|error| error.error)
        .map(|error| error.trim().to_owned())
        .filter(|error| !error.is_empty());

    match code {
        401 => {
            "Server rejected the bearer token (HTTP 401). Check the token in HTTP Sync settings."
                .to_owned()
        }
        403 => "Server forbids this request (HTTP 403).".to_owned(),
        404 => "Not found on server (HTTP 404).".to_owned(),
        413 => "Body too large for the sync server (HTTP 413).".to_owned(),
        429 => match detail {
            Some(detail) => format!("Sync server rate limit reached (HTTP 429): {detail}"),
            None => "Sync server rate limit reached (HTTP 429). Try again in a moment.".to_owned(),
        },
        500..=599 => match detail {
            Some(detail) => format!("Server is having trouble (HTTP {code}): {detail}"),
            None => format!("Server is having trouble (HTTP {code}). Try again in a moment."),
        },
        _ => match detail {
            Some(detail) => format!("HTTP {code}: {detail}"),
            None => format!("HTTP sync request failed (HTTP {code})."),
        },
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ContentRangeInput {
    header: String,
    start: Option<u64>,
    length: u64,
    content_length: Option<u64>,
}

fn content_range(input: ContentRangeInput) -> Result<Value, String> {
    const INVALID: &str = "Invalid partial response.";
    let parse = |number: &str| {
        if number.bytes().all(|byte| byte.is_ascii_digit()) {
            return number
                .parse::<u64>()
                .ok()
                .filter(|value| *value <= i64::MAX as u64);
        }
        None
    };
    let (range, total) = input
        .header
        .trim()
        .strip_prefix("bytes ")
        .and_then(|value| value.split_once('/'))
        .ok_or(INVALID)?;
    let (first, last) = range.split_once('-').ok_or(INVALID)?;
    let first = parse(first).ok_or(INVALID)?;
    let last = parse(last).ok_or(INVALID)?;
    let total = parse(total).ok_or(INVALID)?;
    if input.length == 0 || last >= total || first > last {
        return Err(INVALID.into());
    }
    let expected_first = input
        .start
        .unwrap_or_else(|| total.saturating_sub(input.length));
    let expected_length = total.saturating_sub(expected_first).min(input.length);
    let length = last - first + 1;
    if first != expected_first
        || length != expected_length
        || input
            .content_length
            .is_some_and(|declared| declared != length)
    {
        return Err(INVALID.into());
    }
    Ok(json!({"start": first, "total": total, "length": length}))
}

#[derive(Deserialize)]
struct DigestInput {
    digest: String,
}

fn is_payload_digest(digest: &str) -> bool {
    digest.strip_prefix("sha256:").is_some_and(is_hash)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shared_study_bridge_contract() {
        let cases: Vec<Value> =
            serde_json::from_str(include_str!("../fixtures/study/bridge.json")).unwrap();
        for row in cases {
            let result = handle("sync.study-access", row.clone());
            if row["limit"].is_null() {
                assert!(result.is_err(), "accepted {}", row["name"]);
            } else {
                assert_eq!(result.unwrap(), row["limit"], "{}", row["name"]);
            }
        }
    }

    #[test]
    fn study_event_limit_counts_utf8_bytes() {
        let id = "ee02920b-0a98-4ce5-bd0d-9d338ee0c961";
        let body = json!({"id":id,"v":1,"time":1,"type":"settings","changes":{"word":"日本語"}})
            .to_string();
        let value = format!("{body}{}", " ".repeat(8192 - body.len()));
        let mut request = json!({"op":"put","key":format!("study/v1/events/{id}"),"value":value});
        assert!(handle("sync.study-access", request.clone()).is_ok());
        request["value"] = json!(value + " ");
        assert!(handle("sync.study-access", request).is_err());
    }

    fn prepared(action: Value) -> Value {
        let mut input = action.as_object().unwrap().clone();
        input.insert(
            "baseUrl".into(),
            json!("https://example.test/api/book_sync///"),
        );
        input.insert("bearerToken".into(), json!("test-token"));
        handle("sync.request", Value::Object(input)).unwrap()
    }

    #[test]
    fn builds_kv_requests_with_encoded_keys_queries_and_headers() {
        let request = prepared(
            json!({"action": "put", "key": "books/a+b/text.json", "contentType": "application/json"}),
        );
        assert_eq!(
            request,
            json!({
                "url": "https://example.test/api/book_sync/v1/kv/books/a%2Bb/text.json",
                "method": "PUT",
                "headers": {"Authorization": "Bearer test-token", "Accept": "application/json", "Content-Type": "application/json"},
                "body": null,
            })
        );

        let request = prepared(json!({
            "action": "list", "prefix": "books/猫 +", "cursor": "books/last&~",
            "since": "2026-11-01T08:00:00Z", "limit": 20,
        }));
        assert_eq!(
            request["url"],
            "https://example.test/api/book_sync/v1/kv?prefix=books%2F%E7%8C%AB%20%2B&since=2026-11-01T08%3A00%3A00Z&cursor=books%2Flast%26%7E&limit=20",
        );
        assert_eq!(request["method"], "GET");
        assert_eq!(
            prepared(json!({"action": "list"}))["url"],
            "https://example.test/api/book_sync/v1/kv"
        );
        assert_eq!(
            prepared(json!({"action": "delete", "key": "books/old"}))["method"],
            "DELETE"
        );
    }

    #[test]
    fn builds_multipart_requests_without_touching_raw_part_data() {
        let start = prepared(
            json!({"action": "multipart-start", "key": "books/a/payload.zip", "contentType": "application/zip"}),
        );
        assert_eq!(
            start["url"],
            "https://example.test/api/book_sync/v1/kv-multipart/start"
        );
        assert_eq!(start["method"], "POST");
        assert_eq!(start["headers"]["Content-Type"], JSON);
        assert_eq!(
            serde_json::from_str::<Value>(start["body"].as_str().unwrap()).unwrap(),
            json!({
                "key": "books/a/payload.zip", "contentType": "application/zip",
            })
        );

        let part =
            prepared(json!({"action": "multipart-part", "uploadId": "u/1", "partNumber": 2}));
        assert_eq!(
            part["url"],
            "https://example.test/api/book_sync/v1/kv-multipart/u%2F1/2"
        );
        assert_eq!(part["headers"]["Content-Type"], "application/octet-stream");
        assert_eq!(part["method"], "PUT");
        assert!(part["body"].is_null());

        let finish =
            prepared(json!({"action": "multipart-complete", "uploadId": "u1", "parts": [1, 2]}));
        assert_eq!(
            finish["url"],
            "https://example.test/api/book_sync/v1/kv-multipart/u1/complete"
        );
        assert_eq!(finish["body"], r#"{"parts":[1,2]}"#);

        let abort = prepared(json!({"action": "multipart-abort", "uploadId": "u1"}));
        assert_eq!(abort["method"], "DELETE");
        assert_eq!(
            abort["url"],
            "https://example.test/api/book_sync/v1/kv-multipart/u1"
        );
    }

    #[test]
    fn validates_exact_byte_ranges_and_declared_length_without_overflow() {
        let suffix = prepared(json!({"action": "range", "key": "payload.zip", "length": 50}));
        assert_eq!(suffix["headers"]["Range"], "bytes=-50");
        assert_eq!(suffix["headers"]["Accept-Encoding"], "identity");
        let explicit =
            prepared(json!({"action": "range", "key": "payload.zip", "start": 200, "length": 50}));
        assert_eq!(explicit["headers"]["Range"], "bytes=200-249");
        assert!(handle("sync.request", json!({"action": "range", "baseUrl": "https://example.test", "bearerToken": "x", "key": "payload.zip", "start": i64::MAX, "length": 2})).is_err());

        let valid =
            json!({"header": "bytes 200-219/220", "start": 200, "length": 50, "contentLength": 20});
        assert_eq!(
            handle("sync.content-range", valid).unwrap(),
            json!({"start": 200, "total": 220, "length": 20})
        );
        let small = json!({"header": "bytes 0-3/4", "length": 50});
        assert_eq!(
            handle("sync.content-range", small).unwrap(),
            json!({"start": 0, "total": 4, "length": 4})
        );
        for invalid in [
            json!({"header": "bytes 201-219/220", "start": 200, "length": 50}),
            json!({"header": "bytes 200-218/220", "start": 200, "length": 50}),
            json!({"header": "bytes 200-219/220", "start": 200, "length": 50, "contentLength": 19}),
            json!({"header": "bytes 200-220/220", "start": 200, "length": 50}),
            json!({"header": "bytes 0-1/*", "start": 0, "length": 2}),
            json!({"header": "bytes 0-1/18446744073709551615", "start": 0, "length": 2}),
        ] {
            assert!(handle("sync.content-range", invalid).is_err());
        }
    }

    #[test]
    fn normalizes_sync_errors_and_checks_payload_digests() {
        let upstream = json!({"status": 503, "rawBody": r#"{"error":" overloaded "}"#});
        assert_eq!(
            handle("sync.error-message", upstream).unwrap(),
            "Server is having trouble (HTTP 503): overloaded"
        );
        let unauthorized = json!({"status": 401, "rawBody": "<html>Unauthorized</html>"});
        assert!(
            handle("sync.error-message", unauthorized)
                .unwrap()
                .as_str()
                .unwrap()
                .contains("Check the token")
        );
        let valid = format!("sha256:{}", "3a".repeat(32));
        assert_eq!(
            handle("sync.is-payload-digest", json!({"digest": valid})).unwrap(),
            true
        );
        for invalid in [
            valid.to_uppercase(),
            format!("{valid}\n"),
            format!("\"{valid}\""),
        ] {
            assert_eq!(
                handle("sync.is-payload-digest", json!({"digest": invalid})).unwrap(),
                false
            );
        }
    }
}
