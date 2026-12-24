use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

pub(crate) fn handle(operation: &str, input: Value) -> Result<Value, String> {
    match operation {
        "manga.text-config" => Ok(json!({
            "amount": AMOUNT,
            "threshold": THRESHOLD,
            "presets": PRESETS,
        })),
        "manga.text-sizes" => {
            let input: TextSizes = decode(input)?;
            Ok(json!(input.sizes()))
        }
        "manga.pace" => {
            let input: Pace = decode(input)?;
            Ok(pace_response(input.average_seconds()))
        }
        "manga.progress" => {
            let input: Progress = decode(input)?;
            Ok(input.summary())
        }
        "manga.remaining-seconds" => {
            let input: RemainingTime = decode(input)?;
            Ok(pace_response(input.seconds()))
        }
        _ => Err(format!("Unknown manga operation: {operation}")),
    }
}

fn pace_response(seconds: Option<f64>) -> Value {
    // Decimal text keeps Swift Foundation's JSON number decoding from changing the low bit.
    json!(seconds.map(|seconds| seconds.to_string()))
}

fn decode<T: serde::de::DeserializeOwned>(input: Value) -> Result<T, String> {
    serde_json::from_value(input).map_err(|error| format!("Invalid manga input: {error}"))
}

#[derive(Serialize)]
struct Slider {
    min: i64,
    max: i64,
    step: i64,
}

const AMOUNT: Slider = Slider {
    min: 0,
    max: 100,
    step: 5,
};
const THRESHOLD: Slider = Slider {
    min: 10,
    max: 60,
    step: 1,
};

#[derive(Serialize)]
struct Preset {
    id: &'static str,
    amount: i64,
    threshold: i64,
}

const PRESETS: [Preset; 3] = [
    Preset {
        id: "subtle",
        amount: 25,
        threshold: 24,
    },
    Preset {
        id: "balanced",
        amount: 50,
        threshold: 30,
    },
    Preset {
        id: "strong",
        amount: 75,
        threshold: 40,
    },
];

pub(crate) fn valid_text_settings(amount: i64, threshold: i64) -> bool {
    (AMOUNT.min..=AMOUNT.max).contains(&amount)
        && (THRESHOLD.min..=THRESHOLD.max).contains(&threshold)
}

#[derive(Deserialize)]
struct TextSizes {
    originals: Vec<i64>,
    enabled: bool,
    amount: i64,
    threshold: i64,
}

