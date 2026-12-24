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
}

impl Progress {
    fn summary(mut self) -> Value {
        let total = self.page_count.max(0);
        let position = self.position.clamp(0, total);
        // Forward turns can include rereads. Conversely, jumping ahead does not
        // mean the skipped pages were read. Neither should inflate progress.
        self.pace.pages = self.pace.pages.clamp(0, position);
        let remaining_pages = total - position;
        let seconds_per_page = self.pace.average_seconds();
        let time = RemainingTime {
            remaining_pages,
            seconds_per_page,
        };
        json!({
            "pages": self.pace.pages,
            "remainingPages": remaining_pages,
            "secondsPerPage": pace_response(seconds_per_page),
            "remainingSeconds": pace_response(time.seconds()),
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
    fn progress_and_finish_time_use_the_same_unrounded_rate() {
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
                "pages": 43, "remainingPages": 178,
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
            json!({"pages":0, "remainingPages":0, "secondsPerPage":null, "remainingSeconds":"0"})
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
