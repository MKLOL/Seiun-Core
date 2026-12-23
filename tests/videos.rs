use serde_json::{Value, json};
use std::time::{Duration, Instant};

fn call(operation: &str, payload: Value) -> Value {
    let request = json!({ "operation": operation, "payload": payload }).to_string();
    let mut answer: Value = serde_json::from_str(&hoshi_core::call(&request)).unwrap();
    assert!(answer.get("error").is_none(), "{operation}: {answer}");
    answer["value"].take()
}

fn cases(text: &str) -> Vec<Value> {
    serde_json::from_str(text).unwrap()
}

#[test]
fn every_episode_case() {
    for case in cases(include_str!("../fixtures/videos/episodes.json")) {
        let shows = case.get("shows").cloned().unwrap_or(json!([]));
        let answer = call(
            "videos.episodes",
            json!({ "titles": case["titles"], "shows": shows, "doubtful": case["doubtful"] == true }),
        );
        let episodes: Value = answer
            .as_array()
            .unwrap()
            .iter()
            .map(|episode| match episode {
                Value::Null => Value::Null,
                _ => json!([episode["show"], episode["season"], episode["episode"]]),
            })
            .collect();
        assert_eq!(
            episodes, case["episodes"],
            "{}: {}",
            case["name"], case["titles"]
        );
    }
}

#[test]
fn every_subtitle_file_case_in_any_order() {
    for case in cases(include_str!("../fixtures/videos/subtitle-files.json")) {
        let mut files = case["files"].as_array().unwrap().clone();
        for turn in 0..files.len() {
            let answer = call(
                "videos.subtitle-files",
                json!({ "videos": case["videos"], "files": files }),
            );
            let name = |place: &Value| files[place.as_u64().unwrap() as usize].clone();
            let matches: Value = answer["videos"]
                .as_array()
                .unwrap()
                .iter()
                .map(|found| {
                    found
                        .as_object()
                        .unwrap()
                        .iter()
                        .map(|(role, place)| (role.clone(), name(place)))
                        .collect::<Value>()
                })
                .collect();
            assert_eq!(matches, case["matches"], "{}", case["name"]);
            if turn == 0 && case.get("roles").is_some() {
                assert_eq!(answer["roles"], case["roles"], "{}", case["name"]);
            }
            files.rotate_left(1);
        }
    }
}

#[test]
fn any_name_takes_linear_time() {
    let started = Instant::now();
    let titles: Vec<String> = [
        "s1 ", "- 1 ", "第", " ", "[1", "e", "話1", "#", ".1", "一", " - ",
    ]
    .iter()
    .flat_map(|part| {
        [
            part.repeat(400_000),
            part.repeat(80),
            format!("a{}", part.repeat(3_000)),
        ]
    })
    .collect();
    let many: Vec<String> = (0..20_000)
        .map(|number| format!("Harbour {number}"))
        .collect();
    assert_eq!(
        call("videos.episodes", json!({ "titles": titles }))
            .as_array()
            .unwrap()
            .len(),
        titles.len()
    );
    assert_eq!(
        call("videos.episodes", json!({ "titles": many }))[999]["episode"],
        999
    );
    let files: Vec<String> = titles
        .iter()
        .chain(&many)
        .map(|title| format!("{title}.ja.srt"))
        .collect();
    let answer = call(
        "videos.subtitle-files",
        json!({ "videos": many, "files": files }),
    );
    assert_eq!(answer["videos"][19_999]["japanese"], files.len() - 1);
    assert!(
        started.elapsed() < Duration::from_secs(30),
        "{:?}",
        started.elapsed()
    );
}
