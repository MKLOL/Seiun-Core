// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Isolate ranking cost on replayed native hits. Neither cached probes nor this
 * CPU timer measure the native database, a WebView frame, or touch delivery.
 */
public final class Benchmark extends Replay {
    private record Tap(String context, String scan, List<Hit> hits) {}
    private final List<Tap> taps = new ArrayList<>();
    private final Map<String, List<Hit>> cache = new HashMap<>();
    private static volatile long checksum;

    @Override public List<Hit> lookup(String scan) {
        List<Hit> hits = cache.get(scan);
        if (hits == null) {
            hits = super.lookup(scan);
            if (!missing.isEmpty()) throw new IllegalStateException("Run Replay and fill missing hits first");
            cache.put(scan, hits);
        } else {
            ++probes;
        }
        return hits;
    }

    private void prepare(String prefix) throws Exception {
        load(prefix);
        try (var raw = Files.newBufferedReader(Path.of(prefix + ".raw"))) {
            for (String line; (line = raw.readLine()) != null;) {
                String[] fields = line.split("\t", -1);
                if (fields.length != 2) throw new IOException("Expected only context and raw scan");
                taps.add(new Tap(fields[0], fields[1], lookup(JapaneseTap.dictionaryQuery(fields[1]))));
            }
        }
        if (taps.isEmpty()) throw new IOException("Empty corpus");
    }

    private void measure(boolean report) {
        long[] ns = new long[taps.size()];
        int i = 0;
        long sum = 0;
        probes = 0;
        for (Tap tap : taps) {
            long before = probes;
            long start = System.nanoTime();

            var choice = JapaneseTap.select(tap.scan, tap.context, null, tap.hits, this);
            ns[i++] = System.nanoTime() - start;
            if (probes - before > 1) throw new AssertionError("More than one extra probe");

            if (choice != null) sum += choice.surface.length() + choice.trace.length();
        }
        checksum = sum;
        if (!report) return;
        Arrays.sort(ns);
        System.out.printf(Locale.ROOT, "%d taps, p50 %dns, p95 %dns, p99 %dns, %d extra probes (%.3f%%), checksum %d%n",
                i, ns[i/2], ns[i*95/100], ns[i*99/100], probes, 100.0 * probes / i, checksum);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected corpus prefix and model file");
        try (var in = Files.newInputStream(Path.of(args[1]))) { JapaneseBoundary.loadCandidate(in); }
        Benchmark bench = new Benchmark();
        bench.prepare(args[0]);
        for (int i = 0; i < Math.max(6, 500000 / bench.taps.size()); i++) bench.measure(false);
        for (int i = 0; i < 5; i++) bench.measure(true);
    }
}
