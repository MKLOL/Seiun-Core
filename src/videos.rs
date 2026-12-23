//! What the names of video files say: the show, season and episode, and which subtitle files belong to
//! which video. Names are for display and for choosing files. Nothing is stored or synced under them.
//!
//! Names are compared as they are given, apart from case. Pass them in Unicode's composed form (NFC): files
//! from a Mac can store が as two characters.

use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};

pub(crate) fn handle(operation: &str, input: Value) -> Result<Value, String> {
    let invalid = |error| format!("Invalid video input: {error}");
    match operation {
        "videos.episodes" => {
            let input: Episodes = serde_json::from_value(input).map_err(invalid)?;
            serde_json::to_value(episodes(&input)).map_err(invalid)
        }
        "videos.subtitle-files" => {
            let input: SubtitleFiles = serde_json::from_value(input).map_err(invalid)?;
            serde_json::to_value(subtitle_files(&input)).map_err(invalid)
        }
        _ => Err("Unknown video operation".into()),
    }
}

/// A longer name is no file's name, and nothing to search.
const MAX_NAME: usize = 4096;

// Episodes

#[derive(Deserialize)]
struct Episodes {
    /// Names without their extension. Together they are the neighbours that settle a doubtful number.
    titles: Vec<String>,
    /// Shows known from somewhere else, such as Book Sync.
    #[serde(default)]
    shows: Vec<String>,
    /// Answers doubtful numbers too, for a form that a person can still correct.
    #[serde(default)]
    doubtful: bool,
}

#[derive(Serialize, Clone, Debug, PartialEq)]
struct Episode {
    show: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    season: Option<u32>,
    episode: u32,
}

fn episodes(input: &Episodes) -> Vec<Option<Episode>> {
    enum Guess {
        Certain(Option<Episode>),
        /// Numbers that can be part of the title, as in "Paper Moon 3". First the likeliest.
        Doubtful(Vec<Episode>, Option<Episode>),
    }
    let guesses: Vec<Guess> = input
        .titles
        .iter()
        .map(|title| {
            let name = Name::new(title);
            if let Some(certain) = name
                .marked()
                .or_else(|| name.japanese())
                .or_else(|| name.dashed())
                .or_else(|| name.bracketed())
            {
                return Guess::Certain(Some(certain));
            }
            let mut numbers = name.numbers();
            let padded = numbers.iter().position(|(_, padded)| *padded);
            match padded {
                Some(0) => Guess::Certain(Some(numbers.swap_remove(0).0)),
                _ if numbers.is_empty() => Guess::Certain(None),
                _ => {
                    let likely = padded.map(|at| numbers[at].0.clone());
                    Guess::Doubtful(
                        numbers.into_iter().map(|(episode, _)| episode).collect(),
                        likely,
                    )
                }
            }
        })
        .collect();
    // "Show 12" is an episode beside "Show 11", and a film on its own.
    let mut shows: HashSet<String> = input.shows.iter().map(|show| key(show)).collect();
    let mut numbers: HashMap<String, HashSet<u32>> = HashMap::new();
    for guess in &guesses {
        match guess {
            Guess::Certain(Some(episode)) | Guess::Doubtful(_, Some(episode)) => {
                shows.insert(key(&episode.show));
            }
            _ => {}
        }
        if let Guess::Doubtful(candidates, _) = guess {
            for candidate in candidates {
                numbers
                    .entry(key(&candidate.show))
                    .or_default()
                    .insert(candidate.episode);
            }
        }
    }
    let known = |episode: &Episode| {
        let key = key(&episode.show);
        shows.contains(&key) || numbers.get(&key).is_some_and(|numbers| numbers.len() > 1)
    };
    guesses
        .into_iter()
        .map(|guess| match guess {
            Guess::Certain(episode) => episode,
            Guess::Doubtful(candidates, likely) => {
                let first = candidates.first().filter(|_| input.doubtful).cloned();
                candidates.into_iter().find(known).or(likely).or(first)
            }
        })
        .collect()
}

