// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import static moe.sui.dictionary.JapaneseSpokenForms.starts;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Resolve a tap against actual HoshiDicts results. A Study row is only evidence at its
 * exact start. It can separate 今日 + は, but cannot veto 読ん + で + いた → 読む.
 * Trace steps, like native results, are ordered from the outside in.
 */
public final class JapaneseTap {
    private JapaneseTap() {}

    public interface Rows<T> {
        String surface(T row);
        String term(T row);
        String trace(T row);
        List<T> lookup(String text);
        default boolean isNaAdjective(T row) { return false; }
        default boolean isVerbalNoun(T row) { return false; }
        default boolean isVerb(T row) { return false; }
        default boolean isIAdjective(T row) { return false; }
        default boolean isName(T row) { return false; }
        default boolean hasTrace(T row) { return !trace(row).isEmpty(); }
        default int scanLimit() { return 16; }
    }

    public static final class Choice<T> {
        public final T row;
        /** Secondary dictionary hit contributing the inflection, if any. */
        public final T auxiliary;
        public final String surface, trace;
        /** True when the resolver only restored the first hit's source offsets.
         * This is not a new analysis and a longer Study fallback can still win. */
        public final boolean originalOnly;

        Choice(T row, String surface, String trace) {
            this(row, surface, trace, null);
        }

        Choice(T row, String surface, String trace, T auxiliary) {
            this(row, surface, trace, auxiliary, false);
        }

        private Choice(T row, String surface, String trace, T auxiliary, boolean originalOnly) {
            this.originalOnly = originalOnly;
            this.row = row;
            this.auxiliary = auxiliary;
            this.surface = surface;
            this.trace = trace;
        }
    }

    private static final String DELIMITERS = "。！？!?、，,「」『』…（）()【】．.：:；;“”〝〟〈〉《》";

