//! Subtitle files: SRT, WebVTT and ASS/SSA into timed lines, and lines written back as SRT.
//! `translations` matches a translated SRT to them.
//!
//! Every pass over a file is linear, whatever the file holds. Offsets count UTF-16 units, as Kotlin,
//! Swift and JavaScript do.

use crate::{text, translations};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use std::fs::File;
use std::io::Read;

const MAX_BYTES: u64 = 50_000_000;
pub(crate) const MAX_LINES: usize = 200_000;
/// One subtitle or translation, in UTF-16 units.
pub(crate) const MAX_BODY: usize = 65_536;

/// The answer is JSON text. A track can hold thousands of lines, too many to build as values first.
pub(crate) fn handle(operation: &str, input: Value) -> Result<String, String> {
    fn decode<T: serde::de::DeserializeOwned>(input: Value) -> Result<T, String> {
        serde_json::from_value(input).map_err(|error| format!("Invalid subtitle input: {error}"))
    }
    match operation {
        "subtitles.read" => {
            let input: ReadInput = decode(input)?;
            answer(&match read(&input) {
                Ok(cues) => ReadOutput::Cues(cues),
                Err(problem) => ReadOutput::Problem(problem),
            })
        }
        "subtitles.write" => {
            let input: WriteInput = decode(input)?;
            answer(&write(&input))
        }
        "subtitles.without-blank-lines" => {
            let input: Vec<CueInput> = decode(input)?;
            answer(&input.iter().map(without_blank_lines).collect::<Vec<_>>())
        }
        _ => Err("Unknown subtitle operation".into()),
    }
}

fn answer<T: Serialize>(value: &T) -> Result<String, String> {
    serde_json::to_string(value).map_err(|error| error.to_string())
}

/// A file by its path, or its bytes as Base64. The library only reads.
#[derive(Deserialize)]
struct FileInput {
    /// Only the extension counts: ASS and SSA files are read as such, all others as SRT or WebVTT.
    #[serde(default)]
    name: String,
    path: Option<String>,
    base64: Option<String>,
}

#[derive(Deserialize)]
struct ReadInput {
    source: FileInput,
    translation: Option<FileInput>,
    /// The person chose this translation, so its numbers may mean something else than the apps' own.
    /// Files the apps wrote or transferred load by the first numbering that fits.
    #[serde(default)]
    imported: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "lowercase")]
enum ReadOutput {
    Cues(Vec<Cue>),
    Problem(Problem),
}

#[derive(Serialize)]
struct Problem {
    file: &'static str,
    reason: &'static str,
    /// The number in the translated file that the reason is about.
    #[serde(skip_serializing_if = "Option::is_none")]
    cue: Option<i64>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
struct Reading {
    offset: usize,
    surface: String,
    reading: String,
}

/// A line to show, in playback order.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Cue {
    start_ms: i64,
    end_ms: i64,
    /// Seconds as decimal text, only where they are not exactly the milliseconds divided by 1000.
    #[serde(skip_serializing_if = "Option::is_none")]
    start: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    end: Option<String>,
    text: String,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    readings: Vec<Reading>,
    #[serde(skip_serializing_if = "Option::is_none")]
    translation: Option<String>,
    /// This line's number in a translated SRT that the apps write.
    number: usize,
    /// Its place in the file, counted from 0 and including lines that are never shown.
    ordinal: usize,
    /// The text iOS made its saved ID from, where that is not the text shown.
    #[serde(skip_serializing_if = "Option::is_none")]
    identity: Option<String>,
}

/// A timed block of the Japanese file.
pub(crate) struct Entry {
    pub start_ms: i64,
    pub end_ms: i64,
    start: f64,
    end: f64,
    pub text: String,
    readings: Vec<Reading>,
    identity: Option<String>,
    /// The number written above the block.
    pub number: Option<i64>,
    ordinal: usize,
    /// Exports number these. A line with nothing but positioning tags was once shown, so it still counts.
    pub counted: bool,
    pub shown: bool,
    /// Holds at least an invisible character. Android up to 1.2.6 took that for text.
    pub marked: bool,
}