fn key(show: &str) -> String {
    show.trim().to_lowercase()
}

struct Name {
    original: Vec<char>,
    /// The same characters with plain lower-case letters, digits and spaces.
    folded: Vec<char>,
}

fn is_gap(c: char) -> bool {
    matches!(c, ' ' | '.' | '_' | '-')
}

fn is_dash(c: char) -> bool {
    matches!(c, '-' | '–' | '—')
}

fn opens(c: char) -> bool {
    matches!(
        c,
        '[' | '(' | '{' | '【' | '［' | '（' | '「' | '『' | '〈' | '《'
    )
}

fn closes(c: char) -> bool {
    matches!(
        c,
        ']' | ')' | '}' | '】' | '］' | '）' | '」' | '』' | '〉' | '》'
    )
}

impl Name {
    fn new(title: &str) -> Self {
        let original: Vec<char> = title.trim().chars().take(MAX_NAME).collect();
        let folded = original
            .iter()
            .map(|c| match c {
                '０'..='９' => char::from_u32(*c as u32 - '０' as u32 + '0' as u32).unwrap_or(*c),
                '\u{3000}' => ' ',
                '＃' => '#',
                _ => c.to_ascii_lowercase(),
            })
            .collect();
        Self { original, folded }
    }

    fn at(&self, index: usize) -> Option<char> {
        self.folded.get(index).copied()
    }

    /// The number that starts here and the place after it.
    fn number(
        &self,
        start: usize,
        digits: std::ops::RangeInclusive<usize>,
    ) -> Option<(u32, usize)> {
        let count = self
            .folded
            .get(start..)?
            .iter()
            .take(*digits.end() + 1)
            .take_while(|c| c.is_ascii_digit())
            .count();
        if !digits.contains(&count) {
            return None;
        }
        let value = self.folded[start..start + count]
            .iter()
            .fold(0, |value, c| value * 10 + c.to_digit(10).unwrap_or(0));
        Some((value, start + count))
    }

    /// A number can carry its version, as in "05v2". Then the name ends, or goes on after a gap or bracket.
    fn ends(&self, mut at: usize) -> bool {
        if self.at(at) == Some('v') {
            if let Some((_, end)) = self.number(at + 1, 1..=2) {
                at = end;
            }
        }
        self.at(at)
            .is_none_or(|c| is_gap(c) || opens(c) || closes(c))
    }

    fn skip(&self, mut at: usize, skip: fn(char) -> bool) -> usize {
        while self.at(at).is_some_and(skip) {
            at += 1;
        }
        at
    }

    /// The show is everything before the marker and the gap in front of it.
    fn episode(
        &self,
        end: usize,
        trim: fn(char) -> bool,
        season: Option<u32>,
        episode: u32,
    ) -> Option<Episode> {
        let mut end = end;
        while end > 0 && trim(self.folded[end - 1]) {
            end -= 1;
        }
        let show: String = self.original[..end].iter().collect();
        let show = show.trim();
        (!show.is_empty()).then(|| Episode {
            show: show.into(),
            season,
            episode,
        })
    }

    /// Places where a marker can start: after a gap or an opening bracket.
    fn starts(&self) -> impl Iterator<Item = usize> {
        (1..self.folded.len())
            .filter(|start| is_gap(self.folded[start - 1]) || opens(self.folded[start - 1]))
    }

    /// "S01E05", "e13", "Ep. 5", "Episode 4". Wins wherever it stands, as in "Studio 100 - S01E05".
    fn marked(&self) -> Option<Episode> {
        self.starts().find_map(|start| {
            let mut at = start;
            let season = self
                .at(at)
                .filter(|c| *c == 's')
                .and_then(|_| self.number(at + 1, 1..=4));
            if let Some((_, end)) = season {
                at = self.skip(end, is_gap);
            }
            if self.at(at)? != 'e' {
                return None;
            }
            at += 1;
            let word = if self.at(at) == Some('p') {
                at += 1;
                if self.folded[at..].starts_with(&['i', 's', 'o', 'd', 'e']) {
                    at += 5;
                }
                true
            } else {
                false
            };
            let digits = self.skip(at, is_gap);
            let (number, end) = self.number(digits, 1..=4)?;
            // The E of "WALL-E 2" is a letter of the title.
            if season.is_none() && !word && digits > at && self.at(digits) != Some('0') {
                return None;
            }
            let double = self.at(end) == Some('e') && self.number(end + 1, 1..=4).is_some();
            if !double && !self.ends(end) {
                return None;
            }
            self.episode(
                start,
                |c| is_gap(c) || opens(c),
                season.map(|(season, _)| season),
                number,
            )
        })
    }

