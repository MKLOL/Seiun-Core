# Replaying dictionary taps without Study

The shared asset `JapaneseBoundary.bin` holds 65,536 signed byte coefficients.
The input features are local kana, script classes, prefix lengths and native
dictionary flags. Kanji share a class. The binary contains no text, title IDs,
translation rows, word lists or dictionaries. Inference uses integer addition.
Statistical scoring chooses among existing hits and leaves native inflections alone. A separate rule can reject a kana-folded verb that crosses from a literal particle into katakana.
The grammar rules can extend a span and supply the accompanying analysis.

## Reproducing the audit

Use an empty working directory outside the checkout. Set `T` to this tools
directory and `D` to the directory containing `JapaneseTap.java`. Use JDK 17
or newer. Build `native.cpp` against the same HoshiDicts version as the reader,
including its headers, objects and zstd. Its input is one scan per line.
Supply a JMdict path as argument one. For the manga configuration also supply
a Jiten path as argument two to enable the 16-result limit (64 for
scans starting with したい or しよう, including auxiliary probes).
The standalone tests in [tests/tap-ranking](../../tests/tap-ranking)
exercise both implementations with the same native candidate lists.

Keep the local corpus and answer files outside source control. For each of
`train`, `dev`, `test` and `fresh` create `games.raw` and `manga.raw`. Each line
has two tab-separated fields, up to three UTF-16 units of preceding text and
the raw scan from the tap, limited to 16 code points at punctuation and spaces.
Generate `games.hits.0` by sending its distinct scans to the native helper.
Do the same for manga. Files can be sharded across suffixes 0 to 9.

Keep a separate `.ref` for each corpus in the v84 no-Study replay format.
The tab-separated fields in order are source, line hash, code point offset,
scan, target surface, target reading, native surface, v84 surface, v84 headword,
v84 trace, decision, zero for hints and original headword. Group rows by line
and sort by offset within each line. Use only aligned starts. Do not drop names.

For this version the source split reserves Sakura Wars and Tokimeki Memorial,
Doraemon, Flying Witch and Spy Family. Drop duplicates of those lines from the
other titles. Hash normalized lines using SHA-256, with whitespace collapsed
to single spaces in games and removed in manga. Reserve first hex digits 0–1
for development and 2–3 for an additional check, then fit on 4–f. Training
retains the original corpus order. Keep identical lines in a single split.

```sh
javac --release 17 -d classes "$D"/Japanese{Tap,Boundary,SpokenForms,GrammarForms,Endings,Names}.java "$T"/{Replay,Train,Benchmark}.java
python3 "$T/audit.py" labels
java -Xmx1400m -cp classes moe.sui.dictionary.Train
java -Xmx1100m -cp classes moe.sui.dictionary.Replay test/games model.bin
python3 "$T/audit.py" score test/games
```

Use Bash or Zsh for the brace expansions. To evaluate a shipped model, skip
the label generation and fitting and pass the shipped file directly to Replay.
Replay accepts only the two raw fields and native results. It stops if extra
dictionary probes are missing. Feed `test/games.missing` to the same native
helper, write a new hits shard and rerun until complete. Repeat for manga
and other evaluation prefixes. Scoring reads the answers after prediction.

### Comparing v86 with v85

For a v85 baseline keep the same row format, with the v85 prediction in
columns 8–13. Use the unchanged model. No new training is needed. In this
round manga from the reserved titles with hashes beginning in 0 or 1 was
used for diagnosis after the first run. Separate those rows before quoting
an unseen-line score. Compare the title split separately from the extra
lines with hashes beginning in 2 or 3 from the other titles.

The rankers extend a name with a suffix only when the longest native match
includes a personal name. Accepted tags are `surname`, `given` and `person`,
plus `fem` and `masc` in JMnedict. Kanji spellings must match. The rankers
also check the text after the suffix to avoid splitting words such as
さんぽ. Keep all name positions when scoring. For a like-for-like comparison with v86, use
the older resolver's no-names predictions. The historical `name`
decision is supported only for reading legacy results.

Regenerate the dictionary shards with the current `native.cpp` before
measuring. Each result has `surface|term|flags|trace` fields. B, I and N
denote a verb, an i-adjective or a name, and A and V denote a na-adjective
or a verbal noun. Old A/V-only shards lack the other part-of-speech flags,
so they cannot exercise the new suffix guards.

To measure just the resolver, with prepared native hits in memory, run

```sh
java -Xmx1100m -cp classes moe.sui.dictionary.Benchmark test/games model.bin
java -Xmx1100m -cp classes moe.sui.dictionary.Benchmark test/manga model.bin
```

The benchmark warms up, prints five passes of p50, p95, p99 and extra
query counts, and fails if a tap needs more than one extra query. Time
the actual popup separately with LookupPresentationTest and its
`--pixel-soak` mode. No host ranking measurement includes WebView latency.

The v85 and v86 asset SHA-256 is
`814cb6135cce85b25899fb3d269759fd8729b423597e95f84b10007c09ed785c`.
During the v85 audit the clean rebuild reproduced all four prediction files
byte for byte. Check word-by-word progression, exact rows and early stops
separately. The vocabulary labels may split a single inflection across rows.
A longer match needs a form analysis and consecutive complete rows to count.
A miss counts once and resumes at the next reference start. These checks
measure boundaries, and cannot determine whether every definition is correct.
