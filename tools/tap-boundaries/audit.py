# SPDX-License-Identifier: GPL-2.0-or-later
"""Keep answer processing in a separate process from the production selector."""
import argparse
import re
import unicodedata
from collections import Counter
from itertools import groupby, zip_longest
from pathlib import Path


def groups(prefix):
    with open(prefix + ".ref", encoding="utf-8") as reference, open(prefix + ".raw", encoding="utf-8") as inputs:
        def aligned():
            for answer, raw in zip_longest(reference, inputs):
                if answer is None or raw is None:
                    raise ValueError("Different number of raw examples and labels")
                fields = answer.rstrip("\n").split("\t")
                if len(fields) != 13 or raw.rstrip("\n").split("\t")[1:] != [fields[3]] or fields[11] != "0":
                    raise ValueError("Expected a matching no-hint reference row")
                yield fields
        for _, rows in groupby(aligned(), key=lambda row: row[1]):
            yield list(rows)


def accepted(row, word, trace, words):
    if not word or not row[3].startswith(word):
        return False
    if word == row[4]:
        return True
    if not trace:
        return False
    cursor = int(row[2])
    end = cursor + len(word)
    while cursor < end and cursor in words:
        cursor += len(words[cursor])
    return cursor == end


def labels():
    for corpus in ("games", "manga"):
        prefix = "train/" + corpus
        with open(prefix + ".label", "w", encoding="utf-8") as out:
            for line in groups(prefix):
                words = {int(row[2]): row[4] for row in line}
                for row in line:
                    # Preserve genuine joins, even when a lesson lists the stem separately.
                    keep = row[9] and accepted(row, row[7], row[9], words)
                    print(0 if keep else len(row[4].encode("utf-16-le")) // 2, file=out)


KANA_RUN = re.compile("[ぁ-ゖァ-ヺーｦ-ﾝ\u3099\u309aﾞﾟ]+")


def kana_query(text):
    return KANA_RUN.sub(lambda m: unicodedata.normalize("NFKC", m.group()), text)


def check_result(scan, baseline, raw, word, term, trace, reason, hint):
    if hint != "0" or reason == "study" or not scan.startswith(word):
        raise ValueError("Dictionary or replay mismatch")
    # Older reference files have an empty native field for literal half-width
    # misses. Only accept a newly found prefix if it maps to that same source.
    if raw != baseline and (baseline or not raw or kana_query(scan) == scan
                            or not kana_query(scan).startswith(raw)):
        raise ValueError("Dictionary or replay mismatch")
    if reason == "name":
        if not (term == word and not trace and len(word) > len(raw)):
            raise ValueError("Expected a distinct, literal proper name")
    elif len(word) > len(raw) and not (term and trace) and kana_query(word) != raw:
        raise ValueError("Extension lacks a dictionary headword or explanation")


def score(prefix):
    if Path(prefix + ".missing").stat().st_size:
        raise ValueError("Missing dictionary results")
    stats = {"before": Counter(), "after": Counter()}
    with open(prefix + ".out", encoding="utf-8") as output:
        for line in groups(prefix):
            words = {int(row[2]): row[4] for row in line}
            next_tap = dict.fromkeys(stats, 0)
            complete = dict.fromkeys(stats, True)
            for row in line:
                raw, word, term, trace, reason, hint, _ = next(output).rstrip("\n").split("\t")
                check_result(row[3], row[6], raw, word, term, trace, reason, hint)
                for side, match, analysis in (("before", row[7], row[9]), ("after", word, trace)):
                    pos = int(row[2])
                    ok = accepted(row, match, analysis, words)
                    complete[side] &= ok
                    counts = stats[side]
                    counts["starts"] += 1
                    counts["exact"] += match == row[4]
                    counts["explained_or_exact"] += ok
                    if pos >= next_tap[side]:
                        counts["taps"] += 1
                        counts["successful"] += ok
                        counts["short"] += 0 < len(match) < len(row[4])
                        if ok:
                            next_tap[side] = pos + len(match)
            for side, valid in complete.items():
                stats[side]["lines"] += 1
                stats[side]["whole_lines"] += valid
        if next(output, None) is not None:
            raise ValueError("Extra predictions")
    for key, c in stats.items():
        print(prefix, key, dict(c), "walk %.3f%%, clip %.3f%%, exact %.3f%%" % (
            100 * c["successful"] / c["taps"], 100 * c["short"] / c["taps"],
            100 * c["exact"] / c["starts"]))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["labels", "score"])
    parser.add_argument("prefix", nargs="*")
    args = parser.parse_args()
    if args.mode == "labels":
        labels()
    elif args.prefix:
        for name in args.prefix:
            score(name)
    else:
        parser.error("score requires corpus prefixes")
