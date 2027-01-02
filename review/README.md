# Seiun Study

The reviewer ships as one self-contained page. Android loads it in a WebView. Seiun Mac and private iOS builds embed the same page in WKWebView. The public iOS build excludes the reviewer. Each app keeps credentials and media capture native. Core owns the card format, scoped Book Sync operations, review UI, scheduling, offline cache and import tools.

## Run or build

Open `Open Seiun Study.command` on a Mac with Python 3 and a configured Book Sync token at `~/.hoshi-token`. The launcher uses a local server bound to 127.0.0.1 and a private browser session cookie. Keep that process open while reviewing. Use the same browser profile for offline access. The first launch needs a connection.

In Study, tap **Sync**. Wait for **Ready offline** before disconnecting. Only active card media, the deck font and the collection index are cached. Interrupted downloads resume by hash. Ratings, bury, suspend, display settings and undo are recorded in IndexedDB before advancing. Keep the app data until the outbox has synced. Open Study again after reconnecting or use **Sync** to retry. Use the same account and profile throughout. The duplicate policy must be confirmed online.

Use Node 22 or newer to rebuild. Commit the resulting `dist/study.html` with source changes. The apps consume the pinned file directly so a device build does not need npm. Dependency licenses are included in the page.

```sh
npm ci
npm test
npm run build
node test/browser.mjs
node test/playback.mjs
node --test test/interactions.mjs
python3 -m unittest discover -s test
(cd importer && ./anki-python -m unittest test_export_anki)
```

The browser suite uses a muted Chrome with intercepted HTTP and no external account. Pass a local pack directory to `node test/browser.mjs` for an offline restart and media check. `node test/check-import.mjs /path/to/pack` checks every question and answer and prints only aggregate counts.

## Reviewing

Decks shows what is ready now and how many answers you have given today, including repeated learning steps. Parent totals already include their children. Last sync is the most recent completed data sync on this device. Ready offline refers separately to local media. If sending a review fails, the pending count stays visible until Book Sync confirms delivery. A rejected item stays on the device while other items continue syncing.

Open Settings during a review and go back to the same side of the card. If another device has already graded it, Seiun returns to the deck instead. Browse remembers your search and position when you inspect a result. Use Suspended to find and restore hidden cards. Android system Back and Escape unwind the active screen before leaving Study.

Select a deck to set how new cards mix with reviews or to unbury cards before rollover. Imported decks carry their own order, daily limits, learning steps and sibling rules. For imports made before order was recorded, a multi-deck collection starts with new cards after reviews in the mining deck and mixed elsewhere. Change this on the deck screen. The underlined counter identifies the current queue.

Space or Enter reveals the answer, then selects Good. Once the answer is visible, 1 through 4 grade Again, Hard, Good or Easy. Use R or F5 to replay, minus to bury, @ to suspend and U or Cmd/Ctrl-Z to undo. Keyboard shortcuts respect focused controls. A less-than sign on a learning interval means the card can appear sooner when the queue runs out.

Seiun uses FSRS-7. Intervals, learning delays and the order of individual cards tied on a due date can differ from Anki. Replay follows the imported audio order when using the original front. The simplified word front stays silent.

## How sync works

* The host supplies an opaque account ID, bounded reads, listings and restricted writes. See `src/store.js`, [Android](../android/kotlin/moe/sui/booksync/StudySync.kt), [Apple](../apple/Study/StudySync.swift), [games](../android/java/moe/sui/anki/StudyNote.java) and [desktop](desktop.py). The page never handles bearer tokens. Use an isolated origin and block navigation.
* In the user's `study/v1/` namespace, `manifest` activates verified content-addressed `data/` blocks. `known` indexes imported words. `notes/` stores new cards with compressed attachments. The normal ID is SHA-256 of the trimmed NFC expression. When `duplicates` is true, another copy gets its own ID. Bind retries to the original ID.
* The immutable `events/` log contains UUID-keyed actions. Ratings name the preceding accepted rating. Concurrent grades of one presentation count once. If devices branch offline, keep the longest sequence of dependent answers and break ties by the earliest answer. Undo cannot invalidate a later accepted grade. The server modification cursor overlaps the last minute, and a full listing runs periodically. The client verifies checksums before advancing a cursor.
* The scheduler uses the FSRS-7 model in [ts-fsrs](https://github.com/open-spaced-repetition/ts-fsrs) with fractional elapsed days, deterministic interval fuzz, deck retention, daily limits, rollover and learning steps. Day-based intervals become due at the local rollover on the saved date. Older packs lack the timezone and use the calendar date nearest the stored rollover. Short learning steps keep their exact due time. The importer replays study history after the last reset, preserving the original due dates. It estimates memory only for a learned card without usable history. Optional fitting uses an earlier training window and a chronological holdout.
* Imported templates are rendered statically in the Anki runtime. The reviewer sanitizes the result and resolves images and recordings locally. Template scripts and external resources do not run. The default front shows the word with readings. Study settings can hide readings, add the example or restore the imported front.

## One-time Anki transfer

See the [exporter's instructions](importer/README.md) first. Keep the Anki collection, the export and every derived pack outside version control in a private directory. Back up the originals separately. This is a migration. Later Seiun reviews sync through Book Sync and do not update AnkiWeb.

With Python 3.10+, Pillow, FFmpeg and the dependencies above, use private paths for the export, media source, work area and pack. Model fitting is optional. The library file must contain the verified target library ID. Staging sends the data blocks to the server. Publishing activates the manifest.

```sh
python3 importer/optimize.py "$MEDIA" "$WORK"
node importer/fit.mjs "$EXPORT/collection.json" "$WORK/weights.json"
python3 importer/pack.py "$WORK" "$EXPORT" "$MEDIA" "$PACK"
python3 book_sync.py "$PACK" --library "$LIBRARY"
python3 book_sync.py "$PACK" --library "$LIBRARY" --publish
python3 importer/verify.py "$PACK" "$EXPORT" --library "$LIBRARY"
```

If the temporary pack was cleaned up, run `python3 book_sync.py "$PREVIOUS_PACK" --library "$LIBRARY" --restore-baseline` to download the verified media and index to a new private directory. This only reads the account. It does not create a second Anki backup.

For an older pack that predates calendar due dates, use the original export time zone when extending it. The importer checks that each new date matches the existing rollover timestamp. Old typed-answer cards that still contain literal markers need reconciliation before a new rendering can replace them. An extension never rewrites existing study content.

For additions only, reuse the earlier pack or pass `--baseline "$PREVIOUS_PACK"` to the packer. Add `--extend` to both upload commands. Existing IDs, content, schedules, media and deck options must match. If the source changed an existing card, reconcile before importing. Keep all derived material private.