impl Entry {
    pub fn timing(&self) -> String {
        timing(self.start_ms, self.end_ms)
    }

    /// Android up to 1.2.6 also counted a line of invisible characters.
    pub fn counted_once(&self) -> bool {
        self.marked && self.end_ms > self.start_ms
    }
}

// Characters

/// Nothing to see at the edge of a line, including the marks some converters use to keep a line empty.
pub(crate) fn is_space(c: char) -> bool {
    c.is_whitespace() || matches!(c, '\u{1c}'..='\u{1f}' | '\u{200b}' | '\u{feff}')
}

/// A blank line ends a subtitle. A zero-width space is how authors write an empty line inside one.
pub(crate) fn is_blank(line: &str) -> bool {
    line.chars()
        .all(|c| is_space(c) && !matches!(c, '\u{85}' | '\u{200b}'))
}

pub(crate) fn trim(text: &str) -> &str {
    text.trim_matches(is_space)
}

pub(crate) fn units(text: &str) -> usize {
    text.chars().map(char::len_utf16).sum()
}

pub(crate) fn lines(text: &str) -> impl Iterator<Item = &str> {
    let mut rest = Some(text);
    std::iter::from_fn(move || {
        let text = rest?;
        let Some(end) = text.find(['\n', '\r']) else {
            rest = None;
            return Some(text);
        };
        let after = &text[end..];
        rest = Some(&after[if after.starts_with("\r\n") { 2 } else { 1 }..]);
        Some(&text[..end])
    })
}

// Files

fn problem(file: &'static str, reason: &'static str) -> Problem {
    Problem {
        file,
        reason,
        cue: None,
    }
}

fn contents(input: &FileInput, file: &'static str) -> Result<String, Problem> {
    let bytes = match (&input.path, &input.base64) {
        (Some(path), None) => {
            let mut bytes = Vec::new();
            File::open(path)
                .and_then(|source| source.take(MAX_BYTES + 1).read_to_end(&mut bytes))
                .map_err(|_| problem(file, "unreadable"))?;
            bytes
        }
        (None, Some(data)) if data.len() as u64 / 4 * 3 <= MAX_BYTES + 2 => {
            text::base64(data).ok_or_else(|| problem(file, "unreadable"))?
        }
        (None, Some(_)) => return Err(problem(file, "size")),
        _ => return Err(problem(file, "unreadable")),
    };
    if bytes.is_empty() {
        return Err(problem(file, "empty"));
    }
    if bytes.len() as u64 > MAX_BYTES {
        return Err(problem(file, "size"));
    }
    text::decode(bytes, file == "translation").ok_or_else(|| problem(file, "encoding"))
}

fn read(input: &ReadInput) -> Result<Vec<Cue>, Problem> {
    let source = contents(&input.source, "source")?;
    let extension = input
        .source
        .name
        .rsplit_once('.')
        .map_or("", |(_, extension)| extension);
    let entries = if ["ass", "ssa"]
        .iter()
        .any(|kind| extension.eq_ignore_ascii_case(kind))
    {
        ass(&source)
    } else {
        srt(&source)
    }
    .map_err(|reason| problem("source", reason))?;
    drop(source);
    if !entries.iter().any(|entry| entry.shown) {
        return Err(problem("source", "empty"));
    }
    let playback = playback_order(&entries, |entry| entry.counted);
    let mut translated = match &input.translation {
        None => HashMap::new(),
        Some(file) => {
            let text = contents(file, "translation")?;
            let blocks = translations::blocks(&text).map_err(|(reason, cue)| Problem {
                file: "translation",
                reason,
                cue,
            })?;
            translations::matched(&blocks, &entries, &playback, input.imported).map_err(
                |(reason, cue)| Problem {
                    file: "translation",
                    reason,
                    cue,
                },
            )?
        }
    };
    let mut entries: Vec<Option<Entry>> = entries.into_iter().map(Some).collect();
    let mut cues = Vec::with_capacity(playback.len());
    for (place, index) in playback.into_iter().enumerate() {
        let Some(entry) = entries[index].take().filter(|entry| entry.shown) else {
            continue;
        };
        let exact =
            |seconds: f64, ms: i64| (seconds != ms as f64 / 1000.0).then(|| seconds.to_string());
        cues.push(Cue {
            start_ms: entry.start_ms,
            end_ms: entry.end_ms,
            start: exact(entry.start, entry.start_ms),
            end: exact(entry.end, entry.end_ms),
            text: entry.text,
            readings: entry.readings,
            translation: translated.remove(&index),
            number: place + 1,
            ordinal: entry.ordinal,
            identity: entry.identity,
        });
    }
    Ok(cues)
}

