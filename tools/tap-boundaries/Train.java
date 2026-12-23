// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Offline only. Expects training data split by title, with raw scans and a separate answer file. */
public class Train extends Replay {
    record Example(int[] keys, boolean split) {}
    static final List<Example> examples = new ArrayList<>();
    static final int N = JapaneseBoundary.SIZE;
    static final int[] counts = new int[N];
    void add(String tag) throws IOException {
        try (var in=Files.newBufferedReader(Path.of(tag+".raw"));
             var ref=Files.newBufferedReader(Path.of(tag+".label"))) {
            int[] keys = new int[JapaneseBoundary.FEATURES];
            for (String line; (line=in.readLine())!=null;) {
                int sep = line.indexOf('\t');
                String left=line.substring(0,sep), scan=line.substring(sep+1);
                String label=ref.readLine();
                int splitAt=Integer.parseInt(label);
                var hits=lookup(scan);
                if (hits.size() < 2) continue;
                Hit first=hits.get(0);
                String top=first.surface();
                int n=top.length(), last=n;
                if (n<2 || !scan.startsWith(top)) continue;
                for (int i=1; i<hits.size(); i++) {
                    Hit row=hits.get(i);
                    String word=row.surface();
                    int k=word.length();
                    if (k==0 || k>=last || !top.startsWith(word)) continue;
                    last=k;
                    int count=JapaneseBoundary.features(keys,left,scan,n,k,!first.trace().isEmpty(),
                            top.equals(first.term()),!row.trace().isEmpty(),word.equals(row.term()));
                    for (int j=0;j<count;j++) counts[keys[j]]++;
                    // The games contain many more lines than manga. Oversample
                    // manga during fitting, keeping raw counts for pruning.
                    var example = new Example(Arrays.copyOf(keys, count), k == splitAt);
                    int copies = tag.endsWith("manga") ? 4 : 1;
                    for (int iter = 0; iter < copies; iter++) examples.add(example);
                    if (k==1) break;
                }
            }
            if (ref.readLine()!=null || !missing.isEmpty()) throw new AssertionError("unaligned or missing inputs");
        }
    }

    public static void main(String[] args) throws Exception {
        for (String key : List.of("train/games","train/manga")) {
            Train t = new Train();
            t.load(key);
            t.add(key);
            System.out.println(key+" cumulative comparisons "+examples.size());
        }
        // AdaGrad for a binary logistic model, then signed Q4 coefficients.
        double[] weights = new double[N], sums = new double[N];
        var random = new Random(915);
        for (int epoch=1;epoch<=7;epoch++) {
            Collections.shuffle(examples,random);
            double cost=0;
            for (Example e : examples) {
                double score=0;
                for (int i:e.keys) score+=weights[i];
                double p=1/(1+Math.exp(-score));
                double error=(e.split?1:0)-p;
                cost-=Math.log((e.split?p:1-p)+1e-12);
                for (int i:e.keys) {
                    double g=error - weights[i]*0.6/counts[i];
                    sums[i]+=g*g;
                    weights[i]+=0.14*g/Math.sqrt(1.0+sums[i]);
                }
            }
            System.err.printf(Locale.ROOT,"%d loss %.5f%n",epoch,cost/examples.size());
        }
        byte[] out=new byte[N];
        for (int i = 0; i < N; i++) {
            if (counts[i] < 4) continue;
            long rounded = Math.round(weights[i] * JapaneseBoundary.SCALE);
            out[i] = (byte)Math.max(-127, Math.min(127, rounded));
        }
        Files.write(Path.of("model.bin"),out);
    }
}
