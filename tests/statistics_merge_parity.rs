use hoshi_core::call;
use serde_json::{Value, json};

fn invoke(operation: &str, payload: Value) -> Value {
    let request = json!({"operation": operation, "payload": payload});
    let response: Value = serde_json::from_str(&call(&request.to_string())).unwrap();
    response
        .get("value")
        .unwrap_or_else(|| panic!("Shared merge failed: {response}"))
        .clone()
}

#[test]
fn shared_merge_reproduces_all_captured_android_case_results() {
    let corpus: Value =
        serde_json::from_str(include_str!("fixtures/statistics_merge_android.json")).unwrap();
    assert_eq!(corpus["baseline"], "0ae7fb34");
    let cases = corpus["cases"].as_array().unwrap();
    assert!(cases.len() >= 20);
    for case in cases {
        let rows = case["rows"].as_array().unwrap();
        let mut request = json!({"rows": case["rows"].to_string()});
        if let Some(record_text) = case.get("recordText") {
            request["recordText"] = record_text.clone();
        }
        let result = invoke(
            &format!("statistics-merge.{}", case["kind"].as_str().unwrap()),
            request,
        );
        let actual: Vec<Value> = if case["kind"] == "reading" {
            let patches: Vec<Value> = serde_json::from_str(result.as_str().unwrap()).unwrap();
            patches
                .iter()
                .map(|patch| apply_patch(rows, patch))
                .collect()
        } else {
            result
                .as_array()
                .unwrap()
                .iter()
                .map(|index| rows[index.as_u64().unwrap() as usize].clone())
                .collect()
        };
        assert_eq!(json!(actual), case["expected"], "{}", case["name"]);
    }
}

// Apply the wire patch as the native clients do, retaining the old row's unknown fields and
// the same defaults the Android serializer uses when it persists a sidecar.
fn apply_patch(rows: &[Value], patch: &Value) -> Value {
    let mut row = rows[patch["index"].as_u64().unwrap() as usize].clone();
    let row = row.as_object_mut().unwrap();
    if let Some(residual) = patch["residual"].as_object() {
        for (field, value) in residual {
            if value.is_null() || value.as_object().is_some_and(|map| map.is_empty()) {
                row.remove(field);
            } else {
                row.insert(field.clone(), value.clone());
            }
        }
        row.remove("readingTimeByZone");
    }
    for field in [
        "importedBaseline",
        "lastStatisticModified",
        "mangaPageSeconds",
    ] {
        if let Some(value) = patch.get(field).filter(|value| !value.is_null()) {
            if value.as_object().is_some_and(|map| map.is_empty()) {
                row.remove(field);
            } else {
                row.insert(field.into(), value.clone());
            }
        }
    }
    Value::Object(row.clone())
}

#[test]
fn preferences_use_millisecond_order_then_android_utf16_and_keep_older_named_zone() {
    let choice = |device: &str, updated: i64, zone: Option<&str>| json!({"device": device, "updatedAt": updated, "zone": zone});
    let old_named = choice("old", 1, Some("Asia/Tokyo"));
    let first = choice("😀", 1_800_000_000_000, None);
    let winning = choice("\u{e000}", 1_800_000_000_000, Some(" "));
    let result = invoke(
        "statistics-merge.preferences",
        json!({"choices": [winning, first, old_named], "local": choice("local", 0, None)}),
    );
    assert_eq!(
        result,
        json!({"newest": 0, "outranksLocal": true, "zone": "Asia/Tokyo"})
    );
    let tied_local = invoke(
        "statistics-merge.preferences",
        json!({"choices": [first, winning], "local": choice("\u{e000}", 1_800_000_000_000, Some("Pacific/Chatham"))}),
    );
    assert_eq!(
        tied_local,
        json!({"newest": 1, "outranksLocal": false, "zone": "Pacific/Chatham"})
    );
    assert_eq!(
        invoke(
            "statistics-merge.preferences",
            json!({"choices": [], "local": choice("local", 0, None)})
        ),
        json!({"newest": null, "outranksLocal": false, "zone": null})
    );
}

#[test]
fn malformed_legacy_order_cannot_silently_drop_or_misattribute_a_row() {
    let response: Value = serde_json::from_str(&call(
        &json!({
            "operation": "statistics-merge.manga-text",
            "payload": {"rows": r#"[{"dateKey":"2026-11-07"}]"#, "recordText":[]},
        })
        .to_string(),
    ))
    .unwrap();
    assert!(response.get("error").is_some());
}

#[test]
fn legacy_raw_hour_metadata_keeps_android_order_in_exchange_and_sidecar_documents() {
    let local = r#"{"title":"Fixture","dateKey":"2026-11-07","lastStatisticModified":100,"deviceId":"phone","readingTime":700,"readingTimeByHour":{"2026-11-07T03:00":600,"2026-11-07T04:00":100}}"#;
    let remote = r#"{"title":"Fixture","dateKey":"2026-11-07","lastStatisticModified":100,"deviceId":"phone","readingTime":700,"readingTimeByHour":{"2026-11-07T04:00":150,"2026-11-07T03:00":550}}"#;
    let local_order = invoke(
        "statistics-merge.legacy-hour-order",
        json!({"document": format!("[{local}]")}),
    );
    let remote_order = invoke(
        "statistics-merge.legacy-hour-order",
        json!({"document": format!(r#"{{"version":2,"syncId":"fixture","entries":[{remote}]}}"#)}),
    );
    assert_eq!(
        local_order[0]["hours"],
        json!([["2026-11-07T03:00", 600.0], ["2026-11-07T04:00", 100.0]])
    );
    assert_eq!(
        remote_order[0]["hours"],
        json!([["2026-11-07T04:00", 150.0], ["2026-11-07T03:00", 550.0]])
    );
}