    /// "第5話", "第五話", "5話", "#5".
    fn japanese(&self) -> Option<Episode> {
        let (start, number) = (1..self.folded.len()).find_map(|start| {
            let after = |at: usize, counters: &[char]| {
                self.at(self.skip(at, |c| c == ' '))
                    .is_some_and(|c| counters.contains(&c))
            };
            let number = match self.folded[start] {
                '第' => {
                    let digits = self.skip(start + 1, |c| c == ' ');
                    let (number, end) =
                        self.number(digits, 1..=4).or_else(|| self.kanji(digits))?;
                    after(end, &['話', '回', '集']).then_some(number)
                }
                '#' => self
                    .number(self.skip(start + 1, |c| c == ' '), 1..=4)
                    .filter(|(_, end)| self.ends(*end))
                    .map(|(number, _)| number),
                '0'..='9' if is_gap(self.folded[start - 1]) || opens(self.folded[start - 1]) => {
                    self.number(start, 1..=4)
                        .filter(|(_, end)| after(*end, &['話']))
                        .map(|(number, _)| number)
                }
                _ => None,
            }?;
            Some((start, number))
        })?;
        // "Show - 05 第5話" says it twice.
        let before = Name {
            original: self.original[..start].to_vec(),
            folded: self.folded[..start].to_vec(),
        };
        let twice = before.dashed().or_else(|| {
            before
                .numbers()
                .into_iter()
                .find(|(_, padded)| *padded)
                .map(|(episode, _)| episode)
        });
        twice
            .filter(|episode| episode.episode == number)
            .or_else(|| self.episode(start, |c| is_gap(c) || opens(c), None, number))
    }

    fn kanji(&self, start: usize) -> Option<(u32, usize)> {
        let (mut value, mut digit, mut at) = (0, None, start);
        while let Some(c) = self.at(at).filter(|_| at < start + 7) {
            match "〇一二三四五六七八九".chars().position(|digit| digit == c) {
                Some(next) if digit.is_none() => digit = Some(next as u32),
                _ => {
                    let unit = match c {
                        '十' => 10,
                        '百' => 100,
                        _ => break,
                    };
                    value += digit.take().unwrap_or(1) * unit;
                }
            }
            at += 1;
        }
        (at > start).then_some((value + digit.unwrap_or(0), at))
    }

    /// "Show - 05". Four digits only where they cannot be a year or a picture size.
    fn dashed(&self) -> Option<Episode> {
        (3..self.folded.len())
            .filter(|start| self.folded[start - 1] == ' ')
            .find_map(|start| {
                let long =
                    |number: &u32| (1000..1900).contains(number) && ![1080, 1440].contains(number);
                let (number, end) = self
                    .number(start, 1..=3)
                    .or_else(|| self.number(start, 4..=4).filter(|(number, _)| long(number)))?;
                let spaces = |mut at: usize| {
                    while at > 0 && self.folded[at - 1] == ' ' {
                        at -= 1;
                    }
                    at
                };
                let dash = spaces(start);
                if !self.ends(end)
                    || dash < 2
                    || !is_dash(self.folded[dash - 1])
                    || self.folded[dash - 2] != ' '
                {
                    return None;
                }
                self.episode(spaces(dash - 1), |_| false, None, number)
            })
    }

