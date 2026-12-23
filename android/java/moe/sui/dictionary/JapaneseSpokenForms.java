// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import java.util.List;
import java.util.regex.Pattern;

/** Dictionary-only continuations. The spelling shown to the reader is always a prefix of the scan. */
final class JapaneseSpokenForms {
    private JapaneseSpokenForms() {}

    static <T> JapaneseTap.Choice<T> select(String scan, List<T> hits, JapaneseTap.Rows<T> rows) {
        String top = hits.isEmpty() ? "" : rows.surface(hits.get(0));
        int n = top.length();
        if (n >= scan.length() || !scan.startsWith(top)) return null;
        char next = scan.charAt(n);

        // 帰ろ may have no dictionary prefix at all. Only try restoring う at a
        // clause boundary, never inside another word or in place of a full hit.
        int end = 0;
        int firstEnd = Character.charCount(scan.codePointAt(0));
        if (n <= firstEnd && scan.length() > firstEnd && "こごそぼろお".indexOf(scan.charAt(firstEnd)) >= 0
                && Character.isIdeographic(scan.codePointAt(0))) end = firstEnd + 1;
        else if (n > 0 && next == 'ま' && scan.startsWith("ましょ", n)) end = n + 3;
        if (end > 0 && clauseEnd(scan, end) && scan.codePointCount(0, scan.length()) < rows.scanLimit()) {
            String spoken = scan.substring(0, end);
            String full = spoken + "う";
            for (T row : rows.lookup(full)) {
                if (!full.equals(rows.surface(row))) continue;
                String trace = rows.trace(row);
                if ((end == firstEnd + 1 ? trace.equals("volitional") : starts(trace, "volitional\n-ます"))
                        && !rows.term(row).isEmpty())
                    return new JapaneseTap.Choice<>(row, spoken, "〜う省略\n" + trace);
            }
            return null;
        }
        if (n == 0) return null;

        T first = hits.get(0);
        if (next == 'も' && (top.endsWith("て") || top.endsWith("で"))
                && (n + 1 == scan.length() ? scan.codePointCount(0, scan.length()) < rows.scanLimit()
                        : concessive(scan, n + 1))
                && starts(rows.trace(first), "-て"))
            return append(first, top + "も", "〜ても／でも", rows);

        // Kana often maps directly to a kanji headword (だめ → 駄目).
        // Require the tag on the winning, uninflected entry itself.
        if ((next == 'な' || next == 'に') && (n >= 2 || next == 'な')
                && adjectiveBoundary(scan, n, rows.scanLimit())
                && !rows.hasTrace(first) && rows.isNaAdjective(first)
                && literalOrKana(top, rows.term(first)))
            return new JapaneseTap.Choice<>(first, top + next, "な形容詞＋" + next);

        // One prefix-stripped query, only if the dictionary stopped at お/ご.
        if (n == 1 && (top.equals("お") || top.equals("ご")) && Character.isIdeographic(scan.codePointAt(n))
                && !rows.hasTrace(first))
            return honorific(top, scan.substring(1), rows);

        if ((isMark(next) || smallVowel(next)) && kana(top.charAt(n - 1))) {
            JapaneseTap.Choice<T> result = emphasis(top, next, scan, first, rows, false);
            if (result != null) return result;
        }

        if (n >= 2 && "しすさせ".indexOf(next) >= 0 && n + 1 < scan.length()
                && suruStart(next, scan.charAt(n + 1))
                && (NOUN.matcher(top).matches() || (n >= 3 && n <= 12 && rows.isVerbalNoun(first))))
            return verbalNoun(top, scan.substring(n), hits, rows);

        // Keep the ordinary path free of probes and decoding of homonyms.
        if ("だでのダ駄いけにもっ始終続".indexOf(next) < 0) return null;
        if (top.endsWith("ちゃ") || top.endsWith("じゃ")) {
            if (starts(rows.trace(first), "-ちゃ")) {
                for (String ending : PROHIBITIONS) {
                    if (scan.startsWith(ending, n))
                        return append(first, top + ending, "〜" + top.substring(n - 2) + ending, rows);
                }
            }
        } else if (next == 'け' && (top.endsWith("ちゃい") || top.endsWith("じゃい"))
                && (scan.startsWith("けない", n) || scan.startsWith("けません", n))
                && starts(rows.trace(first), "continuative\n-ちゃう")) {
            // 言っちゃい can look like a stem of 言っちゃう. For a prohibition
            // verify 言っちゃ (言っては) separately and keep its actual trace.
            String base = top.substring(0, n - 1);
            String ending = scan.startsWith("けない", n) ? "いけない" : "いけません";
            for (T row : rows.lookup(base)) {
                if (base.equals(rows.surface(row)) && rows.term(first).equals(rows.term(row))
                        && starts(rows.trace(row), "-ちゃ"))
                    return append(row, base + ending, "〜" + base.substring(base.length() - 2) + ending, rows);
            }
        } else if (top.endsWith("そう") && (scan.startsWith("にない", n) || scan.startsWith("もない", n))
                && starts(rows.trace(first), "-そう")) {
            String ending = scan.substring(n, n + 3);
            return append(first, top + ending, "〜そう" + ending, rows);
        } else if (top.endsWith("てん") || top.endsWith("でん")) {
            String ending = progressiveEnding(scan, n - 1);
            if (ending == null) return null;
            for (T row : hits) {
                if (!top.equals(rows.surface(row))) break;
                String trace = rows.trace(row);
                if (!starts(trace, "-ん\n-いる\n-て")) continue;
                String term = rows.term(row);
                if ((Character.isIdeographic(top.codePointAt(0)) && !term.isEmpty() && term.codePointAt(0) == top.codePointAt(0))
                        || (top.equals("してん") && term.equals("する"))
                        || (top.equals("やってん") && term.equals("やる")))
                    return new JapaneseTap.Choice<>(row, top.substring(0, n - 1) + ending,
                            "〜" + ending + "\n" + trace.substring(3));
            }
        } else if (n > firstEnd && Character.isIdeographic(top.codePointAt(0)) && (scan.startsWith("始め", n)
                || scan.startsWith("終わ", n) || scan.startsWith("続け", n) || scan.startsWith("っこない", n))) {
            // A bare noun can outrank the continuative (e.g. 読み). Require
            // the written stem's verb as well as the actual suffix analysis.
            for (T row : hits) {
                if (!top.equals(rows.surface(row))) break;
                if (!"continuative".equals(rows.trace(row)) || !rows.term(row).startsWith(top.substring(0, n - 1)))
                    continue;
                if (next == 'っ') return append(row, top + "っこない", "〜っこない", rows);
                String verb = next == '始' ? "始める" : next == '終' ? "終わる" : "続ける";
                String rest = scan.substring(n);
                for (T suffix : rows.lookup(rest)) {
                    String surface = rows.surface(suffix);
                    if (surface.length() <= 2 || !rest.startsWith(surface) || !verb.equals(rows.term(suffix))) continue;
                    String trace = rows.trace(suffix);
                    if (trace.isEmpty() && !surface.equals(verb)) continue;
                    return new JapaneseTap.Choice<>(row, top + surface,
                            (trace.isEmpty() ? "" : trace + "\n") + "〜" + verb + "\ncontinuative", suffix);
                }
                return null;
            }
        }
        return null;
    }

