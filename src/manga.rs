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
            Ok(pace_response(input.estimated_seconds()))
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
    // Preserve the supplied order of the Android histogram's floating-point sum. The sorted
    // order is used only for dropping page observations from the two ends of the distribution.
    #[serde(default)]
    samples: Vec<(i64, i64)>,
}

impl Pace {
    fn estimated_seconds(self) -> Option<f64> {
        let reading_seconds = self
            .reading_seconds
            .filter(|seconds| *seconds > 0.0 && seconds.is_finite())?;
        if self.pages <= 0 {
            return None;
        }
        let average = reading_seconds / self.pages as f64;
        let fallback = (average > 0.0 && (3600.0 / average).is_finite()).then_some(average);
        self.trimmed_seconds(reading_seconds).or(fallback)
    }

    fn trimmed_seconds(mut self, reading_seconds: f64) -> Option<f64> {
        self.samples
            .retain(|&(seconds, count)| seconds > 0 && count > 0);
        let mut timed_pages = 0;
        let mut timed_seconds = 0.0;
        for &(seconds, count) in &self.samples {
            if count > self.pages - timed_pages {
                return None;
            }
            timed_pages += count;
            timed_seconds += seconds as f64 * count as f64;
        }
        if timed_pages < 10
            || timed_pages < self.pages - self.pages / 10
            || !(0.9..=1.1).contains(&(timed_seconds / reading_seconds))
        {
            return None;
        }

        self.samples.sort_unstable_by_key(|&(seconds, _)| seconds);
        let trim = timed_pages / 10;
        let end = timed_pages - trim;
        let mut seen = 0;
        let mut kept_seconds = 0.0;
        for (seconds, occurrences) in self.samples {
            let next = seen + occurrences;
            let kept = (next.min(end) - seen.max(trim)).max(0);
            kept_seconds += seconds as f64 * kept as f64;
            if next >= end {
                break;
            }
            seen = next;
        }
        Some(kept_seconds / (timed_pages - 2 * trim) as f64)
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

    fn pace(pages: i64, reading_seconds: f64, samples: &[(i64, i64)]) -> Option<f64> {
        Pace {
            pages,
            reading_seconds: Some(reading_seconds),
            samples: samples.to_vec(),
        }
        .estimated_seconds()
    }

    #[test]
    fn pace_trims_samples_rather_than_distinct_buckets() {
        let samples = [
            (1000, 1),
            (40, 14),
            (1, 1),
            (10, 3),
            (100, 1),
            (-1, 100),
            (900, 0),
        ];
        assert_eq!(pace(20, 1691.0, &samples), Some(36.25));
        assert_eq!(pace(25, 1691.0, &samples), Some(67.64));
        assert_eq!(pace(10, 1691.0, &samples), Some(169.1));
    }

    #[test]
    fn coverage_thresholds_match_android_inclusive_and_rounded_bounds() {
        assert_eq!(
            pace(10, 1000.0, &[(1, 1), (99, 1), (100, 8)]),
            Some(799.0 / 8.0)
        );
        assert_eq!(pace(10, 1000.0, &[(1, 1), (100, 8), (299, 1)]), Some(100.0));
        let samples = [(1, 1), (30, 16), (119, 1)];
        assert_eq!(pace(20, 600.0, &samples), Some(30.0));
        assert_eq!(pace(21, 600.0, &samples), Some(600.0 / 21.0));
        assert_eq!(pace(20, 700.0, &samples), Some(35.0));
        assert_eq!(pace(20, 500.0, &samples), Some(25.0));
        assert_eq!(
            pace(9, 300.0, &[(1, 1), (30, 7), (89, 1)]),
            Some(300.0 / 9.0)
        );
    }

    #[test]
    fn older_and_invalid_histories_keep_android_fallbacks() {
        assert_eq!(
            pace(150, 6164.0, &[(15, 75), (16, 75)]),
            Some(6164.0 / 150.0)
        );
        assert_eq!(pace(150, 6164.0, &[]), Some(6164.0 / 150.0));
        assert_eq!(pace(0, 60.0, &[]), None);
        assert_eq!(pace(10, 0.0, &[(10, 10)]), None);
        assert_eq!(pace(10, f64::NAN, &[(10, 10)]), None);
        assert_eq!(pace(2, f64::from_bits(1), &[]), None);
        assert_eq!(
            pace(i64::MAX, i64::MAX as f64, &[(1, i64::MAX), (2, i64::MAX)]),
            Some(1.0)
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
            json!("36.25")
        );
    }
}
