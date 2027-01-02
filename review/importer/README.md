# Offline desktop Anki import

Use the Mac Anki 26.11 Python, bundled protobuf definitions and native card renderer. With one profile, run from this directory.

```sh
./anki-python -m unittest test_export_anki
./anki-python export_anki.py "$HOME/private-seiun-export"
```

Specify `--source /path/to/collection.anki2` if more than one profile exists. Let desktop sync finish first. The destination must be new and private. Keep it outside a repository, Dropbox or iCloud. The exporter reads the original database and WAL as bytes. SQLite runs only on private copies. It never connects to AnkiWeb, opens the original with Anki, or plays a sound.

- `snapshot.anki2` includes all original schema data, review logs, note types, templates, scheduler settings and tombstones. Preserve it together with **all** originals in `collection.media`. The export indexes media without duplicating a large directory.
- `media.json` records every file with size and SHA-256. `references.json` lists the subset detected in active fields, rendered cards and styles. Check hashes again while transferring.
- `collection.json` contains static cards, original fields as untrusted data, schedule and learning history. Native template expansion resolves cloze and furigana. The static export handles the installed templates' word ruby, translation and summary logic. Arbitrary template JavaScript is never executed. Sanitize rendered content and restrict network access in the client. Do not render raw fields as trusted HTML.
- The private `report.json` contains aggregate counts and hashes. If a required file is absent, the command exits unsuccessfully and lists missing filenames in `missing.json`. Use only output from a successful run. `source-state.json` records the database and WAL file stamps for freshness checks.
- The active history excludes filtered previews and manual edits and starts after the last reset. The raw database preserves those exclusions and history for deleted cards. Existing due dates are based on the local Anki day and cutoff. The scheduler migration is a separate step.

## Adding more cards later

Keep the original published pack, including its `optimized-index.json`. After exporting and optimizing the updated collection, pass that pack to the packer when creating a new output directory.

```sh
python3 pack.py OPTIMIZED EXPORT MEDIA NEW_PACK --baseline PUBLISHED_PACK
```

When reusing the existing pack directory, the packer selects it as the baseline automatically. The packer keeps existing decks on their original FSRS models even if a later fit selects different weights. It reuses previous media chunks and checks existing cards, schedules, deck options and media before updating the manifest. On a later study day, daily counts may reset to zero. Any other change to an existing schedule requires reconciliation.

Run `book_sync.py` with `--extend` to stage the additions. Staging uploads the immutable chunks. Use `--extend --publish` to activate the checked manifest, then run `verify.py` against the new pack and export.