    private static final String[] PROHIBITIONS = {"ダメ", "だめ", "駄目", "いけない", "いけません"};
    private static final Pattern NOUN = Pattern.compile("[\\p{IsHan}々ァ-ヺー]{2,12}");
    private static final Pattern HIRAGANA = Pattern.compile("[ぁ-ゖ]{2,}");
    private static final Pattern KATAKANA = Pattern.compile("[ァ-ヺー]+");

    private static <T> JapaneseTap.Choice<T> honorific(String prefix, String rest, JapaneseTap.Rows<T> rows) {
        List<T> hits = rows.lookup(rest);
        if (hits.isEmpty()) return null;
        T first = hits.get(0);
        String base = rows.surface(first);
        if (base.isEmpty() || !rest.startsWith(base)) return null;
        // The dictionary can include に and its verb, e.g. 力になれる.
        // Only split this when a literal noun also exists in these hits.
        int firstLength = Character.charCount(base.codePointAt(0));
        if (base.startsWith("にな", firstLength)) {
            for (T row : hits) {
                String noun = rows.surface(row);
                if (noun.length() == firstLength && rest.startsWith(noun) && !rows.hasTrace(row)
                        && noun.equals(rows.term(row))) {
                    first = row;
                    base = noun;
                    break;
                }
            }
        }
        int n = base.length();
        String tail = rest.substring(n);
        if (prefix.equals("お") && n >= 2 && kana(base.charAt(n - 1))) {
            // Never interpret the start of したい or したくない as past した.
            String aux = "";
            if (tail.startsWith("しました")) aux = "しました";
            else if (tail.startsWith("したい")) aux = "したい";
            else if (tail.startsWith("した") && (tail.length() == 2 || "くかけがりら".indexOf(tail.charAt(2)) < 0))
                aux = "した";
            else if (tail.startsWith("する")) aux = "する";
            boolean request = tail.startsWith("ください") || tail.startsWith("下さい");
            if (!aux.isEmpty() || request || tail.startsWith("した") || tail.startsWith("です") || tail.startsWith("にな")
                    || tail.startsWith("いたし") || tail.startsWith("しま") || tail.startsWith("して")
                    || tail.startsWith("願") || tail.startsWith("致し") || tail.startsWith("の")) {
                for (T row : hits) {
                    if (!base.equals(rows.surface(row))) break;
                    if (!"continuative".equals(rows.trace(row))) continue;
                    String term = rows.term(row);
                    if (term.length() >= 2 && term.codePointAt(0) == base.codePointAt(0))
                        return new JapaneseTap.Choice<>(row, prefix + base + aux, "お〜" + aux + "\ncontinuative");
                }
                if (request) return null;
            }
        }
        // Refuse an unrelated homophone, a conjugated verb or half a compound.
        if (rows.hasTrace(first) || !base.equals(rows.term(first)) || (n == 1 && prefix.equals("ご"))) return null;
        boolean adjective = rows.isNaAdjective(first);
        if (n > 1 && kana(base.charAt(n - 1)) && !adjective && !base.endsWith("い")
                && !rows.isVerbalNoun(first)) return null;
        if (!tail.isEmpty() && Character.isIdeographic(tail.codePointAt(0))
                && !base.endsWith("い") && !tail.startsWith("下さい")) return null;
        String label = prefix + "＋語";
        if (adjective && tail.startsWith("な") && tail.length() > 1 && nounStart(tail.codePointAt(1)))
            return new JapaneseTap.Choice<>(first, prefix + base + "な", "な形容詞＋な\n" + label);
        return new JapaneseTap.Choice<>(first, prefix + base, label);
    }

