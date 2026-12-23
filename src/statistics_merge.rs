use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap};
use std::fmt;

use serde::de::{MapAccess, Visitor};
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use serde_json::{Value, json};

pub(crate) fn handle(operation: &str, input: Value) -> Result<Value, String> {
    match operation {
        "statistics-merge.reading" => {
            let rows = decode_rows(&input)?;
            encode_patches(merge_reading(ordered_rows(
                rows,
                &input,
                |row: &ReadingRow| row.last_statistic_modified,
            )?))
        }
        "statistics-merge.manga-text" => {
            let rows = decode_rows(&input)?;
            Ok(json!(merge_text(ordered_rows(
                rows,
                &input,
                |row: &TextRow| row.last_modified
            )?)))
        }
        "statistics-merge.legacy-hour-order" => legacy_hour_order(input),
        "statistics-merge.preferences" => {
            let input: PreferenceInput =
                serde_json::from_value(input).map_err(|e| e.to_string())?;
            Ok(preferences(input))
        }
        _ => Err(format!("Unknown statistics merge operation: {operation}")),
    }
}

fn decode_rows<T: serde::de::DeserializeOwned>(input: &Value) -> Result<Vec<T>, String> {
    let rows = input
        .get("rows")
        .and_then(Value::as_str)
        .ok_or("Statistics merge requires encoded rows")?;
    serde_json::from_str(rows).map_err(|e| e.to_string())
}

// Legacy per-book exchanges order equal-stamp candidates by their v2 record text.
// Local saves and monthly device shards instead give the caller's first row precedence.
fn ordered_rows<T>(
    rows: Vec<T>,
    input: &Value,
    stamp: impl Fn(&T) -> i64,
) -> Result<Vec<(usize, T)>, String> {
    let mut rows: Vec<_> = rows.into_iter().enumerate().collect();
    if let Some(order) = input.get("recordText") {
        let record_text = order.as_array().ok_or("Invalid legacy statistics order")?;
        if record_text.len() != rows.len() || record_text.iter().any(|entry| !entry.is_string()) {
            return Err("Invalid legacy statistics order".into());
        }
        rows.sort_by(|(a, left), (b, right)| {
            stamp(right).cmp(&stamp(left)).then_with(|| {
                utf16(
                    record_text[*b].as_str().unwrap(),
                    record_text[*a].as_str().unwrap(),
                )
            })
        });
    }
    Ok(rows)
}

#[derive(Deserialize)]
#[serde(untagged)]
enum ReadingDocument {
    Sidecar(Vec<ReadingRow>),
    Exchange { entries: Vec<ReadingRow> },
}

#[derive(Serialize)]
struct LegacyHours {
    key: String,
    stamp: i64,
    hours: Vec<(String, Seconds)>,
}

fn legacy_hour_order(input: Value) -> Result<Value, String> {
    let raw = input
        .get("document")
        .and_then(Value::as_str)
        .ok_or("Statistics merge requires a raw legacy document")?;
    let document: ReadingDocument = serde_json::from_str(raw).map_err(|error| error.to_string())?;
    let mut rows = match document {
        ReadingDocument::Sidecar(rows) | ReadingDocument::Exchange { entries: rows } => rows,
    };
    // Match the rows that the iOS decoder supplies to the merge. In particular, a corrupt
    // negative value cannot provide ordering metadata for a retained, valid row.
    rows.retain(|row| {
        row.reading_time.0.is_finite() && row.reading_time.0 >= 0.0 && row.characters_read >= 0
    });
    let patches = merge_reading(rows.iter().cloned().enumerate().collect());
    let order: Vec<_> = patches
        .into_iter()
        .map(|patch| {
            let row = &rows[patch.index];
            LegacyHours {
                key: key(&row.date_key, row.device_id.as_deref()),
                stamp: patch
                    .last_statistic_modified
                    .unwrap_or(row.last_statistic_modified),
                hours: patch
                    .residual
                    .map(|r| r.reading_time_by_hour.0)
                    .unwrap_or_else(|| row.reading_time_by_hour.0.clone()),
            }
        })
        .collect();
    serde_json::to_value(order).map_err(|error| error.to_string())
}

