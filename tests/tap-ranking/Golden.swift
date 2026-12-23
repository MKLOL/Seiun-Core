// SPDX-License-Identifier: GPL-3.0-or-later
import CHoshiDicts
import CxxStdlib
import Foundation

/// Builds the same ordered native analyses as Golden.java without a user dictionary.
@main struct Golden {
    static func main() {
        let probes = try! String(contentsOfFile: "kana.tsv", encoding: .utf8)
        for line in probes.split(separator: "\n") {
            let kana = line.split(separator: "\t")
            precondition(JapaneseTap.dictionaryQuery(String(kana[0])).utf8.elementsEqual(kana[1].utf8),
                         "Unexpected dictionary bytes for \(kana[0])")
        }
        for prefix in ["太郎\n— ", "太郎\r\n", "太郎\u{85}－", "太郎\u{2029}–"] {
            precondition(JapaneseTap.context(prefix).isEmpty)
        }
        precondition(JapaneseTap.context("太郎\u{2028}猫") == "猫")
        precondition(JapaneseTap.context("太郎\nﾀﾞか\u{3099}").utf8.elementsEqual("ダが".utf8))
        precondition(JapaneseTap.context("  血") == "  血")
        precondition(JapaneseTap.context("ｶﾞｷﾞｸﾞ").utf8.elementsEqual("ガギグ".utf8))
        for (raw, surface, reading) in [("ﾀｲﾌﾟ", "タイプ", "たいぷ"), ("か\u{3099}っ", "がっ", "がっ"), ("がっ", "か\u{3099}っ", "がっ")] {
            let word = JapaneseTap.StudyWord(surface: surface, reading: reading, meaning: "Study")
            let fallback = word.fallback(after: nil, scan: raw + "だ")!
            precondition(JapaneseTap.matched(fallback).utf8.elementsEqual(raw.utf8))
        }
        var exact = LookupResult()
        exact.matched = std.string("が")
        precondition(JapaneseTap.StudyWord(surface: "か\u{3099}", reading: "が", meaning: "Study")
            .fallback(after: exact, scan: "が") == nil)
        precondition(JapaneseTap.StudyWord(surface: "ふぅ", reading: "ふぅ", meaning: "gloss unavailable\nmore")
            .fallback(after: nil) == nil)
        precondition(JapaneseBoundary.shared != nil)
        var corrupt = try! Data(contentsOf: URL(fileURLWithPath: "JapaneseBoundary.bin"))
        corrupt[corrupt.count - 1] ^= 1
        precondition(JapaneseBoundary.fromBundledData(corrupt) == nil)
        precondition(JapaneseTap.scan("1,000円。次", limit: 16) == "1,000円")
        precondition(JapaneseTap.scan("2.5次元", limit: 16) == "2.5次元")
        precondition(JapaneseTap.scan("３．５，０００", limit: 16) == "３．５，０００")
        precondition(JapaneseTap.scan("1.2", limit: 2) == "1")
        precondition(JapaneseTap.scan("1.次", limit: 16) == "1")
        precondition(JapaneseTap.scan("猫,2", limit: 16) == "猫")
        precondition(JapaneseTap.scan(".5", limit: 16).isEmpty)
        precondition(JapaneseTap.scan("先\u{85}後", limit: 16) == "先")
        precondition(JapaneseTap.scan("先\u{1C}後", limit: 16) == "先")
        precondition(JapaneseTap.scan("食べた？後", limit: 16) == "食べた")
        precondition(JapaneseTap.scan("𠮷野さん", limit: 2) == "𠮷野")
        precondition(JapaneseTap.scan("後\n続き", limit: 16) == "後")
        precondition(JapaneseTap.scan("先　後", limit: 16) == "先")
        precondition(JapaneseTap.context("𠮷野。") == "野。")
        precondition(JapaneseTap.context("何𠮷。") == "𠮷。")
        while let line = readLine() {
            let fields = line.components(separatedBy: "\t")
            var rows = [String: [LookupResult]]()
            for i in stride(from: 4, to: fields.count, by: 6) {
                var hit = LookupResult()
                hit.matched = std.string(fields[i + 1])
                hit.term.expression = std.string(fields[i + 2])
                hit.term.rules = std.string(fields[i + 5])
                var gloss = GlossaryEntry()
                gloss.dict_name = std.string(fields[i + 4].split(separator: " ").contains("JMnedict") ? "JMnedict" : "Fixture")
                gloss.definition_tags = std.string(fields[i + 4])
                hit.term.glossaries.push_back(gloss)
                for name in fields[i + 3].split(separator: "~") {
                    hit.trace.push_back(JapaneseTap.Step(String(name), "Test").group)
                }
                rows[fields[i], default: []].append(hit)
            }
            let result = JapaneseTap.rank(fields[0], precedingText: fields[2], scanLength: Int(fields[3])!,
                hint: fields[1].isEmpty ? nil : fields[1], hits: rows[fields[0]]!) { rows[$0] ?? [] }
            let first = result[0]
            print(JapaneseTap.matched(first), JapaneseTap.expression(first),
                  JapaneseTap.trace(first).joined(separator: "~"), separator: "\t")
        }
    }
}