    private static boolean literalOrKana(String surface, String term) {
        return !term.isEmpty() && (term.equals(surface) || HIRAGANA.matcher(surface).matches());
    }

    static boolean adjectiveBoundary(String scan, int n, int limit) {
        if (n + 1 == scan.length())
            return scan.charAt(n) == 'に' && scan.codePointCount(0, n + 1) < limit;
        int after = scan.codePointAt(n + 1);
        if (scan.charAt(n) == 'に') {
            // A noun also tagged adj-na can precede a case particle.
            if ("対関比沿良悪晒曝".indexOf(after) >= 0 || scan.startsWith("いい", n + 1)
                    || scan.startsWith("よい", n + 1) || scan.startsWith("さら", n + 1)
                    || scan.startsWith("つい", n + 1)
                    || scan.startsWith("つき", n + 1) || scan.startsWith("よる", n + 1)
                    || scan.startsWith("よっ", n + 1)) return false;
            return nounStart(after) || after >= 'あ' && after <= 'ん' && "はもゃへとてのをがぎ".indexOf(after) < 0;
        }
        if (nounStart(after)) return true;
        // Avoid なら, なんだ, なった, ない and other forms beginning in な.
        return scan.startsWith("もの", n + 1) || scan.startsWith("こと", n + 1)
                || scan.startsWith("ひと", n + 1) || scan.startsWith("やつ", n + 1)
                || scan.startsWith("まま", n + 1) || scan.startsWith("ところ", n + 1);
    }