    /// "Show [05][1080p]".
    fn bracketed(&self) -> Option<Episode> {
        (2..self.folded.len())
            .filter(|start| matches!(self.folded[start - 1], '[' | '【' | '［'))
            .find_map(|start| {
                let (number, mut end) = self.number(start, 2..=3)?;
                if self.at(end) == Some('v') {
                    end = self.number(end + 1, 1..=2)?.1;
                }
                if PICTURE_OR_CODEC.contains(&number) || !matches!(self.at(end)?, ']' | '】' | '］')
                {
                    return None;
                }
                self.episode(start, |c| is_gap(c) || opens(c), None, number)
            })
    }

    /// Numbers with nothing but a gap in front, and whether they are padded: "Show 07", "Show 7".
    fn numbers(&self) -> Vec<(Episode, bool)> {
        let mut found: Vec<(Episode, bool)> = Vec::new();
        let mut last = 0;
        for start in (1..self.folded.len()).filter(|start| is_gap(self.folded[start - 1])) {
            let Some((number, end)) = self.number(start, 1..=3) else {
                continue;
            };
            if PICTURE_OR_CODEC.contains(&number) || !self.ends(end) {
                continue;
            }
            let Some(episode) = self.episode(start, is_gap, None, number) else {
                continue;
            };
            let padded = self.folded[start] == '0' && end > start + 1;
            // The 2 of "Show 2 05" belongs to the title, also beside a show named "Show".
            if padded
                && self.skip(last, is_gap) == start
                && found.last().is_some_and(|(_, padded)| !padded)
            {
                found.pop();
            }
            found.push((episode, padded));
            last = end;
            if found.len() == 8 {
                break;
            }
        }
        found
    }
}

const PICTURE_OR_CODEC: [u32; 5] = [264, 265, 480, 576, 720];

// Subtitle files

#[derive(Deserialize)]
struct SubtitleFiles {
    /// Names of videos without their extension.
    videos: Vec<String>,
    /// Names or paths of files that lie beside them or were chosen with them.
    files: Vec<String>,
}

#[derive(Serialize)]
struct SubtitleFilesOutput {
    /// For each file: `translation` or `japanese` by its own name, or nothing where it holds no subtitles.
    roles: Vec<Option<&'static str>>,
    /// For each video: the places of its files in the list above.
    videos: Vec<VideoFiles>,
}

#[derive(Serialize, Default)]
struct VideoFiles {
    #[serde(skip_serializing_if = "Option::is_none")]
    japanese: Option<usize>,
    #[serde(skip_serializing_if = "Option::is_none")]
    translation: Option<usize>,
    /// Named after the video, but marked with another language, as in `Video.en.srt`. Not Japanese, and
    /// without `translated` in its name not known to have the lines of the Japanese file either.
    #[serde(skip_serializing_if = "Option::is_none")]
    other: Option<usize>,
}

struct SubtitleName<'a> {
    path: &'a str,
    stem: String,
    translation: bool,
}

fn subtitle_name(path: &str) -> Option<SubtitleName<'_>> {
    let name = path.rsplit('/').next()?;
    let (stem, extension) = name.rsplit_once('.')?;
    let stem = stem.to_lowercase();
    if stem.len() > MAX_NAME
        || !["srt", "ass", "ssa", "vtt"]
            .iter()
            .any(|kind| extension.eq_ignore_ascii_case(kind))
    {
        return None;
    }
    let translation = stem
        .strip_suffix("translated")
        .is_some_and(|rest| rest.is_empty() || rest.ends_with(['.', '_', ' ', '-']));
    Some(SubtitleName {
        path,
        stem,
        translation,
    })
}

/// `Video.ja-synced.srt` before `Video.ja.srt` before any other, then by name.
fn rank(stem: &str) -> u8 {
    if stem.contains("ja-synced") || stem.contains("jp-synced") {
        0
    } else if stem
        .split(['.', ' ', '_', '-', '(', ')', '[', ']'])
        .any(|tag| ["ja", "jp", "jpn", "japanese"].contains(&tag))
    {
        1
    } else {
        2
    }
}

