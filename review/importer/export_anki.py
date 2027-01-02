"""Prepare an offline Seiun import. Never open the live database with SQLite or Anki.

Run with the installed Anki Python as explained in README.md. No card content,
profile paths or media names are written to the terminal.
"""
import argparse
from collections import Counter, defaultdict
from contextlib import closing
from datetime import datetime, time, timedelta
from hashlib import file_digest
import html
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import tempfile
import unicodedata
from urllib.parse import unquote

from anki.collection import Collection
from anki import lang
from anki.decks_pb2 import Deck
from anki.deck_config_pb2 import DeckConfig
from anki.sound import AV_REF_RE, SoundOrVideoTag, TTSTag
from anki.utils import strip_html
from bs4 import BeautifulSoup


def digest(path):
    with path.open("rb") as f:
        return file_digest(f, "sha256").hexdigest()


def write_json(target, data):
    with target.open("x", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


def stamp(file):
    st = file.stat()
    return st.st_ino, st.st_size, st.st_mtime_ns


def source_state(file):
    return {p.name: stamp(p) for p in (file, file.with_name(file.name + "-wal")) if p.exists()}


def snapshot(source, output):
    # Duplicating the WAL too is essential when desktop Anki is open. Let SQLite
    # replay only committed transactions, then back up to one standalone file.
    for _ in range(4):
        with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
            before = source_state(source)
            try:
                for name in before:
                    shutil.copyfile(source.with_name(name), Path(tmp, name))
            except FileNotFoundError:
                continue
            if before != source_state(source):
                continue
            with closing(sqlite3.connect(Path(tmp, source.name))) as db:
                db.execute("pragma query_only=1")
                with closing(sqlite3.connect(output)) as dest:
                    db.backup(dest)
                    dest.execute("pragma journal_mode=delete")
            return before
    raise RuntimeError("Anki changed during capture. Retry after sync completes.")


def private_db(file):
    db = sqlite3.connect(file.resolve().as_uri() + "?immutable=1&mode=ro", uri=True)
    db.row_factory = sqlite3.Row
    db.create_collation("unicase", lambda a, b: (a.lower() > b.lower()) - (a.lower() < b.lower()))
    db.execute("pragma query_only=1")
    if db.execute("pragma quick_check").fetchone()[0] != "ok":
        raise RuntimeError("Damaged snapshot")
    return db


class Media:
    def __init__(self, files):
        self.files = files
        self.canonical = {unicodedata.normalize("NFC", name): name for name in files}
        self.missing = set()
        self.used = set()

    def resolve(self, ref):
        ref = html.unescape(ref).strip().strip("\"'")
        for name in (ref, unquote(ref)):
            if not name or name in (".", "..") or any(c in name for c in "/\\:\0"):
                continue
            key = name if name in self.files else self.canonical.get(unicodedata.normalize("NFC", name))
            if key is not None:
                self.used.add(key)
                return key
        if ref and not ref.startswith(("data:", "https:", "http:", "//", "#")):
            self.missing.add(ref)
        return ""

    def css(self, value):
        # Only local URLs are permitted. Do not trust escaped CSS or imports.
        if re.search(r"(?i)@import|expression\s*\(|javascript:|</?style|\\", value):
            return ""
        def replace(m):
            file = self.resolve(m[1])
            return 'url("' + file + '")' if file and not re.search(r'[<>"\r\n]', file) else 'none'
        return re.sub(r'url\(([^)]+)\)', replace, value, flags=re.I)

    def av(self, rendered, body):
        def replace(match):
            tags = rendered.question_av_tags if match[2] == "q" else rendered.answer_av_tags
            tag = tags[int(match[3])]
            if isinstance(tag, SoundOrVideoTag):
                name = self.resolve(tag.filename)
                return "[sound:" + html.escape(name, quote=False) + "]" if name else ""
            if isinstance(tag, TTSTag):
                text = BeautifulSoup(tag.field_text, "html.parser").get_text().replace("]", "］")
                return "[tts:" + tag.lang + ":" + html.escape(text, quote=False) + "]"
            raise ValueError("Unknown media tag")
        return AV_REF_RE.sub(replace, body)


def static_html(body, media):
    """Make native templates portable without executing JS from the collection."""
    doc = BeautifulSoup(body, "html.parser")
    for tag in doc.find_all(["script", "style", "noscript", "iframe", "embed", "applet", "object",
                             "form", "input", "meta", "link", "base", "svg", "math", "template"]):
        tag.decompose()
    for tag in doc.find_all(True):
        for attr in list(tag.attrs):
            if attr == "src" and tag.name in ("img", "audio", "video", "source"):
                name = media.resolve(tag[attr])
                if name:
                    tag[attr] = name
                else:
                    del tag[attr]
            elif attr == "style":
                tag[attr] = media.css(tag[attr])
            elif attr not in ("id", "class", "lang", "dir", "hidden", "alt", "title", "width", "height",
                              "open", "controls", "colspan", "rowspan", "align", "color", "size", "face") and not attr.startswith("data-"):
                del tag[attr]
    for hint in doc.select(".hint[style]"):
        hint.attrs.pop("style", None)
    # Mirror the installed Japanese mining template's ruby and short gloss scripts.
    for word in doc.select(".ig-front-word, .ig-word"):
        raw, kana = word.select_one(".ig-surface"), word.select_one(".ig-reading")
        if not raw or not kana:
            continue
        text, reading = raw.get_text().strip(), kana.get_text().strip()
        raw.decompose()
        kana.decompose()
        if not word.find("rt") and reading and reading != text and re.search("[㐀-鿿々]", text):
            ruby, rt = doc.new_tag("ruby"), doc.new_tag("rt")
            ruby.append(text)
            rt.string = reading
            ruby.append(rt)
            word.clear()
            word.append(ruby)
    for answer in doc.select(".ig-answer"):
        brief = answer.select_one(".ig-summary")
        if brief:
            meanings = brief.select_one('[data-sc-content="glossary"], .glossary-content ul[lang="en"], ul.glossary-list')
            if meanings:
                senses = [node.get_text().strip() for node in meanings.find_all(recursive=False)]
                if any(senses):
                    brief.string = "; ".join(list(filter(None, senses))[:4])
        target = answer.select_one(".ig-translation")
        embedded = answer.select_one(".hoshi-sentence-translation")
        if target and not target.get_text().strip() and embedded:
            block = embedded.select_one('[data-dictionary="Sentence translation"]') or embedded
            text = block.get_text("\n").strip()
            target.string = re.split(r"\n\s*\|", re.sub(r"^sentence translation\s*:?", "", text, flags=re.I))[0].strip()
        main, glossary = answer.select_one(".ig-primary"), answer.select_one(".ig-glossary")
        if main and glossary:
            children = main.find_all(recursive=False)
            if main.decode_contents().strip() == glossary.decode_contents().strip():
                glossary.decompose()
            elif len(children) == 1 and children[0] == glossary.find(recursive=False):
                glossary.find(recursive=False).decompose()
    if not doc.get_text(strip=True) and not doc.select_one("img[src], audio[src], video[src]"):
        raise ValueError("No visible card content after rendering")
    return str(doc)


TYPE_MARKER = re.compile(r"\[\[type:(.*?)\]\]")


def typed_answers(front, back, values, ordinal, collection):
    """Resolve the placeholders Anki normally handles in its interactive reviewer."""
    if "[[type:" not in front and "[[type:" not in back:
        return front, back, ""
    answers = []
    remaining = Counter(TYPE_MARKER.findall(back))

    def replace(match):
        spec = match[1]
        # FrontSide may copy the input marker above the actual answer.
        remaining[spec] -= 1
        if remaining[spec]:
            return ""
        *filters, name = spec.split(":")
        # nc affects comparison of typed input, not the displayed answer.
        if name not in values or set(filters) - {"nc", "cloze"}:
            raise ValueError("Unsupported Anki type-in field or filter")
        answer = values[name]
        if "cloze" in filters:
            answer = collection.extract_cloze_for_typing(answer, ordinal + 1)
        if not answer.strip():
            raise ValueError("Empty Anki type-in answer")
        answers.append(answer)
        return answer

    front = TYPE_MARKER.sub("", front)
    back = TYPE_MARKER.sub(replace, back)
    return front, back, " ".join(answers)


def history(rows):
    result = defaultdict(list)
    for row in rows:
        cid, when, rating, kind, factor, interval = row
        if kind == 4 and factor == 0 and interval == 0:
            result[cid].clear()  # Forget. Keep all pre-reset logs in the SQLite backup.
        elif 1 <= rating <= 4 and (kind in (0, 1, 2) or (kind == 3 and factor != 0)):
            result[cid].append({"time": when, "rating": rating})
    return result


def deck_record(row, configs, today, study_date, rollover, learn_ahead_secs, ignore_review_limit):
    deck = Deck.KindContainer.FromString(row["kind"])
    if not deck.HasField("normal"):
        raise ValueError("Filtered decks must be returned before import")
    normal = deck.normal
    common = Deck.Common.FromString(row["common"])
    config = configs[normal.config_id]
    # Today-only overrides expire at rollover. Zero is a real limit.
    overrides = {}
    for key, field in (("newLimitToday", "new_limit_today"), ("reviewLimitToday", "review_limit_today")):
        if normal.HasField(field) and getattr(normal, field).today == today:
            overrides[key] = getattr(normal, field).limit
    options = dict(retention=round(normal.desired_retention or config.desired_retention or 0.9, 6),
                   learningSteps=list(config.learn_steps), relearningSteps=list(config.relearn_steps),
                   maxInterval=config.maximum_review_interval or 36500, rollover=rollover,
                   newLimit=normal.new_limit if normal.HasField("new_limit") else config.new_per_day,
                   reviewLimit=normal.review_limit if normal.HasField("review_limit") else config.reviews_per_day,
                   newMix=config.new_mix, interdayLearningMix=config.interday_learning_mix,
                   newCardsIgnoreReviewLimit=ignore_review_limit, newPerDayMinimum=config.new_per_day_minimum,
                   learnAheadSecs=learn_ahead_secs, reviewOrder=config.review_order,
                   newSortOrder=config.new_card_sort_order, newGatherPriority=config.new_card_gather_priority,
                   skipQuestionOnReplay=config.skip_question_when_replaying_answer,
                   leechThreshold=config.leech_threshold, suspendLeeches=config.leech_action == 0,
                   buryNew=config.bury_new,
                   buryReviews=config.bury_reviews, buryLearning=config.bury_interday_learning)
    return dict(id=str(row["id"]), name=row["name"].replace("\x1f", "::"), options=options,
                autoplay=not config.disable_autoplay, studyDay=study_date.isoformat(),
                newToday=common.new_studied if common.last_day_studied == today else 0,
                reviewToday=common.review_studied if common.last_day_studied == today else 0, **overrides)


def timing(row, options, today, study_date):
    state, queue, due = row["type"], row["queue"], row["due"]
    if row["odid"] or queue not in (-3, -2, -1, 0, 1, 2, 3) or state not in (0, 1, 2, 3):
        raise ValueError("Unsupported queue or filtered card")
    calendar = {}
    if not state:
        due_ms = 0
    elif state in (1, 3) and (queue == 1 or due > 10000000):
        due_ms = due * 1000
    else:
        # day numbers use Anki's negotiated local day, including DST and creation offset.
        local_day = study_date + timedelta(days=due - today)
        calendar["dueDay"] = local_day.isoformat()
        due_ms = int(datetime.combine(local_day, time(options["rollover"])).timestamp() * 1000)
    steps = options["learningSteps"] if state == 1 else options["relearningSteps"]
    left = row["left"] % 1000
    step = max(0, len(steps) - left) if left and state in (1, 3) else 0
    return dict(state=state, due=due_ms, position=due if state == 0 else 0, suspended=queue == -1,
                buried=study_date.isoformat() if queue in (-2, -3) else None,
                interval=row["ivl"], reps=row["reps"], lapses=row["lapses"], step=step,
                factor=row["factor"], data=json.loads(row["data"] or "{}"),
                ankiQueue=queue, ankiDue=due, **calendar)


def render(db, collection, media):
    today = collection.sched.today
    rollover = collection.get_config("rollover", 4)
    study_date = datetime.fromtimestamp(collection.sched.day_cutoff).date() - timedelta(days=1)
    configs = {r["id"]: DeckConfig.Config.FromString(r["config"]) for r in db.execute("select * from deck_config")}
    learn_ahead_secs = collection.get_preferences().scheduling.learn_ahead_secs
    ignore_review_limit = collection.get_config("newCardsIgnoreReviewLimit", False)
    decks = {str(r["id"]): deck_record(r, configs, today, study_date, rollover, learn_ahead_secs, ignore_review_limit)
             for r in db.execute("select * from decks order by id")}
    events = history(db.execute("select cid,id,ease,type,factor,ivl from revlog where cid in (select id from cards) order by id"))
    cards = []
    models = {row["id"]: row["name"] for row in db.execute("select id,name from notetypes")}
    fields = defaultdict(list)
    for r in db.execute("select ntid,name from fields order by ntid,ord"):
        fields[r["ntid"]].append(r["name"])
    for row in db.execute("select c.*,n.mid,n.flds,n.tags,n.guid from cards c join notes n on n.id=c.nid order by c.id"):
        cid, did, mid = row["id"], str(row["did"]), row["mid"]
        values = dict(zip(fields[mid], row["flds"].split("\x1f"), strict=True))
        # Scan fields too. Not every recording or picture is visible on this template.
        for ref in re.findall(r"\[sound:([^\]]+)\]", row["flds"], re.I):
            media.resolve(ref)
        for ref in re.findall(r"""<(?:img|audio|video|source)\b[^>]*?\bsrc\s*=\s*("[^"]+"|'[^']+'|[^\s>]+)""", row["flds"], re.I):
            media.resolve(ref)
        lookup = {k.casefold(): v for k, v in values.items()}
        def field(*keys):
            return next((lookup[key.lower()] for key in keys if lookup.get(key.lower(), "").strip()), "")
        word = next((lookup[k] for k in ["expression", "word", "term", "vocabulary", "kanji", "japanese", "front"] if lookup.get(k)), next(iter(values.values())))
        word = html.unescape(strip_html(word)).strip()
        native = collection.get_card(cid)
        # sched.today unburies expired cards only in the disposable collection.
        # The immutable snapshot can still have yesterday's burial flags.
        if row["queue"] in (-2, -3) and native.queue >= 0:
            row = dict(row, queue=native.queue)
        out = native.render_output()
        log = events[cid]
        front, back, typed = typed_answers(media.av(out, out.question_text), media.av(out, out.answer_text),
                                           values, row["ord"], collection)
        front = static_html(front, media)
        back = static_html(back, media)
        # Preserve native furigana and abbreviate large dictionary HTML just as the installed template does.
        answer = BeautifulSoup(back, "html.parser")
        gloss = answer.select_one(".ig-word-translation")
        meaning = gloss.get_text(" ", strip=True) if gloss else ""
        if not meaning:
            meaning = html.unescape(strip_html(field("WordTranslation", "SelectionText", "Meaning", "English",
                                                    "keyword", "MainDefinition", "Glossary") or typed)).strip()
        card = dict(id=str(cid), noteId=str(row["nid"]), deckId=did, word=word,
                    front=front, back=back,
                    reading=field("ExpressionFurigana", "ExpressionReading", "Furigana", "Reading",
                                  "Transliteration", "onYomi", "kunYomi"),
                    meaning=meaning, sentence=field("SentenceDisplay", "SentenceFurigana", "Sentence", "Example Sentence"),
                    css=media.css(out.css), model=models[mid], fields=values, tags=row["tags"].split(),
                    modelId=str(mid), ordinal=row["ord"], guid=row["guid"], flags=row["flags"],
                    history=log, lastReview=log[-1]["time"] if log else None,
                    **timing(row, decks[did]["options"], today, study_date))
        cards.append(card)
    return dict(v=1, decks=list(decks.values()), cards=cards)


def export(source, output):
    if output.exists() or not source.is_file():
        raise ValueError("Require a fresh output directory and a valid collection")
    output.mkdir(mode=0o700)
    raw = output / "snapshot.anki2"
    before = snapshot(source, raw)
    folder = source.with_name("collection.media")
    if not folder.is_dir() or folder.is_symlink():
        raise ValueError("Missing media folder")
    inventory = {}
    for p in sorted(folder.iterdir()):
        if p.is_symlink() or not p.is_file():
            raise ValueError("Media directory contains a non-file or link")
        start = stamp(p)
        inventory[p.name] = dict(size=start[1], sha256=digest(p))
        if start != stamp(p):
            raise RuntimeError("Media changed during capture")
    media = Media(inventory)
    with closing(private_db(raw)) as db, tempfile.TemporaryDirectory(dir=output) as folder:
        counts = {t: db.execute("select count(*) from " + t).fetchone()[0] for t in
                  ("cards", "notes", "decks", "revlog", "graves", "notetypes", "templates", "deck_config")}
        if db.execute("select ver from col").fetchone()[0] != 18:
            raise ValueError("Unsupported collection version")
        # Anki normally updates config, stats and scheduler bookkeeping on open.
        # Only the disposable working copy is ever opened through the backend.
        scratch = Path(folder, "render.anki2")
        shutil.copyfile(raw, scratch)
        lang.set_lang("en_US")
        col = Collection(str(scratch.resolve()))
        try:
            result = render(db, col, media)
        finally:
            col.close()
    cards = result["cards"]
    if len({card["id"] for card in cards}) != counts["cards"] or len({card["noteId"] for card in cards}) != counts["notes"]:
        raise RuntimeError("Unmatched source notes or cards")
    report = dict(counts=counts, queue=dict(Counter(c["ankiQueue"] for c in cards)),
                  mediaFiles=len(inventory), mediaBytes=sum(x["size"] for x in inventory.values()),
                  referenced=len(media.used), missing=len(media.missing),
                  mediaReferencedBytes=sum(inventory[x]["size"] for x in media.used),
                  events=sum(len(c["history"]) for c in cards),
                  emptyKeys=sum(not c["word"] for c in cards),
                  tts=sum("[tts:" in c["back"] or "[tts:" in c["front"] for c in cards),
                  audio=sum("[sound:" in c["back"] or "[sound:" in c["front"] for c in cards),
                  images=sum("<img" in c["back"] or "<img" in c["front"] for c in cards))
    write_json(output / "media.json", inventory)
    write_json(output / "references.json", sorted(media.used))
    if media.missing:
        write_json(output / "missing.json", sorted(media.missing))
    write_json(output / "collection.json", result)
    report["sha256"] = {name: digest(output / name) for name in ("snapshot.anki2", "media.json", "collection.json")}
    if before != source_state(source):
        raise RuntimeError("Anki changed during export. Repeat to a fresh directory.")
    write_json(output / "source-state.json", before)
    write_json(output / "report.json", report)
    print(json.dumps(report, indent=2))
    if media.missing:
        raise RuntimeError("Referenced media missing. Check private report before use.")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("--source", type=Path)
    args = parser.parse_args()
    if not args.source:
        found = list((Path.home() / "Library/Application Support/Anki2").glob("*/collection.anki2"))
        if len(found) != 1:
            parser.error("Choose a collection explicitly with --source")
        args.source = found[0]
    export(args.source.resolve(), args.output.resolve())