    private static boolean concessive(String scan, int after) {
        // Leave もらう, もっと, もの, もう and もーた to the next tap.
        return "らっのうーんしとどち".indexOf(scan.charAt(after)) < 0
                && !scan.startsWith("いな", after) && !scan.startsWith("いま", after)
                && !scan.startsWith("よか", after);
    }

    // In 読んでんの and 読んでんだ the ん does not negate 読んでいる.
    // Require a final の so a noun followed by possessive の remains available.
    private static String progressiveEnding(String scan, int n) {
        if (scan.startsWith("んの", n)) {
            int after = n + 2;
            if (after < scan.length() && "よねさ".indexOf(scan.charAt(after)) >= 0) after++;
            return clauseEnd(scan, after) ? "んの" : null;
        }
        if (scan.startsWith("んだ", n) && (clauseEnd(scan, n + 2)
                || scan.startsWith("けど", n + 2) || scan.startsWith("から", n + 2))) return "んだ";
        return JapaneseEndings.explanation(scan, n);
    }

    private static boolean suruStart(char first, char second) {
        switch (first) {
            case 'し': return "たてますよろなちと".indexOf(second) >= 0;
            case 'す': return second == 'る' || second == 'れ';
            case 'さ': return second == 'れ' || second == 'せ';
            case 'せ': return second == 'ず' || second == 'よ' || second == 'ぬ';
            default: return false;
        }
    }

    private static <T> JapaneseTap.Choice<T> verbalNoun(String base, String rest, List<T> hits, JapaneseTap.Rows<T> rows) {
        T noun = null;
        for (T hit : hits) {
            if (!base.equals(rows.surface(hit))) break;
            String term = rows.term(hit);
            if ((base.equals(term) || (hit == hits.get(0) && literalOrKana(base, term)))
                    && !rows.hasTrace(hit) && rows.isVerbalNoun(hit)) {
                noun = hit;
                break;
            }
        }
        if (noun == null) return null;
        // Probe only after verifying the vs sense. Some fixed continuations
        // hide the verb under e.g. すると or したば (下端). In those cases
        // still require the exact shorter native する analysis in this batch.
        // Native してよ is often labelled an imperative of している.
        // Probe して directly when the following particle is unambiguous.
        boolean plainTe = rest.startsWith("してよ") && (rest.length() == 3 || JapaneseTap.startsYoi(rest, 3));
        List<T> verbs = rows.lookup(plainTe || rest.startsWith("してもいい") ? "して" : rest);
        if (verbs.isEmpty()) return null;
        String form = rows.surface(verbs.get(0));
        if (!rest.startsWith(form) || !HIRAGANA.matcher(form).matches()) return null;
        // A longer homophone can hide した. Keep the exact past of する
        // from this batch and attach only a verified explanatory ending.
        String explanation = form.startsWith("した") ? JapaneseEndings.explanation(rest, 2) : null;
        if (explanation != null && form.length() <= 2 + explanation.length()) form = "した";
        if (form.equals("すると")) form = "する";
        else if (form.equals("したば") && rest.startsWith("したばかり")) form = "した";
        else if (form.startsWith("しようと")) form = "しよう";
        for (T verb : verbs) {
            String found = rows.surface(verb);
            if (found.length() > form.length()) continue;
            if (!form.equals(found)) break;
            if (!"する".equals(rows.term(verb))) continue;
            String trace = rows.trace(verb);
            if (form.equals("した") && explanation != null && trace.equals("-た"))
                return new JapaneseTap.Choice<>(noun, base + form + explanation,
                        "〜" + explanation + "\n-た\n〜する", verb);
            if (form.equals("してん") && trace.equals("-ん\n-いる\n-て")) {
                String ending = progressiveEnding(rest, 2);
                if (ending != null) return new JapaneseTap.Choice<>(noun, base + "して" + ending,
                        "〜" + ending + "\n" + trace.substring(3) + "\n〜する", verb);
            }
            if (trace.isEmpty() != form.equals("する") || starts(trace, "continuative")
                    || starts(trace, "-げ") || starts(trace, "-ん\n-いる\n-て")) continue;
            if (!trace.isEmpty() && rest.length() > form.length()) {
                // Retain the same verified endings as a standalone verb, e.g.
                // 心配しないでください must not stop at the negative しない.
                JapaneseTap.Choice<T> longer = JapaneseTap.extend(form, rest.substring(form.length()), null, verb, trace);
                if (longer != null) return new JapaneseTap.Choice<>(noun, base + longer.surface, longer.trace + "\n〜する", verb);
            }
            return new JapaneseTap.Choice<>(noun, base + form, trace.isEmpty() ? "〜する" : trace + "\n〜する", verb);
        }
        return null;
    }