    /** Start at the tap, stop at the next delimiter or the code point limit. */
    public static String scan(String source, int limit) {
        int end = 0;
        while (end < source.length() && limit-- > 0) {
            int c = source.codePointAt(end);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85) break;
            if (DELIMITERS.indexOf(c) >= 0) {
                // Decimal and grouping marks are internal only when both digits fit the scan.
                if (".,．，".indexOf(c) < 0 || end == 0 || limit == 0 || end + 1 >= source.length()
                        || !Character.isDigit(source.codePointBefore(end))
                        || !Character.isDigit(source.codePointAt(end + 1))) break;
            }
            end += Character.charCount(c);
        }
        return source.substring(0, end);
    }

    public static int searchDepth(String query, int display) {
        return Math.max(display, query.startsWith("しよう") || query.startsWith("したい") ? 64 : 16);
    }

    public static boolean isPersonName(String dictionary, String definitionTags) {
        return JapaneseNames.isPersonName(dictionary, definitionTags);
    }

    // Restrict compatibility folding to kana runs with half-width kana or voicing marks.
    // In particular, do not rewrite unrelated symbols, digits or kanji.
    private static final Pattern KANA_RUN = Pattern.compile("[ぁ-ゖァ-ヺーｦ-ﾝ\u3099\u309aﾞﾟ]+");

    public static String dictionaryQuery(String source) {
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\u3099' || c == '\u309a' || (c >= 'ｦ' && c <= 'ﾟ')) return foldKana(source);
        }
        return source;
    }

    private static String foldKana(String source) {
        var matches = KANA_RUN.matcher(source);
        StringBuilder out = new StringBuilder(source.length());
        int start = 0;
        while (matches.find()) {
            String part = matches.group();
            out.append(source, start, matches.start());
            out.append(Normalizer.normalize(part, Normalizer.Form.NFKC));
            start = matches.end();
        }
        return out.append(source, start, source.length()).toString();
    }

    // On the rare normalization path, convert a matched prefix back to the
    // exact original source, including the combining mark consumed by the last kana.
    public static String originalPrefix(String scan, String surface) {
        if (scan.startsWith(surface)) return surface;
        surface = dictionaryQuery(surface);
        for (int i = 0; i < scan.length();) {
            i += Character.charCount(scan.codePointAt(i));
            String part = scan.substring(0, i);
            if (foldKana(part).equals(surface)) return part;
        }
        return surface;
    }

    /** Three UTF-16 units of same-line context, after folding kana. */
    public static String context(String left) {
        int end = left.length();
        if (end > 0 && Character.isHighSurrogate(left.charAt(end - 1))) end--;
        int start = end;
        // A voiced kana may occupy two source units. Do not cross a speaker break.
        while (start > 0 && end - start < 6 && "\r\n\u0085\u2028\u2029".indexOf(left.charAt(start - 1)) < 0) start--;
        if (start < end && Character.isLowSurrogate(left.charAt(start))) start++;
        // Keep ordinary spaces before a word as trained. Only strip the
        // complete prefix when it is blank or introduces a speaker.
        int first = start;
        boolean speaker = false;
        while (first < end) {
            char c = left.charAt(first);
            if ("-－–—―".indexOf(c) >= 0) speaker = true;
            else if (!Character.isWhitespace(c) && !Character.isSpaceChar(c)) break;
            first++;
        }
        if (speaker || first == end) start = first;
        String line = dictionaryQuery(left.substring(start, end));
        int offset = Math.max(0, line.length() - 3);
        if (offset > 0 && Character.isLowSurrogate(line.charAt(offset))) offset++;
        return line.substring(offset);
    }

    private static final Pattern NOMINAL = Pattern.compile("[\\p{IsHan}々ァ-ヺー]{2,16}|\\p{IsHan}");
    private static final Pattern KANA = Pattern.compile("[ぁ-ゖァ-ヺー]{1,40}");
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}々ぁ-ゖァ-ヺー・〜～]{1,12}");
    private static final Pattern EXPRESSIVE = Pattern.compile("[っッーぁぃぅぇぉァィゥェォ〜～]{1,4}");
    private static final Pattern NAME = Pattern.compile("[ァ-ヺー]{2,12}");
    private static final Pattern HONORIFIC = Pattern.compile("[おご][\\p{IsHan}々]{2,6}");
    private static final Pattern KANA_FORM = Pattern.compile("[ぁ-ゖァ-ヺー〜～]{1,9}");
    private static final Pattern STUDY_ROLE = Pattern.compile(
            "(?i)\\b(name|nickname|surname|sound|gasp|laughter|exclamation|interjection|sigh|stutter|drawn[- ]out|expressive|mimetic)\\b");
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "(?is)(?:gloss unavailable|no (?:gloss|translation) available|text supplied by the current game event|game.supplied|[-—…?]+).*");
    private static final Pattern VERBAL_NOUN = Pattern.compile("[\\p{IsHan}々ァ-ヺー]{2,12}");
    private static final Pattern VOLITIONAL = Pattern.compile(".*\\p{IsHan}.*[こごそとぼもろおよ]$");

    // Study glosses are explicitly attributed, never assigned to a partial dictionary hit.
    public static boolean useStudy(String surface, String reading, String meaning, String top, String trace) {
        if (surface == null || reading == null || meaning == null) return false;
        surface = dictionaryQuery(surface);
        top = dictionaryQuery(top);
        if (meaning.trim().isEmpty()
                || meaning.length() > 512 || PLACEHOLDER.matcher(meaning.trim()).matches()
                || !KANA.matcher(reading).matches() || !surface.startsWith(top) || surface.length() <= top.length())
            return false;
        if (NOMINAL.matcher(surface).matches()) return true;
        // A layout mark is not evidence for a longer word.
        if (surface.endsWith("～") || surface.endsWith("〜")) return false;
        if (!WORD.matcher(surface).matches()) return false;
        // These have their own readings and meanings in the lesson. A prefix
        // such as み in みうら or 賻 in ふぅ is an unrelated dictionary entry.
        if (STUDY_ROLE.matcher(meaning).find() || surface.endsWith("さん") || surface.endsWith("くん")
                || surface.endsWith("ちゃん") || surface.endsWith("さま") || surface.endsWith("先輩")
                || surface.endsWith("先生") || HONORIFIC.matcher(surface).matches()) return true;
        if (!trace.isEmpty()) return false;
        // Don't replace a real verb with a lesson phrase. Use the lesson for
        // kana speech, mixed-script names, short noun compounds and interjections.
        if (KANA_FORM.matcher(surface).matches()) return true;
        int last = surface.codePointBefore(surface.length());
        return Character.isIdeographic(last) || EXPRESSIVE.matcher(surface.substring(top.length())).matches()
                || surface.endsWith("の") || surface.endsWith("と") || surface.endsWith("に")
                || surface.endsWith("で") || surface.endsWith("は") || surface.endsWith("な");
    }

    private static boolean particle(String s) {
        return s.length() == 1 && "はがをにもへのとでよねぞかや".indexOf(s.charAt(0)) >= 0;
    }

    public static <T> Choice<T> select(String scan, String hint, List<T> hits, Rows<T> rows) {
        return select(scan, "", hint, hits, rows);
    }

    public static <T> Choice<T> select(String scan, String left, String hint, List<T> hits, Rows<T> rows) {
        String query = dictionaryQuery(scan);
        if (!left.isEmpty()) left = context(left);
        if (hint != null) hint = dictionaryQuery(hint);
        if (query == scan || query.equals(scan)) return rank(scan, left, hint, hits, rows);
        Rows<T> folded = new Rows<T>() {
            public String surface(T row) { return dictionaryQuery(rows.surface(row)); }
            public String term(T row) { return rows.term(row); }
            public String trace(T row) { return rows.trace(row); }
            public List<T> lookup(String text) { return rows.lookup(text); }
            public boolean isNaAdjective(T row) { return rows.isNaAdjective(row); }
            public boolean isVerbalNoun(T row) { return rows.isVerbalNoun(row); }
            public boolean isVerb(T row) { return rows.isVerb(row); }
            public boolean isIAdjective(T row) { return rows.isIAdjective(row); }
            public boolean hasTrace(T row) { return rows.hasTrace(row); }
            public boolean isName(T row) { return rows.isName(row); }
            public int scanLimit() { return rows.scanLimit() - (scan.codePointCount(0, scan.length())
                    - query.codePointCount(0, query.length())); }
        };
        Choice<T> choice = rank(query, left, hint, hits, folded);
        if (choice == null) {
            if (hits.isEmpty()) return null;
            T first = hits.get(0);
            String original = originalPrefix(scan, folded.surface(first));
            return original.equals(rows.surface(first)) ? null : new Choice<>(first, original, rows.trace(first), null, true);
        }
        return new Choice<>(choice.row, originalPrefix(scan, choice.surface), choice.trace, choice.auxiliary);
    }

    private static <T> Choice<T> rank(String scan, String left, String hint, List<T> hits, Rows<T> rows) {
        if (hint != null && (hint.isEmpty() || !scan.startsWith(hint))) hint = null;
        if (hint == null) {
            Choice<T> name = JapaneseNames.honorific(scan, hits, rows);
            if (name != null) return name;
        }
        // Choose between equal native analyses before extending a request
        // or compound, so 行ってもいい inherits 行く rather than rare 行る.
        if (hits.size() > 1 && (scan.startsWith("行っ") || scan.startsWith("くれば"))) {
            T first = hits.get(0);
            boolean go = scan.startsWith("行っ");
            String word = rows.surface(first);
            if (rows.term(first).equals(go ? "行る" : "繰る") && rows.hasTrace(first)) {
                for (int i = 1; i < hits.size(); ++i) {
                    T row = hits.get(i);
                    if (!word.equals(rows.surface(row))) break;
                    if (rows.term(row).equals(go ? "行く" : "来る") && rows.trace(row).equals(rows.trace(first))) {
                        List<T> ordered = new ArrayList<>(hits);
                        ordered.add(0, ordered.remove(i));
                        Choice<T> form = selectForm(scan, left, hint, ordered, rows);
                        return form != null ? form : new Choice<>(row, word, rows.trace(row));
                    }
                }
            }
        }
        return selectForm(scan, left, hint, hits, rows);
    }

    private static <T> Choice<T> selectForm(String scan, String left, String hint, List<T> hits, Rows<T> rows) {
        Choice<T> choice = resolve(scan, hint, hits, rows);
        if (choice != null) return choice;
        if (hint != null) {
            if (hits.isEmpty() || hint.length() <= rows.surface(hits.get(0)).length()) return null;
            choice = JapaneseSpokenForms.select(scan, hits, rows);
            return choice != null && hint.equals(choice.surface) ? choice : null;
        }
        choice = JapaneseSpokenForms.select(scan, hits, rows);
        if (choice != null) return choice;
        choice = JapaneseEndings.select(scan, hits, rows);
        if (choice != null) return choice;
        choice = JapaneseGrammarForms.ending(scan, left, hits, rows);
        if (choice != null) return choice;
        choice = preferredForm(scan, hits, rows);
        if (choice != null) return choice;
        choice = JapaneseBoundary.select(scan, left, hits, rows);
        if (choice != null) return choice;
        return JapaneseGrammarForms.select(scan, hits, rows);
    }

    // A literal homophone (した → 下 or いた → 板) can hide the verb.
    // Require an actual analysis at the same length before promoting it.
    private static <T> Choice<T> preferredForm(String scan, List<T> hits, Rows<T> rows) {
        if (hits.isEmpty()) return null;
        String top = rows.surface(hits.get(0));
        if (!scan.startsWith(top)) return null;
        String lemma;
        String form = top;
        switch (top) {
            // These are contracted grammatical expressions in their own right.
            // Keep the actual expression's dictionary entry and explain the change.
            case "んだ": case "んです": case "じゃない":
                for (T row : hits) {
                    if (!top.equals(rows.surface(row))) break;
                    if (top.equals(rows.term(row)) && !rows.hasTrace(row))
                        return new Choice<>(row, top, "〜" + top);
                }
                return null;
            case "したん": case "したんで":
                form = "した";
                // fall through
            case "した": case "して": case "したい": case "したら": case "したり":
            case "しない": case "しよう": case "すれば": case "します":
                lemma = "する"; break;
            case "いた": case "いて": case "いない": case "いれば": case "います":
                lemma = "いる"; break;
            case "きた": case "きて": case "きてる": case "こない":
                lemma = "来る"; break;
            case "できた": case "できて": case "できれば":
                lemma = "出来る"; break;
            case "行った": case "行って": case "行ってた": case "行ってる": case "行っている":
                if (rows.hasTrace(hits.get(0))) return null; // 行う is also valid.
                lemma = "行く"; break;
            case "やった": case "やって": lemma = "やる"; break;
            case "だった": case "だったら": case "だろう":
                for (T row : hits) {
                    if ("だ".equals(rows.surface(row)) && "だ".equals(rows.term(row)) && !rows.hasTrace(row))
                        return new Choice<>(row, top, "〜" + top);
                }
                return null;
            default: return null;
        }
        for (T row : hits) {
            String surface = rows.surface(row);
            if (surface.length() < form.length()) break;
            if (!form.equals(surface) || !lemma.equals(rows.term(row)) || !rows.hasTrace(row)) continue;
            String trace = rows.trace(row);
            if (trace.equals("continuative")) continue;
            Choice<T> longer = extend(form, scan.substring(form.length()), null, row, trace);
            return longer != null ? longer : new Choice<>(row, form, trace);
        }
        return null;
    }

    static boolean startsYoi(String scan, int n) {
        return scan.startsWith("かった", n) || scan.startsWith("ければ", n)
                || scan.startsWith("く", n) || scan.startsWith("い", n);
    }

    private static <T> Choice<T> resolve(String scan, String hint, List<T> hits, Rows<T> rows) {
        String top = hits.isEmpty() ? "" : rows.surface(hits.get(0));
        int n = top.length();
        if (!scan.startsWith(top)) return null;
        if (scan.startsWith("でした") && n < 3 && !"で".equals(hint)) {
            for (T r : rows.lookup("です")) {
                if ("です".equals(rows.term(r)) && "です".equals(rows.surface(r)))
                    return new Choice<>(r, "でした", "〜でした");
            }
        }
        // A clipped volitional (帰ろ, 行こ). Do not expand arbitrary partial kana words.
        if (hint != null && n < hint.length() && (hint.endsWith("ましょ") || VOLITIONAL.matcher(hint).matches())
                && !scan.startsWith("う", hint.length())) {
            String full = hint + "う";
            for (T r : rows.lookup(full)) {
                if (full.equals(rows.surface(r)) && starts(rows.trace(r), "volitional"))
                    return new Choice<>(r, hint, "〜う省略\n" + rows.trace(r));
            }
        }
        // A polite prefix can hide the whole stem (お待ち -> 待つ). Require
        // a native continuative, never a noun guessed from the initial お.
        if (hint != null && n <= 1 && hint.length() >= 3 && hint.startsWith("お")
                && Character.isIdeographic(hint.codePointAt(1))) {
            String stem = hint.substring(1);
            for (T hit : rows.lookup(stem)) {
                if (stem.equals(rows.surface(hit)) && rows.trace(hit).equals("continuative"))
                    return new Choice<>(hit, hint, "お〜\ncontinuative");
            }
        }
        if (hits.isEmpty()) return null;

        // The deinflector treats よ in 聞いてよかった as an imperative ending.
        // Look up the actual connective again. The engine can drop shorter
        // matches of the same headword during deduplication.
        if ((top.endsWith("てよ") || top.endsWith("でよ")) && n < scan.length()
                && startsYoi(scan, n)
                && starts(rows.trace(hits.get(0)), "imperative\n-いる\n-て")) {
            String te = top.substring(0, n - 1);
            for (T r : rows.lookup(te)) {
                if (te.equals(rows.surface(r)) && rows.term(hits.get(0)).equals(rows.term(r))
                        && starts(rows.trace(r), "-て")) return new Choice<>(r, te, rows.trace(r));
            }
        }
        if ("連れてって".equals(hint) && "連れて".equals(top)) {
            for (T r : rows.lookup("連れて行って")) {
                if ("連れて行って".equals(rows.surface(r)) && "連れて行く".equals(rows.term(r))
                        && "-て".equals(rows.trace(r))) return new Choice<>(r, hint, "〜てって\n-て");
            }
        }
        if (hint != null && hint.length() > n && n > 0) {
            Choice<T> lessonForm = lessonForm(scan, hint, top, hits, rows);
            if (lessonForm != null) return lessonForm;
        }
        if (hint != null && hint.length() == n + 1 && hint.endsWith("な")) {
            for (T r : hits) {
                if (!top.equals(rows.surface(r))) break;
                if (rows.hasTrace(r)) continue;
                if (rows.isVerb(r))
                    return new Choice<>(r, hint, "禁止のな");
                if (r == hits.get(0) && rows.isNaAdjective(r) && JapaneseSpokenForms.adjectiveBoundary(scan, n, rows.scanLimit()))
                    return new Choice<>(r, hint, "な形容詞＋な");
            }
        }
        if (hint != null && hint.length() < n) {
            // Only choose a real alternative. Preserve deinflections when a table separates
            // the stem from auxiliaries. A particle cannot be the stem of the following word.
            if (top.equals("だったん") && hint.equals("だっ")) {
                for (T hit : hits) {
                    if ("だった".equals(rows.surface(hit)) && "だった".equals(rows.term(hit)))
                        return new Choice<>(hit, "だった", rows.trace(hit));
                }
            }
            if (top.startsWith("したん") && (hint.equals("した") || hint.equals("し"))) {
                for (T hit : hits) {
                    if ("した".equals(rows.surface(hit)) && "する".equals(rows.term(hit)) && "-た".equals(rows.trace(hit)))
                        return new Choice<>(hit, "した", "-た");
                }
            }
            // Literal homonyms can outrank actual verbs (いない -> 以内).
            // A verified stem with a matching verb analysis is stronger evidence.
            if (!particle(hint) && rows.trace(hits.get(0)).isEmpty()) {
                String lemma = stemVerb(hint);
                if (lemma != null) for (T hit : hits) {
                    if (!top.equals(rows.surface(hit))) break;
                    if (!lemma.equals(rows.term(hit))) continue;
                    String chain = rows.trace(hit);
                    if (chain.isEmpty()) continue;
                    Choice<T> form = n < scan.length() ? extend(top, scan.substring(n), hint, hit, chain) : null;
                    return form != null ? form : new Choice<>(hit, top, chain);
                }
            }
            boolean function = functionWord(hint, top, scan);
            boolean separate = particle(hint) || rows.trace(hits.get(0)).isEmpty();
            if (function || separate && !dictionaryEnding(top, hint)) {
                T alternative = null;
                for (T hit : hits) {
                    if (!hint.equals(rows.surface(hit))) continue;
                    if (hint.equals(rows.term(hit)) && rows.trace(hit).isEmpty())
                        return new Choice<>(hit, hint, "");
                    if (!function && alternative == null) alternative = hit;
                }
                if (alternative != null) return new Choice<>(alternative, hint, rows.trace(alternative));
                // Capped result sets can lose the trailing one-kana particle entirely.
                if (hits.size() >= 16 && (function || particle(hint))) {
                    for (T hit : rows.lookup(hint)) {
                        if (hint.equals(rows.surface(hit)) && hint.equals(rows.term(hit)) && rows.trace(hit).isEmpty())
                            return new Choice<>(hit, hint, "");
                    }
                }
            }
        }
        // Validate the morphology on the same native candidate as the displayed definition.
        // しない can rank 市内 above する + negative. Some dictionaries also list
        // 行かなくちゃ as a whole phrase, with the productive form just below it.
        boolean contracted = top.endsWith("なくちゃ") || top.endsWith("なくっちゃ");
        // Avoid decoding all homonyms on the normal tap path.
        if (contracted || (n > 0 && n < scan.length()
                && "っちでとにもしはなやづいたほ欲".indexOf(scan.charAt(n)) >= 0)) {
            for (T hit : hits) {
                String base = rows.surface(hit);
                if (!base.equals(top) && !(contracted && base.endsWith("なく"))) break;
                String trace = rows.trace(hit);
                if (base.length() == scan.length()) continue;
                if (trace.isEmpty()) continue;
                Choice<T> form = extend(base, scan.substring(base.length()), hint, hit, trace);
                if (form != null && form.surface.length() >= n) return form;
            }
        }
        String expected = suruTransform(top, scan, hint);
        if (expected != null) {
            T verb = suruHit(top, expected, hits, rows);
            if (verb == null && hits.size() >= 16 && !scan.equals(top))
                verb = suruHit(top, expected, rows.lookup(top), rows);
            if (verb != null && verb != hits.get(0)) return new Choice<>(verb, top, rows.trace(verb));
        }
        if (n == scan.length() || n == 0) return null;
        String rest = scan.substring(n);

        // A suru noun and its verb may be separate vocabulary rows. Combine only if the
        // source confirms the whole form AND the suffix actually deinflects to する.
        if (hint != null && hint.length() > n && VERBAL_NOUN.matcher(top).matches()
                && "しすさせ".indexOf(rest.charAt(0)) >= 0) {
            String verb = hint.substring(n);
            for (T v : rows.lookup(verb)) {
                if (!verb.equals(rows.surface(v)) || !"する".equals(rows.term(v))) continue;
                String trace = rows.trace(v);
                return new Choice<>(hits.get(0), hint, (trace.isEmpty() ? "" : trace + "\n") + "〜する", v);
            }
        }
        return null;
    }

    private static <T> T suruHit(String top, String expected, List<T> hits, Rows<T> rows) {
        for (T row : hits)
            if (top.equals(rows.surface(row)) && "する".equals(rows.term(row))
                    && starts(rows.trace(row), expected)) return row;
        return null;
    }

    private static String suruTransform(String top, String scan, String hint) {
        String expected;
        String[] contexts;
        switch (top) {
            case "しない":
                expected = "negative";
                contexts = new String[]{"で", "と", "よう", "こと", "んだ", "です", "ほう"}; break;
            case "した":
                expected = "-た";
                contexts = new String[]{"こと", "ほう", "方が", "んだ", "んです", "のに", "あと"}; break;
            case "して":
                expected = "-て";
                contexts = new String[]{"ほしい", "欲しい", "ください", "下さい", "もいい", "もら", "くれ"}; break;
            case "したい":
                expected = "-たい";
                contexts = new String[]{"です", "んだ", "と思", "こと", "のに"}; break;
            case "しよう":
                expected = "volitional";
                contexts = new String[]{"と", "か", "ぜ", "よ", "ね"}; break;
            default: return null;
        }
        if (top.equals(hint) || "し".equals(hint)) return expected;
        for (String context : contexts) if (scan.startsWith(context, top.length())) return expected;
        return null;
    }

    private static String stemVerb(String hint) {
        switch (hint) {
            case "し": case "すれ": case "しよ": case "さ": return "する";
            case "い": case "くれ": return hint + "る";
            default: return Character.isIdeographic(hint.codePointAt(0)) ? hint + "る" : null;
        }
    }

    // A standalone table word can be homophonous with a much longer, unrelated
    // inflection. Only split if we can also find the literal headword.
    private static boolean functionWord(String h, String top, String scan) {
        switch (h) {
            case "こんな": case "そんな": case "あんな": case "どんな":
            case "さん":
                return true;
            case "なんて": case "なんか": case "とか": case "もう": case "もっと":
            case "なら": case "たら": case "ば": case "こと":
                return scan.length() > top.length() && top.equals(h + "い");
            case "ちゃ": return scan.startsWith("ちゃいけ");
            case "ない": return scan.startsWith("ないだろ") || scan.startsWith("ないじゃ");
            case "もん": return scan.startsWith("もんだ") || scan.startsWith("もんな") || scan.startsWith("もんね");
            case "な": return top.equals("な気");
            case "から": return "さいサ気ね".indexOf(top.charAt(h.length())) >= 0;
            default:
                return (scan.startsWith("さん", h.length()) || scan.startsWith("ちゃん", h.length())
                        || scan.startsWith("くん", h.length()) || scan.startsWith("さま", h.length()))
                        && NAME.matcher(h).matches();
        }
    }

    private static <T> Choice<T> lessonForm(String scan, String hint, String top, List<T> hits, Rows<T> rows) {
        T first = hits.get(0);
        String trace = rows.trace(first);
        String extra = hint.substring(top.length());
        if (JapaneseSpokenForms.kana(top.charAt(top.length() - 1)) && JapaneseSpokenForms.marksOnly(extra, 0))
            return JapaneseSpokenForms.emphasis(top, extra.charAt(0), hint, first, rows, true);
        if (top.length() > 1 && extra.length() <= 3 && trace.isEmpty() && rows.isNaAdjective(first)) {
            switch (extra) {
                case "に":
                    if (!JapaneseSpokenForms.adjectiveBoundary(scan, top.length(), rows.scanLimit())) return null;
                    return new Choice<>(first, hint, "な形容詞＋に");
                case "だ": case "です": case "だった": case "なら": case "で":
                    return new Choice<>(first, hint, "な形容詞＋" + extra);
            }
        }
        if (trace.isEmpty() && top.equals(rows.term(first)) &&
                (top.equals("だ") || top.equals("です") || top.equals("んだ") || top.equals("の")
                    || top.equals("なんだ") || top.equals("そうだ") || top.equals("じゃない"))) {
            switch (extra) {
                case "ね": case "な": case "よ": case "ぞ": case "よね": case "よな": case "か":
                    return new Choice<>(first, hint, "〜" + extra);
            }
        }
        if (extra.equals("だ") && (top.endsWith("てん") || top.endsWith("でん"))) {
            for (T hit : hits) {
                if (!top.equals(rows.surface(hit))) break;
                String chain = rows.trace(hit);
                if (starts(chain, "-ん\n-いる\n-て"))
                    return new Choice<>(hit, hint, "〜んだ\n" + chain.substring(3));
            }
        }
        if (starts(trace, "-て") && extra.equals("から"))
            return new Choice<>(first, hint, "〜てから\n" + trace);
        if (starts(trace, "-く")) {
            switch (extra) {
                case "なる": case "なって": case "なった": case "なれば": case "なります":
                    return new Choice<>(first, hint, "〜く" + extra + "\n" + trace);
            }
        }
        if (trace.equals("continuative") && (extra.startsWith("終わ") || extra.startsWith("始め")
                || extra.startsWith("続け"))) {
            String verb = extra.startsWith("終わ") ? "終わる" : extra.startsWith("始め") ? "始める" : "続ける";
            for (T suffix : rows.lookup(extra)) {
                if (!extra.equals(rows.surface(suffix)) || !verb.equals(rows.term(suffix))) continue;
                String inflection = rows.trace(suffix);
                return new Choice<>(first, hint, (inflection.isEmpty() ? "" : inflection + "\n") + "〜" + verb + "\n" + trace, suffix);
            }
        }
        return null;
    }

    private static boolean dictionaryEnding(String top, String hint) {
        if (particle(hint)) return false;
        String tail = top.substring(hint.length());
        if ((hint.equals("なら") || hint.equals("いけ")) && "なぬんね".indexOf(tail.charAt(0)) >= 0) return true;
        // A split stem like 見 + る or 楽し + い should never be preferred.
        return hint.equals("し") && (tail.equals("て") || tail.equals("たい") || tail.equals("ない") || tail.equals("よう"))
                || tail.equals("る") || tail.equals("い") || tail.equals("する") || tail.equals("した")
                || tail.equals("して") || tail.equals("た") || tail.equals("だ") && hint.length() > 1 && hint.endsWith("ん");
    }

    private static boolean containsStep(String trace, String step) {
        return starts(trace, step) || trace.endsWith("\n" + step) || trace.contains("\n" + step + "\n");
    }

    static <T> Choice<T> extend(String top, String rest, String hint, T hit, String trace) {
        String extra = null, label = null;
        // Respect a separate Study row except for contracted inflections.
        if (top.equals(hint) && !top.endsWith("く")) return null;
        if ((top.endsWith("なきゃ") || top.endsWith("なければ"))
                && containsStep(trace, "negative") && containsStep(trace, "-ば")) {
            String tail = obligation(rest);
            if (!tail.isEmpty()) return new Choice<>(hit, top + tail, "〜" + tail + "\n" + trace);
        }
        if (top.endsWith("く") && starts(trace, "-く") && rest.startsWith("って")) {
            extra = "って";
            label = "〜くって";
            trace = trace.length() > 2 ? trace.substring(3) : "";
        } else if (top.endsWith("なく") && starts(trace, "-く\nnegative")) {
            if (rest.startsWith("たって")) {
                return new Choice<>(hit, top + "たって", "〜なくたって\n" + trace.substring(3));
            }
            if (rest.startsWith("っちゃ")) extra = "っちゃ";
            else if (rest.startsWith("ちゃ")) extra = "ちゃ";
            if (extra != null) {
                label = "〜なく" + extra;
                trace = trace.substring(3);
            }
        } else if (top.endsWith("ない") && starts(trace, "negative")) {
            if (rest.startsWith("で") && !rest.startsWith("です") && !rest.startsWith("でした")
                    && !rest.startsWith("でし") && !rest.startsWith("では") && !rest.startsWith("でも")) {
                extra = rest.startsWith("でください") ? "でください" :
                        rest.startsWith("でくれ")
                        && (rest.length() == 3 || "よっ。！？!?、」』".indexOf(rest.charAt(3)) >= 0
                            || (rest.charAt(3) == 'な' && (rest.length() == 4 || DELIMITERS.indexOf(rest.charAt(4)) >= 0))) ? "でくれ" : "で";
                label = "〜ない" + extra;
            } else if (rest.startsWith("と") && ((top + "と").equals(hint) || !obligation(rest.substring(1)).isEmpty())) {
                extra = "と";
                label = "〜ないと";
            }
        } else if (top.endsWith("ず") && starts(trace, "-ず") && rest.startsWith("に")) {
            extra = "に";
            label = "〜ずに";
            trace = trace.length() > 2 ? trace.substring(3) : "";
        } else if (starts(trace, "-て") && (top.endsWith("て") || top.endsWith("で"))) {
            if ((rest.startsWith("もいい") || rest.startsWith("ほしい") || rest.startsWith("欲しい"))
                    && (hint == null || hint.equals(top + rest.substring(0, 3)))) {
                extra = rest.substring(0, 3);
                label = "〜て" + extra;
            } else if (rest.startsWith("も") && (top + "も").equals(hint)) {
                extra = "も";
                label = "〜ても／でも";
            } else if (rest.startsWith("はいけない") || rest.startsWith("はいけません")) {
                extra = rest.startsWith("はいけない") ? "はいけない" : "はいけません";
                label = "〜" + top.charAt(top.length() - 1) + extra;
            }
        } else if (starts(trace, "-ば") && top.endsWith("ば") && rest.startsWith("いい")
                && (hint == null || hint.equals(top + "いい"))) {
            extra = "いい";
            label = "〜ばいい";
        } else if (starts(trace, "continuative")) {
            String stem = rest.startsWith("やす") ? "やす" : rest.startsWith("にく") ? "にく" :
                    rest.startsWith("づら") ? "づら" : null;
            if (stem != null) {
                for (String ending : ADJECTIVE_ENDINGS) {
                    if (rest.startsWith(ending, stem.length())) {
                        extra = stem + ending;
                        label = "〜" + stem + "い";
                        if (!ending.equals("い")) label = "〜" + ending + "\n" + label;
                        break;
                    }
                }
            }
        }
        if (extra == null) return null;
        String full = top + extra;
        if (label.startsWith("〜なく") || label.equals("〜ないと")) {
            String tail = obligation(rest.substring(extra.length()));
            if (!tail.isEmpty()) {
                label = "〜" + tail + "\n" + label;
                full += tail;
            }
        }
        return new Choice<>(hit, full, trace.isEmpty() ? label : label + "\n" + trace);
    }

    public static String description(String label) {
        switch (label) {
            case "お〜": return "Polite お before a verb stem";
            case "〜てから": return "After doing";
            case "〜てほしい": case "〜て欲しい": return "Want someone to do something";
            case "〜てもいい": return "It is all right to do, or asking permission";
            case "〜ばいい": return "It would be good if, or should do";
            case "〜くなる": return "Become or get into this state";
            case "〜くなって": return "Become, in the connective form";
            case "〜くなった": return "Became, past change of state";
            case "〜くなれば": return "If it becomes";
            case "〜くなります": return "Become, polite form";
            case "〜ー": return "The final sound is drawn out";
            case "〜っ": return "Abrupt, emphatic stop";
            case "〜よ": return "Sentence-final emphasis or assertion";
            case "〜ね": return "Invites agreement or confirmation";
            case "禁止のな": return "After a dictionary-form verb, な can express a prohibition";
            case "〜な": return "Reflective or emphatic sentence ending";
            case "〜ぞ": return "Strong emphasis";
            case "〜よね": case "〜よな": return "Emphasis with a request for agreement";
            case "〜か": return "Question or uncertainty";
            case "〜んだ": return "Spoken explanation, with のだ shortened to んだ";
            case "〜終わる": return "Finish doing";
            case "〜始める": return "Begin doing";
            case "〜続ける": return "Continue doing";
            case "〜なくたって": return "Informal なくても (even without doing)";
            case "な形容詞＋に": return "Adverbial form of a な-adjective";
            case "な形容詞＋だ": return "Plain predicative form of a な-adjective";
            case "な形容詞＋です": return "Polite predicative form of a な-adjective";
            case "な形容詞＋だった": return "Past form of a な-adjective";
            case "な形容詞＋なら": return "Conditional form of a な-adjective";
            case "な形容詞＋で": return "Connective form of a な-adjective";
            case "な形容詞＋な": return "Links a な-adjective to the noun it describes";
            case "〜てって": return "Spoken contraction of 連れて行って (take along)";
            case "〜んです": return "Polite explanation, with のです shortened to んです";
            case "〜じゃない": return "Conversational negative, with ではない shortened to じゃない";
            case "〜だった": return "Plain past of だ (was, were)";
            case "〜だったら": return "Conditional form of だ (if it is or was)";
            case "〜だろう": return "Tentative form of だ (probably, I wonder)";
            case "〜でした": return "Polite past of です (was, were)";
            case "〜う省略": return "The final う of the volitional is shortened in speech";
            case "〜する": return "Adds する (to do) to a noun to form a verb";
            case "〜なくちゃ": case "〜なくっちゃ": return "Casual なくては (if one does not), often implying an obligation";
            case "〜ないで": return "Without doing, or a request not to do something";
            case "〜ないでください": return "Polite request not to do something";
            case "〜ないでくれ": return "Direct request not to do something";
            case "〜ないと": return "If one does not, sometimes implying an obligation";
            case "〜くって": return "Emphatic spoken form of the adjective connective くて";
            case "〜ずに": return "Without doing";
            case "〜ても／でも": return "Even if, even though";
            case "〜てはいけない": case "〜ではいけない":
            case "〜てはいけません": case "〜ではいけません": return "Must not do, not allowed";
            case "〜やすい": return "Easy to do, prone to";
            case "〜にくい": return "Difficult to do";
            case "〜づらい": return "Hard or uncomfortable to do";
            case "〜くなかった": return "Negative past of the adjective";
            case "〜かった": return "Past of the adjective";
            case "〜くない": return "Negative of the adjective";
            case "〜くて": return "Connective form of the adjective";
            case "〜ければ": return "Conditional form of the adjective";
            case "〜く": return "Adverbial form of the adjective";
            case "〜いけない": case "〜ならない": return "With the negative condition, expresses obligation (must)";
            case "〜いけません": case "〜なりません": return "Polite obligation (must)";
            default: return JapaneseGrammarForms.description(JapaneseSpokenForms.description(JapaneseEndings.description(label)));
        }
    }

    private static final String[] ADJECTIVE_ENDINGS = {"くなかった", "かった", "くない", "くて", "ければ", "い", "く"};
    private static final String[] OBLIGATION = {"ならない", "いけない", "いけません", "なりません"};

    private static String obligation(String s) {
        for (String form : OBLIGATION) if (s.startsWith(form)) return form;
        return "";
    }
}
