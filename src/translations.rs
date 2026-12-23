//! Matches a translated SRT to the lines of its Japanese file by number and exact time. Files that the apps
//! write number the lines in playback order. A translator's file can keep the order or the numbers of the
//! Japanese file instead.

use crate::subtitles::{
    Entry, MAX_BODY, MAX_LINES, is_blank, is_space, lines, playback_order, trim, units,
};
use std::collections::{HashMap, HashSet};

pub(crate) struct Block<'a> {
    number: i64,
    timing: &'a str,
    body: String,
}

/// The reason, and the number of the block it is about.
pub(crate) type Refused = (&'static str, Option<i64>);

pub(crate) fn blocks(text: &str) -> Result<Vec<Block<'_>>, Refused> {
    let mut blocks: Vec<Block> = Vec::new();
    let mut seen = HashSet::new();
    let mut block: Vec<&str> = Vec::new();
    let mut length = 0;
    for line in lines(text).chain([""]) {
        if !is_blank(line) {
            length += units(line) + 1;
            if length > MAX_BODY {
                return Err(("size", None));
            }
            block.push(line);
            continue;
        }
        length = 0;
        let Some((&first, rest)) = block.split_first() else {
            continue;
        };
        // A file can start with spaces before its first number.
        let first = if blocks.is_empty() {
            first.trim_start_matches(is_space)
        } else {
            first
        };
        let Ok(number) = first.parse::<i64>() else {
            return Err(("block", None));
        };
        let Some((&timing, body)) = rest.split_first() else {
            return Err(("block", Some(number)));
        };
        if blocks.len() >= MAX_LINES {
            return Err(("size", None));
        }
        if !seen.insert(number) {
            return Err(("duplicate", Some(number)));
        }
        let body = body.join("\n");
        if body.contains("-->") || body.contains("```") {
            return Err(("text", Some(number)));
        }
        blocks.push(Block {
            number,
            timing,
            body,
        });
        block.clear();
    }
    if blocks.iter().all(|block| block.body.is_empty()) {
        return Err(("empty", None));
    }
    Ok(blocks)
}

/// One numbering must fit the whole file, never a different one per block.
pub(crate) fn matched(
    blocks: &[Block],
    entries: &[Entry],
    playback: &[usize],
    imported: bool,
) -> Result<HashMap<usize, String>, Refused> {
    let place = |order: &[usize], number: i64| {
        usize::try_from(number)
            .ok()
            .and_then(|number| order.get(number.checked_sub(1)?).copied())
    };
    let in_file: Vec<usize> = (0..entries.len())
        .filter(|index| entries[*index].counted)
        .collect();
    // A file that starts at 0, or holds blank or zero-length lines, counts differently from the lines shown
    // here. Numbers that repeat or run backwards cannot identify a line.
    let increasing = entries.iter().all(|entry| entry.number.is_some())
        && entries
            .windows(2)
            .all(|pair| pair[0].number < pair[1].number);
    let own: HashMap<i64, usize> = if increasing {
        entries
            .iter()
            .enumerate()
            .filter_map(|(index, entry)| Some((entry.number?, index)))
            .collect()
    } else {
        HashMap::new()
    };
    let mut fits: Vec<Vec<usize>> = Vec::new();
    let mut refusal: Option<(usize, Refused)> = None;
    let mut attempt =
        |numbering: &dyn Fn(i64) -> Option<usize>| match fit(blocks, entries, numbering) {
            Ok(lines) => fits.push(lines),
            // The numbering that got furthest explains best what is wrong.
            Err(failure) if refusal.is_none_or(|earlier| earlier.0 <= failure.0) => {
                refusal = Some(failure)
            }
            Err(_) => {}
        };
    attempt(&|number| place(playback, number));
    attempt(&|number| place(&in_file, number));
    if !own.is_empty() {
        attempt(&|number| own.get(&number).copied());
    }
    if !imported
        && entries
            .iter()
            .any(|entry| entry.counted != entry.counted_once())
    {
        let playback = playback_order(entries, |entry| entry.counted_once());
        attempt(&|number| place(&playback, number));
        // A file the person chose was saved with the numbers it came with.
        let in_file: Vec<usize> = (0..entries.len())
            .filter(|index| entries[*index].counted_once())
            .collect();
        attempt(&|number| place(&in_file, number));
    }
    let Some(lines) = fits.first() else {
        return Err(refusal.map_or(("empty", None), |(_, reason)| reason));
    };
    if imported {
        // Lines shown together share their timestamps, so a few of them can fit two numberings. The wrong
        // line is worse than asking for the rest of the file.
        let differs = |at: &usize| fits.iter().any(|other| other[*at] != lines[*at]);
        if let Some(at) = (0..blocks.len()).find(differs) {
            return Err(("ambiguous", Some(blocks[at].number)));
        }
        if !lines.iter().any(|index| entries[*index].shown) {
            return Err(("empty", None));
        }
    }
    let text = |block: &Block| {
        Some(trim(&block.body))
            .filter(|text| !text.is_empty())
            .map(str::to_owned)
    };
    Ok(lines
        .iter()
        .zip(blocks)
        .filter_map(|(index, block)| Some((*index, text(block)?)))
        .collect())
}

fn fit(
    blocks: &[Block],
    entries: &[Entry],
    numbering: &dyn Fn(i64) -> Option<usize>,
) -> Result<Vec<usize>, (usize, Refused)> {
    let mut lines = Vec::with_capacity(blocks.len());
    for (at, block) in blocks.iter().enumerate() {
        let refused = |reason| Err((at, (reason, Some(block.number))));
        let Some(index) = numbering(block.number) else {
            return refused("number");
        };
        let entry = &entries[index];
        if entry.timing() != block.timing {
            return refused("timing");
        }
        // Only a line that is never shown may be left blank. One without text has nothing to translate.
        if if block.body.is_empty() {
            entry.shown
        } else {
            entry.text.is_empty() && !entry.marked
        } {
            return refused("text");
        }
        lines.push(index);
    }
    Ok(lines)
}