pub(crate) fn playback_order(entries: &[Entry], keep: impl Fn(&Entry) -> bool) -> Vec<usize> {
    let mut order: Vec<usize> = (0..entries.len())
        .filter(|index| keep(&entries[*index]))
        .collect();
    order.sort_by_key(|index| (entries[*index].start_ms, entries[*index].end_ms));
    order
}

// Times

struct Time {
    ms: i64,
    seconds: f64,
}

/// `H:MM:SS.fff`, or `MM:SS.fff` as in WebVTT. A comma is as good as a point.
fn time(token: &str) -> Option<Time> {
    let token = trim(token).replace(',', ".");
    let parts: Vec<&str> = token.splitn(4, ':').collect();
    let (hours, minutes, seconds) = match parts[..] {
        [minutes, seconds] => (0, minutes, seconds),
        [hours, minutes, seconds] => (hours.parse::<i64>().ok()?, minutes, seconds),
        _ => return None,
    };
    let minutes = minutes.parse::<i64>().ok()?;
    let seconds = seconds.parse::<f64>().ok()?;
    if !(0..=9999).contains(&hours)
        || !(0..=59).contains(&minutes)
        || !(0.0..60.0).contains(&seconds)
    {
        return None;
    }
    let thousandths = seconds * 1000.0;
    let whole = thousandths.floor();
    let rounded = whole as i64 + i64::from(thousandths - whole >= 0.5);
    Some(Time {
        ms: hours * 3_600_000 + minutes * 60_000 + rounded,
        seconds: hours as f64 * 3600.0 + minutes as f64 * 60.0 + seconds,
    })
}

fn timestamp(ms: i64) -> String {
    format!(
        "{:02}:{:02}:{:02},{:03}",
        ms / 3_600_000,
        ms / 60_000 % 60,
        ms / 1000 % 60,
        ms % 1000
    )
}

fn timing(start: i64, end: i64) -> String {
    format!("{} --> {}", timestamp(start), timestamp(end))
}

// Markup

/// The first `<name …>` at or after `from`. `None` also means that no later one is complete.
fn opening(text: &str, from: usize, name: &str) -> Option<(usize, usize)> {
    let mut at = from;
    loop {
        at += text[at..].find('<')?;
        let rest = &text[at + 1..];
        let named = rest
            .get(..name.len())
            .is_some_and(|tag| tag.eq_ignore_ascii_case(name))
            && !rest[name.len()..].starts_with(|c: char| c.is_alphanumeric() || c == '_');
        if named {
            let end = at + 1 + name.len();
            return Some((at, end + text[end..].find('>')? + 1));
        }
        at += 1;
    }
}

fn closing(text: &str, from: usize, name: &str) -> Option<(usize, usize)> {
    let mut at = from;
    loop {
        at += text[at..].find("</")?;
        let rest = &text[at + 2..];
        if rest
            .get(..name.len())
            .is_some_and(|tag| tag.eq_ignore_ascii_case(name))
            && rest[name.len()..].starts_with('>')
        {
            return Some((at, at + 3 + name.len()));
        }
        at += 2;
    }
}

