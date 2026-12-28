"""Check both clients against the same scenarios without installing Anki or using a device."""
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "android/java/moe/sui/anki/AnkiFieldMapper.java"
SWIFT = ROOT / "apple/Anki/AnkiFieldMapper.swift"

JAVA_DRIVER = """
import java.util.*;
import moe.sui.anki.AnkiFieldMapper;
class Main {
    public static void main(String[] args) {
        List<String> names = Arrays.asList(args).subList(2, args.length);
        if ("deck".equals(args[0])) {
            String choice = AnkiFieldMapper.preferredModel(args[1], names);
            System.out.println(choice == null ? "" : choice);
            return;
        }
        Map<String, String> m = "auto".equals(args[0])
                ? AnkiFieldMapper.automaticMappings(args[1], names)
                : AnkiFieldMapper.defaultMappings(args[1], names);
        for (String f : names) System.out.println(m.getOrDefault(f, "-"));
    }
}
"""
SWIFT_DRIVER = """
let args = Array(CommandLine.arguments.dropFirst())
let names = Array(args.dropFirst(2))
if args[0] == "deck" {
    print(AnkiFieldMapper.preferredModel(args[1], modelNames: names) ?? "")
} else {
    let m = args[0] == "auto" ? AnkiFieldMapper.automaticMappings(args[1], fields: names)
                             : AnkiFieldMapper.defaultMappings(args[1], fields: names)
    for f in names { print(m[f] ?? "-") }
}
"""


class AnkiFields(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.work = TemporaryDirectory()
        cls.addClassCleanup(cls.work.cleanup)
        tmp = Path(cls.work.name)
        (tmp / "main.swift").write_text(SWIFT_DRIVER)
        (tmp / "Main.java").write_text(JAVA_DRIVER)
        subprocess.run(["swiftc", SWIFT, "main.swift", "-o", "mapper"], cwd=tmp, check=True)
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", ".", JAVA, "Main.java"], cwd=tmp, check=True)
        cls.runners = [[tmp / "mapper"], ["java", "-cp", tmp, "Main"]]

    def check_both(self, args, expected):
        for runner in self.runners:
            with self.subTest(client=runner[0], case=args[:2]):
                result = subprocess.check_output([*runner, *args], encoding="utf-8")
                self.assertEqual(expected, result.splitlines())

    def test_generated_vocabulary(self):
        subprocess.run([sys.executable, ROOT / "tools/anki-fields.py", "--check"], check=True)

    def test_deck_affinity(self):
        for deck, models, expected in [
            ("Language::Mining ig", ["Basic", "Lapis", "Mining ig · Lapis"], "Mining ig · Lapis"),
            ("Mining ig", ["Lapis", "Basic"], "Lapis"),
            ("Custom", ["Custom", "Basic"], "Custom"),
            ("My Cards", ["my_cards", "My-Cards"], ""),
            ("Other", ["Lapis", "Basic"], ""),
        ]:
            self.check_both(["deck", deck, *models], [expected])

    def test_both_lapis_schemas(self):
        fields = {
            "Expression": "{expression}", "ExpressionFurigana": "{furigana-plain}",
            "ExpressionReading": "{reading}", "ExpressionAudio": "{audio}",
            "SelectionText": "{popup-selection-text}", "MainDefinition": "{glossary-first}",
            "DefinitionPicture": "-", "Sentence": "{sentence}", "SentenceFurigana": "{sentence}",
            "SentenceAudio": "{sasayaki-audio}", "Picture": "{book-cover}", "Glossary": "{glossary}",
            "Hint": "-", "IsWordAndSentenceCard": "x", "IsClickCard": "-", "IsSentenceCard": "-",
            "PitchPosition": "{pitch-accent-positions}", "PitchCategories": "{pitch-accent-categories}",
            "Frequency": "{frequencies}", "FreqSort": "{frequency-harmonic-rank}", "MiscInfo": "{document-title}",
        }
        self.check_both(["auto", "Lapis", *fields], list(fields.values()))
        fields.update(SentenceTranslation="-", SentenceDisplay="{sentence}",
                      WordTranslation="{glossary-first}", MiningCheck="-")
        self.check_both(["auto", "Mining ig · Lapis", *fields], list(fields.values()))

    def test_whole_names_and_safe_first_field(self):
        self.check_both(["auto", "Basic", "Front", "Back"], ["{expression}", "{reading}<br>{glossary}"])
        self.check_both(["auto", "Custom", "単語", "読み方", "意味", "例文", "Word_AUDIO", "Ｓｅｎｔｅｎｃｅ Audio",
                         "my sentence audio flag", "unknown", "IsWordAndSentenceCard"],
                        ["{expression}", "{reading}", "{glossary}", "{sentence}", "{audio}",
                         "{sasayaki-audio}", "-", "-", "-"])
        self.check_both(["auto", "Other", "Audio", "Meaning"], ["-", "-"])
        self.check_both(["fill", "Other", "Audio", "Meaning"], ["{audio}", "{glossary}"])

    def test_english_definition_is_an_answer(self):
        for answer in ["English Definition", "English_Definitions", "English Meaning", "Ｅｎｇｌｉｓｈ-Ｍｅａｎｉｎｇｓ"]:
            self.check_both(["auto", "Custom", "Word", answer], ["{expression}", "{glossary}"])

    def test_automatic_setup_needs_more_than_the_front_on_multifield_models(self):
        for fields in [["Word", "My own answer"], ["Front", "English Definition Notes", "Hint"]]:
            self.check_both(["auto", "Custom", *fields], ["-"] * len(fields))
            self.check_both(["fill", "Custom", *fields], ["{expression}"] + ["-"] * (len(fields) - 1))
        self.check_both(["auto", "Custom", "Word"], ["{expression}"])
        self.check_both(["auto", "Custom", "Word", "Expression"], ["-", "-"])
        for metadata in ["Source", "Selection", "Frequency", "FreqSort"]:
            self.check_both(["auto", "Custom", "Word", "My Definition", metadata], ["-", "-", "-"])
        self.check_both(["auto", "Lapis", "Word", "IsWordAndSentenceCard"], ["-", "-"])
        self.check_both(["auto", "Custom", "Word", "Reading", "Other"], ["{expression}", "{reading}", "-"])


if __name__ == "__main__":
    unittest.main()
