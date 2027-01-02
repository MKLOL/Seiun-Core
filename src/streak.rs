use std::collections::BTreeMap;

use chrono::{
    DateTime, FixedOffset, LocalResult, NaiveDate, NaiveDateTime, Offset, TimeZone, Timelike, Utc,
};
use chrono_tz::{America::New_York, Tz};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

pub(crate) fn handle(operation: &str, input: Value) -> Result<Value, String> {
    match operation {
        "streak.edit-goal" => {
            #[derive(Deserialize)]
            struct Edit {
                history: String,
                day: NaiveDate,
                old: i32,
                new: i32,
                stamp: i64,
            }
            let edit: Edit = serde_json::from_value(input).map_err(|e| e.to_string())?;
            let mut goals = crate::goals::Goals::new(&edit.history);
            goals.edit(edit.day, edit.old, edit.new, edit.stamp);
            Ok(json!(goals.encoded()))
        }
        "streak.merge-goals" => {
            let histories: Vec<String> =
                serde_json::from_value(input["histories"].clone()).map_err(|e| e.to_string())?;
            let mut goals = crate::goals::Goals::new("");
            for history in histories {
                goals.merge(&history);
            }
            if let (Some(day), Some(new), Some(stamp)) = (
                input["day"].as_str().and_then(date_key),
                input["minutes"]
                    .as_i64()
                    .and_then(|n| i32::try_from(n).ok()),
                input["stamp"].as_i64(),
            ) {
                // A legacy scalar supplies only the dated value. Merge it as
                // one history entry without inventing a pre-edit baseline.
                if goals.seconds(day, 0.0) != f64::from(new) * 60.0 {
                    goals.merge(&format!("{} {new} {stamp}", day.format("%Y%m%d")));
                }
            }
            let latest = NaiveDate::from_ymd_opt(9999, 12, 31).unwrap();
            Ok(
                json!({"history": goals.encoded(), "minutes": goals.seconds(latest, 0.0) as i32 / 60}),
            )
        }
        "streak.project" => serde_json::from_value(input)
            .map(project)
            .and_then(serde_json::to_value)
            .map_err(|error| error.to_string()),
        "streak.hours" => serde_json::from_value::<HoursInput>(input)
            .map(|input| bucket_hours(&input.row, input.reset, &input.legacy_zone))
            .and_then(serde_json::to_value)
            .map_err(|error| error.to_string()),
        "streak.run" => serde_json::from_value(input)
            .map(run)
            .map_err(|error| error.to_string()),
        _ => Err(format!("Unknown streak operation: {operation}")),
    }
}

const TRAVEL_START: NaiveDate = NaiveDate::from_ymd_opt(2026, 11, 1).unwrap();
const UNAMBIGUOUS_TRAVEL_DATE: NaiveDate = NaiveDate::from_ymd_opt(2026, 11, 4).unwrap();
const TIMING_TOLERANCE: f64 = 0.001;

type Hours = BTreeMap<String, f64>;
type DayShares = BTreeMap<NaiveDate, f64>;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Zone {
    Named(Tz),
    Fixed(FixedOffset),
}

impl Zone {
    fn parse(value: &str) -> Option<Self> {
        if value.is_empty() {
            return None;
        }
        if let Ok(named) = value.parse() {
            return Some(Self::Named(named));
        }
        let value = value
            .strip_prefix("GMT")
            .or_else(|| value.strip_prefix("UTC"))
            .or_else(|| value.strip_prefix("UT"))
            .unwrap_or(value);
        if matches!(value, "" | "Z") {
            return FixedOffset::east_opt(0).map(Self::Fixed);
        }
        let sign = match value.as_bytes().first()? {
            b'+' => 1,
            b'-' => -1,
            _ => return None,
        };
        let value = &value[1..];
        let (hours, minutes, seconds) = if let Some((hours, remainder)) = value.split_once(':') {
            let (minutes, seconds) = remainder.split_once(':').unwrap_or((remainder, "0"));
            (hours, minutes, seconds)
        } else {
            if !value.is_ascii() {
                return None;
            }
            match value.len() {
                1 | 2 => (value, "0", "0"),
                4 => (&value[..2], &value[2..], "0"),
                6 => (&value[..2], &value[2..4], &value[4..]),
                _ => return None,
            }
        };
        let (hours, minutes, seconds) = (
            hours.parse::<u32>().ok()?,
            minutes.parse::<u32>().ok()?,
            seconds.parse::<u32>().ok()?,
        );
        if minutes > 59
            || seconds > 59
            || hours > 18
            || (hours == 18 && (minutes > 0 || seconds > 0))
        {
            return None;
        }
        FixedOffset::east_opt(sign * (hours * 3600 + minutes * 60 + seconds) as i32)
            .map(Self::Fixed)
    }