/// The parentheses that ruby brings along for players without ruby.
fn without_fallbacks(text: &str) -> String {
    let mut kept = String::with_capacity(text.len());
    let mut cursor = 0;
    while let Some((start, inner)) = opening(text, cursor, "rp") {
        let Some((_, end)) = closing(text, inner, "rp") else {
            break;
        };
        kept.push_str(&text[cursor..start]);
        cursor = end;
    }
    kept.push_str(&text[cursor..]);
    kept
}

/// Drops every span from `open` to the next `close` with something between them.
fn without_spans(text: &str, open: char, close: char, allow_empty: bool) -> String {
    let mut kept = String::with_capacity(text.len());
    let mut cursor = 0;
    while let Some(start) = text[cursor..].find(open).map(|at| cursor + at) {
        kept.push_str(&text[cursor..start]);
        let Some(length) = text[start + 1..].find(close) else {
            cursor = start;
            break;
        };
        if length == 0 && !allow_empty {
            kept.push(open);
            cursor = start + 1;
        } else {
            cursor = start + 1 + length + 1;
        }
    }
    kept.push_str(&text[cursor..]);
    kept
}

/// Tags out first, then entities. `&amp;lt;` stays `&lt;`.
fn plain(text: &str) -> String {
    let text = without_spans(text, '<', '>', false);
    if !text.contains('&') {
        return text;
    }
    let mut kept = String::with_capacity(text.len());
    let mut rest = &text[..];
    while let Some(at) = rest.find('&') {
        kept.push_str(&rest[..at]);
        rest = &rest[at..];
        let entity = [
            ("&lt;", '<'),
            ("&gt;", '>'),
            ("&nbsp;", ' '),
            ("&amp;", '&'),
        ]
        .into_iter()
        .find(|(name, _)| rest.starts_with(name));
        let (length, character) =
            entity.map_or((1, '&'), |(name, character)| (name.len(), character));
        kept.push(character);
        rest = &rest[length..];
    }
    kept.push_str(rest);
    kept
}

/// ASS positioning that converters leave in SRT text, and WebVTT's names for the invisible direction marks.
fn without_positioning(text: &str) -> String {
    let mut kept = String::with_capacity(text.len());
    let mut cursor = 0;
    let mut stop = 0; // The next brace or line end, so that unclosed tags are not searched again.
    while let Some(at) = text[cursor..].find(['{', '&']).map(|at| cursor + at) {
        kept.push_str(&text[cursor..at]);
        let rest = &text[at..];
        let length = if rest.starts_with("{\\") {
            if stop <= at {
                stop = rest
                    .find(['}', '\n'])
                    .map_or(text.len(), |length| at + length);
            }
            if text[stop..].starts_with('}') {
                stop + 1 - at
            } else {
                0
            }
        } else if rest.starts_with("&lrm;") || rest.starts_with("&rlm;") {
            5
        } else {
            0
        };
        if length == 0 {
            kept.push_str(&rest[..1]);
        }
        cursor = at + length.max(1);
    }
    kept.push_str(&text[cursor..]);
    kept
}

#[derive(Serialize)]
struct CueText {
    text: String,
    readings: Vec<Reading>,
}

