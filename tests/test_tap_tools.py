"""Offline model experiments must not weaken model validation on devices."""
from pathlib import Path
import subprocess
import runpy
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class TapTools(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        cls.work = Path(cls.temp.name)
        cls.model = cls.work / "candidate.bin"
        weights = bytearray((ROOT / "swift-dictionary/JapaneseBoundary.bin").read_bytes())
        weights[0] ^= 1
        cls.model.write_bytes(weights)
        probe = cls.work / "CheckBundle.java"
        probe.write_text("""import java.nio.file.*;
public class CheckBundle {
    public static void main(String[] args) throws Exception {
        try (var stream = Files.newInputStream(Path.of(args[0]))) {
            moe.sui.dictionary.JapaneseBoundary.load(stream);
        }
    }
}
""")
        tools = ROOT / "tools/tap-boundaries"
        subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-d", cls.work,
                        *sorted((ROOT / "android/java/moe/sui/dictionary").glob("Japanese*.java")),
                        tools / "Replay.java", tools / "Benchmark.java", probe], check=True)
        (cls.work / "sample.raw").write_text("\tﾀｲﾌﾟ\n\tか\u3099っ\n")
        (cls.work / "sample.hits.0").write_text("タイプ\tタイプ|タイプ||\nがっ\tがっ|がっ||\n")

    def run_cli(self, name, model):
        return subprocess.run(["java", "-cp", self.work, "moe.sui.dictionary." + name, "sample", model],
                              cwd=self.work, capture_output=True, text=True)

    def test_replay_preserves_source_spans(self):
        output = self.run_cli("Replay", self.model)
        self.assertEqual(output.returncode, 0, output.stderr)
        lines = (self.work / "sample.out").read_text().splitlines()
        self.assertEqual([line.split("\t")[:2] for line in lines], [["タイプ", "ﾀｲﾌﾟ"], ["がっ", "か\u3099っ"]])

    def test_audit_only_accepts_matching_normalized_prefixes(self):
        check = runpy.run_path(ROOT / "tools/tap-boundaries/audit.py")["check_result"]
        check("ｾｰﾌﾞﾌｧｲﾙ", "", "セーブ", "ｾｰﾌﾞ", "セーブ", "", "split", "0")
        for scan, baseline, raw, word in [("ｾｰﾌﾞ", "", "別", "ｾｰﾌﾞ"), ("ﾀｲﾌﾟ", "タイ", "タイプ", "ﾀｲﾌﾟ"),
                                         ("仮名", "", "仮名", "仮名"), ("食べる", "食", "食", "食べる")]:
            with self.assertRaises(ValueError):
                check(scan, baseline, raw, word, raw, "", "split", "0")

    def test_benchmark_uses_normalized_queries(self):
        output = self.run_cli("Benchmark", self.model)
        self.assertEqual(output.returncode, 0, output.stderr)
        self.assertIn("2 taps", output.stdout)

    def test_only_offline_tools_allow_candidate_weights(self):
        check = subprocess.run(["java", "-cp", self.work, "CheckBundle", self.model], capture_output=True, text=True)
        self.assertIn("Unexpected boundary model digest", check.stderr)
        for delta in [-1, 1]:
            bad = self.work / "bad.bin"
            bad.write_bytes(bytes(65536 + delta))
            self.assertNotEqual(self.run_cli("Replay", bad).returncode, 0)