    static <T> JapaneseTap.Choice<T> emphasis(String top, char next, String scan,
                                                        T first, JapaneseTap.Rows<T> rows, boolean hinted) {
        int n = top.length();
        // Manga can join balloons with no punctuation. A script change
        // after ー is enough to stop, but never split another kana word.
        int stop = scan.length();
        if (next == 'ー' && n >= 2 && top.charAt(n - 1) <= 'ゖ') {
            int at = n + 1;
            while (at < stop && at - n < 4 && scan.charAt(at) == 'ー') at++;
            if (at < stop && scan.charAt(at) != 'ッ' && nounStart(scan.codePointAt(at))) stop = at;
        }
        if (!hinted && stop == scan.length() && scan.codePointCount(0, stop) >= rows.scanLimit()) return null;
        String spoken = scan.substring(0, stop);
        if (!marksOnly(spoken, n)) return null;
        // A katakana name may need the vowel for its ordinary spelling.
        // Do not promote an unrelated homonym (エリ → 領 or 撰る) for エリー.
        if ((isMark(top.charAt(0)) && marksOnly(top, 0)) || (next == 'ー' && KATAKANA.matcher(top).matches())
                || (smallVowel(next) && !lengthens(top.charAt(n - 1), next))) return null;
        String trace = rows.trace(first);
        String term = rows.term(first);
        if (term.isEmpty()) return null;
        if (trace.isEmpty()) {
            // A kana spelling may still have okurigana in common with
            // its written form (おやすみ → お休み). Exclude short homophones.
            if (!sameSpelling(top, term) && !spokenAlias(top, term) && !(next == 'ー' && n >= 3 && top.charAt(n - 1) <= 'ゖ'
                    && term.charAt(term.length() - 1) == top.charAt(n - 1))) return null;
        } else if (!emphaticForm(trace)) return null;
        String mark = "〜" + spoken.substring(n);
        return new JapaneseTap.Choice<>(first, spoken, trace.isEmpty() ? mark : mark + "\n" + trace);
    }

    private static boolean spokenAlias(String word, String term) {
        switch (word) {
            case "みんな": case "みな": return "皆".equals(term);
            case "あなた": return "貴方".equals(term) || "貴女".equals(term);
            case "あんた": return "貴方".equals(term);
            case "やつ": return "奴".equals(term);
            case "ぼく": return "僕".equals(term);
            case "だめ": return "駄目".equals(term);
            case "ほんと": case "ほんとう": return "本当".equals(term);
            case "ばか": return "馬鹿".equals(term) || "莫迦".equals(term);
            default: return false;
        }
    }

    static boolean kana(char c) {
        return c >= 'ぁ' && c <= 'ゖ' || c >= 'ァ' && c <= 'ヺ' || c == 'ー';
    }

    private static boolean emphaticForm(String trace) {
        return starts(trace, "-た") || starts(trace, "-て") || starts(trace, "-ます")
                || starts(trace, "negative") || starts(trace, "imperative") || starts(trace, "volitional")
                || starts(trace, "-いる") || starts(trace, "-たい") || starts(trace, "-ください")
                || starts(trace, "-え");
    }