/// Keeps ruby as readings beside the text, including mixed bases such as 食べ物. Also says whether a zero-width
/// space or the like is there, even where the text is empty.
fn cue_text(input: &str) -> (CueText, bool) {
    let body = if input.contains('<') {
        without_fallbacks(input)
    } else {
        input.to_owned()
    };
    let mut text = String::with_capacity(body.len());
    let mut length = 0;
    let mut readings: Vec<Reading> = Vec::new();
    let mut add = |part: &str, reading: Option<&str>| {
        let part = plain(part);
        let offset = length;
        length += units(&part);
        text.push_str(&part);
        if let Some(reading) = reading.map(plain) {
            let reading = trim(&reading);
            if !part.is_empty() && !reading.is_empty() {
                readings.push(Reading {
                    offset,
                    surface: part,
                    reading: reading.into(),
                });
            }
        }
    };
    let mut cursor = 0;
    while let Some((start, inside)) = opening(&body, cursor, "ruby") {
        let Some((inside_end, end)) = closing(&body, inside, "ruby") else {
            break;
        };
        add(&body[cursor..start], None);
        let inner = &body[inside..inside_end];
        let mut last = 0;
        while let Some((base_end, reading_start)) = opening(inner, last, "rt") {
            let Some((reading_end, next)) = closing(inner, reading_start, "rt") else {
                break;
            };
            add(
                &inner[last..base_end],
                Some(&inner[reading_start..reading_end]),
            );
            last = next;
        }
        add(&inner[last..], None);
        cursor = end;
    }
    add(&body[cursor..], None);
    let left = units(&text[..text.len() - text.trim_start_matches(is_space).len()]);
    let shown = trim(&text);
    let right = left + units(shown);
    readings.retain_mut(|reading| {
        let fits = reading.offset >= left && reading.offset + units(&reading.surface) <= right;
        reading.offset = reading.offset.wrapping_sub(left);
        fits
    });
    (
        CueText {
            text: shown.to_owned(),
            readings,
        },
        !is_blank(&text),
    )
}

// Formats

fn srt(source: &str) -> Result<Vec<Entry>, &'static str> {
    let mut entries: Vec<Entry> = Vec::new();
    let mut times: Option<(Time, Time)> = None;
    let mut number = None;
    let mut previous = "";
    let mut body: Vec<&str> = Vec::new();
    let mut length = 0;
    for line in lines(source).map(Some).chain([None]) {
        let timed = line.is_some_and(|line| line.contains("-->"));
        if let Some(line) = line.filter(|line| !timed && !is_blank(line)) {
            if times.is_some() {
                length += units(line) + 1;
                if length > MAX_BODY {
                    return Err("size");
                }
                body.push(line);
            }
            previous = line;
            continue;
        }
        if let Some((start, end)) = times.take() {
            // Some files leave out the blank line, so the last line can be the next block's number.
            if timed && body.last().is_some_and(|last| last.parse::<i64>().is_ok()) {
                body.pop();
            }
            if entries.len() >= MAX_LINES {
                return Err("size");
            }
            entries.push(entry(start, end, number, entries.len(), &body));
        }
        body.clear();
        length = 0;
        if let Some(line) = line {
            if timed {
                number = trim(previous).parse().ok();
                times = line.split_once("-->").and_then(|(start, end)| {
                    let end = end.trim_start_matches(is_space).split(is_space).next()?;
                    Some((time(start)?, time(end)?))
                });
            }
            previous = line;
        }
    }
    Ok(entries)
}

fn entry(start: Time, end: Time, number: Option<i64>, ordinal: usize, body: &[&str]) -> Entry {
    let tagged = body.join("\n");
    let clean = without_positioning(&tagged);
    let (CueText { mut text, readings }, mut marked) = cue_text(&clean);
    // iOS once ended the block at a line of zero-width spaces, and made its IDs with the tags still in the text.
    let seen = body
        .iter()
        .position(|line| line.chars().all(|c| is_space(c) && c != '\u{85}'))
        .map(|count| body[..count].join("\n"));
    let original = seen.as_ref().unwrap_or(&tagged);
    let mut identity = (original != &clean)
        .then(|| cue_text(original).0.text)
        .filter(|identity| *identity != text);
    let tags_only = text.is_empty();
    if tags_only {
        let (all, tagged) = cue_text(&tagged);
        text = all.text;
        marked |= tagged;
        identity = None;
    }
    let timed = end.ms > start.ms;
    let counted = timed && !text.is_empty();
    Entry {
        counted,
        shown: counted && !tags_only,
        marked,
        start_ms: start.ms,
        end_ms: end.ms,
        start: start.seconds,
        end: end.seconds,
        text,
        readings,
        identity,
        number,
        ordinal,
    }
}

