use serde_json::{Value, json};
use std::time::{Duration, Instant};

fn call(operation: &str, payload: Value) -> Value {
    let request = json!({ "operation": operation, "payload": payload }).to_string();
    let mut answer: Value = serde_json::from_str(&hoshi_core::call(&request)).unwrap();
    assert!(answer.get("error").is_none(), "{operation}: {answer}");
    answer["value"].take()
}

fn encode(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    bytes
        .chunks(3)
        .flat_map(|group| {
            let value = (0..3).fold(0u32, |value, at| {
                value << 8 | u32::from(*group.get(at).unwrap_or(&0))
            });
            (0..4).map(move |at| match at > group.len() {
                true => '=',
                false => DIGITS[(value >> (18 - 6 * at) & 63) as usize] as char,
            })
        })
        .collect()
}

fn read(name: &str, source: &[u8], translation: Option<&[u8]>, imported: bool) -> Value {
    let translation = translation.map(|bytes| json!({ "base64": encode(bytes) }));
    let source = json!({ "name": name, "base64": encode(source) });
    call(
        "subtitles.read",
        json!({ "source": source, "translation": translation, "imported": imported }),
    )
}

/// The other implementations of the glue code run the same file.
#[test]
fn every_case_in_the_shared_file() {
    let cases: Vec<Value> =
        serde_json::from_str(include_str!("../fixtures/subtitles/cases.json")).unwrap();
    for case in &cases {
        let file = |text: &str, base64: &str| {
            match &case[base64] {
            Value::String(data) => Some(json!({ "name": format!("a.{}", case["file"].as_str().unwrap()), "base64": data })),
            _ => case[text]
                .as_str()
                .map(|text| json!({ "name": format!("a.{}", case["file"].as_str().unwrap()), "base64": encode(text.as_bytes()) })),
        }
        };
        let answer = call(
            "subtitles.read",
            json!({
                "source": file("text", "base64"),
                "translation": file("translation", "translationBase64"),
                "imported": case["imported"] == true,
            }),
        );
        if let Some(problem) = case.get("problem") {
            assert_eq!(&answer["problem"], problem, "{}", case["name"]);
            continue;
        }
        let expected = case["cues"].as_array().unwrap();
        let cues: Vec<Value> = answer["cues"]
            .as_array()
            .unwrap_or_else(|| panic!("{}: {answer}", case["name"]))
            .iter()
            .zip(expected)
            .map(|(cue, expected)| {
                let mut row = json!({ "ms": [cue["startMs"], cue["endMs"]], "text": cue["text"] });
                if let Some(readings) = cue.get("readings").and_then(Value::as_array) {
                    row["readings"] = readings
                        .iter()
                        .map(|r| json!([r["offset"], r["surface"], r["reading"]]))
                        .collect();
                }
                if let Some(translation) = cue.get("translation") {
                    row["translation"] = translation.clone();
                }
                if expected.get("number").is_some() {
                    row["number"] = cue["number"].clone();
                }
                row
            })
            .collect();
        assert_eq!(&cues, expected, "{}", case["name"]);
        assert_eq!(
            answer["cues"].as_array().unwrap().len(),
            expected.len(),
            "{}",
            case["name"]
        );
    }
    assert!(cases.len() > 40);
}

#[test]
fn a_written_file_reads_back_the_same() {
    let source = "WEBVTT\n\n00:00.123 --> 00:04.500\n🌙 &lt;笑&gt; <ruby>星<rt>ほし</rt></ruby>&amp;<ruby>雲<rt>くも</rt></ruby>。\n\n\
        00:05.000 --> 00:06.000\n上\n&nbsp;\n<ruby>下<rt>した</rt></ruby>--&gt;";
    let translation = "2\n00:00:05,000 --> 00:00:06,000\nBelow\n";
    let cues = read(
        "a.vtt",
        source.as_bytes(),
        Some(translation.as_bytes()),
        false,
    )["cues"]
        .take();
    let write = |cues: &Value, translated| {
        call(
            "subtitles.write",
            json!({ "cues": cues, "translated": translated }),
        )
    };
    assert_eq!(write(&cues, true), translation);
    let japanese = write(&cues, false);
    assert_eq!(
        japanese,
        "1\n00:00:00,123 --> 00:00:04,500\n🌙 &lt;笑&gt; <ruby>星<rt>ほし</rt></ruby>&amp;<ruby>雲<rt>くも</rt></ruby>。\n\n\
         2\n00:00:05,000 --> 00:00:06,000\n上\n<ruby>下<rt>した</rt></ruby>--&gt;\n"
    );
    let expected = call("subtitles.without-blank-lines", cues.clone());
    assert_eq!(
        expected[1],
        json!({ "text": "上\n下-->", "readings": [{ "offset": 2, "surface": "下", "reading": "した" }] })
    );
    let received = read(
        "a.srt",
        japanese.as_str().unwrap().as_bytes(),
        Some(translation.as_bytes()),
        false,
    )["cues"]
        .take();
    for (index, cue) in received.as_array().unwrap().iter().enumerate() {
        assert_eq!(cue["text"], expected[index]["text"]);
        assert_eq!(cue["readings"], expected[index]["readings"]);
        assert_eq!(cue["startMs"], cues[index]["startMs"]);
    }
    assert_eq!(received[1]["translation"], "Below");
}

