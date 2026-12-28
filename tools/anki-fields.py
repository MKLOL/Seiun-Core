"""Generate the field vocabulary for both native mappers. Run with --check in tests."""
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
# Canonical roles also let clients with their own renderers find the correct slot.
# Match whole normalized names only. In particular, translations are not sentences.
RULES = {
    "Expression": ("{expression}", "word|vocabulary|vocab|term|headword|target word|japanese|kanji|単語|語彙|見出し語|表現|日本語|漢字"),
    "ExpressionReading": ("{reading}", "reading|kana|word reading|vocab reading|pronunciation|読み|読み方|よみ|かな|仮名"),
    "ExpressionFurigana": ("{furigana-plain}", "furigana|word furigana|振り仮名|ふりがな|振りがな"),
    "ExpressionAudio": ("{audio}", "audio|word audio|vocab audio|vocabulary audio|pronunciation audio|audio word|sound|音声|単語音声|発音音声"),
    "SelectionText": ("{popup-selection-text}", "selection|selected text"),
    "MainDefinition": ("{glossary-first}", "short definition|primary definition"),
    "Glossary": ("{glossary}", "definition|definitions|meaning|meanings|english|english definition|english definitions|english meaning|english meanings|translation|word meaning|意味|定義|英語|語義"),
    "Sentence": ("{sentence}", "example|example sentence|context|japanese sentence|sentence text|例文|文|文章"),
    "SentenceFurigana": ("{sentence}", ""),
    "SentenceDisplay": ("{sentence}", ""),
    "WordTranslation": ("{glossary-first}", ""),
    "SentenceAudio": ("{sasayaki-audio}", "example audio|example sentence audio|audio sentence|context audio|文音声|例文音声|文章音声"),
    "Picture": ("{book-cover}", "image|book cover|screenshot|画像|写真"),
    "PitchPosition": ("{pitch-accent-positions}", "pitch positions|pitch accent positions|pitch accent|ピッチアクセント"),
    "PitchCategories": ("{pitch-accent-categories}", "pitch accent categories"),
    "Frequency": ("{frequencies}", "frequencies|頻度|出現頻度"),
    "FreqSort": ("{frequency-harmonic-rank}", "frequency rank|frequency harmonic rank"),
    "MiscInfo": ("{document-title}", "source|document title|book title|出典"),
    "Front": ("{expression}", "question|表面"),
    "Back": ("{reading}<br>{glossary}", "answer|裏面"),
    "IsWordAndSentenceCard": ("x", ""),
    # Known Lapis slots with no general-purpose Seiun value.
    "DefinitionPicture": ("", ""), "Hint": ("", ""), "IsClickCard": ("", ""),
    "IsSentenceCard": ("", ""), "SentenceTranslation": ("", ""), "MiningCheck": ("", ""),
}

def generate(path, swift):
    source = path.read_text()
    prefix, rest = source.split("    // BEGIN generated Anki rules\n")
    _, suffix = rest.split("    // END generated Anki rules\n")
    lines = []
    for role, (template, aliases) in RULES.items():
        args = ", ".join(json.dumps(arg, ensure_ascii=False) for arg in (role, template, aliases))
        lines.append(f"        add({args})" + ("" if swift else ";"))
    result = prefix + "    // BEGIN generated Anki rules\n" + "\n".join(lines) + "\n    // END generated Anki rules\n" + suffix
    if "--check" in sys.argv:
        if result != source:
            sys.exit(f"Stale Anki rules in {path}. Run python3 tools/anki-fields.py")
    else:
        path.write_text(result)

generate(ROOT / "android/java/moe/sui/anki/AnkiFieldMapper.java", False)
generate(ROOT / "apple/Anki/AnkiFieldMapper.swift", True)
