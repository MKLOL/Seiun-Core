// SPDX-License-Identifier: GPL-3.0-or-later
package moe.sui.dictionary;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Minimal native result adapter. Reads run.py's generated fixture stream. */
public final class Golden implements JapaneseTap.Rows<Golden.Row> {
    record Row(String surface, String term, String trace, List<String> tags) {}
    private int limit;
    public int scanLimit() { return limit; }
    private final Map<String, List<Row>> hits = new HashMap<>();
    public String surface(Row row) { return row.surface; }
    public String term(Row row) { return row.term; }
    public String trace(Row row) { return row.trace; }
    public boolean isNaAdjective(Row row) { return row.tags.contains("adj-na"); }
    public boolean isVerbalNoun(Row row) { return row.tags.contains("vs"); }
    public boolean isVerb(Row row) {
        return row.tags.stream().anyMatch(tag -> tag.startsWith("v1") || tag.startsWith("v5")
                || tag.startsWith("vs-") || tag.equals("vk") || tag.equals("vz"));
    }
    public boolean isIAdjective(Row row) { return row.tags.contains("adj-i") || row.tags.contains("adj-ix"); }
    public boolean isName(Row row) {
        return JapaneseTap.isPersonName(row.tags.contains("JMnedict") ? "JMnedict" : "Fixture", String.join(" ", row.tags));
    }
    public List<Row> lookup(String query) { return hits.getOrDefault(query, List.of()); }

    String probe(String line) {
        hits.clear();
        String[] fields = line.split("\t", -1);
        limit = Integer.parseInt(fields[3]);
        for (int i = 4; i < fields.length; i += 6) {
            hits.computeIfAbsent(fields[i], key -> new ArrayList<>())
                .add(new Row(fields[i+1], fields[i+2], fields[i+3].replace('~', '\n'),
                        Arrays.asList(fields[i+4].split(" "))));
        }
        String scan = fields[0], hint = fields[1].isEmpty() ? null : fields[1];
        List<Row> nativeRows = lookup(scan);
        JapaneseTap.Choice<Row> choice = JapaneseTap.select(scan, fields[2], hint, nativeRows, this);
        if (choice != null && (choice.trace.endsWith("〜する") || choice.trace.contains("〜始める"))) {
            if (choice.auxiliary == null || choice.auxiliary.trace.isEmpty())
                throw new AssertionError("Missing winning inflection row in " + scan);
        }
        Row row = choice == null ? nativeRows.get(0) : choice.row;
        String trace = choice == null ? row.trace : choice.trace;
        for (String label : trace.split("\n"))
            if (label.startsWith("〜") && JapaneseTap.description(label).equals(label))
                throw new AssertionError("Missing gloss for " + label + " in " + scan);
        return String.join("\t", choice == null ? row.surface : choice.surface, row.term, trace.replace('\n', '~'));
    }

    public static void main(String[] args) throws Exception {
        for (String probe : Files.readAllLines(Path.of("kana.tsv"))) {
            String[] kana = probe.split("\t");
            if (!JapaneseTap.dictionaryQuery(kana[0]).equals(kana[1]))
                throw new AssertionError("Unexpected dictionary bytes for " + kana[0]);
        }
        if (!JapaneseTap.context("太郎\n— ").isEmpty() || !JapaneseTap.context("太郎\r\n").isEmpty()
                || !JapaneseTap.context("太郎\u0085－").isEmpty() || !JapaneseTap.context("太郎\u2028猫").equals("猫")
                || !JapaneseTap.context("太郎\u2029–").isEmpty()
                || !JapaneseTap.context("太郎\nﾀﾞか\u3099").equals("ダが")
                || !JapaneseTap.context("  血").equals("  血")
                || !JapaneseTap.context("ｶﾞｷﾞｸﾞ").equals("ガギグ"))
            throw new AssertionError("Context inherited another speaker or lost kana");
        if (!JapaneseTap.originalPrefix("ﾀｲﾌﾟだ", "タイプ").equals("ﾀｲﾌﾟ")
                || !JapaneseTap.originalPrefix("か\u3099っ", "がっ").equals("か\u3099っ")
                || !JapaneseTap.originalPrefix("がっ", "か\u3099っ").equals("がっ")
                || !JapaneseTap.useStudy("タイプ", "たいぷ", "type", "ﾀｲ", "")
                || JapaneseTap.useStudy("か\u3099", "が", "Study", "が", "")
                || JapaneseTap.useStudy("ふぅ", "ふぅ", "gloss unavailable\nmore", "ふ", ""))
            throw new AssertionError("Study supplied an invalid gloss or original span");
        Golden adapter = new Golden();
        adapter.limit = 16;
        var span = JapaneseTap.select("ﾀｲﾌﾟ", "タイプ", List.of(new Row("タイ", "タイ", "", List.of())), adapter);
        if (span == null || !span.originalOnly || !span.surface.equals("ﾀｲ"))
            throw new AssertionError("Original prefix must allow a longer Study fallback");
        byte[] model = Files.readAllBytes(Path.of("JapaneseBoundary.bin"));
        JapaneseBoundary.load(new java.io.ByteArrayInputStream(model));
        model[model.length - 1] ^= 1;
        try {
            JapaneseBoundary.load(new java.io.ByteArrayInputStream(model));
            throw new AssertionError("Accepted a corrupted model");
        } catch (java.io.IOException expected) {
            // The real model must still be usable for the following cases.
        }
        if (!JapaneseTap.scan("1,000円。次", 16).equals("1,000円")
                || !JapaneseTap.scan("2.5次元", 16).equals("2.5次元")
                || !JapaneseTap.scan("３．５，０００", 16).equals("３．５，０００")
                || !JapaneseTap.scan("1.2", 2).equals("1")
                || !JapaneseTap.scan("1.次", 16).equals("1")
                || !JapaneseTap.scan("猫,2", 16).equals("猫")
                || !JapaneseTap.scan(".5", 16).isEmpty()
                || !JapaneseTap.scan("先\u0085後", 16).equals("先")
                || !JapaneseTap.scan("先\u001c後", 16).equals("先"))
            throw new AssertionError("Number or punctuation split incorrectly");
        if (!JapaneseTap.scan("食べた？後", 16).equals("食べた")
                || !JapaneseTap.scan("𠮷野さん", 2).equals("𠮷野")
                || !JapaneseTap.scan("後\n続き", 16).equals("後")
                || !JapaneseTap.scan("先　後", 16).equals("先")
                || !JapaneseTap.context("𠮷野。").equals("野。")
                || !JapaneseTap.context("何𠮷。").equals("𠮷。"))
            throw new AssertionError("Invalid tap boundary");
        if (JapaneseTap.useStudy("ふぅ", "ふぅ", "gloss unavailable", "ふ", "")
                || !JapaneseTap.useStudy("ふぅ", "ふぅ", "phew", "ふ", ""))
            throw new AssertionError("Study must supply a real gloss");
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        Golden golden = new Golden();
        for (String line; (line = reader.readLine()) != null;) System.out.println(golden.probe(line));
    }
}
