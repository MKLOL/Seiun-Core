# Seiun Core

The study logic shared by [Seiun for Android](https://github.com/MKLOL/Hoshi-Reader-Android) and
[Seiun for iPhone and iPad](https://github.com/MKLOL/Seiun-iOS), Japanese immersion apps for manga, books, video and
podcasts. Both apps include this repository as a Git submodule and are built from the same rules, so a word tap, a reading
streak or a sync conflict has the same result everywhere.

Code, package and class names still use the library's earlier name, Sui.

## What is inside

| Folder | What it does |
| --- | --- |
| [`review/`](review/) | Shared offline flashcard reviewer, FSRS-7 scheduler, Book Sync client and Anki migration tools. |
| `native/` | Dated streak goals and streak calculation in C++, with a C interface for Rust, Swift and JNI. |
| `src/` | Rust rules for reading statistics, sync and merging, for subtitle files and the names of videos, and the JSON entry point both readers call. |
| `swift-dictionary/` | The Swift side of dictionary lookup: which word a tap means, conjugations, names, and popup entries. |
| `android/java/` | The same tap rules in Java, plus dictionary downloads and checks of an update's identity and signature. |
| `apple/` | Swift helpers for downloads, streak goals and popup web views, and the shared popup scripts and styles. |
| `swift-dictionary/JapaneseBoundary.bin` | 65,536 weights that rank possible word boundaries. Both platforms use the same file. |
| `fixtures/`, `tests/` | Cases that every implementation has to pass. |

Three small rules stay in each app, and a case file keeps them equal. Sorting episodes needs the language rules of the device
(`fixtures/videos/episode-order.json`). Folding readings in brackets and finding the lines for the current moment run while a
video plays (`inline-readings.json` and `playback.json` in `fixtures/subtitles/`).

The apps own their storage, screens and platform code. The dictionary engine is
[hoshidicts](https://github.com/Manhhao/hoshidicts), a separate project.

## Anki field suggestions

Seiun for iOS and Android infer templates from whole field names. A deck name can
suggest a model for a fresh setup. Automatic setup requires a word in the first field.
For models with several fields, it also requires a possible answer. A second copy
of the word, a selection, a source, a frequency or a Lapis flag alone is insufficient.
Users can still fill recognized fields explicitly or keep their own mappings.
PPSSPP Duo uses the same field roles with its own Lapis rendering and media handling.
Each app owns the settings and decides when to apply a suggestion.

Edit the shared aliases in [tools/anki-fields.py](tools/anki-fields.py) and run
`python3 tools/anki-fields.py` to update both native tables. With Swift and a JDK on
your path, run `python3 tests/test_anki_fields.py` to check both clients against the same cases.

## Book Sync

Seiun for Android, Seiun for iPhone and iPad, and PPSSPP Duo consume this repository at a pinned revision.
The reader apps call the same Rust request, range and merge rules. Each platform keeps its native scheduling and storage.

- **Android** uses [BookSyncHttp](android/java/moe/sui/booksync/BookSyncHttp.java) for request setup, guarded streams and response validation. Duo uses the Java clients for Sec files, multipart saves, bookmarks, key-value records and signed updates. Large downloads live in a private directory per revision. Only the completed file gets the target name.
- **Seiun Android** also compiles [android/kotlin](android/kotlin/moe/sui/booksync) with Kotlin serialization and coroutines. The app supplies the Rust bridge, origin policy and atomic checkpoint storage to `BookSyncRuntime`. Archive parts, catalog paging, podcast transfers, statistics exchange and usage sync live here.
- **iPhone and iPad** use the [Swift client](apple/BookSync) with URLSession, background restoration, split archives, podcasts and statistics. Supply the same background session identifier on relaunch to recover outstanding tasks.

Apps own account selection, consent, token storage, local databases, scheduling and UI. Keep the existing remote keys, hashes and checkpoint formats when changing transports. Anonymous reporting stays behind the app's consent check.

Deploy the Book Sync server before upgrading Seiun readers. A compatible server returns `Book-Sync-Conditional-Put: 1` on `GET /v1/kv`. Daily and monthly usage logs use `If-None-Match: *` for creation and `If-Match` with the version read for replacement. After HTTP 412, merge the latest history and retry up to two more times. Keep existing event lines byte for byte so a different append order or gzip encoder never creates a second copy. Older servers can ignore the conditions and older clients can still overwrite changes. Upgrade all writers sharing a device ID for conflict protection.

Run `swift test` for the Apple fixtures. On Android, include `tests/book-sync/kotlin` in the host test source set and run the reader's sync tests. For Java use the Duo host suite, which builds [BookSyncHttpTest](tests/book-sync/BookSyncHttpTest.java) against org.json and tests the consumer adapters. The fixtures use fake responses or local servers.

## Shared Study contract

The two mobile reviewers pass each Book Sync read, listing and write to `sync.study-access` in
[`src/sync.rs`](src/sync.rs). It checks the operation, key, cursor and event envelope and returns the maximum body
size in bytes. The native adapters own the connection and send the original event bytes so an exact retry
can confirm a lost receipt. The protocol never needs an account token in the web view or in the rule.

Change [the contract examples](fixtures/study/bridge.json) with the rule. Rust, the Android bridge,
the private iOS bridge and the standalone Python host run these cases. The Python host works without a Rust install.
Card creation, receipts and the durable outbox stay native and work without opening the reviewer.

When changing the web reviewer, run `npm ci`, `npm run build`, `npm test`, `npm run check:bundle` and
`python3 -m unittest discover -s test` from `review/`. Commit the generated page with its sources.
The bundle check compares a fresh build without rewriting the pinned page. Android packages it directly.
Xcode generates a Swift source in the target's build directory. Only private builds compile the page.

## Use it

Add the repository as a submodule and pin a commit:

```bash
git submodule add https://github.com/MKLOL/Seiun-Core.git shared/seiun-core
```

- **Rust:** depend on the package by path.
- **Swift:** add the package in `Package.swift`. For dictionary taps, compile `swift-dictionary/` into the app next to the
  hoshidicts binding and copy `JapaneseBoundary.bin` into the app bundle.
- **Android:** add `android/java` as a source folder and package `JapaneseBoundary.bin` at the root of the assets.

For a tap, call `lookupTapAsync` with a short prefix from `JapaneseTap.context` and the text from the tap onwards. Use the
first result's matched text for the highlight. Typed searches and links inside dictionaries use an ordinary lookup.

## Change it

1. Change the rule and its test here, in every language that implements it.
2. Run the tests:

   ```bash
   cargo test --locked
   swift test
   swift test -Xswiftc -DSEIUN_PRIVATE_STUDY
   python3 tests/test_consumer_updates.py
   python3 tests/test_tap_tools.py
   ```

   See [the tap cases](tests/tap-ranking) for the Java and Swift comparison, and
   [the replay tools](tools/tap-boundaries) for measuring a new set of weights.
3. Push the commit, then update the pinned commit in each app. `tools/update-consumers.py` can do this for several
   checkouts at once.

After committing both app pins, run the following from the Core checkout at the intended revision.

```bash
python3 tools/update-consumers.py --verify-pins /path/to/seiun-android /path/to/seiun-ios
```

This offline check compares each committed pin, staged pin and local checkout with the target commit.
Use `--check` separately when checking whether an update can be applied.

## Streak history

A goal edit takes effect on the current study-day label calculated by the app, including its reset hour. On the first edit the library saves the previously configured minimum as the baseline for older activity. A day's threshold stays effective until the next dated edit. Synced histories merge by date and edit time, with deterministic tie breaking. Legacy clients can continue reading the current numeric minimum. Older builds that only stored one minimum cannot reconstruct changes made before the dated history existed.

## License

GNU General Public License v3.0. See [LICENSE](LICENSE). Files adapted from GPL-2.0-or-later code say so at the top.
