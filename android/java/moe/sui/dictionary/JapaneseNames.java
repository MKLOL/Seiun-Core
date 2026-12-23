// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import java.util.List;

/** Extend a genuine native name entry, preserving the user's dictionary and reading. */
final class JapaneseNames {
    private JapaneseNames() {}

    private static final String[] SUFFIXES = { "ちゃん", "くん", "さん", "さま" };

    static boolean isPersonName(String dictionary, String definitionTags) {
        if (definitionTags == null || definitionTags.isEmpty()) return false;
        boolean names = dictionary != null && dictionary.regionMatches(true, 0, "JMnedict", 0, 8);
        for (String tag : definitionTags.split("\\s+")) {
            if (tag.equals("surname") || tag.equals("given") || tag.equals("person")) return true;
            // In JMdict these refer to speech style, not the person's gender.
            if (names && (tag.equals("fem") || tag.equals("masc"))) return true;
        }
        return false;
    }

    private static boolean boundary(String suffix, String tail) {
        if (tail.isEmpty() || "。！？!?、…「」『』（）()，,．.".indexOf(tail.charAt(0)) >= 0) return true;
        // Do not take the start of ちゃんと, くんで, さんぽ, さまよう, etc.
        if (tail.startsWith("です") || tail.startsWith("でした")) return true;
        if (suffix.equals("ちゃん") && tail.startsWith("と") || suffix.equals("くん") && tail.startsWith("で")) return false;
        return "はがをのにもとへだで".indexOf(tail.charAt(0)) >= 0
                || tail.startsWith("って") || tail.startsWith("たち") || tail.startsWith("から")
                || tail.equals("よ") || tail.equals("ね");
    }

    static <T> JapaneseTap.Choice<T> honorific(String scan, List<T> hits, JapaneseTap.Rows<T> rows) {
        if (hits.isEmpty() || scan.length() < 3) return null;
        String top = rows.surface(hits.get(0));
        int n = top.length();
        if (n == 0 || n >= scan.length() || !scan.startsWith(top)) return null;
        for (String suffix : SUFFIXES) {
            if (!scan.startsWith(suffix, n)) continue;
            if (n == 1 && JapaneseSpokenForms.kana(top.charAt(0))) return null;
            if (!boundary(suffix, scan.substring(n + suffix.length()))) return null;
            boolean written = top.codePoints().anyMatch(Character::isIdeographic);
            for (T row : hits) {
                if (top.equals(rows.surface(row)) && (!written || top.equals(rows.term(row)))
                        && !rows.hasTrace(row) && rows.isName(row)) {
                    return new JapaneseTap.Choice<>(row, top + suffix, "〜" + suffix);
                }
            }
            break;
        }
        return null;
    }
}
