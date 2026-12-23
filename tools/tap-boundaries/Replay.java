// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Run the production tap resolver from raw text and native dictionary results only. */
public class Replay implements JapaneseTap.Rows<Replay.Hit> {
    record Hit(String surface, String term, String tags, String trace) {}
    public boolean isVerbalNoun(Hit h) { return h.tags.contains("V"); }
    public boolean isNaAdjective(Hit h) { return h.tags.contains("A"); }
    public boolean isVerb(Hit h) { return h.tags.contains("B"); }
    public boolean isIAdjective(Hit h) { return h.tags.contains("I"); }
    public boolean isName(Hit h) { return h.tags.contains("N"); }
    public String surface(Hit h) { return h.surface; }
    public String trace(Hit h) { return h.trace; }
    public String term(Hit h) { return h.term; }
    private final Map<String, String> data = new HashMap<>();

    final TreeSet<String> missing = new TreeSet<>();
    long probes;
    public List<Hit> lookup(String s) {
        ++probes;
        String raw = data.get(s);
        if (raw == null) { missing.add(s); return List.of(); }
        if (raw.isEmpty()) return List.of();
        List<Hit> result = new ArrayList<>();
        for (String hit : raw.split("\t")) {
            int a = hit.indexOf('|'), b = hit.indexOf('|', a+1);
            int c = hit.indexOf('|', b + 1);
            String tags = hit.substring(b + 1, c);
            result.add(new Hit(hit.substring(0, a), hit.substring(a + 1, b),
                    tags, hit.substring(c + 1).replace('~', '\n').trim()));
        }
        return result;
    }

    void load(String tag) throws Exception {
        for (int i=0; i<10; i++) {
            if (!Files.exists(Path.of(tag+".hits."+i))) continue;
            try (var in = Files.newBufferedReader(Path.of(tag+".hits."+i))) {
                for (String line; (line = in.readLine()) != null;) {
                    int t=line.indexOf('\t');
                    if (t == -1) data.put(line, "");
                    else data.put(line.substring(0,t), line.substring(t+1));
                }
            }
        }
    }

    void score(String tag) throws Exception {

        load(tag);
        try (var in=Files.newBufferedReader(Path.of(tag+".raw"));
             var out=Files.newBufferedWriter(Path.of(tag+".out"))) {
            for (String line; (line=in.readLine())!=null;) {
                var p = line.split("\t",-1);
                if (p.length != 2) throw new IOException("Expected only left context and raw scan");
                String scan=p[1];
                var hits = lookup(JapaneseTap.dictionaryQuery(scan)); --probes;
                var top = hits.isEmpty() ? new Hit("","","","") : hits.get(0);

                var choice = JapaneseTap.select(scan, p[0], null, hits, this);
                String match=top.surface, term=top.term, trace=top.trace, reason="native";
                if (choice != null) {
                    match = choice.surface; term=choice.row.term; trace=choice.trace;
                    reason = JapaneseTap.dictionaryQuery(match).equals(JapaneseTap.dictionaryQuery(choice.row.surface)) && trace.equals(choice.row.trace) ? "split" : "form";
                }
                if (JapaneseTap.dictionaryQuery(match).length() > JapaneseTap.dictionaryQuery(top.surface).length() && (term.isEmpty() || trace.isEmpty())) throw new AssertionError(line);
                if (!match.equals(top.surface) && !scan.startsWith(match)) throw new AssertionError(line);
                out.write(String.join("\t",top.surface,match,term,trace.replace('\n','~'),reason,"0",top.term));
                out.newLine();
            }
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected corpus prefix and model file");
        try (InputStream input = Files.newInputStream(Path.of(args[1]))) {
            JapaneseBoundary.loadCandidate(input);
        }
        Replay replay = new Replay();
        replay.score(args[0]);
        Files.write(Path.of(args[0] + ".missing"), replay.missing);
        System.err.println("Additional probes: " + replay.probes);
        if (!replay.missing.isEmpty()) {
            throw new IOException("Fill missing native queries in a new .hits.N shard before scoring");
        }
    }
}
