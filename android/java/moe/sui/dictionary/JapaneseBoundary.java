// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.dictionary;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Prefer a shorter native dictionary prefix only with evidence of a break.
 * Integer log odds from local character pairs, scripts, and dictionary shape.
 * No sentence keys, token lists, annotations or I/O on the lookup path.
 */
public final class JapaneseBoundary {
    private JapaneseBoundary() {}
    static final int SIZE = 65536;
    static final int SCALE = 16;
    private static volatile byte[] weights;

    private static byte[] readModel(InputStream source) throws IOException {
        byte[] model = new byte[SIZE];
        new DataInputStream(source).readFully(model);
        if (source.read() != -1) throw new IOException("Unexpected boundary model size");
        return model;
    }

    // Offline Replay and Benchmark must be able to score a freshly trained model.
    static void loadCandidate(InputStream source) throws IOException {
        weights = readModel(source);
    }

    public static void load(InputStream source) throws IOException {
        byte[] model = readModel(source);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(model);
            String expected = "814cb6135cce85b25899fb3d269759fd8729b423597e95f84b10007c09ed785c";
            for (int i = 0; i < digest.length; i++) {
                if ((digest[i] & 255) != Integer.parseInt(expected.substring(i * 2, i * 2 + 2), 16))
                    throw new IOException("Unexpected boundary model digest");
            }
        } catch (NoSuchAlgorithmException error) {
            throw new IOException("Cannot validate boundary model", error);
        }
        weights = model;
    }

    static <T> JapaneseTap.Choice<T> select(String scan, String left, List<T> hits, JapaneseTap.Rows<T> rows) {
        byte[] model = weights;
        if (model == null || hits.size() < 2) return null;
        T first = hits.get(0);
        String top = rows.surface(first);
        int n = top.length();
        if (n < 2 || !scan.startsWith(top) || symbol(top, 0) >= 93) return null;
        // HoshiDicts folds katakana. はオレたち can otherwise start with
        // 羽織る and にエレベーター with 煮える. Require a separate, literal
        // particle already present among the results, and keep all alternatives.
        if (!left.isEmpty() && scan.length() >= 3 && "はをのがにもとでへかや".indexOf(top.charAt(0)) >= 0
                && symbol(scan, 1) == 91 && (symbol(scan, 2) == 91 || symbol(scan, 2) == 90)
                && !top.equals(rows.term(first))) {
            for (int i = 1; i < hits.size(); ++i) {
                T row = hits.get(i);
                String part = rows.surface(row);
                if (part.length() == 1 && top.startsWith(part) && part.equals(rows.term(row)) && !rows.hasTrace(row))
                    return new JapaneseTap.Choice<>(row, part, "");
            }
        }
        // Ambiguity between two real conjugations belongs to the morphology
        // rules. Statistical splitting must never remove the native trace.
        if (rows.hasTrace(first)) return null;
        boolean literal = top.equals(rows.term(first));
        int previous = n;
        // Cutting an exact written entry needs stronger evidence than
        // rejecting an unrelated homophone (e.g. はいい → 廃位).
        // Sentence-initial はい is usually an acknowledgement. Do not
        // infer a topic marker when there is no preceding topic.
        if (top.equals("はい") && (left.isEmpty() || symbol(left, left.length() - 1) == 93)) return null;
        if (top.equals("である") && (scan.length() == n ? n < rows.scanLimit() :
                Character.isWhitespace(scan.charAt(n)) || "ぞよなねか。！？!?、…」』）．〜～".indexOf(scan.charAt(n)) >= 0))
            return null;
        int best = literal ? 22 : 16;
        T winner = null;
        int[] keys = null;
        for (int i = 1; i < hits.size(); i++) {
            T row = hits.get(i);
            String word = rows.surface(row);
            int k = word.length();
            if (k == 0 || k >= previous || !top.startsWith(word)) continue;
            previous = k;
            if (keys == null) keys = new int[FEATURES];
            int count = features(keys, left, scan, n, k, false,
                    literal, rows.hasTrace(row), word.equals(rows.term(row)));
            int score = score(keys, count, model);
            if (score > best) {
                best = score;
                winner = row;
            }
            if (k == 1) break;
        }
        // The manga reader commonly limits results to 16. A crowd of longer
        // homophones can evict the particle (e.g. は + いい). Check it only
        // after a strong score and only accept the actual literal entry.
        if (previous > 1 && hits.size() >= 16 && "はがをにもへのとで".indexOf(scan.charAt(0)) >= 0) {
            if (keys == null) keys = new int[FEATURES];
            int count = features(keys, left, scan, n, 1, false, literal, false, true);
            int score = score(keys, count, model);
            if (score > Math.max(best, 32)) {
                String part = scan.substring(0, 1);
                for (T row : rows.lookup(part)) {
                    if (part.equals(rows.surface(row)) && part.equals(rows.term(row)) && !rows.hasTrace(row)) {
                        best = score;
                        winner = row;
                        break;
                    }
                }
            }
        }
        if (winner == null) return null;
        // In the uncertain band, keep a verified grammar construction intact.
        // Its breakdown lets the reader advance without losing a particle.
        if (best <= (literal ? 66 : 50)) {
            JapaneseTap.Choice<T> grammar = JapaneseGrammarForms.select(scan, hits, rows);
            if (grammar != null) return grammar;
        }
        return new JapaneseTap.Choice<>(winner, rows.surface(winner), rows.trace(winner));
    }

    private static int score(int[] keys, int count, byte[] model) {
        int sum = 0;
        for (int i = 0; i < count; ++i) sum += model[keys[i]];
        return sum;
    }

    // Character features use only immediate neighbours. UTF-16 units match the
    // dictionary's offsets. Collapse kanji to a class for unseen names/words.
    private static int symbol(String text, int i) {
        if (i < 0 || i >= text.length()) return 0;
        char c = text.charAt(i);
        if (c >= 'ぁ' && c <= 'ゖ') return c - 'ぁ' + 1;
        if (c == 'ー') return 90;
        if (c >= 'ァ' && c <= 'ヺ') return 91;
        // Keep UTF-16 feature offsets, but classify both halves by the scalar.
        int scalar = Character.isLowSurrogate(c) ? text.codePointBefore(i + 1) : text.codePointAt(i);
        if (c == '々' || Character.isIdeographic(scalar)) return 92;
        return 93;
    }

    private static int kind(int symbol) {
        return symbol == 0 ? 0 : symbol < 90 ? 1 : symbol - 88;
    }

    private static int hash(int id, int a, int b, int c) {
        int x = (id << 21) | (a << 14) | (b << 7) | c;
        x ^= x >>> 16;
        x *= 0x7feb352d;
        x ^= x >>> 15;
        return x & (SIZE - 1);
    }

    static final int FEATURES = 40;

    // Training and inference share this implementation. No feature contains
    // more than three characters or an identifier of the book or game.
    static int features(int[] keys, String left, String scan, int n, int k, boolean topForm,
            boolean topLiteral, boolean shortForm, boolean shortLiteral) {
        int l = symbol(left, left.length() - 1), m = symbol(left, left.length() - 2);
        int a = symbol(scan, 0), b = symbol(scan, 1), c = symbol(scan, 2);
        int u = k == 1 ? l : symbol(scan, k - 2);
        int v = symbol(scan, k - 1), w = symbol(scan, k), x = symbol(scan, k + 1);
        int y = symbol(scan, n - 1), z = symbol(scan, n);
        int shape = (topForm ? 8 : 0) | (topLiteral ? 4 : 0) | (shortForm ? 2 : 0) | (shortLiteral ? 1 : 0);
        int len = Math.min(n, 7) * 8 + Math.min(k, 7);
        int i = 0;
        keys[i++] = hash(1, 0, 0, 0);
        keys[i++] = hash(2, len, 0, 0);
        keys[i++] = hash(3, shape, 0, 0);
        keys[i++] = hash(4, shape, len, 0);
        keys[i++] = hash(5, l, 0, 0);
        keys[i++] = hash(6, a, 0, 0);
        keys[i++] = hash(7, v, 0, 0);
        keys[i++] = hash(8, w, 0, 0);
        keys[i++] = hash(9, z, 0, 0);
        keys[i++] = hash(10, l, a, 0);
        keys[i++] = hash(11, m, l, a);
        keys[i++] = hash(12, a, b, 0);
        keys[i++] = hash(13, a, b, c);
        keys[i++] = hash(14, u, v, 0);
        keys[i++] = hash(15, v, w, 0);
        keys[i++] = hash(16, w, x, 0);
        keys[i++] = hash(17, u, v, w);
        keys[i++] = hash(18, v, w, x);
        keys[i++] = hash(19, y, z, 0);
        keys[i++] = hash(20, len, v, w);
        keys[i++] = hash(21, len, a, b);
        keys[i++] = hash(22, shape, a, b);
        keys[i++] = hash(23, shape, v, w);
        keys[i++] = hash(24, len, kind(l), a);
        keys[i++] = hash(25, len, kind(u), kind(v));
        keys[i++] = hash(26, len, kind(w), kind(x));
        keys[i++] = hash(27, len, kind(y), kind(z));
        keys[i++] = hash(28, shape, kind(v), kind(w));
        keys[i++] = hash(29, kind(l), a, b);
        keys[i++] = hash(30, kind(u), v, w);
        keys[i++] = hash(31, v, w, kind(x));
        keys[i++] = hash(32, a, b, kind(z));
        keys[i++] = hash(33, len, y, z);
        keys[i++] = hash(34, shape, a, y);
        keys[i++] = hash(35, kind(l), kind(a), kind(b));
        keys[i++] = hash(36, kind(v), kind(w), kind(x));
        return i;
    }
}