/// The columns named by a `Format:` line.
struct AssFields {
    count: usize,
    start: Option<usize>,
    end: Option<usize>,
    text: Option<usize>,
}

impl AssFields {
    fn new(format: &str) -> Self {
        let place = |name: &str| {
            format
                .split(',')
                .position(|field| trim(field).eq_ignore_ascii_case(name))
        };
        Self {
            count: format.split(',').count(),
            start: place("start"),
            end: place("end"),
            text: place("text"),
        }
    }
}

fn ass(source: &str) -> Result<Vec<Entry>, &'static str> {
    let mut fields = AssFields {
        count: 10,
        start: Some(1),
        end: Some(2),
        text: Some(9),
    };
    let mut events = false;
    let mut entries = Vec::new();
    let after = |line: &str, prefix: &str| {
        line.get(..prefix.len())
            .filter(|start| start.eq_ignore_ascii_case(prefix))
            .map(str::len)
    };
    for raw in lines(source) {
        // An invisible character at the end of the line is its text, if there is no other.
        let line = raw.trim_start_matches(is_space);
        if line.starts_with('[') {
            events = trim(line).eq_ignore_ascii_case("[events]");
        }
        if !events {
            continue;
        }
        if let Some(start) = after(line, "Format:") {
            fields = AssFields::new(&line[start..]);
            continue;
        }
        let Some(start) = after(line, "Dialogue:") else {
            continue;
        };
        // The text comes last and can hold commas of its own.
        let values: Vec<&str> = line[start..].splitn(fields.count, ',').collect();
        let value = |field: Option<usize>| values.get(field?).copied();
        let (Some(start), Some(end), Some(body)) =
            (value(fields.start), value(fields.end), value(fields.text))
        else {
            continue;
        };
        if values.len() != fields.count || is_drawing(body) {
            continue;
        }
        let (Some(start), Some(end)) = (time(start), time(end)) else {
            continue;
        };
        if entries.len() >= MAX_LINES {
            return Err("size");
        }
        // Not a line anyone reads, but it keeps its place in the file.
        let text = if units(raw) > MAX_BODY {
            String::new()
        } else {
            ass_text(body)
        };
        let timed = end.ms > start.ms;
        let shown = timed && !trim(&text).is_empty();
        entries.push(Entry {
            start_ms: start.ms,
            end_ms: end.ms,
            start: start.seconds,
            end: end.seconds,
            counted: shown,
            shown,
            marked: !text.split('\n').all(is_blank),
            text: trim(&text).to_owned(),
            readings: Vec::new(),
            identity: None,
            number: None,
            ordinal: entries.len(),
        });
    }
    Ok(entries)
}

/// `{\p1}` and its kind turn the text into the outline of a shape.
fn is_drawing(body: &str) -> bool {
    let mut open = false;
    for (at, byte) in body.bytes().enumerate() {
        match byte {
            b'{' => open = true,
            b'}' => open = false,
            b'\\' if open => {
                if let [b'p', b'1'..=b'9', ..] = body.as_bytes()[at + 1..] {
                    return true;
                }
            }
            _ => {}
        }
    }
    false
}

fn ass_text(body: &str) -> String {
    let body = without_spans(body, '{', '}', true);
    let mut text = String::with_capacity(body.len());
    let mut rest = &body[..];
    while let Some(at) = rest.find('\\') {
        text.push_str(&rest[..at]);
        let (length, character) = match rest.as_bytes().get(at + 1) {
            Some(b'N' | b'n') => (2, '\n'),
            Some(b'h') => (2, ' '),
            _ => (1, '\\'),
        };
        text.push(character);
        rest = &rest[at + length..];
    }
    text.push_str(rest);
    text
}

