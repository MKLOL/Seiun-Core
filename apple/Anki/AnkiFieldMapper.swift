import Foundation

/// Field roles and templates are generated from tools/anki-fields.py for Swift and Java.
public nonisolated enum AnkiFieldMapper {
    private static func key(_ value: String) -> String {
        value.precomposedStringWithCompatibilityMapping.lowercased().filter {
            !$0.isWhitespace && !"_./·:()-".contains($0)
        }
    }

    private static let rules: [String: (role: String, template: String)] = {
        var result = [String: (String, String)]()
        func add(_ role: String, _ template: String, _ aliases: String) {
            result[key(role)] = (role, template)
            for alias in aliases.split(separator: "|") {
                result[key(String(alias))] = (role, template)
            }
        }
    // BEGIN generated Anki rules
        add("Expression", "{expression}", "word|vocabulary|vocab|term|headword|target word|japanese|kanji|単語|語彙|見出し語|表現|日本語|漢字")
        add("ExpressionReading", "{reading}", "reading|kana|word reading|vocab reading|pronunciation|読み|読み方|よみ|かな|仮名")
        add("ExpressionFurigana", "{furigana-plain}", "furigana|word furigana|振り仮名|ふりがな|振りがな")
        add("ExpressionAudio", "{audio}", "audio|word audio|vocab audio|vocabulary audio|pronunciation audio|audio word|sound|音声|単語音声|発音音声")
        add("SelectionText", "{popup-selection-text}", "selection|selected text")
        add("MainDefinition", "{glossary-first}", "short definition|primary definition")
        add("Glossary", "{glossary}", "definition|definitions|meaning|meanings|english|english definition|english definitions|english meaning|english meanings|translation|word meaning|意味|定義|英語|語義")
        add("Sentence", "{sentence}", "example|example sentence|context|japanese sentence|sentence text|例文|文|文章")
        add("SentenceFurigana", "{sentence}", "")
        add("SentenceDisplay", "{sentence}", "")
        add("WordTranslation", "{glossary-first}", "")
        add("SentenceAudio", "{sasayaki-audio}", "example audio|example sentence audio|audio sentence|context audio|文音声|例文音声|文章音声")
        add("Picture", "{book-cover}", "image|book cover|screenshot|画像|写真")
        add("PitchPosition", "{pitch-accent-positions}", "pitch positions|pitch accent positions|pitch accent|ピッチアクセント")
        add("PitchCategories", "{pitch-accent-categories}", "pitch accent categories")
        add("Frequency", "{frequencies}", "frequencies|頻度|出現頻度")
        add("FreqSort", "{frequency-harmonic-rank}", "frequency rank|frequency harmonic rank")
        add("MiscInfo", "{document-title}", "source|document title|book title|出典")
        add("Front", "{expression}", "question|表面")
        add("Back", "{reading}<br>{glossary}", "answer|裏面")
        add("IsWordAndSentenceCard", "x", "")
        add("DefinitionPicture", "", "")
        add("Hint", "", "")
        add("IsClickCard", "", "")
        add("IsSentenceCard", "", "")
        add("SentenceTranslation", "", "")
        add("MiningCheck", "", "")
    // END generated Anki rules
        return result
    }()

    public static func role(_ field: String) -> String? { rules[key(field)]?.role }

    public static func isLapis(_ modelName: String, fields: [String]) -> Bool {
        key(modelName).contains("lapis") ||
            Set(fields.compactMap(role)).isSuperset(of: ["Expression", "MainDefinition", "Sentence"])
    }

    /// A word, selection, source label, rank or Lapis flag alone cannot supply an answer.
    public static func isAnswerTemplate(_ value: String) -> Bool {
        switch value.trimmingCharacters(in: .whitespacesAndNewlines) {
        case "", "x", "{expression}", "{popup-selection-text}", "{document-title}",
             "{frequencies}", "{frequency-harmonic-rank}": false
        default: true
        }
    }

    /// Automatic setup must agree with word-based duplicate checking on Anki's first field.
    public static func automaticMappings(_ modelName: String, fields: [String]) -> [String: String] {
        let result = defaultMappings(modelName, fields: fields)
        guard let first = fields.first, result[first] == "{expression}" else { return [:] }
        guard fields.count == 1 || result.values.contains(where: isAnswerTemplate) else { return [:] }
        return result
    }

    /// For an explicit request to fill gaps. Keep Anki's exact spelling.
    public static func defaultMappings(_ modelName: String, fields: [String]) -> [String: String] {
        let lapis = isLapis(modelName, fields: fields)
        var result: [String: String] = [:]
        for field in fields {
            guard let rule = rules[key(field)], !rule.template.isEmpty,
                  rule.role != "IsWordAndSentenceCard" || lapis else { continue }
            result[field] = rule.template
        }
        return result
    }

    /// Deck names are hints, not a model binding. Never guess between equally good matches.
    public static func preferredModel(_ deck: String?, modelNames: [String]) -> String? {
        guard let deck, let last = deck.components(separatedBy: "::").last else { return nil }
        let leaf = key(last)
        guard !leaf.isEmpty else { return nil }
        var best: String?
        var bestScore = 0
        for name in modelNames {
            let model = key(name)
            let score: Int
            if model == leaf + "lapis" { score = 3 }
            else if model == leaf { score = 2 }
            else if (leaf.contains("mining") || leaf.contains("lapis")) && model == "lapis" { score = 1 }
            else { continue }
            if score > bestScore {
                bestScore = score
                best = name
            } else if score == bestScore {
                best = nil
            }
        }
        return best
    }
}