#[test]
fn writing_skips_readings_that_do_not_fit() {
    let reading = |offset: i64, surface: &str| json!({ "offset": offset, "surface": surface, "reading": "よみ" });
    let readings = [
        reading(i64::MIN, "東"),
        reading(-1, "東"),
        reading(1, "東"),
        reading(0, "東京"),
        reading(1, "京"),
        reading(i64::MAX, "京"),
    ];
    let cues = json!([{ "startMs": 0, "endMs": 1000, "text": "東京", "readings": readings }]);
    let written = call(
        "subtitles.write",
        json!({ "cues": cues, "translated": false }),
    );
    assert_eq!(
        written,
        "1\n00:00:00,000 --> 00:00:01,000\n<ruby>東京<rt>よみ</rt></ruby>\n"
    );
}

/// iOS keeps translations under an ID made from the exact seconds, the place in the file and the first text.
#[test]
fn what_saved_ids_are_made_of() {
    let source = "1\n00:00:01,000 --> 00:00:01,000\n空\n\n2\n01:02:03.4567 --> 01:02:04,1\n{\\an8}<i>上</i>\n\n\
        3\n00:00:01,1 --> 00:00:02,000\n一\n\u{200b}\n二";
    let cues = read("a.srt", source.as_bytes(), None, false)["cues"].take();
    assert_eq!(cues[1]["ordinal"], 1);
    assert_eq!(cues[1]["identity"], "{\\an8}上");
    assert_eq!(cues[1]["startMs"], 3_723_457);
    assert_eq!(cues[1]["start"], (3600.0 + 120.0 + 3.4567_f64).to_string());
    assert_eq!(cues[0]["identity"], "一");
    assert_eq!(cues[0]["text"], "一\n\u{200b}\n二");
    assert!(cues[0].get("start").is_none());
}

#[test]
fn files_are_read_by_path_and_never_too_large() {
    let folder = std::env::temp_dir().join(format!("subtitles-{}", std::process::id()));
    std::fs::create_dir_all(&folder).unwrap();
    let path = folder.join("a.srt");
    let read = |path: &std::path::Path| {
        call(
            "subtitles.read",
            json!({ "source": { "name": "a.srt", "path": path } }),
        )
    };
    std::fs::write(&path, "1\n00:00:01,000 --> 00:00:02,000\n猫").unwrap();
    assert_eq!(read(&path)["cues"][0]["text"], "猫");
    std::fs::File::options()
        .write(true)
        .open(&path)
        .unwrap()
        .set_len(50_000_001)
        .unwrap();
    assert_eq!(
        read(&path)["problem"],
        json!({ "file": "source", "reason": "size" })
    );
    std::fs::remove_file(&path).unwrap();
    assert_eq!(read(&path)["problem"]["reason"], "unreadable");
    assert_eq!(read(&folder)["problem"]["reason"], "unreadable");
    std::fs::remove_dir(&folder).unwrap();
}

#[test]
fn one_huge_line_is_refused_only_where_it_would_be_shown() {
    let long = "あ".repeat(70_000);
    let timed = "00:00:01,000 --> 00:00:02,000\n";
    assert_eq!(
        read("a.srt", format!("1\n{timed}{long}").as_bytes(), None, false)["problem"]["reason"],
        "size"
    );
    let source = format!("WEBVTT\n\nNOTE {long}\n\n{timed}猫");
    assert_eq!(
        read("a.vtt", source.as_bytes(), None, false)["cues"][0]["text"],
        "猫"
    );
    let translation = format!("1\n{timed}{long}");
    let answer = read(
        "a.srt",
        format!("1\n{timed}猫").as_bytes(),
        Some(translation.as_bytes()),
        true,
    );
    assert_eq!(
        answer["problem"],
        json!({ "file": "translation", "reason": "size" })
    );
    let events = "[Events]\nFormat: Start, End, Text\nDialogue: 0:00:01.00,0:00:02.00,";
    let source = format!(
        "{events}{{\\p1}}m {long}\nDialogue: 0:00:01.00,0:00:02.00,{long}\nDialogue: 0:00:01.00,0:00:02.00,猫"
    );
    let cues = read("a.ass", source.as_bytes(), None, false)["cues"].take();
    assert_eq!(
        (
            cues.as_array().unwrap().len(),
            &cues[0]["text"],
            &cues[0]["ordinal"]
        ),
        (1, &json!("猫"), &json!(1))
    );
}