fn encode_patches(patches: Vec<Patch>) -> Result<Value, String> {
    serde_json::to_string(&patches)
        .map(Value::String)
        .map_err(|e| e.to_string())
}

// Keep the order in which Android accumulated these floating-point values. Standard JSON
// object sorting would change arithmetic at the tolerance boundary and reorder saved sidecars.
#[derive(Clone, Debug)]
struct OrderedMap<T>(Vec<(String, T)>);

impl<T> Default for OrderedMap<T> {
    fn default() -> Self {
        Self(Vec::new())
    }
}

impl<T: PartialEq> PartialEq for OrderedMap<T> {
    fn eq(&self, other: &Self) -> bool {
        if self.0.len() != other.0.len() {
            return false;
        }
        let index: HashMap<_, _> = other.0.iter().map(|(key, value)| (key, value)).collect();
        self.0
            .iter()
            .all(|(key, value)| index.get(key) == Some(&value))
    }
}

impl<T: Serialize> Serialize for OrderedMap<T> {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.collect_map(self.0.iter().map(|(key, value)| (key, value)))
    }
}

impl<'de, T: Deserialize<'de>> Deserialize<'de> for OrderedMap<T> {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        struct MapVisitor<T>(std::marker::PhantomData<T>);
        impl<'de, T: Deserialize<'de>> Visitor<'de> for MapVisitor<T> {
            type Value = OrderedMap<T>;

            fn expecting(&self, fmt: &mut fmt::Formatter<'_>) -> fmt::Result {
                fmt.write_str("an object with ordered statistics values")
            }

            fn visit_map<A: MapAccess<'de>>(self, mut entries: A) -> Result<Self::Value, A::Error> {
                let mut ordered = Vec::new();
                while let Some(pair) = entries.next_entry()? {
                    ordered.push(pair);
                }
                Ok(OrderedMap(ordered))
            }
        }
        deserializer.deserialize_map(MapVisitor(std::marker::PhantomData))
    }
}

#[derive(Clone, Copy, Debug, Default)]
struct Seconds(f64);

impl PartialEq for Seconds {
    fn eq(&self, other: &Self) -> bool {
        self.0.to_bits() == other.0.to_bits() || (self.0.is_nan() && other.0.is_nan())
    }
}

impl<'de> Deserialize<'de> for Seconds {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        struct SecondsVisitor;
        impl Visitor<'_> for SecondsVisitor {
            type Value = Seconds;
            fn expecting(&self, fmt: &mut fmt::Formatter<'_>) -> fmt::Result {
                fmt.write_str("a reading duration")
            }
            fn visit_f64<E>(self, value: f64) -> Result<Seconds, E> {
                Ok(Seconds(value))
            }
            fn visit_i64<E>(self, value: i64) -> Result<Seconds, E> {
                Ok(Seconds(value as f64))
            }
            fn visit_u64<E>(self, value: u64) -> Result<Seconds, E> {
                Ok(Seconds(value as f64))
            }
            fn visit_str<E: serde::de::Error>(self, value: &str) -> Result<Seconds, E> {
                match value {
                    "NaN" => Ok(Seconds(f64::NAN)),
                    "Infinity" => Ok(Seconds(f64::INFINITY)),
                    "-Infinity" => Ok(Seconds(f64::NEG_INFINITY)),
                    _ => Err(E::custom("invalid reading duration")),
                }
            }
        }
        deserializer.deserialize_any(SecondsVisitor)
    }
}

impl Serialize for Seconds {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        if self.0.is_nan() {
            serializer.serialize_str("NaN")
        } else if self.0 == f64::INFINITY {
            serializer.serialize_str("Infinity")
        } else if self.0 == f64::NEG_INFINITY {
            serializer.serialize_str("-Infinity")
        } else {
            serializer.serialize_f64(self.0)
        }
    }
}

type Hours = OrderedMap<Seconds>;

