from contextlib import closing
from datetime import date, datetime
from pathlib import Path
import sqlite3
import tempfile
import unittest
from types import SimpleNamespace
from anki import lang
from anki.collection import Collection
from anki.sound import SoundOrVideoTag, TTSTag
from export_anki import Media, history, private_db, render, snapshot, static_html, timing, typed_answers


class ImportTests(unittest.TestCase):
    def test_type_answers_are_rendered_and_sanitized(self):
        with tempfile.TemporaryDirectory() as parent:
            path = Path(parent) / "synthetic.anki2"
            lang.set_lang("en_US")
            col = Collection(str(path))
            try:
                basic = col.models.by_name("Basic (type in the answer)")
                note = col.new_note(basic)
                note["Front"], note["Back"] = "食べる", "to eat"
                col.add_note(note, 1)
                self.assertIn("[[type:Back]]", note.cards()[0].render_output().answer_text)
                cloze = col.models.by_name("Cloze")
                cloze["tmpls"][0].update(qfmt="{{cloze:Text}} {{type:nc:cloze:Text}}",
                                         afmt="{{FrontSide}}<hr id=answer>{{type:nc:cloze:Text}}")
                col.models.update_dict(cloze)
                fill = col.new_note(cloze)
                fill["Text"] = "See {{c1::one::number}}, {{c2::two}}, {{c1::three}}"
                col.add_note(fill, 1)
                copy = Path(parent) / "copy.anki2"
                snapshot(path, copy)
                with closing(private_db(copy)) as db:
                    cards = render(db, col, Media(set()))["cards"]
                self.assertEqual(len(cards), 3)
                for card in cards:
                    self.assertNotIn("[[type:", card["front"] + card["back"])
                    if card["noteId"] == str(note.id):
                        self.assertEqual(card["front"].strip(), "食べる")
                        expected = "to eat"
                    else:
                        expected = ("one, three", "two")[card["ordinal"]]
                    self.assertTrue(card["back"].endswith(expected))
                    self.assertEqual(card["meaning"], expected)
            finally:
                col.close()

    def test_type_answer_variants_and_errors(self):
        marker = "[[type:nc:Back]]"
        fields = {"Back": "<b>café</b><script>bad()</script>"}
        front, back, _ = typed_answers("question " + marker, marker, fields, 0, None)
        self.assertEqual("question", front.strip())
        self.assertEqual("<b>café</b>", static_html(back, Media(set())))
        for invalid in ("[[type:unknown:Back]]", "[[type:Missing]]", "[[type:Empty]]"):
            with self.assertRaisesRegex(ValueError, "type-in"):
                typed_answers("question", invalid, fields | {"Empty": ""}, 0, None)

    def test_snapshot_expired_burials_use_anki_restored_queue(self):
        with tempfile.TemporaryDirectory() as parent:
            path = Path(parent) / "synthetic.anki2"
            lang.set_lang("en_US")
            col = Collection(str(path))
            try:
                for state, queue in ((0, -2), (2, -3), (3, -2), (2, -1)):
                    note = col.new_note(col.models.current())
                    note["Front"], note["Back"] = str(state), "answer"
                    col.add_note(note, 1)
                    col.db.execute("update cards set type=?, queue=?, due=7 where nid=?", state, queue, note.id)
                col.db.execute("update col set crt=crt-86400")
            finally:
                col.close()
            raw, scratch = Path(parent) / "raw.anki2", Path(parent) / "scratch.anki2"
            snapshot(path, raw)
            snapshot(path, scratch)
            with closing(private_db(raw)) as db, closing(Collection(str(scratch))) as col:
                cards = render(db, col, Media(set()))["cards"]
                self.assertEqual(db.execute("select count(*) from cards where queue in (-2,-3)").fetchone()[0], 3)
            self.assertEqual(sorted(c["ankiQueue"] for c in cards), [-1, 0, 2, 3])
            self.assertTrue(all(c["buried"] is None for c in cards))
            self.assertEqual(sum(c["suspended"] for c in cards), 1)

    def test_snapshot_includes_committed_wal_without_touching_source(self):
        with tempfile.TemporaryDirectory() as temp:
            source = Path(temp) / "source.anki2"
            dest = Path(temp) / "snapshot.anki2"
            db = sqlite3.connect(source)
            db.execute("pragma journal_mode=wal")
            db.execute("create table notes(id)")
            db.execute("insert into notes values (1)")
            db.commit()
            db.execute("insert into notes values (2)")
            old = {x.name: x.read_bytes() for x in source.parent.iterdir()}
            snapshot(source, dest)
            for name, content in old.items():
                self.assertEqual(content, source.with_name(name).read_bytes())
            db.close()
            check = private_db(dest)
            self.assertEqual([1], [r[0] for r in check.execute("select * from notes")])
            check.close()

    def test_reset_and_preview_are_not_learning(self):
        events = history([(1, 100, 3, 0, 2100, -600), (1, 200, 0, 4, 0, 0),
                          (1, 300, 4, 3, 0, 0), (1, 400, 2, 0, 900, -90),
                          (1, 420, 1, 2, 900, -60), (1, 500, 0, 4, 1000, 1)])
        self.assertEqual([400, 420], [x["time"] for x in events[1]])

    def test_learned_card_without_history_has_no_last_review_timestamp(self):
        with tempfile.TemporaryDirectory() as parent:
            path = Path(parent) / "synthetic.anki2"
            lang.set_lang("en_US")
            col = Collection(str(path))
            try:
                note = col.new_note(col.models.current())
                note["Front"], note["Back"] = "表", "裏"
                col.add_note(note, 1)
                col.db.execute("update cards set type=2, queue=2, ivl=5 where nid=?", note.id)
                copy = Path(parent) / "copy.anki2"
                snapshot(path, copy)
                with closing(private_db(copy)) as db:
                    card, = render(db, col, Media(set()))["cards"]
                self.assertEqual(card["state"], 2)
                self.assertIsNone(card["lastReview"])
            finally:
                col.close()

    def test_native_queue_settings_and_expiring_overrides(self):
        with tempfile.TemporaryDirectory() as parent:
            lang.set_lang("en_US")
            path = Path(parent) / "synthetic.anki2"
            col = Collection(str(path))
            try:
                prefs = col.get_preferences()
                prefs.scheduling.learn_ahead_secs = 0
                col.set_preferences(prefs)
                col.set_config("newCardsIgnoreReviewLimit", True)
                config = col.decks.get_config(1)
                config.update(newMix=2, interdayLearningMix=1, newPerDayMinimum=2,
                              reviewOrder=4, newSortOrder=1, newGatherPriority=3, replayq=False)
                col.decks.update_config(config)
                today = col.sched.today
                deck = col.decks.get(1)
                deck.update(newLimit=7, reviewLimit=25,
                            newLimitToday=dict(limit=0, today=today),
                            reviewLimitToday=dict(limit=3, today=today))
                col.decks.update(deck)
                def exported(name):
                    copy = Path(parent) / name
                    snapshot(path, copy)
                    with closing(private_db(copy)) as db:
                        return render(db, col, Media(set()))["decks"][0]
                current = exported("current.anki2")
                expected = dict(newMix=2, interdayLearningMix=1, newPerDayMinimum=2, learnAheadSecs=0,
                                reviewOrder=4, newSortOrder=1, newGatherPriority=3, newLimit=7,
                                reviewLimit=25, newCardsIgnoreReviewLimit=True, skipQuestionOnReplay=True)
                self.assertEqual({k: current["options"][k] for k in expected}, expected)
                self.assertEqual(current["newLimitToday"], 0)
                self.assertEqual(current["reviewLimitToday"], 3)
                deck.update(newLimitToday=None, reviewLimitToday=dict(limit=3, today=today+1))
                col.decks.update(deck)
                no_override = exported("no_override.anki2")
                self.assertNotIn("newLimitToday", no_override)
                self.assertNotIn("reviewLimitToday", no_override)
                self.assertEqual(no_override["options"], current["options"])
            finally:
                col.close()

    def test_native_audio_and_tts(self):
        m = Media({"test.mp3"})
        out = SimpleNamespace(question_av_tags=[SoundOrVideoTag("test.mp3")],
                              answer_av_tags=[TTSTag("ねこ", "ja_JP", [], 1.0, [])])
        self.assertEqual("[sound:test.mp3][tts:ja_JP:ねこ]", m.av(out, "[anki:play:q:0][anki:play:a:0]"))

    def test_scripted_ruby_and_safe_local_media(self):
        m = Media({"shot.jpg"})
        rendered = static_html('<span class="ig-word">猫<span hidden class="ig-surface">猫</span>'
                               '<span hidden class="ig-reading">ねこ</span></span>'
                               '<script>fetch("remote")</script><img onerror="run()" src="shot.jpg">'
                               '<img src="https://example.net/x"><iframe src="untrusted"></iframe>', m)
        self.assertIn("<ruby>猫<rt>ねこ</rt></ruby>", rendered)
        self.assertIn('src="shot.jpg"', rendered)
        for forbidden in ("script", "onerror", "https:", "iframe"):
            self.assertNotIn(forbidden, rendered)
        self.assertEqual("shot.jpg", m.resolve("&quot;shot.jpg&quot;"))
        self.assertEqual("", m.resolve("../shot.jpg"))

    def test_due_units_and_suspension(self):
        opts = {"learningSteps": [1, 10], "relearningSteps": [10], "rollover": 4}
        card = dict(type=2, queue=2, due=6, odid=0, left=0, ivl=4, reps=3, lapses=0, factor=2500, data="{}")
        def timed(**kwargs):
            return timing(card | kwargs, opts, 5, date(2026, 7, 4))
        self.assertEqual(datetime(2026, 7, 5, 4).timestamp()*1000, timed()["due"])
        for change in ({}, dict(queue=-1), dict(type=1, queue=3), dict(type=3, queue=-3)):
            self.assertEqual("2026-07-05", timed(**change)["dueDay"])
        for change in (dict(type=0, queue=0), dict(type=1, queue=1), dict(type=3, queue=-1, due=1770172800)):
            self.assertNotIn("dueDay", timed(**change))
        self.assertEqual(0, timed(type=0, queue=0)["due"])
        self.assertEqual(6, timed(type=0, queue=0)["position"])
        self.assertEqual(123000, timed(type=1, queue=1, due=123)["due"])
        self.assertTrue(timed(queue=-1)["suspended"])
        self.assertEqual("2026-07-04", timed(queue=-2)["buried"])


if __name__ == "__main__":
    unittest.main()