/// Several megabytes that would keep a careless parser busy for hours.
#[test]
fn hostile_files_take_linear_time() {
    let timed = "00:00:01,000 --> 00:00:02,000\n";
    let body = |part: &str| part.repeat(60_000 / part.len());
    let mut files = Vec::new();
    for part in [
        "<",
        "<ruby",
        "<ruby>",
        "<ruby>a<rt>",
        "<rp>",
        "{\\",
        "{",
        "&",
        "&amp;",
        "</",
        "a:",
        "\u{200b}",
        "<rt>",
    ] {
        let block = format!("1\n{timed}{}\n\n", body(part));
        files.push(("a.srt", block.repeat(60)));
        files.push((
            "a.ass",
            format!(
                "[Events]\nFormat: Start, End, Text\nDialogue: 0:00:01.00,0:00:02.00,{}\n",
                body(part)
            )
            .repeat(30),
        ));
    }
    files.push(("a.srt", format!("{timed}\n").repeat(150_000)));
    files.push(("a.srt", "-->".repeat(1_000_000)));
    files.push(("a.srt", format!("1\n{}\nx", ":".repeat(3_000_000) + "-->")));
    files.push((
        "a.ass",
        format!(
            "[Events]\nFormat: {}\n{}",
            ",".repeat(1_000_000),
            "Dialogue: ,,\n".repeat(100_000)
        ),
    ));
    let started = Instant::now();
    for (name, text) in &files {
        read(name, text.as_bytes(), Some(text.as_bytes()), true);
    }
    assert!(
        started.elapsed() < Duration::from_secs(60),
        "{:?}",
        started.elapsed()
    );
}

/// Whatever the bytes are, the answer is lines or a named problem.
#[test]
fn damaged_files_never_stop_the_app() {
    let seed = "\u{feff}1\r\n00:00:01,000 --> 00:00:02,000\n<ruby>食<rt>た</rt></ruby>{\\an8}&lt;🌙\n\n2\n00:03.5 --> 00:04.5\n[Events]\n\
        Format: Start, End, Text\nDialogue: 0:00:01.00,0:00:02.00,{\\p1}a\\N\\h\n```\n-->\u{200b}\n";
    let mut state = 0x9e37_79b9_7f4a_7c15u64;
    let mut random = |limit: usize| {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        (state % limit as u64) as usize
    };
    for round in 0..4_000 {
        let mut bytes = seed.as_bytes().to_vec();
        for _ in 0..1 + random(12) {
            let at = random(bytes.len());
            match random(4) {
                0 => bytes[at] = random(256) as u8,
                1 => drop(bytes.remove(at)),
                2 => {
                    let part = bytes[random(at + 1)..=at].to_vec();
                    let to = random(bytes.len());
                    bytes.splice(to..to, part);
                }
                _ => bytes.truncate(at.max(8)),
            }
        }
        let name = ["a.srt", "a.ass", "a.vtt", ""][round % 4];
        for answer in [
            read(name, &bytes, Some(&bytes), round % 2 == 0),
            read(name, &bytes, None, false),
        ] {
            assert!(
                answer["cues"].is_array() != answer["problem"].is_object(),
                "{answer}"
            );
            if answer["cues"].is_array() {
                call(
                    "subtitles.write",
                    json!({ "cues": answer["cues"], "translated": false }),
                );
            }
        }
    }
}

#[test]
fn wrong_requests_are_errors() {
    for request in [
        json!({ "operation": "subtitles.read", "payload": {} }),
        json!({ "operation": "subtitles.read", "payload": { "source": 1 } }),
        json!({ "operation": "subtitles.write", "payload": { "cues": [{ "startMs": "x" }], "translated": true } }),
        json!({ "operation": "subtitles.nothing", "payload": {} }),
    ] {
        let answer: Value = serde_json::from_str(&hoshi_core::call(&request.to_string())).unwrap();
        assert!(answer["error"].is_string(), "{request}: {answer}");
    }
}