    private static char fold(char c) {
        return c >= 'ァ' && c <= 'ヶ' ? (char) (c - 0x60) : c;
    }

    private static boolean sameSpelling(String a, String b) {
        if (a.length() != b.length()) return false;
        for (int i = 0; i < a.length(); i++) if (fold(a.charAt(i)) != fold(b.charAt(i))) return false;
        return true;
    }

    private static boolean nounStart(int c) {
        return Character.isIdeographic(c) || c >= 'ァ' && c <= 'ヺ';
    }

    private static boolean smallVowel(char c) {
        return "ぁぃぅぇぉ".indexOf(c) >= 0;
    }

    private static boolean lengthens(char previous, char vowel) {
        switch (vowel) {
            case 'ぁ': return "ぁあかがさざただなはばぱまゃやらわ".indexOf(previous) >= 0;
            case 'ぃ': return "ぃいきぎしじちぢにひびぴみり".indexOf(previous) >= 0;
            case 'ぅ': return "ぅうくぐすずつづぬふぶぷむゅゆる".indexOf(previous) >= 0;
            case 'ぇ': return "ぇえけげせぜてでねへべぺめれ".indexOf(previous) >= 0;
            case 'ぉ': return "ぉおこごそぞとどのほぼぽもょよろを".indexOf(previous) >= 0;
            default: return false;
        }
    }

    private static boolean isMark(char c) {
        return c == 'ー' || c == 'っ' || c == 'ッ';
    }

    static boolean marksOnly(String text, int start) {
        if (text.length() - start > 4 || start >= text.length()) return false;
        char first = text.charAt(start);
        int i = start;
        if (smallVowel(first)) {
            while (i < text.length() && text.charAt(i) == first) i++;
            while (i < text.length() && (text.charAt(i) == '～' || text.charAt(i) == '〜')) i++;
        }
        for (; i < text.length(); i++) if (!isMark(text.charAt(i))) return false;
        return true;
    }

    private static boolean clauseEnd(String s, int end) {
        if (end < s.length() && "っか".indexOf(s.charAt(end)) >= 0) end++;
        return end == s.length() || "。！？!?…．、，」』）ー〜～".indexOf(s.charAt(end)) >= 0;
    }

    static boolean starts(String trace, String steps) {
        return trace.startsWith(steps) && (trace.length() == steps.length() || trace.charAt(steps.length()) == '\n');
    }

    private static <T> JapaneseTap.Choice<T> append(T row, String surface, String label, JapaneseTap.Rows<T> rows) {
        return rows.term(row).isEmpty() ? null : new JapaneseTap.Choice<>(row, surface, label + "\n" + rows.trace(row));
    }

    public static String description(String name) {
        if (name.startsWith("〜") && marksOnly(name, 1)) {
            if (name.indexOf('ー') < 0 && !smallVowel(name.charAt(1))) return "Abrupt, emphatic stop";
            return name.indexOf('っ') >= 0 || name.indexOf('ッ') >= 0
                    ? "A drawn-out sound with an emphatic stop" : "The final sound is drawn out";
        }
        switch (name) {
            case "お＋語": case "ご＋語": return "Polite prefix before a noun or adjective";
            case "お〜する": return "Humble form using お, a verb stem and する";
            case "お〜したい": return "Want to do something, using the humble お〜する form";
            case "お〜した": return "Past humble form using お, a verb stem and した";
            case "お〜しました": return "Polite past humble form using お, a verb stem and しました";
            case "〜ちゃダメ": case "〜ちゃだめ": case "〜ちゃ駄目":
            case "〜ちゃいけない": case "〜ちゃいけません":
            case "〜じゃダメ": case "〜じゃだめ": case "〜じゃ駄目":
            case "〜じゃいけない": case "〜じゃいけません":
                return "Must not do, with ては or では shortened to ちゃ or じゃ";
            case "〜そうにない": case "〜そうもない": return "It seems unlikely to happen";
            case "〜んの": return "Spoken るの shortened to んの in a question or explanation";
            case "〜っこない": return "There is no way it can happen";
            default: return name;
        }
    }
}
