use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap, HashSet};

pub(crate) fn handle(operation: &str, input: Value) -> Result<Value, String> {
    match operation {
        "conflicts.position-graph" => call(input, position_graph),
        "conflicts.position-merge" => call(input, merge_positions),
        "conflicts.bounded-frontier" => call(input, bounded_frontier),
        "conflicts.settings-device" => call(input, |input: DeviceInput| valid_device(&input.id)),
        "conflicts.settings-records" => call(input, validate_settings),
        "conflicts.settings-value" => call(input, |field: SettingValue| {
            valid_value(&field.name, &field.value, field.sasayaki)
        }),
        "conflicts.settings-winners" => call(input, setting_winners),
        "conflicts.settings-next-clock" => call(input, next_clock),
        _ => Err(format!("Unknown conflict operation: {operation}")),
    }
}

fn call<I: serde::de::DeserializeOwned, O: Serialize>(
    input: Value,
    operation: impl FnOnce(I) -> O,
) -> Result<Value, String> {
    serde_json::from_value(input)
        .map(operation)
        .and_then(serde_json::to_value)
        .map_err(|error| error.to_string())
}

const HISTORY_PER_DEVICE: usize = 50;
const MAX_FRONTIER: usize = 256;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Head {
    id: String,
    origin_id: String,
    sequence: i64,
    compatibility_at: f64,
    occurred_at: f64,
    #[serde(default)]
    seen: Vec<Observation>,
}

impl Head {
    fn observes(&self, other: &Head) -> bool {
        (self.origin_id == other.origin_id && self.sequence > other.sequence)
            || self
                .seen
                .iter()
                .find(|seen| seen.origin == other.origin_id)
                .map(|seen| seen.sequence)
                .unwrap_or_default()
                >= other.sequence
    }

    fn display_order(&self, other: &Head) -> Ordering {
        self.compatibility_at
            .total_cmp(&other.compatibility_at)
            .then_with(|| self.occurred_at.total_cmp(&other.occurred_at))
            .then_with(|| utf16_order(&self.id, &other.id))
    }
}

fn utf16_order(left: &str, right: &str) -> Ordering {
    left.encode_utf16().cmp(right.encode_utf16())
}

fn history_order(left_stamp: f64, left_id: &str, right_stamp: f64, right_id: &str) -> Ordering {
    left_stamp
        .total_cmp(&right_stamp)
        .then_with(|| utf16_order(left_id, right_id))
}

#[derive(Deserialize)]
struct HeadEntry {
    key: String,
    #[serde(flatten)]
    head: Head,
}

#[derive(Deserialize)]
struct Observation {
    origin: String,
    sequence: i64,
}

type Heads = Vec<HeadEntry>;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct GraphInput {
    heads: Heads,
    #[serde(default)]
    winner_only: bool,
}

#[derive(Serialize)]
struct PositionGraph<'a> {
    winner: Option<usize>,
    frontier: Vec<FrontierEntry<'a>>,
}

#[derive(Serialize)]
struct FrontierEntry<'a> {
    origin: &'a str,
    sequence: i64,
}

fn position_graph(input: GraphInput) -> Value {
    let heads = input.heads;
    if input.winner_only {
        return json!({ "winner": position_winner(&heads) });
    }
    let head_keys: HashSet<&str> = heads.iter().map(|entry| entry.key.as_str()).collect();
    let mut frontier = Vec::new();
    let mut indices = HashMap::new();
    for HeadEntry { head, .. } in &heads {
        for seen in &head.seen {
            if !seen.origin.starts_with("legacy-") || head_keys.contains(seen.origin.as_str()) {
                store_frontier(&mut frontier, &mut indices, &seen.origin, seen.sequence);
            }
        }
        store_frontier(&mut frontier, &mut indices, &head.origin_id, head.sequence);
    }
    json!(PositionGraph {
        winner: position_winner(&heads),
        frontier
    })
}

