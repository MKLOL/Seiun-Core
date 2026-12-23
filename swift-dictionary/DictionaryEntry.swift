// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
import CHoshiDicts

nonisolated enum DictionaryEntry {
    static func entryDict(from result: LookupResult) -> [String: Any] {
        let expression = cxxStringToSwift(result.term.expression)
        let reading = cxxStringToSwift(result.term.reading)
        let matched = cxxStringToSwift(result.matched)
        let deinflectionTrace = result.trace.reversed().map {
            [
                "name": cxxStringToSwift($0.name),
                "description": cxxStringToSwift($0.description),
            ]
        }

        var glossaries: [[String: Any]] = []
        for glossary in result.term.glossaries {
            var entry: [String: Any] = [:]
            entry["dictionary"] = cxxStringToSwift(glossary.dict_name)
            entry["content"] = cxxStringToSwift(glossary.glossary)
            entry["definitionTags"] = cxxStringToSwift(glossary.definition_tags)
            entry["termTags"] = cxxStringToSwift(glossary.term_tags)
            glossaries.append(entry)
        }

        var frequencies: [[String: Any]] = []
        for frequency in result.term.frequencies {
            var frequencyTags: [[String: Any]] = []
            for frequencyTag in frequency.frequencies {
                var tag: [String: Any] = [:]
                tag["value"] = Int(frequencyTag.value)
                tag["displayValue"] = cxxStringToSwift(frequencyTag.display_value)
                frequencyTags.append(tag)
            }
            var entry: [String: Any] = [:]
            entry["dictionary"] = cxxStringToSwift(frequency.dict_name)
            entry["frequencies"] = frequencyTags
            frequencies.append(entry)
        }

        var pitches: [[String: Any]] = []
        for pitchEntry in result.term.pitches {
            var pitchPositions: [Int] = []
            for element in pitchEntry.pitch_positions {
                let position = Int(element)
                if !pitchPositions.contains(position) {
                    pitchPositions.append(position)
                }
            }
            var entry: [String: Any] = [:]
            entry["dictionary"] = cxxStringToSwift(pitchEntry.dict_name)
            entry["pitchPositions"] = pitchPositions
            pitches.append(entry)
        }

        let rules = cxxStringToSwift(result.term.rules).split(separator: " ").map { String($0) }

        var entry: [String: Any] = [:]
        entry["expression"] = expression
        entry["reading"] = reading
        entry["matched"] = matched
        entry["deinflectionTrace"] = deinflectionTrace
        entry["glossaries"] = glossaries
        entry["frequencies"] = frequencies
        entry["pitches"] = pitches
        entry["rules"] = rules
        return entry
    }
}