    fn offset_at(self, time: DateTime<Utc>) -> i32 {
        match self {
            Self::Named(zone) => time.with_timezone(&zone).offset().fix().local_minus_utc(),
            Self::Fixed(zone) => zone.local_minus_utc(),
        }
    }

    fn wall_time_at(self, time: DateTime<Utc>) -> NaiveDateTime {
        match self {
            Self::Named(zone) => time.with_timezone(&zone).naive_local(),
            Self::Fixed(zone) => time.with_timezone(&zone).naive_local(),
        }
    }

    fn resolve_wall_time(self, wall: NaiveDateTime) -> Option<DateTime<Utc>> {
        match self {
            Self::Named(zone) => {
                // Like java.time, take the earlier instant in an overlap. In a gap, use the
                // offset from immediately before it so (for example) 02:30 becomes 03:30.
                match zone.from_local_datetime(&wall) {
                    LocalResult::Single(time) | LocalResult::Ambiguous(time, _) => {
                        Some(time.to_utc())
                    }
                    LocalResult::None => chrono_tz::GapInfo::new(&wall, &zone)?
                        .begin?
                        .1
                        .fix()
                        .from_local_datetime(&wall)
                        .single()
                        .map(|time| time.to_utc()),
                }
            }
            Self::Fixed(zone) => zone
                .from_local_datetime(&wall)
                .single()
                .map(|time| time.to_utc()),
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Row {
    key: String,
    date: String,
    seconds: f64,
    updated_at: i64,
    time_zone: Option<String>,
    hours: Hours,
    zones: BTreeMap<String, Hours>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CharacterRow {
    key: String,
    date: String,
    count: u64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Projection {
    rows: Vec<Row>,
    characters: Vec<CharacterRow>,
    reset: i32,
    legacy_zone: String,
    include_credit: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct HoursInput {
    row: Row,
    reset: i32,
    legacy_zone: String,
}

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct ReadingDay {
    seconds: f64,
    characters: u64,
    streak_credit: f64,
}

fn date_key(key: &str) -> Option<NaiveDate> {
    if key.len() != 10 {
        return None;
    }
    NaiveDate::parse_from_str(key, "%Y-%m-%d")
        .ok()
        .filter(|day| day.to_string() == key)
}

fn hour_key(key: &str) -> Option<NaiveDateTime> {
    date_key(key.get(..10)?)?;
    let bytes = key.as_bytes();
    let digits = |digits: &[u8]| digits.iter().all(u8::is_ascii_digit);
    if bytes.len() < 16
        || bytes[10] != b'T'
        || bytes[13] != b':'
        || !digits(&bytes[11..13])
        || !digits(&bytes[14..16])
    {
        return None;
    }
    if bytes.len() == 16 {
        return NaiveDateTime::parse_from_str(key, "%Y-%m-%dT%H:%M").ok();
    }
    if bytes.len() == 17
        || bytes.len() == 18
        || bytes.len() == 20
        || bytes.len() > 29
        || bytes[16] != b':'
        || !digits(&bytes[17..19])
        || bytes[17] > b'5'
        || (bytes.len() > 19 && (bytes[19] != b'.' || !digits(&bytes[20..])))
    {
        return None;
    }
    NaiveDateTime::parse_from_str(key, "%Y-%m-%dT%H:%M:%S%.f").ok()
}

fn add_seconds(a: f64, b: f64) -> f64 {
    (a + b).min(f64::MAX)
}

fn reading_day(wall: NaiveDateTime, reset: u32) -> NaiveDate {
    if wall.hour() < reset {
        wall.date().pred_opt().unwrap_or(wall.date())
    } else {
        wall.date()
    }
}

fn legacy_source(row: &Row, target: Zone) -> Zone {
    if let Some(source) = row.time_zone.as_deref().and_then(Zone::parse) {
        return source;
    }
    let Some(stamp) =
        DateTime::from_timestamp_millis(row.updated_at).filter(|_| row.updated_at > 0)
    else {
        return target;
    };
    let Some(last_hour) = row.hours.keys().filter_map(|key| hour_key(key)).max() else {
        return target;
    };
    let low = last_hour.and_utc().signed_duration_since(stamp);
    let target_offset = chrono::Duration::seconds(target.offset_at(stamp).into());
    if target_offset > low && target_offset <= low + chrono::Duration::seconds(3660) {
        return target;
    }
    if (row.seconds - row.hours.values().sum::<f64>()).abs() > 1.0 {
        return target;
    }
    // `num_seconds` truncates toward zero; integer epoch arithmetic retains floor semantics.
    let inferred = last_hour
        .and_utc()
        .timestamp_millis()
        .saturating_sub(row.updated_at)
        .div_euclid(3_600_000)
        + 1;
    if !(-14..=14).contains(&inferred) {
        return target;
    }
    FixedOffset::east_opt(inferred as i32 * 3600)
        .map(Zone::Fixed)
        .unwrap_or(target)
}

fn bucket_hours(row: &Row, reset: i32, legacy_zone: &str) -> Vec<(NaiveDateTime, f64)> {
    let Some(date) = date_key(&row.date) else {
        return Vec::new();
    };
    let legacy = Zone::parse(legacy_zone).unwrap_or(Zone::Named(New_York));
    bounded_hours(row, date, reset.clamp(0, 23) as u32, legacy).0
}

// The row total is authoritative for both the hourly chart and daily statistics.
// Time without a recorded hour belongs to the row's date, never a made-up hour.
fn bounded_hours(
    row: &Row,
    date: NaiveDate,
    reset: u32,
    legacy: Zone,
) -> (Vec<(NaiveDateTime, f64)>, f64) {
    if !row.seconds.is_finite() || row.seconds <= 0.0 {
        return (Vec::new(), 0.0);
    }
    let mut hours = row_hours(row, date, reset, legacy);
    let known = hours
        .iter()
        .map(|&(_, seconds)| seconds)
        .fold(0.0, add_seconds);
    if known > row.seconds {
        let scale = row.seconds / known;
        for (_, seconds) in &mut hours {
            *seconds *= scale;
        }
    }
    (hours, (row.seconds - known).max(0.0))
}

fn row_hours(row: &Row, date: NaiveDate, reset: u32, legacy: Zone) -> Vec<(NaiveDateTime, f64)> {
    let previous = date.pred_opt().unwrap_or(date);
    let flatten;
    let hours = if row.hours.is_empty() {
        let mut merged = Hours::new();
        for hours in row.zones.values() {
            for (key, seconds) in hours {
                if seconds.is_finite() && *seconds > 0.0 {
                    let entry = merged.entry(key.clone()).or_default();
                    *entry = add_seconds(*entry, *seconds);
                }
            }
        }
        flatten = merged;
        &flatten
    } else {
        &row.hours
    };
    let source = (previous < UNAMBIGUOUS_TRAVEL_DATE).then(|| legacy_source(row, legacy));
    let mut output = Vec::new();
    for (key, &seconds) in hours {
        if !seconds.is_finite() || seconds <= 0.0 {
            continue;
        }
        let Some(wall) = hour_key(key).filter(|wall| (previous..=date).contains(&wall.date()))
        else {
            continue;
        };
        let Some(source) = source.filter(|_| wall.date() < UNAMBIGUOUS_TRAVEL_DATE) else {
            output.push((wall, seconds));
            continue;
        };
        let zone_shares: Vec<_> = row
            .zones
            .iter()
            .filter_map(|(zone, hours)| {
                let seconds = hours
                    .get(key)
                    .copied()
                    .filter(|seconds| seconds.is_finite() && *seconds > 0.0)?;
                Some((Zone::parse(zone).unwrap_or(Zone::Named(New_York)), seconds))
            })
            .collect();
        let shares = if (zone_shares.iter().map(|&(_, seconds)| seconds).sum::<f64>() - seconds)
            .abs()
            <= TIMING_TOLERANCE
            && !zone_shares.is_empty()
        {
            zone_shares
        } else {
            vec![(source, seconds)]
        };
        for (source, seconds) in shares {
            let shared_wall = if source == legacy {
                wall
            } else {
                source
                    .resolve_wall_time(wall)
                    .map(|instant| legacy.wall_time_at(instant))
                    .filter(|&wall| reading_day(wall, reset) < TRAVEL_START)
                    .unwrap_or(wall)
            };
            output.push((shared_wall, seconds));
        }
    }
    output
}

fn project(input: Projection) -> BTreeMap<NaiveDate, ReadingDay> {
    let reset = input.reset.clamp(0, 23) as u32;
    let legacy = Zone::parse(&input.legacy_zone).unwrap_or(Zone::Named(New_York));
    let mut days = BTreeMap::<_, ReadingDay>::new();
    let mut shares = BTreeMap::<_, DayShares>::new();
    let mut date_shares = BTreeMap::<_, DayShares>::new();
    for row in &input.rows {
        let Some(date) = date_key(&row.date) else {
            continue;
        };
        let (hours, unknown) = bounded_hours(row, date, reset, legacy);
        for (day, seconds) in hours
            .into_iter()
            .map(|(hour, seconds)| (reading_day(hour, reset), seconds))
            .chain([(date, unknown)])
        {
            if seconds <= 0.0 {
                continue;
            }
            let daily = days.entry(day).or_default();
            daily.seconds = add_seconds(daily.seconds, seconds);
            let share = shares
                .entry(row.key.as_str())
                .or_default()
                .entry(day)
                .or_default();
            *share = add_seconds(*share, seconds);
            let share = date_shares.entry(date).or_default().entry(day).or_default();
            *share = add_seconds(*share, seconds);
        }
        if input.include_credit && reset > 0 && date < TRAVEL_START && unknown > TIMING_TOLERANCE {
            if let Some(previous) = date.pred_opt() {
                let daily = days.entry(previous).or_default();
                daily.streak_credit = add_seconds(daily.streak_credit, unknown);
            }
        }
    }
    for row in input.characters {
        if row.count == 0 {
            continue;
        }
        let Some(date) = date_key(&row.date) else {
            continue;
        };
        let Some(shares) = shares
            .get(row.key.as_str())
            .or_else(|| date_shares.get(&date))
        else {
            let daily = days.entry(date).or_default();
            daily.characters = daily.characters.saturating_add(row.count);
            continue;
        };
        let total = shares.values().copied().fold(0.0, add_seconds);
        let mut allocations: Vec<_> = shares
            .iter()
            .map(|(&day, &seconds)| {
                let exact = row.count as f64 * (seconds / total);
                (day, (exact as u64).min(row.count), exact.fract())
            })
            .collect();
        allocations.sort_by(|(first_day, _, first), (second_day, _, second)| {
            second
                .total_cmp(first)
                .then_with(|| first_day.cmp(second_day))
        });
        let mut left = row.count.saturating_sub(
            allocations
                .iter()
                .map(|&(_, count, _)| count)
                .fold(0, u64::saturating_add),
        );
        for (day, mut count, _) in allocations {
            if left > 0 {
                count = count.saturating_add(1);
                left -= 1;
            }
            let daily = days.entry(day).or_default();
            daily.characters = daily.characters.saturating_add(count);
        }
    }
    days.retain(|_, day| day.seconds > 0.0 || day.characters > 0 || day.streak_credit > 0.0);
    days
}

#[derive(Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct Run {
    last_day: Option<NaiveDate>,
    trailing: u32,
    longest: u32,
    count: u32,
}

#[derive(Deserialize)]
struct RunInput {
    #[serde(default)]
    state: Run,
    days: Vec<(String, f64)>,
    goal: f64,
    #[serde(default)]
    history: String,
    through: String,
    today: Option<String>,
}

fn run(input: RunInput) -> Value {
    let mut state = input.state;
    let through = date_key(&input.through);
    let today = input.today.as_deref().and_then(date_key);
    let today_seconds = input
        .today
        .as_ref()
        .and_then(|today| {
            input
                .days
                .iter()
                .find_map(|(date, seconds)| (date == today).then_some(*seconds))
        })
        .unwrap_or_default();
    let goals = crate::goals::Goals::new(&input.history);
    let mut run = crate::goals::Run {
        trailing: state.trailing,
        longest: state.longest,
        count: state.count,
        ..Default::default()
    };
    run.set_last(state.last_day);
    let mut days: Vec<_> = input
        .days
        .into_iter()
        .filter_map(|(key, seconds)| Some((date_key(&key)?, seconds)))
        .filter(|(day, _)| Some(*day) <= through)
        .collect();
    days.sort_unstable_by_key(|(day, _)| *day);
    for (day, seconds) in days {
        run.record(&goals, day, seconds, input.goal);
    }
    state.last_day = run.last_day();
    state.trailing = run.trailing;
    state.longest = run.longest;
    state.count = run.count;
    json!({ "state": state, "current": today.map_or(0, |day| run.current(day)),
            "longest": run.longest, "count": run.count, "todaySeconds": today_seconds,
            "todayGoal": today.map_or(input.goal, |day| goals.seconds(day, input.goal)) })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(key: &str, date: &str, seconds: f64, zone: Option<&str>, hours: Value) -> Value {
        json!({
            "key": key, "date": date, "seconds": seconds, "timeZone": zone,
            "updatedAt": 0, "hours": hours, "zones": {},
        })
    }

    fn projection(rows: &[Value], characters: Value) -> Value {
        handle(
            "streak.project",
            json!({
                "rows": rows, "characters": characters, "reset": 3,
                "legacyZone": "America/New_York", "includeCredit": true,
            }),
        )
        .unwrap()
    }

    #[test]
    fn cutoff_preserves_october_and_counts_two_devices_by_their_local_november_dates() {
        let days = projection(
            &[
                row(
                    "a",
                    "2026-11-01",
                    600.0,
                    Some("Asia/Tokyo"),
                    json!({"2026-11-01T12:00": 600}),
                ),
                row(
                    "a",
                    "2026-11-01",
                    600.0,
                    Some("Asia/Tokyo"),
                    json!({"2026-11-01T18:00": 600}),
                ),
                row(
                    "b",
                    "2026-11-02",
                    600.0,
                    Some("America/Los_Angeles"),
                    json!({"2026-11-02T20:00": 600}),
                ),
            ],
            json!([]),
        );
        for day in ["2026-10-31", "2026-11-01", "2026-11-02"] {
            assert_eq!(days[day]["seconds"], 600.0);
        }
    }

    #[test]
    fn old_untimed_reading_gets_streak_only_credit_and_november_does_not_backfill() {
        let days = projection(
            &[
                row("a", "2026-10-31", 600.0, None, json!({})),
                row("b", "2026-11-01", 601.0, None, json!({})),
            ],
            json!([]),
        );
        assert_eq!(days["2026-10-30"]["seconds"], 0.0);
        assert_eq!(days["2026-10-30"]["streakCredit"], 600.0);
        assert_eq!(days["2026-10-31"]["seconds"], 600.0);
        assert_eq!(days["2026-10-31"]["streakCredit"], 0.0);
        assert_eq!(days["2026-11-01"]["seconds"], 601.0);
    }

    #[test]
    fn exact_hours_are_bounded_and_characters_follow_the_device() {
        let days = projection(
            &[
                row(
                    "a",
                    "2026-11-09",
                    60.0,
                    None,
                    json!({
                        "2026-11-08T23:00": 30, "2026-11-09T10:00": 60, "2026-11-08T3:00": 100, "2026-11-07T23:00": 200,
                    }),
                ),
                row(
                    "b",
                    "2026-11-09",
                    60.0,
                    Some("Asia/Tokyo"),
                    json!({"2026-11-09T02:00": 60}),
                ),
            ],
            json!([
                {"key": "a", "date": "2026-11-09", "count": 3},
                {"key": "b", "date": "2026-11-09", "count": 10},
            ]),
        );
        assert_eq!(days["2026-11-08"]["seconds"], 80.0);
        assert_eq!(days["2026-11-09"]["seconds"], 40.0);
        assert_eq!(days["2026-11-08"]["characters"], 11);
        assert_eq!(days["2026-11-09"]["characters"], 2);
        assert_eq!(days.as_object().unwrap().len(), 2);
    }

    #[test]
    fn hourly_details_and_days_share_the_same_row_total_across_reset() {
        for (total, before, after, unknown) in [
            (60.0, 20.0, 40.0, 0.0),
            (90.0, 30.0, 60.0, 0.0),
            (110.0, 30.0, 60.0, 20.0),
            (0.0, 0.0, 0.0, 0.0),
            (-1.0, 0.0, 0.0, 0.0),
        ] {
            let record = row(
                "device",
                "2026-11-09",
                total,
                None,
                json!({"2026-11-09T02:00": 30, "2026-11-09T03:00": 60}),
            );
            let hours = handle(
                "streak.hours",
                json!({"row": record, "reset": 3, "legacyZone": "America/New_York"}),
            )
            .unwrap();
            let days = projection(&[record], json!([]));
            if total <= 0.0 {
                assert_eq!(hours, json!([]));
                assert_eq!(days, json!({}));
                continue;
            }
            assert_eq!(
                hours,
                json!([
                    ["2026-11-09T02:00:00", before],
                    ["2026-11-09T03:00:00", after]
                ])
            );
            assert_eq!(days["2026-11-08"]["seconds"], before);
            assert_eq!(days["2026-11-09"]["seconds"], after + unknown);
            assert_eq!(before + after + unknown, total);
        }
    }

    #[test]
    fn hour_details_reject_leap_seconds_and_keep_normal_fractional_seconds() {
        let result = handle(
            "streak.hours",
            json!({
                "row": row("a", "2026-11-20", 120.0, None, json!({
                    "2026-11-20T23:59:60": 60,
                    "2026-11-20T23:59:59.123": 60,
                })), "reset": 3, "legacyZone": "America/New_York",
            }),
        )
        .unwrap();
        assert_eq!(result, json!([["2026-11-20T23:59:59.123", 60.0]]));
    }

    #[test]
    fn fractional_cutoff_distinguishes_hours_on_either_side() {
        let days = projection(
            &[row(
                "a",
                "2026-11-01",
                60.0,
                Some("GMT+0545"),
                json!({
                    "2026-11-01T13:00": 25, "2026-11-01T13:45": 35,
                }),
            )],
            json!([]),
        );
        assert_eq!(days["2026-10-31"]["seconds"], 25.0);
        assert_eq!(days["2026-11-01"]["seconds"], 35.0);
    }

    #[test]
    fn cached_run_adds_days_once_and_keeps_yesterday_alive_until_reset() {
        let prefix = handle(
            "streak.run",
            json!({
                "days": [["2026-10-31", 600], ["2026-10-30", 600]],
                "through": "2026-10-31", "goal": 600,
            }),
        )
        .unwrap();
        let result = handle("streak.run", json!({
            "state": prefix["state"], "days": [
                ["2026-11-02", 50], ["2026-11-03", 600], ["2026-11-01", 601], ["2026-11-01", 602],
            ],
            "through": "2026-11-02", "today": "2026-11-02", "goal": 600,
        })).unwrap();
        assert_eq!(result["current"], 3);
        assert_eq!(result["longest"], 3);
        assert_eq!(result["count"], 3);
        assert_eq!(result["todaySeconds"], 50.0);
    }
}