fn store_frontier<'a>(
    frontier: &mut Vec<FrontierEntry<'a>>,
    indices: &mut HashMap<&'a str, usize>,
    origin: &'a str,
    sequence: i64,
) {
    let next = frontier.len();
    let index = *indices.entry(origin).or_insert(next);
    if index == next {
        frontier.push(FrontierEntry {
            origin,
            sequence: sequence.max(0),
        });
    } else {
        frontier[index].sequence = frontier[index].sequence.max(sequence);
    }
}

fn position_winner(heads: &Heads) -> Option<usize> {
    // Index other heads' observations on the large, valid journal path. Duplicate ids
    // and mismatched origin keys in old journals use the same pairwise logic as Android.
    let mut observed = HashMap::new();
    let use_index = heads.len() > 8
        && heads
            .iter()
            .all(|entry| entry.key == entry.head.origin_id && entry.head.sequence > 0)
        && heads
            .iter()
            .map(|entry| &entry.head.id)
            .collect::<HashSet<_>>()
            .len()
            == heads.len();
    if use_index {
        for HeadEntry { head, .. } in heads {
            for seen in &head.seen {
                if seen.origin != head.origin_id {
                    let count = observed.entry(&seen.origin).or_insert(0);
                    *count = (*count).max(seen.sequence);
                }
            }
        }
    }
    let mut winner: Option<usize> = None;
    for (
        index,
        HeadEntry {
            head: candidate, ..
        },
    ) in heads.iter().enumerate()
    {
        let seen = if use_index {
            observed
                .get(&candidate.origin_id)
                .copied()
                .unwrap_or_default()
                >= candidate.sequence
        } else {
            heads
                .iter()
                .any(|entry| entry.head.id != candidate.id && entry.head.observes(candidate))
        };
        if !seen && winner.is_none_or(|old| heads[old].head.display_order(candidate).is_lt()) {
            winner = Some(index);
        }
    }
    winner
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PositionMerge {
    heads: Heads,
    history: Vec<HistoryEvent>,
    incoming: Vec<HistoryEvent>,
    pending: Vec<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct HistoryEvent {
    id: String,
    device_id: String,
    compatibility_at: f64,
    // Incoming events replace heads. Existing history only needs id, device and timestamp.
    #[serde(default)]
    origin_id: String,
    #[serde(default)]
    sequence: i64,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PositionMergeResult {
    updated_heads: Vec<usize>,
    events: Vec<usize>,
    pending: Vec<String>,
}

fn merge_positions(input: PositionMerge) -> PositionMergeResult {
    let mut heads: HashMap<&str, (i64, &str)> = input
        .heads
        .iter()
        .map(|entry| {
            (
                entry.key.as_str(),
                (entry.head.sequence, entry.head.id.as_str()),
            )
        })
        .collect();
    let mut updated_heads = Vec::new();
    for (index, event) in input.incoming.iter().enumerate() {
        let candidate = (event.sequence, event.id.as_str());
        if heads
            .get(event.origin_id.as_str())
            .is_none_or(|(number, id)| {
                event
                    .sequence
                    .cmp(number)
                    .then_with(|| utf16_order(&event.id, id))
                    .is_gt()
            })
        {
            heads.insert(&event.origin_id, candidate);
            updated_heads.push(index);
        }
    }

    let all: Vec<&HistoryEvent> = input.history.iter().chain(&input.incoming).collect();
    // Keep the last representation of a repeated id, as Android's associateBy does.
    let by_id: HashMap<_, _> = all
        .iter()
        .enumerate()
        .map(|(index, event)| (event.id.as_str(), index))
        .collect();
    let mut by_device: HashMap<&str, Vec<usize>> = HashMap::new();
    for index in by_id.into_values() {
        by_device
            .entry(&all[index].device_id)
            .or_default()
            .push(index);
    }
    let order = |left: &usize, right: &usize| {
        let left = all[*left];
        let right = all[*right];
        history_order(
            left.compatibility_at,
            &left.id,
            right.compatibility_at,
            &right.id,
        )
    };
    let mut events: Vec<usize> = by_device
        .into_values()
        .flat_map(|mut device| {
            device.sort_unstable_by(order);
            let start = device.len().saturating_sub(HISTORY_PER_DEVICE);
            device.into_iter().skip(start)
        })
        .collect();
    events.sort_unstable_by(order);
    let retained: HashSet<&str> = events
        .iter()
        .map(|index| all[*index].id.as_str())
        .chain(heads.values().map(|(_, id)| *id))
        .collect();

    let mut seen = HashSet::new();
    let pending = input
        .pending
        .iter()
        .filter(|id| retained.contains(id.as_str()) && seen.insert(id.as_str()))
        .cloned()
        .collect();
    PositionMergeResult {
        updated_heads,
        events,
        pending,
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct FrontierBound {
    frontier: BTreeMap<String, i64>,
    own_origin: String,
    winner_origin: Option<String>,
    heads: Heads,
}

fn bounded_frontier(mut input: FrontierBound) -> BTreeMap<String, i64> {
    if input.frontier.len() < MAX_FRONTIER {
        return input.frontier;
    }
    input.frontier.entry(input.own_origin.clone()).or_insert(0);
    if input.frontier.len() <= MAX_FRONTIER {
        return input.frontier;
    }
    let heads: HashMap<&str, &Head> = input
        .heads
        .iter()
        .map(|entry| (entry.key.as_str(), &entry.head))
        .collect();
    let priority = |origin: &str| {
        if origin == input.own_origin {
            0
        } else if Some(origin) == input.winner_origin.as_deref() {
            1
        } else {
            2
        }
    };
    let mut frontier: Vec<_> = input.frontier.into_iter().collect();
    frontier.sort_unstable_by(|(left, _), (right, _)| {
        priority(left)
            .cmp(&priority(right))
            .then_with(
                || match (heads.get(left.as_str()), heads.get(right.as_str())) {
                    (Some(left), Some(right)) => right.display_order(left),
                    (Some(_), None) => Ordering::Less,
                    (None, Some(_)) => Ordering::Greater,
                    (None, None) => Ordering::Equal,
                },
            )
            .then_with(|| utf16_order(left, right))
    });
    frontier.into_iter().take(MAX_FRONTIER).collect()
}

const MAX_RECORDS: usize = 256;
const MAX_CLOCK: i64 = 253_402_300_799_999;
const CLOCK_SKEW: i64 = 86_400_000;

#[derive(Deserialize)]
struct DeviceInput {
    id: String,
}

fn valid_device(device: &str) -> bool {
    (1..=128).contains(&device.len())
        && device
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-'))
}

fn valid_name(name: &str) -> bool {
    (1..=128).contains(&name.len())
        && name.as_bytes()[0].is_ascii_alphabetic()
        && name
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'.' | b'-'))
        && !matches!(
            name,
            "statisticsSyncEnabled"
                | "statisticsSyncMode"
                | "statisticsStreakMinimumMinutes"
                | "statisticsDayResetHour"
                | "statisticsSettingsUpdatedAt"
                | "statisticsTimeZone"
        )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SettingValue {
    name: String,
    value: Value,
    #[serde(default)]
    sasayaki: bool,
}

#[derive(Deserialize)]
struct Revision {
    #[serde(rename = "editedAt")]
    edited_at: i64,
    #[serde(rename = "deviceId")]
    device_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SettingRecord {
    name: String,
    #[serde(flatten)]
    revision: Revision,
    value: Value,
    encoded_length: usize,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SettingsValidation {
    records: Vec<SettingRecord>,
    now: Option<i64>,
    #[serde(default)]
    sasayaki: bool,
    #[serde(default)]
    only_sasayaki: bool,
}

fn validate_settings(input: SettingsValidation) -> &'static str {
    if input.records.len() > MAX_RECORDS
        || input.records.iter().any(|record| {
            !valid_name(&record.name)
                || !valid_device(&record.revision.device_id)
                || !(0..=MAX_CLOCK).contains(&record.revision.edited_at)
                || record.encoded_length > 4096
                || (input.only_sasayaki && !record.name.starts_with("sasayaki."))
                || !valid_value(&record.name, &record.value, input.sasayaki)
        })
    {
        return "invalid";
    }
    if let Some(now) = input.now {
        let latest = now.clamp(0, MAX_CLOCK - CLOCK_SKEW) + CLOCK_SKEW;
        if input
            .records
            .iter()
            .any(|record| record.revision.edited_at > latest)
        {
            return "future";
        }
    }
    "valid"
}

fn valid_value(name: &str, value: &Value, sasayaki: bool) -> bool {
    let integer = |start, end| {
        value
            .as_i64()
            .is_some_and(|number| (start..=end).contains(&number))
    };
    let decimal = |start, end| {
        value
            .as_f64()
            .is_some_and(|number| (start..=end).contains(&number))
    };
    match name {
        "mangaTextEnlargement.android" | "mangaTextEnlargement.ios" => {
            matches!(value.get("enabled"), Some(Value::Bool(_)))
                && value
                    .get("amount")
                    .and_then(Value::as_i64)
                    .zip(value.get("threshold").and_then(Value::as_i64))
                    .is_some_and(|(amount, threshold)| {
                        crate::manga::valid_text_settings(amount, threshold)
                    })
        }
        "eInkMode"
        | "disablePageTurnAnimation"
        | "systemLightSepia"
        | "sepiaInvertInDark"
        | "verticalWriting"
        | "hideFurigana"
        | "showSentenceTranslations"
        | "continuousMode"
        | "showStatisticsToggle"
        | "showReadingSpeed"
        | "showReadingTime"
        | "avoidPageBreak"
        | "justifyText"
        | "blurImages"
        | "layoutAdvanced"
        | "showTitle"
        | "showCharacters"
        | "showPercentage"
        | "alwaysShowProgress"
        | "showProgressTop"
        | "showReaderBackButton"
        | "popupActionBar"
        | "popupFullWidth"
        | "popupSwipeToDismiss"
        | "popupReducedMotionScrolling"
        | "volumeKeysTurnPages"
        | "volumeKeysSeekSasayaki"
        | "reverseVolumeKeyDirection"
        | "keepScreenOnWhileReading"
        | "mangaSingleTapLookup"
        | "mangaUseNotoSansJp"
        | "mangaShowCopyButton"
        | "mangaShowFurigana" => value.is_boolean(),
        "fontSize" => integer(16, 60),
        "chapterSwipeDistance" => integer(10, 60),
        "horizontalPadding" | "verticalPadding" => integer(0, 50),
        "popupWidth" => integer(100, 1600),
        "popupHeight" => integer(100, 2000),
        "popupSwipeThreshold" => integer(20, 60),
        "popupReducedMotionScrollPercent" => integer(40, 100),
        "popupReducedMotionSwipeThreshold" => integer(0, 100),
        "lineHeight" => decimal(1.0, 2.5),
        "characterSpacing" => decimal(-10.0, 10.0),
        "paragraphSpacing" => decimal(0.0, 3.0),
        "popupScale" => decimal(0.8, 1.5),
        "dictionaryCard.width" | "translationCard.width" => {
            value.is_null() || decimal(100.0, 1600.0)
        }
        "dictionaryCard.height" | "translationCard.height" => {
            value.is_null() || decimal(100.0, 2000.0)
        }
        "dictionaryCard.scale"
        | "translationCard.scale"
        | "dictionaryCard.fontScale"
        | "translationCard.fontScale" => value.is_null() || decimal(0.5, 3.0),
        "customBackgroundColor" | "customTextColor" | "customInfoColor" => integer(0, 0xffff_ffff),
        "theme" => matches!(
            value.as_str(),
            Some("System" | "Light" | "Dark" | "Sepia" | "Custom")
        ),
        "uiTheme" => matches!(value.as_str(), Some("System" | "Light" | "Dark")),
        "selectedFont" => value.as_str().is_some_and(|text| {
            !text
                .chars()
                .all(|c| (c != '\u{85}' && c.is_whitespace()) || ('\u{1c}'..='\u{1f}').contains(&c))
                && text.encode_utf16().count() <= 255
                && !text.contains(['/', '\0'])
        }),
        "sasayaki.syncEnabled" | "sasayaki.copyAudiobookToPrivateStorage" if sasayaki => false,
        "sasayaki.enabled"
        | "sasayaki.showReaderToggle"
        | "sasayaki.showReaderBottomPlaybackControls"
        | "sasayaki.reverseVerticalReaderSkipButtons"
        | "sasayaki.autoScroll"
        | "sasayaki.autoPause"
            if sasayaki =>
        {
            value.is_boolean()
        }
        "sasayaki.lightTextColor"
        | "sasayaki.lightBackgroundColor"
        | "sasayaki.darkTextColor"
        | "sasayaki.darkBackgroundColor"
            if sasayaki =>
        {
            integer(0, 0xffff_ffff)
        }
        "sasayaki.readerSkipButtonAction" if sasayaki => matches!(
            value.as_str(),
            Some("Cue" | "Seconds5" | "Seconds10" | "Seconds15" | "Seconds30")
        ),
        _ => true,
    }
}

#[derive(Deserialize)]
struct SettingsComparison {
    candidates: Vec<NamedRevision>,
    current: HashMap<String, Revision>,
}

#[derive(Deserialize)]
struct NamedRevision {
    name: String,
    #[serde(flatten)]
    revision: Revision,
}

fn setting_winners(input: SettingsComparison) -> Vec<String> {
    input
        .candidates
        .into_iter()
        .filter_map(
            |NamedRevision {
                 name,
                 revision: candidate,
             }| {
                input
                    .current
                    .get(&name)
                    .is_none_or(|old| {
                        candidate
                            .edited_at
                            .cmp(&old.edited_at)
                            .then_with(|| utf16_order(&candidate.device_id, &old.device_id))
                            .is_gt()
                    })
                    .then_some(name)
            },
        )
        .collect()
}

#[derive(Deserialize)]
struct Clock {
    now: i64,
    previous: i64,
}

fn next_clock(input: Clock) -> Option<i64> {
    let next = input
        .now
        .clamp(1, MAX_CLOCK)
        .max(input.previous.checked_add(1)?);
    (next <= MAX_CLOCK).then_some(next)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn head(id: &str, origin: &str, sequence: i64, stamp: f64, seen: Value) -> Value {
        json!({
            "key": origin, "id": id, "originId": origin, "sequence": sequence,
            "occurredAt": stamp, "compatibilityAt": stamp, "seen": seen
        })
    }

    #[test]
    fn causal_navigation_can_move_back_even_if_its_wall_clock_is_earlier() {
        let newer = head("forward", "phone", 2, 200.0, json!([]));
        let backwards = head(
            "back",
            "tablet",
            1,
            190.0,
            json!([
                {"origin":"phone","sequence":2}, {"origin":"legacy-forgotten","sequence":17}
            ]),
        );
        let legacy = head("old", "legacy-present", 2, 100.0, json!([]));
        let graph = handle(
            "conflicts.position-graph",
            json!({"heads":[newer, backwards, legacy]}),
        )
        .unwrap();
        assert_eq!(graph["winner"], 1);
        assert_eq!(
            graph["frontier"],
            json!([
                {"origin":"phone","sequence":2}, {"origin":"tablet","sequence":1}, {"origin":"legacy-present","sequence":2}
            ])
        );
    }

    #[test]
    fn winner_uses_occurred_at_and_android_utf16_order_for_same_compatibility_stamp() {
        let mut later_compatibility = head("late", "late", 1, 20.0, json!([]));
        later_compatibility["occurredAt"] = json!(10.0);
        let bmp = head("\u{e000}", "bmp", 1, 20.0, json!([]));
        let supplementary = head("\u{10000}", "supplementary", 1, 20.0, json!([]));
        let graph = handle(
            "conflicts.position-graph",
            json!({
                "heads":[later_compatibility, bmp, supplementary], "winnerOnly": true,
            }),
        )
        .unwrap();
        assert_eq!(graph, json!({"winner":1}));
    }

    #[test]
    fn indexed_winner_excludes_self_observation_and_handles_many_peers() {
        let mut heads: Vec<_> = (0..512)
            .map(|n| {
                head(
                    &format!("event-{n}"),
                    &format!("origin-{n}"),
                    1,
                    n as f64,
                    json!([{"origin":format!("origin-{n}"),"sequence":1}]),
                )
            })
            .collect();
        let graph = |heads: &[Value]| {
            handle(
                "conflicts.position-graph",
                json!({"heads":heads,"winnerOnly":true}),
            )
            .unwrap()
        };
        assert_eq!(graph(&heads)["winner"], 511);
        heads[510]["seen"] = json!([{"origin":"origin-511","sequence":1}]);
        assert_eq!(graph(&heads)["winner"], 510);
        heads[509]["seen"] = json!([{"origin":"origin-510","sequence":1}]);
        assert_eq!(graph(&heads)["winner"], 509);
    }

    #[test]
    fn duplicate_head_ids_fall_back_to_pairwise_android_semantics() {
        let mut heads: Vec<_> = (0..12)
            .map(|n| {
                head(
                    &format!("event-{n}"),
                    &format!("origin-{n}"),
                    1,
                    n as f64,
                    json!([]),
                )
            })
            .collect();
        heads[10]["id"] = json!("event-11");
        heads[10]["seen"] = json!([{"origin":"origin-11","sequence":2}]);
        let graph = handle("conflicts.position-graph", json!({"heads":heads})).unwrap();
        assert_eq!(graph["winner"], 11);
    }

    #[test]
    fn the_visible_head_and_local_counter_have_room_at_the_frontier_limit() {
        let heads: Vec<_> = (0..258)
            .map(|n| {
                head(
                    &format!("event-{n}"),
                    &format!("origin-{n}"),
                    1,
                    n as f64,
                    json!([]),
                )
            })
            .collect();
        let frontier: BTreeMap<_, _> = (0..258).map(|n| (format!("origin-{n}"), 1)).collect();
        let output = handle("conflicts.bounded-frontier", json!({
            "heads": heads, "frontier": frontier, "ownOrigin":"local-reset", "winnerOrigin":"origin-0"
        })).unwrap();
        let output = output.as_object().unwrap();
        assert_eq!(output.len(), 256);
        assert_eq!(output["local-reset"], 0);
        assert!(output.contains_key("origin-0"));
        assert!(output.contains_key("origin-257"));
        assert!(!output.contains_key("origin-1"));
        assert!(!output.contains_key("origin-2"));
        assert!(!output.contains_key("origin-3"));
    }

    #[test]
    fn replay_uses_last_event_payload_without_overriding_the_equal_revision_head() {
        let existing = head("same", "origin", 7, 10.0, json!([]));
        let plan = handle("conflicts.position-merge", json!({
            "heads": [existing],
            "history": [{"id":"same","deviceId":"phone","compatibilityAt":10.0}],
            "incoming": [{"id":"same","deviceId":"phone","originId":"origin","sequence":7,"compatibilityAt":10.0}],
            "pending":["same","same","missing"],
        })).unwrap();
        assert_eq!(
            plan,
            json!({"updatedHeads":[],"events":[1],"pending":["same"]})
        );
    }

    #[test]
    fn trims_fifty_events_per_device_without_dropping_its_independent_unsent_head() {
        let mut incoming: Vec<_> = (1..=55)
            .map(|n| {
                json!({
                    "id":format!("event-{n}"), "deviceId":"phone", "originId":"current",
                    "sequence":n, "compatibilityAt":100+n
                })
            })
            .collect();
        incoming.push(json!({"id":"head","deviceId":"phone","originId":"previous","sequence":1,"compatibilityAt":1.0}));
        incoming.push(json!({"id":"tablet","deviceId":"tablet","originId":"peer","sequence":1,"compatibilityAt":1.0}));
        let sparse = handle("conflicts.position-merge", json!({
            "heads":[], "history":[], "incoming":incoming, "pending":["head","event-1","event-55","tablet"]
        })).unwrap();
        assert_eq!(sparse["pending"], json!(["head", "event-55", "tablet"]));
        assert_eq!(
            sparse["events"],
            json!(std::iter::once(56).chain(5..55).collect::<Vec<_>>())
        );
    }

    fn record(name: &str, value: Value, size: usize, clock: i64, device: &str) -> Value {
        json!({"name":name,"value":value,"editedAt":clock,"deviceId":device,"encodedLength":size})
    }

    #[test]
    fn wire_validation_rejects_invalid_types_and_keeps_future_preferences() {
        let cases = [
            ("fontSize", json!(16), true),
            ("fontSize", json!(16.0), false),
            ("fontSize", json!("18"), false),
            ("fontSize", json!(61), false),
            ("horizontalPadding", json!(0), true),
            ("lineHeight", json!(2.5), true),
            ("dictionaryCard.scale", Value::Null, true),
            ("translationCard.height", json!(2001), false),
            ("popupFullWidth", json!(false), true),
            ("popupFullWidth", json!(0), false),
            ("theme", json!("Sepia"), true),
            ("uiTheme", json!("Sepia"), false),
            ("customTextColor", json!(4_294_967_295u64), true),
            ("customTextColor", json!(4_294_967_296u64), false),
            ("selectedFont", json!("\u{a0}\u{1c}"), false),
            ("selectedFont", json!("\u{85}"), true),
            ("selectedFont", json!("a/b"), false),
            ("selectedFont", json!("somefont.ttf"), true),
            ("statisticsTimeZone", json!("Asia/Tokyo"), false),
            ("future.field", json!({"opaque":[true,null]}), true),
            ("mangaEnlargeSmallText", json!("historical"), true),
            ("-bad", json!(true), false),
        ];
        for (name, value, valid) in cases {
            let status = handle(
                "conflicts.settings-records",
                json!({
                    "records":[record(name, value, 123, 0, "android-a")]
                }),
            )
            .unwrap();
            assert_eq!(status, if valid { "valid" } else { "invalid" }, "{name}");
        }
    }

    #[test]
    fn manga_preferences_agree_on_limits_but_can_have_distinct_platform_values() {
        for key in ["mangaTextEnlargement.android", "mangaTextEnlargement.ios"] {
            for (amount, threshold, valid) in [
                (0, 10, true),
                (100, 60, true),
                (101, 60, false),
                (0, 61, false),
                (0, 9, false),
            ] {
                let status = handle(
                    "conflicts.settings-value",
                    json!({
                        "name":key,"value":{"enabled":false,"amount":amount,"threshold":threshold}
                    }),
                )
                .unwrap();
                assert_eq!(status, valid);
            }
        }
        let revisions = [
            record(
                "mangaTextEnlargement.android",
                json!({"enabled":true,"amount":20,"threshold":22}),
                55,
                10,
                "android",
            ),
            record(
                "mangaTextEnlargement.ios",
                json!({"enabled":false,"amount":0,"threshold":30}),
                55,
                15,
                "ios",
            ),
        ];
        let output = handle("conflicts.settings-winners", json!({
            "candidates":revisions,"current":{"mangaTextEnlargement.android":{"editedAt":12,"deviceId":"android"}}
        })).unwrap();
        assert_eq!(output, json!(["mangaTextEnlargement.ios"]));
    }

    #[test]
    fn reader_and_sasayaki_validate_their_separate_namespaces() {
        let records = [
            record("sasayaki.syncEnabled", json!(true), 4, 0, "android"),
            record(
                "sasayaki.readerSkipButtonAction",
                json!("Seconds5"),
                10,
                0,
                "android",
            ),
        ];
        let validate = |value| handle("conflicts.settings-records", value).unwrap();
        assert_eq!(validate(json!({"records":records})), "valid");
        assert_eq!(
            validate(json!({"records":records,"sasayaki":true})),
            "invalid"
        );
        assert_eq!(
            validate(json!({"records":[records[1]],"onlySasayaki":true,"sasayaki":true})),
            "valid"
        );
        assert_eq!(
            validate(
                json!({"records":[record("fontSize", json!(22), 2, 0, "android")],
            "onlySasayaki":true,"sasayaki":true})
            ),
            "invalid"
        );
    }

    #[test]
    fn buckets_enforce_the_legacy_size_device_and_clock_limits() {
        let validate = |size, clock, device: &str, now| {
            handle(
                "conflicts.settings-records",
                json!({
                    "records":[record("future", json!(true), size, clock, device)], "now":now,
                }),
            )
            .unwrap()
        };
        assert_eq!(validate(4096, CLOCK_SKEW, "android_1", 0), "valid");
        assert_eq!(validate(4097, CLOCK_SKEW, "android_1", 0), "invalid");
        assert_eq!(validate(4096, CLOCK_SKEW + 1, "android_1", 0), "future");
        assert_eq!(validate(4, 0, "bad device", 0), "invalid");
        assert_eq!(validate(4, MAX_CLOCK, "android", i64::MAX), "valid");
        assert_eq!(validate(4, MAX_CLOCK + 1, "android", i64::MAX), "invalid");
        let extra = vec![record("future", json!(true), 4, 0, "android"); 257];
        assert_eq!(
            handle("conflicts.settings-records", json!({"records":extra})).unwrap(),
            "invalid"
        );
    }

    #[test]
    fn settings_are_won_by_clock_then_writer_never_payload() {
        let output = handle(
            "conflicts.settings-winners",
            json!({
                "candidates":[
                    {"name":"same","editedAt":22,"deviceId":"a","value":false},
                    {"name":"new-device","editedAt":22,"deviceId":"b"},
                    {"name":"earlier","editedAt":21,"deviceId":"z"},
                    {"name":"null-reset","editedAt":23,"deviceId":"a","value":null},
                    {"name":"first","editedAt":0,"deviceId":"b"}
                ],
                "current":{
                    "same":{"editedAt":22,"deviceId":"a"},
                    "new-device":{"editedAt":22,"deviceId":"a"},
                    "earlier":{"editedAt":22,"deviceId":"a"},
                    "null-reset":{"editedAt":22,"deviceId":"z"}
                }
            }),
        )
        .unwrap();
        assert_eq!(output, json!(["new-device", "null-reset", "first"]));
        let next = |now, previous| {
            handle(
                "conflicts.settings-next-clock",
                json!({"now":now,"previous":previous}),
            )
            .unwrap()
        };
        assert_eq!(next(0, 50), 51);
        assert_eq!(next(0, 0), 1);
        assert_eq!(next(MAX_CLOCK, MAX_CLOCK - 1), MAX_CLOCK);
        assert_eq!(next(MAX_CLOCK, MAX_CLOCK), Value::Null);
    }
}