impl TextSizes {
    fn sizes(self) -> Vec<i64> {
        let (amount, threshold) = if valid_text_settings(self.amount, self.threshold) {
            (self.amount, self.threshold)
        } else {
            (
                self.amount.clamp(AMOUNT.min, AMOUNT.max),
                self.threshold.clamp(THRESHOLD.min, THRESHOLD.max),
            )
        };
        self.originals
            .into_iter()
            .map(|original| {
                let original = original.max(1);
                if self.enabled {
                    // A bounded fraction of positive headroom keeps the size nondecreasing.
                    original + (threshold - original).max(0) * amount / 100
                } else {
                    original
                }
            })
            .collect()
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Pace {
    pages: i64,
    reading_seconds: Option<f64>,
}

impl Pace {
    fn average_seconds(&self) -> Option<f64> {
        let seconds = self.reading_seconds?;
        if self.pages <= 0 || seconds <= 0.0 || !seconds.is_finite() {
            return None;
        }
        let average = seconds / self.pages as f64;
        (average > 0.0 && (3600.0 / average).is_finite()).then_some(average)
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Progress {
    #[serde(flatten)]
    pace: Pace,
    // One-based last visible page, including a second page in a spread.
    position: i64,
    page_count: i64,
    #[serde(default)]
    page_characters: Option<Vec<i64>>,
    #[serde(default)]
    samples: Vec<(i64, i64)>,
    #[serde(default)]
    prior_books: Vec<PriorBook>,
}

impl Progress {
    fn summary(mut self) -> Value {
        let total = self.page_count.max(0);
        let position = self.position.clamp(0, total);
        let forecast = self.forecast(position);
        // Forward turns can include rereads. Conversely, jumping ahead does not
        // mean the skipped pages were read. Neither should inflate progress.
        self.pace.pages = self.pace.pages.clamp(0, position);
        let remaining_pages = total - position;
        let seconds_per_page = self.pace.average_seconds();
        let time = RemainingTime {
            remaining_pages,
            seconds_per_page: forecast
                .as_ref()
                .map_or(seconds_per_page, |f| f.seconds_per_page),
        };
        json!({
            "pages": self.pace.pages,
            "remainingPages": remaining_pages,
            "secondsPerPage": pace_response(seconds_per_page),
            "remainingSeconds": pace_response(time.seconds()),
            "quickTurns": forecast.as_ref().map_or(0, |f| f.quick_turns),
            "historyBooks": forecast.as_ref().map_or(0, |f| f.history_books),
        })
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RemainingTime {
    remaining_pages: i64,
    seconds_per_page: Option<f64>,
}

impl RemainingTime {
    fn seconds(self) -> Option<f64> {
        if self.remaining_pages <= 0 {
            return Some(0.0);
        }
        let estimate = self.seconds_per_page? * self.remaining_pages as f64;
        (estimate > 0.0 && estimate.is_finite()).then_some(estimate)
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PriorBook {
    pages: i64,
    characters: i64,
    reading_seconds: f64,
}

struct Forecast {
    seconds_per_page: Option<f64>,
    quick_turns: i64,
    history_books: usize,
}

// Estimate the work in a page, allowing for artwork and navigation even without text.
// Cap OCR spikes (copyright pages, ads) and the effect of changing text density.
fn page_load(characters: f64) -> f64 {
    20.0 + characters.clamp(0.0, 400.0)
}

fn average_load(pages: &[i64]) -> f64 {
    pages.iter().map(|&n| page_load(n as f64)).sum::<f64>() / pages.len() as f64
}

impl Progress {
    /// Reaching the last page is the finish. At page p, the next turn leaves p behind.
    /// Durations have no page IDs. Approximate the pages actually studied by the most
    /// recent completed pages, so a skimmed introduction doesn't dominate the estimate.
    fn forecast(&self, position: i64) -> Option<Forecast> {
        let text = self.page_characters.as_deref()?;
        if position < 1 || position >= self.page_count || self.page_count != text.len() as i64 {
            return None;
        }
        let index = position as usize - 1;
        let upcoming = average_load(&text[index..text.len() - 1]);
        let adjust = |load: f64| (upcoming / load).clamp(2.0 / 3.0, 1.5);
        let has_text = text.iter().any(|&v| v > 0);

        // One vote per substantial volume. The median resists an unusually hard book.
        // Older summaries include rapid rereads in their denominator. The modest uplift
        // compensates for those turns only in the prior, never in measured pace.
        let mut rates = Vec::new();
        for book in &self.prior_books {
            if book.pages < 30 || book.characters <= 0 {
                continue;
            }
            let turns = book.pages as f64;
            let rate = book.reading_seconds / turns;
            if rate.is_finite() && rate > 3.0 {
                let scale = if has_text {
                    adjust(page_load(book.characters as f64 / turns))
                } else {
                    1.0
                };
                rates.push(rate * scale * 1.2);
            }
        }
        rates.sort_unstable_by(f64::total_cmp);
        let count = rates.len();
        let prior = if count > 0 {
            rates[(count - 1) / 2] * 0.5 + rates[count / 2] * 0.5
        } else {
            0.0
        };
        // Ten pages of evidence per previous volume, up to sixty. The current
        // volume progressively outweighs the library as its real sample grows.
        let weight = count.min(6) as f64 * 10.0;

        let turns = self.pace.pages.max(0);
        let mut timed = 0;
        let mut quick = 0;
        let mut matched = 0.0;
        for &(seconds, samples) in &self.samples {
            if seconds <= 0 || samples <= 0 {
                continue;
            }
            if samples > turns - timed {
                // Inconsistent merged history: ignore the entire histogram.
                (timed, quick, matched) = (0, 0, 0.0);
                break;
            }
            timed += samples;
            matched += seconds as f64 * samples as f64;
            if seconds <= 3 {
                quick += samples;
            }
        }
        let sustained = turns - quick;
        let local = self
            .pace
            .reading_seconds
            .filter(|s| s.is_finite() && *s > 0.0);
        let seconds_per_page = match local {
            Some(elapsed) if sustained >= 3 && index > 0 => {
                let start = index.saturating_sub(sustained as usize);
                let scale = adjust(average_load(&text[start..index]));
                // Bound time not attributed to a completed turn (e.g. an open page).
                // A partial histogram cannot account for older time, so keep it all.
                // Even the slowest recorded pages always contribute in full.
                let seconds = if timed == turns {
                    elapsed.min(matched + 3.0 * turns as f64)
                } else {
                    elapsed
                };
                let observed = seconds * scale;
                // One or two books have no robust median. Don't let an abandoned
                // session in another volume overwhelm this volume's evidence.
                let prior = if count < 3 {
                    let rate = observed / sustained as f64;
                    prior.clamp(rate * 0.5, rate * 2.0)
                } else {
                    prior
                };
                Some((observed + prior * weight) / (sustained as f64 + weight))
            }
            _ if count > 0 => Some(prior),
            _ => None,
        };
        Some(Forecast {
            seconds_per_page,
            quick_turns: quick,
            history_books: count,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sizes(originals: &[i64], enabled: bool, amount: i64, threshold: i64) -> Vec<i64> {
        TextSizes {
            originals: originals.to_vec(),
            enabled,
            amount,
            threshold,
        }
        .sizes()
    }

    #[test]
    fn sizes_match_android_defaults_and_presets_in_the_original_order() {
        let originals = [12, 20, 30, 40, 12];
        assert_eq!(sizes(&originals, true, 25, 24), [15, 21, 30, 40, 15]);
        assert_eq!(sizes(&originals, true, 50, 30), [21, 25, 30, 40, 21]);
        assert_eq!(sizes(&originals, true, 75, 40), [33, 35, 37, 40, 33]);
        assert_eq!(sizes(&originals, false, 75, 40), originals);
        assert_eq!(sizes(&originals, true, 0, 60), originals);
    }

    #[test]
    fn size_limits_clamp_legacy_values_and_preserve_int_max() {
        let originals = [i64::MIN, -10, 0, 1, 6, 50, i64::MAX];
        assert_eq!(
            sizes(&originals, true, 150, -100),
            [10, 10, 10, 10, 10, 50, i64::MAX]
        );
        assert_eq!(
            sizes(&originals, true, -1, 123),
            [1, 1, 1, 1, 6, 50, i64::MAX]
        );
        assert_eq!(
            sizes(&originals, false, 150, 123),
            [1, 1, 1, 1, 6, 50, i64::MAX]
        );
        assert!(sizes(&[], true, 50, 30).is_empty());
    }

    #[test]
    fn every_valid_slider_combination_preserves_source_order_and_cutoff() {
        let originals: Vec<_> = (1..=120).collect();
        for threshold in THRESHOLD.min..=THRESHOLD.max {
            for amount in AMOUNT.min..=AMOUNT.max {
                let output = sizes(&originals, true, amount, threshold);
                assert!(output.windows(2).all(|pair| pair[0] <= pair[1]));
                assert!(originals.iter().zip(output).all(|(&original, fitted)| {
                    if original < threshold {
                        (original..=threshold).contains(&fitted)
                    } else {
                        original == fitted
                    }
                }));
            }
        }
    }

    #[test]
    fn skewed_manga_history_counts_all_active_time() {
        let old_sheet = json!({"pages": 50, "readingSeconds": 1734.0,
            "samples": [[1,5], [21,24], [22,16], [150,3], [210,1], [213,1]]});
        assert_eq!(handle("manga.pace", old_sheet).unwrap(), json!("34.68"));
    }

    #[test]
    fn legacy_progress_without_text_uses_the_same_unrounded_rate() {
        let summary = handle(
            "manga.progress",
            json!({
                "pages": 50, "readingSeconds": 1734.0, "position": 43, "pageCount": 221,
                "samples": [[1,5], [21,24], [22,16], [150,3], [210,1], [213,1]]
            }),
        )
        .unwrap();
        let seconds = 1734.0 / 43.0;
        assert_eq!(
            summary,
            json!({
                "pages": 43, "remainingPages": 178, "quickTurns":0, "historyBooks":0,
                "secondsPerPage": seconds.to_string(),
                "remainingSeconds": (178.0 * seconds).to_string()
            })
        );
        assert_eq!(format!("{:.1}", 3600.0 / seconds), "89.3");
    }

    #[test]
    fn neither_extra_turns_nor_jumps_buy_progress() {
        for turns in [0, 1, 43, 50, 221, i64::MAX] {
            for position in [-1, 0, 1, 43, 221, i64::MAX] {
                let result = handle(
                    "manga.progress",
                    json!({
                        "pages": turns, "readingSeconds": 1734.5,
                        "position": position, "pageCount": 221
                    }),
                )
                .unwrap();
                let current = position.clamp(0, 221);
                let counted = current.min(turns);
                assert_eq!(result["pages"], counted);
                assert_eq!(result["remainingPages"], 221 - current);
                assert_eq!(
                    result["secondsPerPage"],
                    pace_response((counted > 0).then(|| 1734.5 / counted as f64))
                );
                if current == 221 {
                    assert_eq!(result["remainingSeconds"], "0");
                } else if counted == 0 {
                    assert!(result["remainingSeconds"].is_null());
                }
            }
        }
    }

    #[test]
    fn invalid_pace_does_not_produce_an_estimate() {
        for seconds in [
            None,
            Some(0.0),
            Some(-1.0),
            Some(f64::NAN),
            Some(f64::INFINITY),
            Some(f64::from_bits(1)),
        ] {
            assert_eq!(
                Pace {
                    pages: 10,
                    reading_seconds: seconds
                }
                .average_seconds(),
                None
            );
        }
        let empty = handle(
            "manga.progress",
            json!({
                "pages": -1, "readingSeconds": null, "position": -1, "pageCount": 0
            }),
        )
        .unwrap();
        assert_eq!(
            empty,
            json!({"pages":0, "remainingPages":0,"quickTurns":0,"historyBooks":0, "secondsPerPage":null, "remainingSeconds":"0"})
        );
    }

    #[test]
    fn remaining_time_distinguishes_finished_unknown_and_overflow() {
        let estimate = |remaining_pages, seconds_per_page| {
            RemainingTime {
                remaining_pages,
                seconds_per_page,
            }
            .seconds()
        };
        assert_eq!(estimate(10, Some(36.25)), Some(362.5));
        assert_eq!(estimate(0, None), Some(0.0));
        assert_eq!(estimate(-1, Some(30.0)), Some(0.0));
        assert_eq!(estimate(10, None), None);
        assert_eq!(estimate(10, Some(-2.0)), None);
        assert_eq!(estimate(10, Some(f64::MAX)), None);
    }

    fn mixed_volume() -> Value {
        // Synthetic: quickly flip through front matter, then study sustained pages.
        json!({
            "position":43, "pageCount":221, "pages":50, "readingSeconds":1734.0,
            "pageCharacters":vec![100;221], "samples":[[1,34],[105,16]]
        })
    }

    fn run(input: Value) -> Value {
        handle("manga.progress", input).unwrap()
    }

    fn seconds(summary: &Value) -> f64 {
        summary["remainingSeconds"]
            .as_str()
            .unwrap()
            .parse()
            .unwrap()
    }

    #[test]
    fn a_skim_changes_the_forecast_but_never_rewrites_measured_pace() {
        let mut input = mixed_volume();
        let result = run(input.clone());
        assert_eq!(result["quickTurns"], 34);
        assert_eq!(result["pages"], 43);
        assert_eq!(result["secondsPerPage"], (1734.0_f64 / 43.0).to_string());
        assert_eq!(seconds(&result), 1734.0 / 16.0 * 178.0);
        input["priorBooks"] = json!([{"pages":100,"characters":10000,"readingSeconds":5000.0}]);
        let personalized = run(input);
        assert_eq!(personalized["historyBooks"], 1);
        assert_eq!(personalized["secondsPerPage"], result["secondsPerPage"]);
        assert_eq!(seconds(&personalized), (1734.0 + 600.0) / 26.0 * 178.0);
    }

    #[test]
    fn more_text_means_more_time_with_bounded_adjustment_and_correct_page_edges() {
        let mut input = json!({"position":4,"pageCount":6,"pages":3,"readingSeconds":120.0,
            "pageCharacters":[100,100,100,100,100,900]});
        assert_eq!(seconds(&run(input.clone())), 80.0);
        input["pageCharacters"] = json!([100, 100, 100, 160, 100, 0]);
        assert_eq!(seconds(&run(input.clone())), 100.0);
        input["pageCharacters"] = json!([100, 100, 100, 999999, 999999, 0]);
        assert_eq!(seconds(&run(input.clone())), 120.0);
        input["pageCharacters"] = json!([100, 100, 100, 0, 0, 0]);
        assert!((seconds(&run(input.clone())) - 80.0 * 2.0 / 3.0).abs() < 1e-8);
        input["pageCharacters"] = json!([0, 0, 0, 0, 0, 0]);
        assert_eq!(seconds(&run(input)), 80.0);
    }

    #[test]
    fn wait_for_real_reading_or_a_valid_history_and_stop_at_end() {
        let mut input = mixed_volume();
        input["samples"] = json!([[3, 48], [200, 2]]);
        assert!(run(input.clone())["remainingSeconds"].is_null());
        input["priorBooks"] = json!([
            {"pages":1,"characters":10,"readingSeconds":123.0},
            {"pages":100,"characters":0,"readingSeconds":5000.0},
            {"pages":100,"characters":10000,"readingSeconds":10.0},
            {"pages":100,"characters":10000,"readingSeconds":2000.0},
            {"pages":100,"characters":10000,"readingSeconds":5000.0},
            {"pages":100,"characters":10000,"readingSeconds":120000.0}
        ]);
        let result = run(input.clone());
        assert_eq!(result["historyBooks"], 3);
        assert_eq!(seconds(&result), 178.0 * 60.0);
        input["position"] = json!(221);
        assert_eq!(seconds(&run(input)), 0.0);
    }

    #[test]
    fn stale_or_incomplete_buckets_do_not_discard_unmatched_reading_time() {
        let mut input = mixed_volume();
        input["samples"] = json!([[1, 2], [30, 2]]);
        assert_eq!(seconds(&run(input.clone())), 1734.0 / 48.0 * 178.0);
        input["samples"] = json!([[1, 2], [15, i64::MAX]]);
        let result = run(input.clone());
        assert_eq!(result["quickTurns"], 0);
        assert_eq!(seconds(&result), 1734.0 / 50.0 * 178.0);
        input["pageCharacters"] = json!([100]);
        assert_eq!(seconds(&run(input)), 1734.0 / 43.0 * 178.0);
    }

    #[test]
    fn slow_completed_pages_are_retained_but_one_open_page_cannot_dominate() {
        let mut input = mixed_volume();
        input["samples"] = json!([[10, 49], [1000, 1]]);
        input["readingSeconds"] = json!(20000.0);
        let result = run(input);
        assert_eq!(seconds(&result), (490.0 + 1000.0 + 150.0) / 50.0 * 178.0);
        assert_eq!(result["secondsPerPage"], (20000.0_f64 / 43.0).to_string());
    }

    #[test]
    fn one_extreme_prior_cannot_dominate_observed_reading() {
        let result = run(json!({
            "position":21, "pageCount":31, "pages":20, "readingSeconds":800.0,
            "pageCharacters":vec![100;31],
            "priorBooks":[{"pages":30, "characters":3000, "readingSeconds":30000.0}]
        }));
        assert_eq!(result["secondsPerPage"], "40");
        assert!((seconds(&result) - 1600.0 / 30.0 * 10.0).abs() < 1e-8);
    }

    #[test]
    fn bridge_preserves_null_pace_and_json_configuration() {
        let settings = handle("manga.text-config", json!({})).unwrap();
        assert_eq!(
            settings["presets"][1],
            json!({"id": "balanced", "amount": 50, "threshold": 30})
        );
        assert_eq!(settings["amount"], json!({"min": 0, "max": 100, "step": 5}));
        assert_eq!(
            settings["threshold"],
            json!({"min": 10, "max": 60, "step": 1})
        );
        assert_eq!(
            handle("manga.pace", json!({"pages": 3, "readingSeconds": null})).unwrap(),
            Value::Null
        );
        assert_eq!(
            handle(
                "manga.pace",
                json!({"pages": 20, "readingSeconds": 1691.0, "samples":
            [[1000, 1], [40, 14], [1, 1], [10, 3], [100, 1]]})
            )
            .unwrap(),
            json!("84.55")
        );
    }
}
