// SPDX-License-Identifier: GPL-3.0-or-later

import CHoshiDicts
import CxxStdlib
import Foundation

extension LookupEngine {
    @concurrent
    func lookupTapAsync(_ text: String, maxResults: Int, scanLength: Int,
                        precedingText: String = "", hint: String? = nil,
                        study: JapaneseTap.StudyWord? = nil) async -> LookupSnapshot {
        guard scanLength > 0, maxResults > 0, !Task.isCancelled else { return LookupSnapshot(results: [], styles: [:]) }
        let scan = JapaneseTap.scan(text, limit: scanLength)
        guard !scan.isEmpty else { return LookupSnapshot(results: [], styles: [:]) }
        return await lookupOnWorker { cancelled in
            let hits = self.lookup(JapaneseTap.dictionaryQuery(scan), maxResults: JapaneseTap.searchDepth(scan, display: maxResults),
                                   scanLength: scanLength)
            guard !cancelled() else { return [] }
            let ranked = JapaneseTap.rank(scan, precedingText: precedingText, scanLength: scanLength,
                                          hint: study?.surface ?? hint, hits: hits) { query in
                guard !cancelled() else { return [] }
                return self.lookup(query, maxResults: JapaneseTap.searchDepth(query, display: maxResults),
                                   scanLength: query.unicodeScalars.count)
            }
            if let study, let entry = study.fallback(after: ranked.first, scan: scan) {
                return [entry] + ranked.prefix(maxResults - 1)
            }
            return Array(ranked.prefix(maxResults))
        }
    }
}

