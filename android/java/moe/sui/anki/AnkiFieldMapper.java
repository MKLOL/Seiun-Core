package moe.sui.anki;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** No Android dependency. Also used by PPSSPP Duo's custom card renderer. */
public final class AnkiFieldMapper {
    private AnkiFieldMapper() {}
    private static final Pattern SEPARATORS = Pattern.compile("[\\s_./·:()（）\\-]+");
    private static final Map<String, String> roles = new HashMap<>();
    private static final Map<String, String> templates = new HashMap<>();

    private static String key(String value) {
        return SEPARATORS.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static void add(String role, String template, String aliases) {
        roles.put(key(role), role);
        if (!aliases.isEmpty()) {
            for (String alias : aliases.split("\\|")) roles.put(key(alias), role);
        }
        if (!template.isEmpty()) templates.put(role, template);
    }

    static {
    // BEGIN generated Anki rules
        add("Expression", "{expression}", "word|vocabulary|vocab|term|headword|target word|japanese|kanji|単語|語彙|見出し語|表現|日本語|漢字");
        add("ExpressionReading", "{reading}", "reading|kana|word reading|vocab reading|pronunciation|読み|読み方|よみ|かな|仮名");
        add("ExpressionFurigana", "{furigana-plain}", "furigana|word furigana|振り仮名|ふりがな|振りがな");
        add("ExpressionAudio", "{audio}", "audio|word audio|vocab audio|vocabulary audio|pronunciation audio|audio word|sound|音声|単語音声|発音音声");
        add("SelectionText", "{popup-selection-text}", "selection|selected text");
        add("MainDefinition", "{glossary-first}", "short definition|primary definition");
        add("Glossary", "{glossary}", "definition|definitions|meaning|meanings|english|english definition|english definitions|english meaning|english meanings|translation|word meaning|意味|定義|英語|語義");
        add("Sentence", "{sentence}", "example|example sentence|context|japanese sentence|sentence text|例文|文|文章");
        add("SentenceFurigana", "{sentence}", "");
        add("SentenceDisplay", "{sentence}", "");
        add("WordTranslation", "{glossary-first}", "");
        add("SentenceAudio", "{sasayaki-audio}", "example audio|example sentence audio|audio sentence|context audio|文音声|例文音声|文章音声");
        add("Picture", "{book-cover}", "image|book cover|screenshot|画像|写真");
        add("PitchPosition", "{pitch-accent-positions}", "pitch positions|pitch accent positions|pitch accent|ピッチアクセント");
        add("PitchCategories", "{pitch-accent-categories}", "pitch accent categories");
        add("Frequency", "{frequencies}", "frequencies|頻度|出現頻度");
        add("FreqSort", "{frequency-harmonic-rank}", "frequency rank|frequency harmonic rank");
        add("MiscInfo", "{document-title}", "source|document title|book title|出典");
        add("Front", "{expression}", "question|表面");
        add("Back", "{reading}<br>{glossary}", "answer|裏面");
        add("IsWordAndSentenceCard", "x", "");
        add("DefinitionPicture", "", "");
        add("Hint", "", "");
        add("IsClickCard", "", "");
        add("IsSentenceCard", "", "");
        add("SentenceTranslation", "", "");
        add("MiningCheck", "", "");
    // END generated Anki rules
    }

    public static String role(String field) {
        return roles.get(key(field));
    }

    public static boolean isLapis(String modelName, List<String> fields) {
        if (key(modelName).contains("lapis")) return true;
        boolean word = false, definition = false, sentence = false;
        for (String field : fields) {
            String name = role(field);
            word |= "Expression".equals(name);
            definition |= "MainDefinition".equals(name);
            sentence |= "Sentence".equals(name);
        }
        return word && definition && sentence;
    }

    /** A word, selection, source label, rank or Lapis flag alone cannot supply an answer. */
    public static boolean isAnswerTemplate(String value) {
        if (value == null) return false;
        switch (value.trim()) {
            case "": case "x": case "{expression}": case "{popup-selection-text}":
            case "{document-title}": case "{frequencies}": case "{frequency-harmonic-rank}":
                return false;
            default: return true;
        }
    }

    /** Automatic setup must agree with word-based duplicate checking on Anki's first field. */
    public static Map<String, String> automaticMappings(String modelName, List<String> fields) {
        Map<String, String> result = defaultMappings(modelName, fields);
        if (!fields.isEmpty() && "{expression}".equals(result.get(fields.get(0)))) {
            if (fields.size() == 1) return result;
            for (String value : result.values()) if (isAnswerTemplate(value)) return result;
        }
        result.clear();
        return result;
    }

    /** For an explicit request to fill gaps. Keep the original Anki field keys. */
    public static Map<String, String> defaultMappings(String modelName, List<String> fields) {
        boolean lapis = isLapis(modelName, fields);
        Map<String, String> result = new LinkedHashMap<>();
        for (String field : fields) {
            String role = role(field);
            if ("IsWordAndSentenceCard".equals(role) && !lapis) continue;
            String template = templates.get(role);
            if (template != null) result.put(field, template);
        }
        return result;
    }

    /** Deck names are hints, not a model binding. Never guess between equally good matches. */
    public static String preferredModel(String deck, List<String> modelNames) {
        if (deck == null) return null;
        int separator = deck.lastIndexOf("::");
        String leaf = key(separator < 0 ? deck : deck.substring(separator + 2));
        if (leaf.isEmpty()) return null;
        String best = null;
        int bestScore = 0;
        for (String name : modelNames) {
            String model = key(name);
            int score = model.equals(leaf + "lapis") ? 3
                    : model.equals(leaf) ? 2
                    : (leaf.contains("mining") || leaf.contains("lapis")) && model.equals("lapis") ? 1 : 0;
            if (score > bestScore) {
                bestScore = score;
                best = name;
            } else if (score == bestScore) {
                best = null;
            }
        }
        return best;
    }
}