/// Whether what follows the video's name marks another language: `.en`, `[English SDH]`, `.pt-br.forced`.
/// Only a whole part between points or brackets counts, so ` - The English Teacher` is a title.
fn is_other_language(suffix: &str) -> bool {
    const LANGUAGES: &str = " en eng english de ger deu german deutsch fr fre fra french es spa esp spanish it ita \
        italian pt por pob portuguese ru rus russian zh chi zho chs cht sc tc chinese ko kor korean ar ara arabic pl pol \
        polish nl dut nld dutch tr tur turkish vi vie vietnamese th tha thai id ind indonesian ms may msa malay hi hin \
        hindi sv swe swedish da dan danish no nor nob norwegian fi fin finnish cs cze ces czech hu hun hungarian ro rum \
        ron romanian el gre ell greek he heb hebrew uk ukr ukrainian bg bul bulgarian ";
    const DETAILS: &str = " us gb uk br cn tw hk hans hant latam la sdh cc forced full signs songs sub subs subtitles ";
    let lists = |list: &str, word: &str| list.contains(&format!(" {word} "));
    let mut other = false;
    for part in suffix.split(['.', '[', ']', '(', ')']) {
        let mut words = part.split([' ', '_', '-']).filter(|word| !word.is_empty());
        let Some(first) = words.next() else { continue };
        if ["ja", "jp", "jpn", "japanese"].contains(&first) {
            return false;
        }
        other |= lists(LANGUAGES, first) && words.all(|word| lists(DETAILS, word));
    }
    other
}

fn subtitle_files(input: &SubtitleFiles) -> SubtitleFilesOutput {
    let files: Vec<Option<SubtitleName>> =
        input.files.iter().map(|path| subtitle_name(path)).collect();
    // The same name can stand for several videos, and each of them gets the file.
    let mut videos: HashMap<String, VideoFiles> = HashMap::new();
    for video in &input.videos {
        if !video.is_empty() {
            videos.entry(video.to_lowercase()).or_default();
        }
    }
    let better = |index: usize, held: Option<usize>, rank: fn(&str) -> u8| {
        let order = |index: usize| {
            files[index]
                .as_ref()
                .map(|file| (rank(&file.stem), file.path))
        };
        held.is_none_or(|held| order(index) < order(held))
    };
    for (index, file) in files.iter().enumerate() {
        let Some(file) = file else { continue };
        if file.translation {
            // Only the whole name counts. "Film - 2.translated" is not for "Film".
            let marked = file.stem.strip_suffix("translated").unwrap_or_default();
            let video = marked.trim_end_matches(['.', '_', ' ', '-']);
            for end in video.len()..marked.len() {
                if let Some(found) = videos.get_mut(&marked[..end]) {
                    if better(index, found.translation, |_| 0) {
                        found.translation = Some(index);
                    }
                }
            }
            continue;
        }
        // The longest name that fits, so "Film - 2.srt" goes to "Film - 2" and not to "Film".
        let ends = file
            .stem
            .char_indices()
            .filter(|(_, c)| ". _-([".contains(*c))
            .map(|(end, _)| end);
        let longest = ends
            .chain([file.stem.len()])
            .rfind(|end| videos.contains_key(&file.stem[..*end]));
        let Some(end) = longest else { continue };
        let Some(found) = videos.get_mut(&file.stem[..end]) else {
            continue;
        };
        if is_other_language(&file.stem[end..]) {
            if better(index, found.other, |_| 0) {
                found.other = Some(index);
            }
        } else if better(index, found.japanese, rank) {
            found.japanese = Some(index);
        }
    }
    SubtitleFilesOutput {
        roles: files
            .iter()
            .map(|file| {
                file.as_ref().map(|file| {
                    if file.translation {
                        "translation"
                    } else {
                        "japanese"
                    }
                })
            })
            .collect(),
        videos: input
            .videos
            .iter()
            .map(|video| {
                let found = videos.get(&video.to_lowercase());
                found.map_or_else(VideoFiles::default, |found| VideoFiles { ..*found })
            })
            .collect(),
    }
}
