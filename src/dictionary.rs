use serde_json::{Value, json};

pub(crate) fn handle(operation: &str, input: Value) -> Result<Value, String> {
    macro_rules! asset {
        ($name:literal) => {
            include_str!(concat!("../apple/Resources/", $name))
        };
    }
    match operation {
        "dictionary.catalog" => {
            serde_json::from_str(asset!("dictionaries.json")).map_err(|e| e.to_string())
        }
        "dictionary.popup" => {
            let platform = input["platform"].as_str();
            let extra = match platform {
                Some("android") => asset!("popup-kana.js"),
                Some("ios") => asset!("popup-apple.js"),
                _ => return Err("Unknown popup host".into()),
            };
            Ok(json!({
                "script": ([asset!("popup-common.js"), extra, asset!("popup-readers.js")].join("\n")),
                "style": asset!("popup.css")
            }))
        }
        _ => Err("Unknown dictionary operation".into()),
    }
}
