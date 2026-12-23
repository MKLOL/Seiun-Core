# Japanese tap regression tests

Run from the core checkout with Python 3.10+ and JDK 17+. Select a mode explicitly. Use the JVM-only option for Android host tests.

```sh
python3 tests/tap-ranking/run.py --jvm-only
```

To test Swift against the same cases on macOS, first build the macOS Debug target of an app that
links the Swift resolver, in its `build/DD` directory. The runner uses the CHoshiDicts and zstd
objects and the Swift package headers from that build. It needs no dictionaries or reader data.

```sh
python3 tests/tap-ranking/run.py --viewer /path/to/app
```

Both runners load the actual boundary model. A fixture contains a scan,
the ordered native hits and optionally left context, a Study hint, a scan limit, or
results of auxiliary queries. A hit contains its matched text, dictionary
headword, optional transform steps separated by `~`, optional definition tags,
and optional native rules. Add `JMnedict` to the tags to simulate its glossary.
Rules are supplied separately so the test can distinguish POS tags from
deinflection metadata.
The expected array checks matched text, headword and every transform
step in the first result. Include the empty third field for plain words.
The ambiguous particle and adjective tests intentionally
fill all 16 slots so that a correct result needs another dictionary query.

The context pair for はいい人 checks an actual statistical split after 彼
and the intact sentence-initial はい. Both adapters also reject a single-byte
change to the real model. The expected matched text is compared byte for byte,
including original combining marks and half-width kana. Both runners also
check native query bytes against Python normalization for 84 composable
kana and half-width voicing pairs. Surrounding symbols and digits must stay
unchanged.

For corpus measurements and timing, see the
[offline replay guide](../../tools/tap-boundaries).
