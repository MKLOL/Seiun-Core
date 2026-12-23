// SPDX-License-Identifier: GPL-3.0-or-later

import CHoshiDicts
import CxxStdlib
import Foundation

nonisolated extension JapaneseTap {
    static func hasTag(_ hit: LookupResult, _ tag: Substring) -> Bool {
        hit.term.glossaries.contains {
            cxxStringToSwift($0.definition_tags).split(separator: " ").contains(tag)
        }
    }

    static func isVerb(_ hit: LookupResult) -> Bool {
        func verb(_ tag: Substring) -> Bool {
            tag.hasPrefix("v1") || tag.hasPrefix("v5") || tag.hasPrefix("vs-") || tag == "vk" || tag == "vz"
        }
        // Bare vs also marks nouns that take する. It cannot license 禁止のな.
        return hit.term.glossaries.contains {
            cxxStringToSwift($0.definition_tags).split(separator: " ").contains(where: verb)
        }
    }

    static func isIAdjective(_ hit: LookupResult) -> Bool {
        hasTag(hit, "adj-i") || hasTag(hit, "adj-ix")
    }

    private static func nounStart(_ unit: Unicode.Scalar) -> Bool {
        unit.properties.isIdeographic || (0x30A1...0x30FA).contains(unit.value)
    }

    /// Only a repeated vowel that agrees with the preceding mora is emphasis.
    /// The wave dash alone is often punctuation.
    static func drawnOut(_ ending: Substring, after previous: Character?) -> Bool {
        guard let vowel = ending.first, let previous else { return false }
        let compatible: String
        switch vowel {
        case "ぁ": compatible = "ぁあかがさざただなはばぱまゃやらわ"
        case "ぃ": compatible = "ぃいきぎしじちぢにひびぴみり"
        case "ぅ": compatible = "ぅうくぐすずつづぬふぶぷむゅゆる"
        case "ぇ": compatible = "ぇえけげせぜてでねへべぺめれ"
        case "ぉ": compatible = "ぉおこごそぞとどのほぼぽもょよろを"
        default: return false
        }
        return compatible.contains(previous) && ending.drop(while: { $0 == vowel })
            .drop(while: { $0 == "〜" || $0 == "～" }).allSatisfy { "ーっッ".contains($0) }
    }

    private static func hiragana(_ word: String) -> Bool {
        word.utf16.count >= 2 && word.unicodeScalars.allSatisfy { (0x3041...0x3096).contains($0.value) }
    }

    static func adjectiveBoundary(_ rest: String, complete: Bool) -> Bool {
        let after = rest.unicodeScalars.dropFirst()
        guard let next = after.first else { return rest == "に" && complete }
        if rest.first == "に" {
            // A noun also tagged adj-na can precede a case particle.
            if "対関比沿良悪晒曝".unicodeScalars.contains(next) ||
                ["いい", "よい", "さら", "つい", "つき", "よる", "よっ"].contains(where: rest.dropFirst().hasPrefix) { return false }
            return nounStart(next) ||
                ((0x3042...0x3093).contains(next.value) && !"はもゃへとてのをがぎ".unicodeScalars.contains(next))
        }
        if nounStart(next) { return true }
        return ["もの", "こと", "ひと", "やつ", "まま", "ところ"].contains(where: rest.dropFirst().hasPrefix)
    }

    private static func explanatoryStep(_ ending: String) -> Step {
        switch ending {
        case "んの": return Step("〜んの", "Spoken るの shortened to んの in a question or explanation.")
        case "んです": return Step("〜んです", "Polite explanatory のです in speech.")
        default: return Step("〜んだ", "Spoken explanation, with のだ shortened to んだ.")
        }
    }

    // In 読んでんの and 読んでんだ the ん does not negate 読んでいる.
    // Require a final の so a noun followed by possessive の remains available.
    private static func progressiveEnding(_ rest: Substring) -> String? {
        if rest.hasPrefix("んの") {
            var tail = rest.dropFirst(2)
            if let particle = tail.first, "よねさ".contains(particle) { tail = tail.dropFirst() }
            return clauseEnd(tail) ? "んの" : nil
        }
        if rest.hasPrefix("んだ"), clauseEnd(rest.dropFirst(2)) || rest.hasPrefix("んだけど") || rest.hasPrefix("んだから") {
            return "んだ"
        }
        return explanation(rest)
    }

    private static func suruStart(_ rest: String) -> Bool {
        guard let second = rest.dropFirst().first else { return false }
        switch rest.first {
        case "し": return "たてますよろなちと".contains(second)
        case "す": return "るれ".contains(second)
        case "さ": return "れせ".contains(second)
        case "せ": return "ずよぬ".contains(second)
        default: return false
        }
    }

    /// The noun owns the definition. Keep the second verb's native transformations
    /// before the compound marker in the outside-in trace used by the popup.
    static func combined(_ base: LookupResult, _ suffix: LookupResult, _ label: Step) -> LookupResult {
        var result = base
        result.matched = std.string(matched(base) + matched(suffix))
        result.trace = suffix.trace
        result.trace.push_back(label.group)
        for step in base.trace { result.trace.push_back(step) }
        return result
    }

    private static func verbalNoun(top: String, rest: String, hits: [LookupResult],
                                   lookup: (String) -> [LookupResult]) -> LookupResult? {
        guard (2...12).contains(top.utf16.count), suruStart(rest),
              top.unicodeScalars.allSatisfy({ nounStart($0) || $0 == "々" || $0 == "ー" })
                || (top.utf16.count >= 3 && hasTag(hits[0], "vs")),
              let noun = hits.enumerated().prefix(while: { matched($0.element) == top }).first(where: { i, row in
                  guard row.trace.isEmpty, hasTag(row, "vs") else { return false }
                  let term = expression(row)
                  return term == top || (i == 0 && !term.isEmpty && hiragana(top))
              })?.element else { return nil }

        // One query, only after a real vs sense. A few fixed continuations
        // can outrank the verb. Still require its own analysis in this batch.
        let plainTe = rest.hasPrefix("してよ") && (rest == "してよ" || startsYoi(String(rest.dropFirst(3))))
        let verbs = lookup(plainTe || rest.hasPrefix("してもいい") ? "して" : rest)
        guard var form = verbs.first.map(matched), rest.hasPrefix(form), hiragana(form) else { return nil }
        // A longer homophone can hide した. Keep the exact past of する from this batch.
        let ending = form.hasPrefix("した") ? explanation(rest.dropFirst(2)) : nil
        if let ending, form.count <= 2 + ending.count { form = "した" }
        if form == "すると" { form = "する" }
        if form == "したば", rest.hasPrefix("したばかり") { form = "した" }
        if form.hasPrefix("しようと") { form = "しよう" }
        for verb in verbs {
            let found = matched(verb)
            if found.utf16.count > form.utf16.count { continue }
            guard found == form else { break }
            guard expression(verb) == "する" else { continue }
            let steps = trace(verb)
            let label = Step("〜する", "する turns this noun into a verb.")
            if form == "した", let ending, steps == ["-た"] {
                return combined(noun, extending(verb, to: form + ending, steps: [explanatoryStep(ending)]), label)
            }
            if form == "してん", steps == ["-ん", "-いる", "-て"],
               let ending = progressiveEnding(rest.dropFirst(2)) {
                let spoken = extending(verb, to: "して" + ending, steps: [explanatoryStep(ending)], replacing: 1)
                return combined(noun, spoken, label)
            }
            guard steps.isEmpty == (form == "する"), steps.first != "continuative", steps.first != "-げ",
                  !steps.starts(with: ["-ん", "-いる", "-て"]) else { continue }
            let remaining = String(rest.dropFirst(form.count))
            let longer = remaining.isEmpty || steps.isEmpty ? nil : extended(verb, top: form, rest: remaining, hint: nil)
            return combined(noun, longer ?? verb, label)
        }
        return nil
    }

    /// One lookup with the prefix removed. Preserve the verb's own stem
    /// analysis on requests, or a literal headword on nouns and adjectives.
    private static func honorific(_ prefix: String, rest: String, hits: [LookupResult]) -> LookupResult? {
        guard var first = hits.first else { return nil }
        var base = matched(first)
        guard !base.isEmpty, rest.hasPrefix(base) else { return nil }

        // 力になれる may outrank 力. Only separate it if we have the noun.
        if base.dropFirst().hasPrefix("にな"), let noun = hits.first(where: {
            matched($0) == String(rest.prefix(1)) && $0.trace.isEmpty && expression($0) == matched($0)
        }) {
            first = noun
            base = matched(noun)
        }
        let tail = rest.dropFirst(base.count)
        let kana = base.unicodeScalars.last.map { (0x3041...0x3096).contains($0.value) ||
            (0x30A1...0x30FA).contains($0.value) || $0 == "ー" } ?? false
        if prefix == "お", base.utf16.count >= 2, kana {
            // The した in したい, したくない or したら is not a standalone past.
            let suffix = ["しました", "したい", "した", "する"].first { candidate in
                guard tail.hasPrefix(candidate) else { return false }
                if candidate == "した", let next = tail.dropFirst(2).first, "くかけがりら".contains(next) { return false }
                return true
            } ?? ""
            let request = tail.hasPrefix("ください") || tail.hasPrefix("下さい")
            if !suffix.isEmpty || request ||
               ["した", "です", "にな", "いたし", "しま", "して", "願", "致し", "の"].contains(where: tail.hasPrefix) {
                for row in hits {
                    guard matched(row) == base else { break }
                    guard trace(row) == ["continuative"] else { continue }
                    let term = expression(row)
                    guard term.utf16.count >= 2, term.first == base.first else { continue }
                    let gloss: String
                    switch suffix {
                    case "しました": gloss = "Polite past humble form with お and a verb stem."
                    case "したい": gloss = "Want to do something, using the humble お and a verb stem."
                    case "した": gloss = "Past humble form with お and a verb stem."
                    case "する": gloss = "Humble form with お and a verb stem."
                    default: gloss = "Polite お before a verb stem."
                    }
                    return extending(row, to: prefix + base + suffix, steps: [Step("お〜" + suffix, gloss)])
                }
                if request { return nil }
            }
        }
        guard first.trace.isEmpty, base == expression(first), base.utf16.count > 1 || prefix == "お" else { return nil }
        let adjective = hasTag(first, "adj-na")
        if base.utf16.count > 1, kana, !adjective, !base.hasSuffix("い"), !hasTag(first, "vs") { return nil }
        if tail.unicodeScalars.first?.properties.isIdeographic == true, !base.hasSuffix("い"), !tail.hasPrefix("下さい") {
            return nil
        }
        let step = Step(prefix + "＋語", "Polite prefix before a noun or adjective.")
        if adjective, tail.first == "な", tail.dropFirst().unicodeScalars.first.map(nounStart) == true {
            return extending(first, to: prefix + base + "な", steps: [
                Step("な形容詞＋な", "Links a な-adjective to a noun."), step
            ])
        }
        return extending(first, to: prefix + base, steps: [step])
    }

    static func spoken(top: String, rest: String, complete: Bool, hits: [LookupResult],
                       lookup: (String) -> [LookupResult]) -> LookupResult? {
        guard let next = rest.unicodeScalars.first,
              top == "お" || top == "ご" || "もなしすさせだでのダ駄いけにっ始終続".unicodeScalars.contains(next),
              let first = hits.first else { return nil }
        switch next {
        case "も" where top.hasSuffix("て") || top.hasSuffix("で"):
            if rest.dropFirst().first.map({ !"らっのうーんしとどち".contains($0) }) ?? complete,
               !["もいな", "もいま", "もよか"].contains(where: rest.hasPrefix),
               trace(first).first == "-て", !expression(first).isEmpty {
                return extending(first, to: top + "も", steps: [Step("〜ても／でも", "Even if, or even though.")])
            }
        case "な", "に":
            if (top.utf16.count >= 2 || next == "な"), adjectiveBoundary(rest, complete: complete),
               first.trace.isEmpty, hasTag(first, "adj-na"), !expression(first).isEmpty,
               expression(first) == top || hiragana(top) {
                let meaning = next == "な" ? "Links a な-adjective to the noun it describes." : "Adverbial form of a な-adjective."
                return extending(first, to: top + String(next), steps: [Step("な形容詞＋" + String(next), meaning)])
            }
        case "し", "す", "さ", "せ":
            return verbalNoun(top: top, rest: rest, hits: hits, lookup: lookup)
        default: break
        }

        if top == "お" || top == "ご", next.properties.isIdeographic, first.trace.isEmpty {
            return honorific(top, rest: rest, hits: lookup(rest))
        }

        guard "だでのダ駄いけにもっ始終続".unicodeScalars.contains(next) else { return nil }
        func prohibition(_ verb: LookupResult, _ base: String, _ ending: String) -> LookupResult {
            extending(verb, to: base + ending, steps: [
                Step("〜" + base.suffix(2) + ending, "Must not do, with ては or では shortened to ちゃ or じゃ.")
            ])
        }
        if top.hasSuffix("ちゃ") || top.hasSuffix("じゃ") {
            if trace(first).first == "-ちゃ", !expression(first).isEmpty,
               let ending = ["ダメ", "だめ", "駄目", "いけない", "いけません"].first(where: rest.hasPrefix) {
                return prohibition(first, top, ending)
            }
        } else if next == "け", top.hasSuffix("ちゃい") || top.hasSuffix("じゃい"),
                  rest.hasPrefix("けない") || rest.hasPrefix("けません"),
                  trace(first).starts(with: ["continuative", "-ちゃう"]) {
            let base = String(top.dropLast())
            if let verb = lookup(base).first(where: {
                matched($0) == base && expression($0) == expression(first) && trace($0).first == "-ちゃ"
            }) {
                return prohibition(verb, base, rest.hasPrefix("けない") ? "いけない" : "いけません")
            }
        } else if top.hasSuffix("そう"), rest.hasPrefix("にない") || rest.hasPrefix("もない"),
                  trace(first).first == "-そう", !expression(first).isEmpty {
            let ending = String(rest.prefix(3))
            return extending(first, to: top + ending, steps: [Step("〜そう" + ending, "It seems unlikely to happen.")])
        } else if top.hasSuffix("てん") || top.hasSuffix("でん"),
                  let ending = progressiveEnding(("ん" + rest)[...]) {
            for row in hits.prefix(while: { matched($0) == top }) where trace(row).starts(with: ["-ん", "-いる", "-て"]) {
                let term = expression(row)
                guard (top.unicodeScalars.first?.properties.isIdeographic == true && term.first == top.first) ||
                      (top == "してん" && term == "する") || (top == "やってん" && term == "やる") else { continue }
                return extending(row, to: String(top.dropLast()) + ending, steps: [explanatoryStep(ending)], replacing: 1)
            }
        } else if top.count >= 2, top.unicodeScalars.first?.properties.isIdeographic == true,
                  ["始め", "終わ", "続け", "っこない"].contains(where: rest.hasPrefix),
                  let stem = hits.prefix(while: { matched($0) == top }).first(where: {
                      trace($0) == ["continuative"] && expression($0).hasPrefix(top.dropLast())
                  }) {
            if next == "っ" {
                return extending(stem, to: top + "っこない", steps: [Step("〜っこない", "There is no way it can happen.")])
            }
            let step = next == "始" ? Step("〜始める", "Begin doing.") :
                       next == "終" ? Step("〜終わる", "Finish doing.") : Step("〜続ける", "Continue doing.")
            let verb = String(step.name.dropFirst())
            for suffix in lookup(rest) where expression(suffix) == verb {
                let surface = matched(suffix)
                if surface.count > 2, rest.hasPrefix(surface), !suffix.trace.isEmpty || surface == verb {
                    return combined(stem, suffix, step)
                }
            }
        }
        return nil
    }
}