nonisolated extension JapaneseTap {
    /// The lookup and its ranker must see the same suffix. Leave the source
    /// sentence and its offsets intact for selection and mining.
    static func scan(_ suffix: String, limit: Int) -> String {
        let scalars = suffix.unicodeScalars.prefix(max(0, limit))
        var end = scalars.startIndex
        while end != scalars.endIndex {
            let scalar = scalars[end]
            if scalar.properties.isWhitespace || (0x1c...0x1f).contains(scalar.value) { break }
            let next = scalars.index(after: end)
            if delimiters.contains(scalar) {
                guard ".,．，".unicodeScalars.contains(scalar), end != scalars.startIndex, next != scalars.endIndex,
                      scalars[scalars.index(before: end)].properties.numericType == .decimal,
                      scalars[next].properties.numericType == .decimal else { break }
            }
            end = next
        }
        return String(scalars[..<end])
    }
    private static let delimiters = Set("。！？!?、，,「」『』…（）()【】．.：:；;“”〝〟〈〉《》".unicodeScalars)

    /// Normalize only kana runs containing combining marks or half-width kana.
    /// In particular, NFKC on the whole sentence can replace unrelated symbols.
    static func dictionaryQuery(_ source: String) -> String {
        guard source.unicodeScalars.contains(where: { isVoicing($0.value) || (0xFF66...0xFF9D).contains($0.value) }) else { return source }
        return foldKana(source)
    }

    private static func foldKana(_ source: String) -> String {
        func kana(_ c: Unicode.Scalar) -> Bool {
            let n = c.value
            return (0x3041...0x3096).contains(n) || (0x30A1...0x30FA).contains(n)
                || n == 0x30FC || (0xFF66...0xFF9D).contains(n) || isVoicing(n)
        }
        // Foundation can leave a combining dakuten after folding half-width
        // marks. Native dictionaries compare the resulting bytes literally.
        func compose(_ run: String) -> String {
            run.precomposedStringWithCompatibilityMapping.precomposedStringWithCanonicalMapping
        }
        var result = ""
        var syllables = ""
        for scalar in source.unicodeScalars {
            if kana(scalar) { syllables.unicodeScalars.append(scalar) }
            else {
                result += compose(syllables)
                syllables = ""
                result.unicodeScalars.append(scalar)
            }
        }
        return result + compose(syllables)
    }

    /// Restore a normalized Study surface to the exact text used for highlighting.
    static func originalPrefix(_ scan: String, _ surface: String) -> String {
        if scan.utf8.starts(with: surface.utf8) { return surface }
        let target = dictionaryQuery(surface)
        var prefix = ""
        for scalar in scan.unicodeScalars {
            prefix.unicodeScalars.append(scalar)
            if dictionaryQuery(prefix).utf8.elementsEqual(target.utf8) { return prefix }
        }
        return surface
    }

    private static func isVoicing(_ n: UInt32) -> Bool {
        n == 0x3099 || n == 0x309A || n == 0xFF9E || n == 0xFF9F
    }

    /// Homophones may crowd する out of a short result list, including in
    /// secondary scans such as しようと思う when looking up 勉強しよう.
    static func searchDepth(_ query: String, display: Int) -> Int {
        max(display, query.hasPrefix("しよう") || query.hasPrefix("したい") ? 64 : 16)
    }

    /// Only supplied by a fully aligned lesson at its exact word start.
    struct StudyWord: Sendable, Equatable {
        let surface: String
        let reading: String?
        let meaning: String

        /// Keep the actual dictionary entry and trace whenever they explain
        /// the word. A lesson definition must be labelled, never grafted on
        /// to an unrelated prefix hit or interpreted as Yomitan markup.
        func fallback(after first: LookupResult?, scan: String? = nil) -> LookupResult? {
            let top = JapaneseTap.dictionaryQuery(first.map(JapaneseTap.matched) ?? "")
            let normalized = JapaneseTap.dictionaryQuery(surface)
            guard normalized.hasPrefix(top), normalized.utf16.count > top.utf16.count,
                  JapaneseTap.dictionaryQuery(scan ?? surface).hasPrefix(normalized),
                  let reading, reading.range(of: #"^[ぁ-ゖァ-ヺー]{1,40}$"#, options: .regularExpression) != nil,
                  !meaning.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, meaning.utf16.count <= 512,
                  meaning.range(of: #"(?i)^\s*(?:gloss unavailable|no (?:gloss|translation) available|text supplied by the current game event|game.supplied|[-—…?])"#, options: .regularExpression) == nil,
                  maySupply(surface: normalized, top: top, hasTrace: first.map { !$0.trace.isEmpty } ?? false),
                  let data = try? JSONEncoder().encode(meaning) else { return nil }
            var entry = LookupResult()
            entry.matched = std.string(JapaneseTap.originalPrefix(scan ?? surface, surface))
            entry.deinflected = std.string(surface)
            entry.term.expression = entry.deinflected
            entry.term.reading = std.string(reading)
            var gloss = GlossaryEntry()
            gloss.dict_name = std.string("Study")
            gloss.glossary = std.string(String(decoding: data, as: UTF8.self))
            entry.term.glossaries.push_back(gloss)
            return entry
        }

        // Same admission rules as Java JapaneseTap.useStudy.
        private func maySupply(surface: String, top: String, hasTrace: Bool) -> Bool {
            func matches(_ pattern: String) -> Bool {
                surface.range(of: pattern, options: .regularExpression) != nil
            }
            if matches(#"^(?:[\p{Han}々ァ-ヺー]{2,16}|\p{Han})$"#) { return true }
            guard !surface.hasSuffix("～"), !surface.hasSuffix("〜"),
                  matches(#"^[\p{Han}々ぁ-ゖァ-ヺー・〜～]{1,12}$"#) else { return false }
            if meaning.range(of: #"(?i)\b(name|nickname|surname|sound|gasp|laughter|exclamation|interjection|sigh|stutter|drawn[- ]out|expressive|mimetic)\b"#, options: .regularExpression) != nil ||
                ["さん", "くん", "ちゃん", "さま", "先輩", "先生"].contains(where: surface.hasSuffix) ||
                matches(#"^[おご][\p{Han}々]{2,6}$"#) { return true }
            guard !hasTrace else { return false }
            return matches(#"^[ぁ-ゖァ-ヺー〜～]{1,9}$"#) ||
                surface.unicodeScalars.last?.properties.isIdeographic == true ||
                surface.dropFirst(top.count).range(of: #"^[っッーぁぃぅぇぉァィゥェォ〜～]{1,4}$"#, options: .regularExpression) != nil ||
                ["の", "と", "に", "で", "は", "な"].contains(where: surface.hasSuffix)
        }
    }
}

/// A dictionary hit owns its glosses, reading, headword and trace. Extend only the hit
/// whose native trace proves the construction, even when another homophone ranked first.
nonisolated enum JapaneseTap {
    struct Step {
        let name: String
        let meaning: String
        init(_ name: String, _ meaning: String) {
            self.name = name
            self.meaning = meaning
        }
        var group: TransformGroup {
            var group = TransformGroup()
            group.name = std.string(name)
            group.description = std.string(meaning)
            return group
        }
    }

    static func matched(_ hit: LookupResult) -> String { cxxStringToSwift(hit.matched) }
    static func expression(_ hit: LookupResult) -> String { cxxStringToSwift(hit.term.expression) }
    static func trace(_ hit: LookupResult) -> [String] { hit.trace.map { cxxStringToSwift($0.name) } }

    private static func sameSpelling(_ word: String, _ term: String) -> Bool {
        func folded(_ c: Unicode.Scalar) -> UInt32 {
            (0x30A1...0x30F6).contains(c.value) ? c.value - 0x60 : c.value
        }
        return word.unicodeScalars.elementsEqual(term.unicodeScalars) { folded($0) == folded($1) }
    }

    private static func canEmphasize(_ hit: LookupResult, top: String, ending: Substring) -> Bool {
        guard !top.allSatisfy({ "ーっッ".contains($0) }), !expression(hit).isEmpty else { return false }
        if ending.first == "ー", top.unicodeScalars.allSatisfy({
            (0x30A1...0x30FA).contains($0.value) || $0.value == 0x30FC
        }) { return false } // The vowel may be part of a katakana name.
        guard let outer = hit.trace.first else {
            let term = expression(hit)
            switch (top, term) {
            case ("みんな", "皆"), ("みな", "皆"), ("あなた", "貴方"), ("あなた", "貴女"),
                 ("あんた", "貴方"), ("やつ", "奴"), ("ぼく", "僕"), ("だめ", "駄目"),
                 ("ほんと", "本当"), ("ほんとう", "本当"), ("ばか", "馬鹿"), ("ばか", "莫迦"):
                return true
            default: break
            }
            return sameSpelling(top, term) ||
                (ending.first == "ー" && top.utf16.count >= 3 && (top.unicodeScalars.last?.value ?? 0) <= 0x3096 &&
                 term.last == top.last)
        }
        return ["-た", "-て", "-ます", "negative", "imperative", "volitional", "-いる", "-たい", "-ください", "-え"]
            .contains(cxxStringToSwift(outer.name))
    }

    static func clauseEnd(_ tail: Substring) -> Bool {
        let end = tail.first == "っ" || tail.first == "か" ? tail.dropFirst() : tail
        return end.first.map { "。！？!?…．、，」』）ー〜～".contains($0) } ?? true
    }

    /// In the absence of a lesson, try a dropped う only at a clause boundary.
    private static func clippedVolitional(scan: String, top: String, lookup: (String) -> [LookupResult]) -> LookupResult? {
        guard scan.utf8.count > top.utf8.count else { return nil }
        let short: Substring
        let polite: Bool
        if top.count < 2, let first = scan.unicodeScalars.first, first.properties.isIdeographic,
           let vowel = scan.dropFirst().first, "こごそぼろお".contains(vowel) {
            short = scan.prefix(2)
            polite = false
        } else if !top.isEmpty, scan.utf8.dropFirst(top.utf8.count).starts(with: "ましょ".utf8) {
            short = scan.prefix(top.count + 3)
            polite = true
        } else { return nil }
        guard clauseEnd(scan.dropFirst(short.count)) else { return nil }
        let full = String(short) + "う"
        for verb in lookup(full) where matched(verb) == full && !expression(verb).isEmpty {
            let steps = trace(verb)
            if polite ? steps.starts(with: ["volitional", "-ます"]) : steps == ["volitional"] {
                return extending(verb, to: String(short), steps: [
                    Step("〜う省略", "Casual volitional with final う dropped.")
                ])
            }
        }
        return nil
    }

    /// Native order is outside-in. DictionaryEntry reverses it for the popup.
    static func extending(_ hit: LookupResult, to surface: String, steps: [Step],
                                  replacing count: Int = 0) -> LookupResult {
        var result = hit
        result.matched = std.string(surface)
        result.trace.clear()
        for step in steps { result.trace.push_back(step.group) }
        for group in hit.trace.dropFirst(count) { result.trace.push_back(group) }
        return result
    }

    /// Keep three UTF-16 units on the same line, allowing two raw units
    /// per voiced kana. A speaker dash alone supplies no preceding context.
    static func context(_ prefix: String) -> String {
        func tail(_ text: String, _ limit: Int) -> String {
            let units = text.utf16.suffix(limit)
            guard let first = units.first else { return "" }
            return String(decoding: units.dropFirst((0xDC00...0xDFFF).contains(first) ? 1 : 0), as: UTF16.self)
        }
        let units = tail(prefix, 6).unicodeScalars
        let start = units.lastIndex(where: { "\r\n\u{85}\u{2028}\u{2029}".unicodeScalars.contains($0) })
            .map { units.index(after: $0) } ?? units.startIndex
        let line = units[start...]
        let body = line.drop(while: { $0.properties.isWhitespace || "-－–—―".unicodeScalars.contains($0) })
        let speaker = line[..<body.startIndex].contains { "-－–—―".unicodeScalars.contains($0) }
        return tail(dictionaryQuery(String(speaker || body.isEmpty ? body : line)), 3)
    }

    /// Without a frequency dictionary, 行る and 繰る can appear first. Resolve
    /// these ties before attaching an ending, keeping both native entries.
    private static func preferCommonVerb(top: String, hits: [LookupResult]) -> [LookupResult] {
        guard top.hasPrefix("行っ") || top == "くれば", let first = hits.first, !first.trace.isEmpty else { return hits }
        let preferred: String
        switch (top == "くれば", expression(first)) {
        case (true, "繰る"): preferred = "来る"
        case (false, "行る"): preferred = "行く"
        default: return hits
        }
        let steps = trace(first)
        guard let index = hits.firstIndex(where: {
            matched($0) == top && expression($0) == preferred && trace($0) == steps
        }) else { return hits }
        var ordered = hits
        let verb = ordered.remove(at: index)
        ordered.insert(verb, at: 0)
        return ordered
    }

    static func rank(_ scan: String, precedingText: String = "", scanLength: Int = 16,
                     hint: String?, hits: [LookupResult],
                     lookup: (String) -> [LookupResult]) -> [LookupResult] {
        let query = dictionaryQuery(scan)
        let precedingText = precedingText.isEmpty ? "" : context(precedingText)
        let hint = hint.map(dictionaryQuery)
        if query.utf8.elementsEqual(scan.utf8) {
            return rankQuery(scan, precedingText: precedingText, scanLength: scanLength,
                             hint: hint, hits: hits, lookup: lookup)
        }
        func folded(_ results: [LookupResult]) -> [LookupResult] {
            results.map { hit in
                var copy = hit
                copy.matched = std.string(dictionaryQuery(matched(hit)))
                return copy
            }
        }
        let consumed = scan.unicodeScalars.count - query.unicodeScalars.count
        var ranked = rankQuery(query, precedingText: precedingText, scanLength: scanLength - consumed,
                               hint: hint, hits: folded(hits), lookup: { folded(lookup($0)) })
        // Keep offsets in original UTF-16. Canonical String equality alone
        // cannot tell whether a decomposed dakuten is still in the highlight.
        var prefixes = [String: String]()
        var prefix = ""
        for scalar in scan.unicodeScalars {
            prefix.unicodeScalars.append(scalar)
            prefixes[foldKana(prefix)] = prefix
        }
        for i in ranked.indices {
            if let original = prefixes[matched(ranked[i])] {
                ranked[i].matched = std.string(original)
            }
        }
        return ranked
    }

    private static func rankQuery(_ scan: String, precedingText: String, scanLength: Int,
                                  hint: String?, hits: [LookupResult],
                                  lookup: (String) -> [LookupResult]) -> [LookupResult] {
        let hint = hint.flatMap { !$0.isEmpty && scan.hasPrefix($0) ? $0 : nil }
        let top = hits.first.map(matched) ?? ""
        guard scan.hasPrefix(top) else { return hits }
        let hits = preferCommonVerb(top: top, hits: hits)
        func promote(_ hit: LookupResult) -> [LookupResult] {
            var result = [hit]
            result.reserveCapacity(hits.count + 1)
            for index in hits.indices where hits[index].term.expression != hit.term.expression ||
                hits[index].term.reading != hit.term.reading {
                result.append(hits[index])
            }
            return result
        }

        if hint == nil, let name = JapaneseNames.honorific(scan, hits) {
            return promote(name)
        }
        if scan.hasPrefix("でした"), top.count < 3, hint != "で",
           let copula = lookup("です").first(where: { matched($0) == "です" && expression($0) == "です" }) {
            return promote(extending(copula, to: "でした", steps: [Step("〜でした", "Polite past of です.")]))
        }

        let complete = scan.unicodeScalars.count < scanLength
        if hint == nil, complete, let verb = clippedVolitional(scan: scan, top: top, lookup: lookup) {
            return promote(verb)
        }
        // With a verified lesson, its exact boundary can also justify a mid-clause form.
        if let hint, top.count < hint.count, !scan.dropFirst(hint.count).hasPrefix("う"),
           hint.hasSuffix("ましょ") || hint.range(of: #"\p{Han}.*[こごそとぼもろおよ]$"#, options: .regularExpression) != nil {
            let full = hint + "う"
            if let verb = lookup(full).first(where: { matched($0) == full && trace($0).first == "volitional" }) {
                return promote(extending(verb, to: hint, steps: [Step("〜う省略", "Casual volitional with final う dropped.")]))
            }
        }
        if let hint, top.utf16.count <= 1, hint.utf16.count >= 3, hint.first == "お",
           hint.unicodeScalars.dropFirst().first?.properties.isIdeographic == true {
            let stem = String(hint.dropFirst())
            if let verb = lookup(stem).first(where: { matched($0) == stem && trace($0) == ["continuative"] }) {
                return promote(extending(verb, to: hint, steps: [Step("お〜", "Polite お before a verb stem.")]))
            }
        }
        guard let first = hits.first, !top.isEmpty else { return hits }
        let rest = String(scan.dropFirst(top.count))
        // In 聞いてよかった the よ starts よかった, whereas 入れてよ is
        // a complete request. Confirm the same verb has an actual plain て-form.
        if (top.hasSuffix("てよ") || top.hasSuffix("でよ")),
           startsYoi(rest),
           trace(first).starts(with: ["imperative", "-いる", "-て"]) {
            let plain = String(top.dropLast())
            if let verb = lookup(plain).first(where: {
                matched($0) == plain && expression($0) == expression(first) && trace($0).first == "-て"
            }) { return promote(verb) }
        }
        if let hint {
            if hint == "連れてって", top == "連れて",
               let verb = lookup("連れて行って").first(where: {
                   matched($0) == "連れて行って" && expression($0) == "連れて行く" && trace($0) == ["-て"]
               }) {
                return promote(extending(verb, to: hint, steps: [
                    Step("〜てって", "Spoken contraction of 連れて行って (take along).")
                ]))
            }
            if hint.count > top.count, let form = lessonForm(hint, top: top, rest: rest, complete: complete,
                                                            hits: hits, lookup: lookup) {
                return promote(form)
            }
            if hint.count < top.count, let form = shorterHint(hint, scan: scan, top: top, rest: rest,
                                                             hits: hits, lookup: lookup) {
                return promote(form)
            }
        }
        // Avoid copying native rows and inspecting traces on ordinary taps.
        let contracted = top.hasSuffix("なくちゃ") || top.hasSuffix("なくっちゃ")
        if contracted || rest.unicodeScalars.first.map({ "っちでとにもしはなやづいたほ欲".unicodeScalars.contains($0) }) == true {
            for row in hits {
                let base = matched(row)
                guard base == top || (contracted && base.hasSuffix("なく")) else { break }
                guard !row.trace.isEmpty else { continue }
                let tail = base == top ? rest : String(scan.dropFirst(base.count))
                if let result = extended(row, top: base, rest: tail, hint: hint),
                   matched(result).count >= top.count { return promote(result) }
            }
        }

        if let hint, hint.count > top.count, let next = rest.first, "しすさせ".contains(next),
           top.range(of: #"^[\p{Han}々ァ-ヺー]{2,12}$"#, options: .regularExpression) != nil {
            let suffix = String(hint.dropFirst(top.count))
            if let suru = lookup(suffix).first(where: { matched($0) == suffix && expression($0) == "する" }) {
                var noun = first
                noun.matched = std.string(hint)
                noun.trace = suru.trace
                noun.trace.push_back(Step("〜する", "する turns this noun into a verb.").group)
                return promote(noun)
            }
        }
        if let expected = suruTransform(top, rest: rest, hint: hint) {
            func verified(_ row: LookupResult) -> Bool {
                matched(row) == top && expression(row) == "する" && trace(row).first == expected
            }
            if !verified(first), let verb = hits.first(where: verified)
                ?? (hits.count >= 16 && scan != top ? lookup(top).first(where: verified) : nil) {
                return promote(verb)
            }
        }
        if hint == nil || (hint?.count ?? 0) > top.count,
           let spoken = spoken(top: top, rest: rest, complete: complete, hits: hits, lookup: lookup),
           hint == nil || matched(spoken) == hint {
            return promote(spoken)
        }
        // Without a verified row, a final っ can mark a clipped utterance. Never
        // swallow the start of a following word or a scan truncated at its limit.
        if let next = rest.unicodeScalars.first, "ーっッぁぃぅぇぉ".unicodeScalars.contains(next),
           let kana = top.unicodeScalars.last, (0x3041...0x3096).contains(kana.value) || (0x30A1...0x30FA).contains(kana.value) || kana.value == 0x30FC {
            var ending = (hint ?? scan).dropFirst(top.count)
            if hint == nil, next == "ー", top.utf16.count >= 2, kana.value <= 0x3096 {
                let marks = ending.prefix(while: { $0 == "ー" })
                if let after = ending.dropFirst(marks.count).unicodeScalars.first, after != "ッ",
                   after.properties.isIdeographic || (0x30A1...0x30FA).contains(after.value) {
                    ending = marks
                }
            }
            if !ending.isEmpty, ending.count <= 4, hint != nil || complete || ending.count < rest.count,
               ending.allSatisfy({ "ーっッ".contains($0) }) || drawnOut(ending, after: top.last),
               canEmphasize(first, top: top, ending: ending) {
                let meaning: String
                if ending.allSatisfy({ $0 == "っ" || $0 == "ッ" }) {
                    meaning = "Abrupt, emphatic stop."
                } else if ending.contains("っ") || ending.contains("ッ") {
                    meaning = "A drawn-out sound with an emphatic stop."
                } else {
                    meaning = "The final sound is drawn out."
                }
                let label = Step("〜" + ending, meaning)
                return promote(extending(first, to: top + ending, steps: [label]))
            }
        }
        if hint == nil, let suffix = ending(top: top, rest: rest, complete: complete, hits: hits, lookup: lookup) {
            return promote(suffix)
        }
        if hint == nil, let ending = grammarEnding(complete: complete, precedingText: precedingText,
                                                    top: top, scan: scan, hits: hits) {
            return promote(ending)
        }
        if hint == nil, let preferred = preferredForm(top: top, scan: scan, hits: hits) {
            return promote(preferred)
        }
        if hint == nil, let candidate = JapaneseBoundary.shared?.select(
            scan: scan, precedingText: precedingText, top: top, hits: hits, complete: complete, lookup: lookup
        ) {
            return promote(candidate)
        }
        if hint == nil, first.trace.isEmpty, let form = grammarForm(top: top, scan: scan, hits: hits) {
            return promote(form)
        }
        return hits
    }

    /// A literal homophone like 以内 can hide いる + negative. Require an actual
    /// analysis for the same surface, retaining that entry's own headword and trace.
    private static func preferredForm(top: String, scan: String, hits: [LookupResult]) -> LookupResult? {
        var form = top
        let lemma: String
        switch top {
        case "んだ", "んです", "じゃない":
            guard let expressionRow = hits.first(where: {
                matched($0) == top && expression($0) == top && $0.trace.isEmpty
            }) else { return nil }
            let gloss = top == "じゃない" ? "Conversational contraction of ではない."
                : top == "んだ" ? "Contraction of the explanatory のだ." : "Polite contraction of the explanatory のです."
            return extending(expressionRow, to: top, steps: [Step("〜" + top, gloss)])
        case "したん", "したんで":
            form = "した"
            lemma = "する"
        case "した", "して", "したい", "したら", "したり", "しない", "しよう", "すれば", "します":
            lemma = "する"
        case "いた", "いて", "いない", "いれば", "います":
            lemma = "いる"
        case "きた", "きて", "きてる", "こない":
            lemma = "来る"
        case "できた", "できて", "できれば":
            lemma = "出来る"
        case "行った", "行って", "行ってた", "行ってる", "行っている":
            guard hits.first?.trace.isEmpty == true else { return nil }
            lemma = "行く"
        case "やった", "やって":
            lemma = "やる"
        case "だった", "だったら", "だろう":
            guard let copula = hits.first(where: {
                matched($0) == "だ" && expression($0) == "だ" && $0.trace.isEmpty
            }) else { return nil }
            let gloss = top == "だった" ? "Plain past of the copula だ."
                : top == "だったら" ? "Conditional of だ. If that is the case."
                : "Tentative judgment or a request for confirmation."
            return extending(copula, to: top, steps: [Step("〜" + top, gloss)])
        default: return nil
        }
        for row in hits where matched(row) == form && expression(row) == lemma && !row.trace.isEmpty {
            if trace(row) == ["continuative"] { continue }
            let tail = String(scan.dropFirst(form.count))
            return extended(row, top: form, rest: tail, hint: nil) ?? row
        }
        return nil
    }

    // An aligned hint may disambiguate a homophone, but it cannot invent
    // a headword or split a verified inflection into stem and auxiliary.
    private static func shorterHint(_ hint: String, scan: String, top: String, rest: String,
                                    hits: [LookupResult], lookup: (String) -> [LookupResult]) -> LookupResult? {
        if top == "だったん", hint == "だっ",
           let hit = hits.first(where: { matched($0) == "だった" && expression($0) == "だった" }) { return hit }
        if top.hasPrefix("したん"), hint == "し" || hint == "した",
           let hit = hits.first(where: {
               matched($0) == "した" && expression($0) == "する" && trace($0) == ["-た"]
           }) { return hit }
        let particle = hint.count == 1 && "はがをにもへのとでよねぞかや".contains(hint.first!)
        let literal = hits[0].trace.isEmpty
        if !particle, literal {
            let lemma: String?
            switch hint {
            case "し", "すれ", "しよ", "さ": lemma = "する"
            case "い", "くれ": lemma = hint + "る"
            default: lemma = hint.unicodeScalars.first?.properties.isIdeographic == true ? hint + "る" : nil
            }
            if let lemma {
                for row in hits {
                    guard matched(row) == top else { break }
                    if expression(row) == lemma && !row.trace.isEmpty {
                        return extended(row, top: top, rest: rest, hint: hint) ?? row
                    }
                }
            }
        }
        let tail = String(top.dropFirst(hint.count))
        let function: Bool
        switch hint {
        case "こんな", "そんな", "あんな", "どんな", "さん": function = true
        case "なんて", "なんか", "とか", "もう", "もっと", "なら", "たら", "ば", "こと":
            function = !rest.isEmpty && tail == "い"
        case "ちゃ": function = scan.hasPrefix("ちゃいけ")
        case "ない": function = scan.hasPrefix("ないだろ") || scan.hasPrefix("ないじゃ")
        case "もん": function = ["もんだ", "もんな", "もんね"].contains(where: scan.hasPrefix)
        case "な": function = top == "な気"
        case "から": function = tail.first.map { "さいサ気ね".contains($0) } ?? false
        default:
            function = ["さん", "ちゃん", "くん", "さま"].contains(where: scan.dropFirst(hint.count).hasPrefix)
                && hint.range(of: #"^[ァ-ヺー]{2,12}$"#, options: .regularExpression) != nil
        }
        if !function && !particle {
            guard literal else { return nil }
            if (hint == "なら" || hint == "いけ"), let next = tail.first, "なぬんね".contains(next) { return nil }
            if hint == "し" && ["て", "たい", "ない", "よう"].contains(tail) ||
               ["る", "い", "する", "した", "して", "た"].contains(tail) ||
               tail == "だ" && hint.utf16.count > 1 && hint.hasSuffix("ん") { return nil }
        }
        var alternative: LookupResult?
        for row in hits where matched(row) == hint {
            if expression(row) == hint && row.trace.isEmpty { return row }
            if !function && alternative == nil { alternative = row }
        }
        if let alternative { return alternative }
        guard hits.count >= 16, function || particle else { return nil }
        return lookup(hint).first { matched($0) == hint && expression($0) == hint && $0.trace.isEmpty }
    }

    private static func lessonForm(_ hint: String, top: String, rest: String, complete: Bool,
                                   hits: [LookupResult], lookup: (String) -> [LookupResult]) -> LookupResult? {
        let extra = String(hint.dropFirst(top.count))
        let first = hits[0]
        let chain = trace(first)
        func attach(_ label: String, _ meaning: String) -> LookupResult {
            extending(first, to: hint, steps: [Step(label, meaning)])
        }
        if top.utf16.count > 1, chain.isEmpty, hasTag(first, "adj-na") {
            if extra == "に", !adjectiveBoundary(rest, complete: complete) { return nil }
            let meanings = ["に": "Adverbial form.", "だ": "Plain predicative form.",
                            "です": "Polite predicative form.", "だった": "Past form.",
                            "なら": "Conditional form.", "で": "Connective form."]
            if let meaning = meanings[extra] { return attach("な形容詞＋" + extra, meaning) }
        }
        if chain.isEmpty, top == expression(first),
           ["だ", "です", "んだ", "の", "なんだ", "そうだ", "じゃない"].contains(top) {
            let meanings = ["ね": "Seeks agreement.", "よ": "Emphasizes information for the listener.",
                            "ぞ": "Adds force to an assertion.", "な": "Expresses reflection or emphasis.",
                            "よね": "Asks the listener to confirm an assertion.",
                            "よな": "Emphasis with a request for agreement.", "か": "Question or uncertainty."]
            if let meaning = meanings[extra] { return attach("〜" + extra, meaning) }
        }
        if extra == "だ", top.hasSuffix("てん") || top.hasSuffix("でん"),
           let row = hits.first(where: {
               matched($0) == top && trace($0).starts(with: ["-ん", "-いる", "-て"])
           }) {
            return extending(row, to: hint, steps: [
                Step("〜んだ", "Spoken explanation, with のだ shortened to んだ.")
            ], replacing: 1)
        }
        if chain.first == "-て" && extra == "から" { return attach("〜てから", "After doing.") }
        if chain.first == "-く" {
            let meanings = ["なる": "Become.", "なって": "Become, connective form.", "なった": "Became.",
                            "なれば": "If it becomes.", "なります": "Become, polite form."]
            if let meaning = meanings[extra] { return attach("〜く" + extra, meaning) }
        }
        if chain == ["continuative"] {
            let suffixes = [("終わ", "終わる", "Finish doing."), ("始め", "始める", "Begin doing."),
                            ("続け", "続ける", "Continue doing.")]
            for (start, lemma, gloss) in suffixes where extra.hasPrefix(start) {
                if let suffix = lookup(extra).first(where: { matched($0) == extra && expression($0) == lemma }) {
                    return combined(first, suffix, Step("〜" + lemma, gloss))
                }
            }
        }
        if extra == "な" {
            for (index, row) in hits.enumerated() {
                guard matched(row) == top else { break }
                if !row.trace.isEmpty { continue }
                if isVerb(row) {
                    return extending(row, to: hint, steps: [
                        Step("禁止のな", "After a dictionary-form verb, な can express a prohibition.")
                    ])
                }
                if index == 0, hasTag(row, "adj-na"), adjectiveBoundary(rest, complete: complete) {
                    return attach("な形容詞＋な", "Links a な-adjective to a noun.")
                }
            }
        }
        return nil
    }

    static func startsYoi(_ rest: String) -> Bool {
        ["かった", "ければ", "く", "い"].contains(where: rest.hasPrefix)
    }

    private static func suruTransform(_ top: String, rest: String, hint: String?) -> String? {
        let label: String
        let context: [String]
        switch top {
        case "しない": (label, context) = ("negative", ["で", "と", "よう", "こと", "んだ", "です", "ほう"])
        case "した": (label, context) = ("-た", ["こと", "ほう", "方が", "んだ", "んです", "のに", "あと"])
        case "して": (label, context) = ("-て", ["ほしい", "欲しい", "ください", "下さい", "もいい", "もら", "くれ"])
        case "したい": (label, context) = ("-たい", ["です", "んだ", "と思", "こと", "のに"])
        case "しよう": (label, context) = ("volitional", ["と", "か", "ぜ", "よ", "ね"])
        default: return nil
        }
        return hint == top || hint == "し" || context.contains(where: rest.hasPrefix) ? label : nil
    }

    static func extended(_ hit: LookupResult, top: String, rest: String, hint: String?) -> LookupResult? {
        let names = trace(hit)
        let separate = top == hint
        func extend(_ extra: String, _ step: Step, replacing count: Int = 0) -> LookupResult {
            extending(hit, to: top + extra, steps: [step], replacing: count)
        }
        func obligation(_ tail: String) -> String? {
            ["いけません", "なりません", "いけない", "ならない"].first(where: tail.hasPrefix)
        }
        func duty(_ ending: String) -> Step {
            Step("〜" + ending, "With a negative conditional, expresses an obligation to do something.")
        }
        if top.hasSuffix("なく"), rest.hasPrefix("たって"), names.starts(with: ["-く", "negative"]) {
            return extend("たって", Step("〜なくたって", "Informal なくても, even without doing."), replacing: 1)
        }
        if top.hasSuffix("なく"), names.starts(with: ["-く", "negative"]),
           let suffix = ["っちゃ", "ちゃ"].first(where: rest.hasPrefix) {
            let conditional = Step("〜なく" + suffix, "Contraction of なくては. Often implies “have to” on its own.")
            if let tail = obligation(String(rest.dropFirst(suffix.count))) {
                return extending(hit, to: top + suffix + tail, steps: [duty(tail), conditional], replacing: 1)
            }
            return extend(suffix, conditional, replacing: 1)
        }
        if top.hasSuffix("く"), names.first == "-く", rest.hasPrefix("って") {
            return extend("って", Step("〜くって", "Colloquial connective form of an い-adjective, like くて."), replacing: 1)
        }
        guard !separate else { return nil }
        if (top.hasSuffix("なきゃ") || top.hasSuffix("なければ")), names.contains("negative"),
           names.contains("-ば"), let ending = obligation(rest) {
            return extend(ending, duty(ending))
        }
        if top.hasSuffix("ない"), names.first == "negative" {
            if rest.hasPrefix("で"), !["です", "でし", "では", "でも"].contains(where: rest.hasPrefix) {
                if rest.hasPrefix("でください") {
                    return extend("でください", Step("〜ないでください", "Polite request not to do something."))
                }
                if rest.hasPrefix("でくれ"),
                   rest.dropFirst(3).first.map({ "よっ。！？!?、」』".contains($0) }) ?? true ||
                   (rest.hasPrefix("でくれな") && (rest.dropFirst(4).unicodeScalars.first.map(delimiters.contains) ?? true)) {
                    return extend("でくれ", Step("〜ないでくれ", "Direct request not to do something."))
                }
                return extend("で", Step("〜ないで", "Without doing something, or a negative request."))
            }
            if rest.hasPrefix("と"), let tail = obligation(String(rest.dropFirst())) {
                return extending(hit, to: top + "と" + tail, steps: [
                    duty(tail), Step("〜ないと", "If one does not.")
                ])
            }
            if rest.hasPrefix("と"), hint == top + "と" {
                return extend("と", Step("〜ないと", "If one does not. Often implies “must” when the consequence is left unsaid."))
            }
        }
        if top.hasSuffix("ず"), names.first == "-ず", rest.hasPrefix("に") {
            return extend("に", Step("〜ずに", "Without doing something."), replacing: 1)
        }
        if names.first == "-ば", top.hasSuffix("ば"), rest.hasPrefix("いい"), hint == nil || hint == top + "いい" {
            return extend("いい", Step("〜ばいい", "Suggests what someone should do, or asks for advice."))
        }
        if names.first == "-て", top.hasSuffix("て") || top.hasSuffix("で") {
            if let ending = ["もいい", "ほしい", "欲しい"].first(where: rest.hasPrefix),
               hint == nil || hint == top + ending {
                return extend(ending, Step("〜て" + ending, ending == "もいい"
                    ? "Gives or asks for permission." : "Expresses a wish for someone to do something."))
            }
            if rest.hasPrefix("も"), hint == top + "も" {
                return extend("も", Step("〜ても／でも", "Even if, or even though."))
            }
            if let ending = ["はいけません", "はいけない"].first(where: rest.hasPrefix) {
                return extend(ending, Step("〜" + top.suffix(1) + ending, "Prohibition. One must not do this."))
            }
        }
        if names.first == "continuative", let stem = ["やす", "にく", "づら"].first(where: rest.hasPrefix) {
            let ease = Step("〜" + stem + "い", stem == "やす" ? "Easy to do." : "Difficult to do.")
            let endings = [
                ("くなかった", "Negative past."), ("かった", "Past."), ("くない", "Negative."),
                ("くて", "Connective form."), ("ければ", "Conditional."), ("い", ""), ("く", "Adverbial form.")
            ]
            let ending = rest.dropFirst(stem.count)
            for (suffix, meaning) in endings where ending.hasPrefix(suffix) {
                let steps = suffix == "い" ? [ease] : [Step("〜" + suffix, meaning), ease]
                return extending(hit, to: top + stem + suffix, steps: steps)
            }
        }
        return nil
    }
}
