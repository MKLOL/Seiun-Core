// SPDX-License-Identifier: GPL-3.0-or-later
import CHoshiDicts
import CxxStdlib
import Foundation

/// The selected dictionary owns the spelling, reading and senses. Only extend a
/// name when it already covers the longest matched span and has a literal suffix.
nonisolated enum JapaneseNames {
    private static func isPersonName(_ glossary: GlossaryEntry) -> Bool {
        let tags = cxxStringToSwift(glossary.definition_tags).split(whereSeparator: { $0.isWhitespace })
        if tags.contains("surname") || tags.contains("given") || tags.contains("person") { return true }
        // JMdict uses fem/masc for speech style, JMnedict for given names.
        return (tags.contains("fem") || tags.contains("masc")) &&
            cxxStringToSwift(glossary.dict_name).lowercased().hasPrefix("jmnedict")
    }

    private static func boundary(_ suffix: String, _ tail: Substring) -> Bool {
        guard let first = tail.first else { return true }
        if "。！？!?、…「」『』（）()，,．.".contains(first) || tail.hasPrefix("です") || tail.hasPrefix("でした") { return true }
        if suffix == "ちゃん" && first == "と" || suffix == "くん" && first == "で" { return false }
        return "はがをのにもとへだで".contains(first) || tail.hasPrefix("って") || tail.hasPrefix("たち") ||
            tail.hasPrefix("から") || tail == "よ" || tail == "ね"
    }

    static func honorific(_ scan: String, _ hits: [LookupResult]) -> LookupResult? {
        guard let first = hits.first else { return nil }
        let top = cxxStringToSwift(first.matched)
        guard !top.isEmpty, scan.hasPrefix(top) else { return nil }
        let rest = scan.dropFirst(top.count)
        guard let suffix = ["ちゃん", "くん", "さん", "さま"].first(where: { rest.hasPrefix($0) }),
              boundary(suffix, rest.dropFirst(suffix.count)) else { return nil }
        if top.utf16.count == 1, let c = top.unicodeScalars.first,
           (0x3041...0x3096).contains(c.value) || (0x30A1...0x30FA).contains(c.value) || c == "ー" { return nil }
        let written = top.unicodeScalars.contains { $0.properties.isIdeographic }
        guard var result = hits.first(where: { hit in
            hit.trace.isEmpty && cxxStringToSwift(hit.matched) == top &&
                (!written || cxxStringToSwift(hit.term.expression) == top) &&
                hit.term.glossaries.contains(where: isPersonName)
        }) else { return nil }
        let description: String
        switch suffix {
        case "ちゃん": description = "Affectionate or familiar name suffix."
        case "くん": description = "Familiar suffix for a peer or junior."
        case "さま": description = "Highly respectful name suffix."
        default: description = "Polite name suffix."
        }
        result.matched = std.string(top + suffix)
        result.trace.push_back(JapaneseTap.Step("〜" + suffix, description).group)
        return result
    }
}