impl Hours {
    fn total(&self) -> f64 {
        self.0.iter().fold(0.0, |total, (_, value)| total + value.0)
    }
}

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
struct Checkpoint {
    characters_read: i64,
    reading_time: Seconds,
    last_statistic_modified: i64,
    #[serde(default)]
    reading_time_by_hour: Hours,
    time_zone: Option<String>,
}

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
struct Baseline {
    characters_read: i64,
    reading_time: Seconds,
    source_modified: i64,
    #[serde(default)]
    reading_time_by_hour: Hours,
    time_zone: Option<String>,
    #[serde(default)]
    included_devices: OrderedMap<Checkpoint>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct ReadingRow {
    title: String,
    date_key: String,
    characters_read: i64,
    reading_time: Seconds,
    min_reading_speed: i64,
    alt_min_reading_speed: i64,
    last_reading_speed: i64,
    max_reading_speed: i64,
    last_statistic_modified: i64,
    device_id: Option<String>,
    device_name: Option<String>,
    reading_time_by_hour: Hours,
    time_zone: Option<String>,
    imported_baseline: Option<Baseline>,
    manga_page_seconds: BTreeMap<i64, i64>,
    reading_time_by_zone: OrderedMap<Hours>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct Residual {
    reading_time: Seconds,
    characters_read: i64,
    last_reading_speed: i32,
    reading_time_by_hour: Hours,
    time_zone: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct Patch {
    index: usize,
    residual: Option<Residual>,
    imported_baseline: Option<Baseline>,
    last_statistic_modified: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    manga_page_seconds: Option<BTreeMap<i64, i64>>,
}

struct MergedRow {
    index: usize,
    row: ReadingRow,
    merged_baseline: bool,
    merged_histogram: bool,
}

impl MergedRow {
    fn new(index: usize, mut row: ReadingRow) -> Self {
        if let Some(baseline) = &row.imported_baseline {
            let residual = residual(baseline);
            row.reading_time = residual.reading_time;
            row.characters_read = residual.characters_read;
            row.last_reading_speed = i64::from(residual.last_reading_speed);
            row.reading_time_by_hour = residual.reading_time_by_hour;
            row.time_zone = residual.time_zone;
            row.reading_time_by_zone = OrderedMap::default();
        }
        Self {
            index,
            row,
            merged_baseline: false,
            merged_histogram: false,
        }
    }

    fn merge(self, index: usize, mut candidate: ReadingRow) -> Self {
        let old = &self.row;
        let mut histogram = old.manga_page_seconds.clone();
        for (&duration, &count) in &candidate.manga_page_seconds {
            let slot = histogram.entry(duration).or_default();
            *slot = (*slot).max(count);
        }
        for (&duration, &count) in &old.manga_page_seconds {
            if !candidate.manga_page_seconds.contains_key(&duration) && count < 0 {
                histogram.insert(duration, 0);
            }
        }
        if let (Some(left), Some(right)) = (&old.imported_baseline, &candidate.imported_baseline) {
            if let Some(baseline) = merge_baseline(left, right) {
                let mut row = self.row;
                row.last_statistic_modified = row
                    .last_statistic_modified
                    .max(candidate.last_statistic_modified);
                row.imported_baseline = Some(baseline);
                row.manga_page_seconds = histogram;
                return Self {
                    merged_baseline: true,
                    merged_histogram: true,
                    ..Self::new(self.index, row)
                };
            }
        }
        let mut result = if prefers_candidate(old, &candidate) {
            candidate.manga_page_seconds = histogram;
            Self::new(index, candidate)
        } else {
            let mut result = self;
            result.row.manga_page_seconds = histogram;
            result
        };
        result.merged_histogram = true;
        result
    }

    fn patch(self) -> Patch {
        Patch {
            index: self.index,
            residual: self.row.imported_baseline.as_ref().map(residual),
            imported_baseline: self
                .merged_baseline
                .then_some(self.row.imported_baseline)
                .flatten(),
            last_statistic_modified: self
                .merged_baseline
                .then_some(self.row.last_statistic_modified),
            manga_page_seconds: self.merged_histogram.then_some(self.row.manga_page_seconds),
        }
    }
}

fn key(day: &str, device: Option<&str>) -> String {
    format!("{day}\0{}", device.unwrap_or_default())
}

fn merge_reading(rows: Vec<(usize, ReadingRow)>) -> Vec<Patch> {
    let mut keys = HashMap::new();
    let mut ordered = Vec::<Option<MergedRow>>::new();
    for (index, row) in rows {
        let slot = *keys
            .entry(key(&row.date_key, row.device_id.as_deref()))
            .or_insert_with(|| {
                ordered.push(None);
                ordered.len() - 1
            });
        ordered[slot] = Some(match ordered[slot].take() {
            Some(existing) => existing.merge(index, row),
            None => MergedRow::new(index, row),
        });
    }
    ordered
        .into_iter()
        .flatten()
        .map(MergedRow::patch)
        .collect()
}

fn compare_seconds(a: Seconds, b: Seconds) -> Ordering {
    match (a.0.is_nan(), b.0.is_nan()) {
        (true, true) => Ordering::Equal,
        (true, false) => Ordering::Greater,
        (false, true) => Ordering::Less,
        (false, false) => a.0.total_cmp(&b.0),
    }
}

fn prefers_candidate(old: &ReadingRow, row: &ReadingRow) -> bool {
    if row.last_statistic_modified != old.last_statistic_modified {
        return row.last_statistic_modified > old.last_statistic_modified;
    }
    let newer_import = row.imported_baseline.as_ref().is_some_and(|candidate| {
        old.imported_baseline.as_ref().is_none_or(|prior| {
            candidate
                .source_modified
                .cmp(&prior.source_modified)
                .then_with(|| compare_seconds(candidate.reading_time, prior.reading_time))
                .then_with(|| candidate.characters_read.cmp(&prior.characters_read))
                .is_gt()
        })
    });
    let same_counters = row.title == old.title
        && row.date_key == old.date_key
        && row.characters_read == old.characters_read
        && row.reading_time == old.reading_time
        && row.min_reading_speed == old.min_reading_speed
        && row.alt_min_reading_speed == old.alt_min_reading_speed
        && row.last_reading_speed == old.last_reading_speed
        && row.max_reading_speed == old.max_reading_speed
        && row.device_id == old.device_id
        && row.device_name == old.device_name
        && row.imported_baseline == old.imported_baseline;
    newer_import
        || (same_counters
            && (row.reading_time_by_hour.total() > old.reading_time_by_hour.total()
                || (row.reading_time_by_hour == old.reading_time_by_hour
                    && zone_evidence(row) > zone_evidence(old))))
}

fn zone_evidence(row: &ReadingRow) -> u8 {
    if !row.reading_time_by_zone.0.is_empty() {
        2
    } else {
        u8::from(row.time_zone.is_some())
    }
}

fn utf16(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

fn merge_baseline(left: &Baseline, right: &Baseline) -> Option<Baseline> {
    if left.source_modified != right.source_modified
        || left.characters_read != right.characters_read
        || left.reading_time != right.reading_time
        || left.time_zone != right.time_zone
        || left.reading_time_by_hour != right.reading_time_by_hour
    {
        return None;
    }
    let mut included = HashMap::new();
    for (device, row) in left
        .included_devices
        .0
        .iter()
        .chain(&right.included_devices.0)
    {
        let previous = included.entry(device).or_insert(row);
        if row
            .last_statistic_modified
            .cmp(&previous.last_statistic_modified)
            .then_with(|| compare_seconds(row.reading_time, previous.reading_time))
            .then_with(|| row.characters_read.cmp(&previous.characters_read))
            .is_gt()
        {
            *previous = row;
        }
    }
    let mut devices: Vec<_> = included
        .into_iter()
        .map(|(key, value)| (key.clone(), value.clone()))
        .collect();
    devices.sort_by(|(a, _), (b, _)| utf16(a, b));
    Some(Baseline {
        included_devices: OrderedMap(devices),
        ..left.clone()
    })
}

fn at_least_zero(value: f64) -> f64 {
    // Kotlin's coerceAtLeast keeps NaN and negative zero when comparing against zero.
    if value < 0.0 { 0.0 } else { value }
}

fn residual(baseline: &Baseline) -> Residual {
    let devices = &baseline.included_devices.0;
    let seconds = at_least_zero(
        baseline.reading_time.0
            - devices
                .iter()
                .fold(0.0, |total, (_, item)| total + item.reading_time.0),
    );
    let sum = devices
        .iter()
        .map(|(_, item)| i128::from(item.characters_read))
        .sum::<i128>();
    let characters = if i32::try_from(baseline.characters_read).is_ok()
        && devices
            .iter()
            .all(|(_, item)| i32::try_from(item.characters_read).is_ok())
    {
        // Android stores these counters in Int. Preserve its overflow behavior when the
        // component counters fit its wire type; accept wider iOS legacy rows as well.
        i64::from(
            (baseline.characters_read as i32)
                .wrapping_sub(sum as i32)
                .max(0),
        )
    } else {
        (i128::from(baseline.characters_read) - sum).clamp(0, i128::from(i64::MAX)) as i64
    };
    let mut hours = Hours::default();
    if !baseline.reading_time_by_hour.0.is_empty()
        && devices.iter().all(|(_, item)| {
            (item.reading_time.0 - item.reading_time_by_hour.total()).abs() < 0.001
                && (item.time_zone.is_none()
                    || baseline.time_zone.is_none()
                    || item.time_zone == baseline.time_zone)
        })
    {
        let mut included = HashMap::new();
        for (_, item) in devices {
            for (hour, seconds) in &item.reading_time_by_hour.0 {
                *included.entry(hour).or_insert(0.0) += seconds.0;
            }
        }
        hours.0 = baseline
            .reading_time_by_hour
            .0
            .iter()
            .filter_map(|(hour, value)| {
                let value =
                    at_least_zero(value.0 - included.get(hour).copied().unwrap_or_default());
                (value > 0.0).then(|| (hour.clone(), Seconds(value)))
            })
            .collect();
        if hours
            .total()
            .partial_cmp(&(seconds + 0.001))
            .is_none_or(Ordering::is_gt)
        {
            hours.0.clear();
        }
    }
    Residual {
        reading_time: Seconds(seconds),
        characters_read: characters,
        last_reading_speed: if seconds > 0.0 {
            (characters as f64 / seconds * 3600.0) as i32
        } else {
            0
        },
        time_zone: if hours.0.is_empty() {
            None
        } else {
            baseline.time_zone.clone()
        },
        reading_time_by_hour: hours,
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TextRow {
    date_key: String,
    device_id: Option<String>,
    #[serde(default)]
    last_modified: i64,
}

fn merge_text(rows: Vec<(usize, TextRow)>) -> Vec<usize> {
    let mut keys = HashMap::new();
    let mut ordered: Vec<(usize, i64)> = Vec::new();
    for (index, row) in rows {
        let slot = *keys
            .entry(key(&row.date_key, row.device_id.as_deref()))
            .or_insert_with(|| {
                ordered.push((index, row.last_modified));
                ordered.len() - 1
            });
        if row.last_modified > ordered[slot].1 {
            ordered[slot] = (index, row.last_modified);
        }
    }
    ordered.into_iter().map(|(index, _)| index).collect()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PreferenceChoice {
    device: String,
    updated_at: i64,
    zone: Option<String>,
}

#[derive(Deserialize)]
struct PreferenceInput {
    choices: Vec<PreferenceChoice>,
    local: PreferenceChoice,
}

fn rank(a: &PreferenceChoice, b: &PreferenceChoice) -> Ordering {
    a.updated_at
        .cmp(&b.updated_at)
        .then_with(|| utf16(&a.device, &b.device))
}

fn nonblank(zone: &str) -> bool {
    zone.chars()
        .any(|ch| ch == '\u{85}' || !(ch.is_whitespace() || ('\u{1c}'..='\u{1f}').contains(&ch)))
}

fn preferences(input: PreferenceInput) -> Value {
    let newest = input
        .choices
        .iter()
        .enumerate()
        .reduce(|a, b| if rank(a.1, b.1).is_lt() { b } else { a });
    let named = input
        .choices
        .iter()
        .filter(|choice| choice.zone.as_deref().is_some_and(nonblank))
        .chain(std::iter::once(&input.local).filter(|choice| choice.zone.is_some()))
        .reduce(|a, b| if rank(a, b).is_lt() { b } else { a });
    json!({
        "newest": newest.map(|(index, _)| index),
        "outranksLocal": newest.is_some_and(|(_, choice)| rank(choice, &input.local).is_gt()),
        "zone": named.and_then(|choice| choice.zone.as_deref()),
    })
}