// Writing

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WriteInput {
    cues: Vec<CueInput>,
    /// The translations with the lines' numbers, or the Japanese text with its readings.
    translated: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CueInput {
    #[serde(default)]
    start_ms: i64,
    #[serde(default)]
    end_ms: i64,
    #[serde(default)]
    text: String,
    #[serde(default)]
    readings: Vec<ReadingInput>,
    translation: Option<String>,
    number: Option<u64>,
}

/// Saved readings can hold any offset.
#[derive(Deserialize)]
struct ReadingInput {
    offset: i64,
    surface: String,
    reading: String,
}

fn write(input: &WriteInput) -> String {
    let mut srt = String::new();
    for (index, cue) in input.cues.iter().enumerate() {
        let body = if input.translated {
            let translation = cue.translation.as_deref().unwrap_or("");
            lines(translation)
                .filter(|line| !is_blank(line))
                .collect::<Vec<_>>()
                .join("\n")
        } else {
            with_ruby(&without_blank_lines(cue))
        };
        if input.translated && body.is_empty() {
            continue;
        }
        if !srt.is_empty() {
            srt.push('\n');
        }
        let number = cue
            .number
            .filter(|_| input.translated)
            .unwrap_or(index as u64 + 1);
        srt.push_str(&format!(
            "{number}\n{}\n{body}\n",
            timing(cue.start_ms.max(0), cue.end_ms.max(0))
        ));
    }
    srt
}

/// The line as an SRT file can hold it: there, a blank line would end it.
fn without_blank_lines(cue: &CueInput) -> CueText {
    let mut readings: Vec<(usize, &ReadingInput)> = cue
        .readings
        .iter()
        .filter_map(|reading| Some((usize::try_from(reading.offset).ok()?, reading)))
        .collect();
    readings.sort_by_key(|(offset, _)| *offset);
    let mut readings = readings.into_iter().peekable();
    let mut kept: Vec<u16> = Vec::with_capacity(cue.text.len());
    let mut moved = Vec::new();
    let mut start = 0;
    for line in cue.text.split('\n') {
        let end = start + units(line);
        let blank = is_blank(line);
        if !blank && !kept.is_empty() {
            kept.push('\n' as u16);
        }
        while let Some((offset, reading)) = readings.next_if(|(offset, _)| *offset < end) {
            if !blank && offset >= start {
                moved.push((kept.len() + offset - start, reading));
            }
        }
        if !blank {
            kept.extend(line.encode_utf16());
        }
        start = end + 1;
    }
    let readings = moved
        .into_iter()
        .filter(|(offset, reading)| {
            let surface = reading.surface.encode_utf16();
            kept.get(*offset..).is_some_and(|rest| {
                surface.clone().count() <= rest.len() && surface.zip(rest).all(|(a, b)| a == *b)
            })
        })
        .map(|(offset, reading)| Reading {
            offset,
            surface: reading.surface.clone(),
            reading: reading.reading.clone(),
        })
        .collect();
    CueText {
        text: String::from_utf16_lossy(&kept),
        readings,
    }
}

fn with_ruby(cue: &CueText) -> String {
    let escape = |text: &str| {
        text.replace('&', "&amp;")
            .replace('<', "&lt;")
            .replace('>', "&gt;")
    };
    let text: Vec<u16> = cue.text.encode_utf16().collect();
    let part = |from: usize, to: usize| escape(&String::from_utf16_lossy(&text[from..to]));
    let mut body = String::with_capacity(cue.text.len());
    let mut cursor = 0;
    for Reading {
        offset,
        surface,
        reading,
    } in &cue.readings
    {
        let end = offset + units(surface);
        if *offset < cursor || surface.is_empty() {
            continue;
        }
        body.push_str(&part(cursor, *offset));
        body.push_str(&format!(
            "<ruby>{}<rt>{}</rt></ruby>",
            escape(surface),
            escape(reading)
        ));
        cursor = end;
    }
    body.push_str(&part(cursor, text.len()));
    body
}
