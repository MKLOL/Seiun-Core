use serde_json::{Value, json};

fn call(op: &str, payload: Value) -> Value {
    let result = hoshi_core::call(&json!({"operation": op, "payload": payload}).to_string());
    let result: Value = serde_json::from_str(&result).unwrap();
    result
        .get("value")
        .unwrap_or_else(|| panic!("Unexpected study core result: {result}"))
        .clone()
}

fn edit(history: Value, day: &str, old: i32, new: i32, stamp: i64) -> Value {
    call(
        "streak.edit-goal",
        json!({ "history":history, "day":day, "old":old, "new":new, "stamp":stamp }),
    )
}

#[test]
fn changing_a_goal_preserves_both_completed_and_missed_days() {
    let raised = edit(json!(""), "2026-12-03", 10, 15, 1);
    let lowered = edit(raised, "2026-12-04", 15, 5, 2);
    let days = json!([
        ["2026-11-30", 599.99],
        ["2026-12-01", 600],
        ["2026-12-02", 600],
        ["2026-12-03", 899.99],
        ["2026-12-04", 300]
    ]);
    for (today, current, longest, count, goal) in [
        ("2026-11-30", 0, 0, 0, 600.0),
        ("2026-12-02", 2, 2, 2, 600.0),
        ("2026-12-03", 2, 2, 2, 900.0),
        ("2026-12-04", 1, 2, 3, 300.0),
    ] {
        let result = call(
            "streak.run",
            json!({"days":days, "history":lowered, "through":today, "today":today, "goal":300}),
        );
        assert_eq!(
            (
                result["current"].as_i64(),
                result["longest"].as_i64(),
                result["count"].as_i64(),
                result["todayGoal"].as_f64()
            ),
            (Some(current), Some(longest), Some(count), Some(goal)),
            "{today}"
        );
    }
}

#[test]
fn offline_histories_converge_and_replayed_edits_do_not_rewrite_the_baseline() {
    let a = edit(json!(""), "2026-12-02", 7, 15, 100);
    let b = edit(json!(""), "2026-12-04", 7, 20, 200);
    let c = edit(a.clone(), "2026-12-02", 15, 8, 101);
    let merge = |histories: Value| call("streak.merge-goals", json!({"histories":histories}));
    let merged = merge(json!([a, b, c, a]));
    assert_eq!(merged, merge(json!([c, b, a])));
    assert_eq!(merged, merge(json!([merged["history"], b])));
    assert_eq!(
        merged["history"],
        "0 7 100\n20261202 8 101\n20261204 20 200\n"
    );
    assert_eq!(merged["minutes"], 20);
    let legacy = call(
        "streak.merge-goals",
        json!({"histories":[merged["history"]], "day":"2026-12-05", "minutes":5, "stamp":300}),
    );
    assert_eq!(
        legacy["history"],
        "0 7 100\n20261202 8 101\n20261204 20 200\n20261205 5 300\n"
    );
}

#[test]
fn traveling_back_a_day_does_not_reinstate_an_older_goal_tomorrow() {
    let tokyo = edit(json!(""), "2026-12-04", 10, 20, 100);
    let new_york = edit(json!(""), "2026-12-03", 10, 25, 200);
    let merged = call("streak.merge-goals", json!({"histories":[tokyo, new_york]}));
    assert_eq!(merged["minutes"], 25);
    for (day, goal) in [
        ("2026-12-02", 600.0),
        ("2026-12-03", 1500.0),
        ("2026-12-04", 1500.0),
    ] {
        let result = call(
            "streak.run",
            json!({"days":[], "history":merged["history"], "through":day,"today":day,"goal":1500}),
        );
        assert_eq!(result["todayGoal"].as_f64(), Some(goal));
    }
}

#[test]
fn legacy_scalar_without_history_keeps_the_edit_and_leaves_prior_days_unknown() {
    let merge = |histories: Value, minutes, stamp| {
        call(
            "streak.merge-goals",
            json!({"histories":histories, "day":"2026-12-03", "minutes":minutes, "stamp":stamp}),
        )
    };
    let unchanged = json!({"history":"0 15 1\n", "minutes":15});
    assert_eq!(merge(json!(["0 15 1\n"]), 15, 101), unchanged);
    let first = merge(json!([]), 15, 100);
    assert_eq!(first, json!({"history":"20261203 15 100\n", "minutes":15}));
    assert_eq!(merge(json!([""]), 15, 100), first);
    assert_eq!(merge(json!([first["history"]]), 15, 100), first);
    assert_eq!(merge(json!([first["history"]]), 10, 99), first);
    let prior = call(
        "streak.run",
        json!({"days":[], "history":first["history"], "through":"2026-12-02",
               "today":"2026-12-02", "goal":300}),
    );
    assert_eq!(prior["todayGoal"], 300.0);
    for (minutes, stamp) in [(0, 1), (601, 1), (10, -1)] {
        assert_eq!(
            merge(json!([]), minutes, stamp),
            json!({"history":"", "minutes":0})
        );
    }
}
