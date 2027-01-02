// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.anki;

import moe.sui.booksync.BookSyncHttp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One Book Sync record owns the fields and all media. Shared by the handheld and Mac readers. */
public final class StudyNote {
    private static final String API = "https://seiun.moe/api/book_sync/v1/";
    public static final int MAX = 16 * 1024 * 1024;
    private static final String RETRY = "Could not verify the Book Sync card. Check your connection and retry.";
    private static final String TOO_LARGE = "This card is too large for Book Sync.";
    private static final String SIGN_IN = "Reconnect Book Sync in settings and retry.";
    private final String expressionId;
    private String id;
    // Retain the pending receipt across a retry. A missing response does not prove a missing write.
    private String pendingEtag;
    private final JSONObject note;
    private final JSONObject fields;
    private final JSONArray media;
    private byte[] frozen;

    /** Platform-specific because Android 21 through 25 do not have java.util.Base64. */
    @FunctionalInterface public interface Encoder { String encode(byte[] bytes); }

    public static String normalize(String word) {
        return Normalizer.normalize(word.replaceAll("^[\\s\\p{Z}]+|[\\s\\p{Z}]+$", ""), Normalizer.Form.NFC);
    }

    public static String id(String word) {
        return hash(normalize(word).getBytes(StandardCharsets.UTF_8));
    }

    public static String hash(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(Character.forDigit((b & 255) >>> 4, 16))
                    .append(Character.forDigit(b & 15, 16));
            return out.toString();
        } catch (NoSuchAlgorithmException missing) { throw new AssertionError(missing); }
    }

    public String id() { return id; }
    public JSONObject json() { return note; }

    /** Named fields stay mutable while the caller maps media tags into custom templates. */
    public StudyNote(String source, String deck, String model, String word, String reading, String meaning,
                     String sentence, JSONObject fields) throws JSONException, IOException {
        word = normalize(word);
        if (word.isEmpty()) throw new IOException("Choose a word before adding a card.");
        this.fields = fields;
        media = new JSONArray();
        expressionId = id = hash(word.getBytes(StandardCharsets.UTF_8));
        note = new JSONObject().put("v", 1).put("id", id).put("created", System.currentTimeMillis())
                .put("deck", deck).put("model", model).put("source", source).put("word", word)
                .put("reading", reading == null ? "" : reading).put("meaning", meaning).put("sentence", sentence)
                .put("fields", fields).put("media", media);
    }

    /** A prepared record always replays the exact UTF-8 body and ID journaled before PUT. */
    StudyNote(byte[] bytes, boolean prepared) throws IOException, JSONException {
        note = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        fields = note.getJSONObject("fields");
        media = note.getJSONArray("media");
        expressionId = id(note.getString("word"));
        id = note.getString("id");
        if (note.getInt("v") != 1 || !id.matches("[a-f0-9]{64}") || (!prepared && !id.equals(expressionId)))
            throw new IOException("Invalid queued card.");
        frozen = bytes;
        if (prepared) pendingEtag = "sha256:" + hash(bytes);
    }

    byte[] payload() throws IOException {
        byte[] bytes = frozen != null ? frozen : note.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX) throw new IOException(TOO_LARGE);
        return bytes;
    }

    public static String meaning(List<String> definitions) {
        StringBuilder value = new StringBuilder();
        for (String definition : definitions) {
            if (value.length() != 0) value.append("; ");
            value.append(definition);
        }
        return value.toString();
    }

    public void attach(File file, boolean audio, Encoder encoder) throws IOException, JSONException {
        if (file == null) return;
        try (InputStream input = new FileInputStream(file)) {
            attach(BookSyncHttp.readLimited(input, 2 * 1024 * 1024), audio, encoder);
        }
    }

    public void attach(byte[] bytes, boolean audio, Encoder encoder) throws IOException, JSONException {
        if (audio ? bytes.length < 8 || !new String(bytes, 4, 4, StandardCharsets.US_ASCII).equals("ftyp")
                : bytes.length < 3 || (bytes[0] & 255) != 255 || (bytes[1] & 255) != 216 || (bytes[2] & 255) != 255) throw new IOException("Invalid card attachment.");
        if (bytes.length > 2 * 1024 * 1024) throw new IOException(TOO_LARGE);
        String name = "Seiun-" + hash(bytes) + (audio ? ".m4a" : ".jpg");
        fields.put(audio ? "SentenceAudio" : "Picture", audio ? "[sound:" + name + "]" : "<img src=\"" + name + "\">");
        addMedia(name, audio ? "audio/mp4" : "image/jpeg", encoder.encode(bytes));
    }

    /** Use this for existing field tags. The data is raw Base64, without a data URI prefix. */
    public void addMedia(String name, String mime, String base64) throws JSONException, IOException {
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\") ||
                name.equals(".") || name.equals("..") || mime == null || mime.isEmpty() ||
                base64 == null || base64.isEmpty() || base64.startsWith("data:"))
            throw new IOException("Invalid card attachment.");
        if (base64.length() > MAX) throw new IOException(TOO_LARGE);
        media.put(new JSONObject().put("name", name).put("mime", mime).put("data", base64));
    }

    private static HttpURLConnection open(String token, String method, String path) throws IOException {
        return request(token, method, "kv/study/v1/" + path);
    }

    private static HttpURLConnection request(String token, String method, String path) throws IOException {
        if (token == null || token.length() > 1024 || !token.matches("[!-~]+")) throw new IOException(SIGN_IN);
        Map<String,String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + token);
        headers.put("Accept-Encoding", "identity");
        return BookSyncHttp.open(new URL(API + path), method, headers, 12000, 30000);
    }

    /**
     * Resolve the default for a signed-in game reader on its worker thread.
     * Never guess from an alias, a token or the local profile. Failed verification
     * leaves the destination unresolved, so callers can offer an explicit choice.
     */
    public static boolean defaultBookSync(String token) throws IOException, JSONException {
        HttpURLConnection c = request(token, "GET", "me");
        try {
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Cache-Control", "no-store");
            int status = c.getResponseCode();
            if (status != 200) throw failure(status);
            try (InputStream input = c.getInputStream()) {
                String body = new String(BookSyncHttp.readLimited(input, 16384), StandardCharsets.UTF_8);
                Object value = new JSONObject(body).opt("username");
                if (!(value instanceof String)) throw new IOException(SIGN_IN);
                String name = (String)value;
                if (name.trim().isEmpty() || name.length() > 256) throw new IOException(SIGN_IN);
                for (int i = 0; i < name.length(); ++i)
                    if (Character.isISOControl(name.charAt(i))) throw new IOException(SIGN_IN);
                return "dragos".equals(name);
            }
        } finally { c.disconnect(); }
    }

    /** Query the library, excluding all bookmarks. Older game builds do not bundle BookSyncRecords. */
    public static String library(String token) throws IOException, JSONException {
        String last = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        HttpURLConnection c = request(token, "GET", "reader-bookmarks?after=" + last);
        try {
            int status = c.getResponseCode();
            if (status != 200) throw failure(status);
            try (InputStream input = c.getInputStream()) {
                String body = new String(BookSyncHttp.readLimited(input, 65536), StandardCharsets.UTF_8);
                String library = new JSONObject(body).getString("library");
                if (!library.matches("[0-9a-f]{64}")) throw new IOException(SIGN_IN);
                return library;
            }
        } finally { c.disconnect(); }
    }

    static final class Rejected extends IOException {
        Rejected(int status) { super(status == 413 ? TOO_LARGE : "Book Sync rejected this card."); }
    }

    private static IOException failure(int status) {
        return new IOException(status == 401 || status == 403 ? SIGN_IN : status == 413 ? TOO_LARGE : RETRY);
    }

    // The imported expression list can be large. Reuse it only after revalidation for this token.
    private static final class Known {
        final String scope, etag;
        final Set<String> ids;
        Known(String scope, String etag, Set<String> ids) {
            this.scope = scope;
            this.etag = etag;
            this.ids = ids;
        }
    }
    private static volatile Known known;

    private boolean imported(String token) throws IOException, JSONException {
        String scope = hash(token.getBytes(StandardCharsets.UTF_8));
        Known previous = known;
        HttpURLConnection c = open(token, "GET", "known");
        try {
            boolean cached = previous != null && previous.scope.equals(scope);
            if (cached) c.setRequestProperty("If-None-Match", previous.etag);
            int status = c.getResponseCode();
            if (status == 404) return false;
            if (status == 304 && cached) return previous.ids.contains(id);
            if (status != 200) throw failure(status);
            byte[] bytes;
            try (InputStream input = c.getInputStream()) { bytes = BookSyncHttp.readLimited(input, MAX); }
            JSONArray list = new JSONArray(new String(bytes, StandardCharsets.UTF_8));
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < list.length(); ++i) {
                String entry = list.getString(i);
                if (entry.length() != 64) throw new IOException(RETRY);
                for (int j = 0; j < entry.length(); ++j) {
                    char ch = entry.charAt(j);
                    if ((ch < '0' || ch > '9') && (ch < 'a' || ch > 'f')) throw new IOException(RETRY);
                }
                ids.add(entry);
            }
            String etag = c.getHeaderField("ETag");
            String digest = "sha256:" + hash(bytes);
            if (digest.equals(etag) || ('"'+digest+'"').equals(etag)) known = new Known(scope, etag, ids);
            return ids.contains(id);
        } finally { c.disconnect(); }
    }

    /** Avoid a settings request on a new word. Fail closed for invalid or unavailable settings. */
    private static boolean duplicatesAllowed(String token) throws IOException {
        HttpURLConnection c = open(token, "GET", "duplicates");
        try {
            int status = c.getResponseCode();
            if (status == 404) return false;
            if (status != 200) throw failure(status);
            try (InputStream input = c.getInputStream()) {
                String setting = new String(BookSyncHttp.readLimited(input, 256), StandardCharsets.UTF_8).trim();
                if ("true".equals(setting)) return true;
                if ("false".equals(setting)) return false;
                throw new IOException(RETRY);
            }
        } finally { c.disconnect(); }
    }

    /**
     * Blocking network call. Returns false for a duplicate. Older KV servers ignore
     * If-None-Match on writes, so check each candidate key before uploading as well.
     * Retrying this same instance reuses the chosen ID, including a permitted second copy.
     */
    public synchronized boolean send(String token) throws IOException, JSONException {
        return send(token, bytes -> {}, false);
    }

    interface Journal { void prepare(byte[] bytes) throws IOException; }

    synchronized boolean send(String token, Journal journal, boolean retryConflict) throws IOException, JSONException {
        if (token == null) throw new IOException(SIGN_IN);
        if (pendingEtag != null) {
            Boolean prior = existing(token);
            if (Boolean.TRUE.equals(prior)) return true;
            // A previously chosen secondary key is final, even on explicit retry.
            if (!id.equals(expressionId)) return prior == null && duplicatesAllowed(token) && put(token, journal);
            if (prior == null && !imported(token)) return put(token, journal);
            // The original expression now belongs to a different note or an imported word.
            // Hold it first. Only an explicit retry of that held record may choose another key.
            if (!retryConflict) return false;
        } else if (id.equals(expressionId) && !imported(token) && existing(token) == null && put(token, journal)) {
            return true;
        }
        if (!duplicatesAllowed(token)) return false;
        if (id.equals(expressionId)) {
            id = hash((expressionId + ":" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
            note.put("id", id);
            frozen = null;
            pendingEtag = null; // put() must journal the replacement body before sending it.
        }
        return existing(token) == null && put(token, journal);
    }

    // Null means absent. Only the identical payload may confirm a previously attempted write.
    private Boolean existing(String token) throws IOException {
        HttpURLConnection check = open(token, "GET", "notes/" + id);
        try {
            int status = check.getResponseCode();
            if (status == 404) return null;
            if (status != 200) throw failure(status);
            if (pendingEtag == null) return false;
            String etag = check.getHeaderField("ETag");
            if (pendingEtag.equals(etag) || ('"'+pendingEtag+'"').equals(etag)) return true;
            try (InputStream input = check.getInputStream()) {
                return pendingEtag.equals("sha256:" + hash(BookSyncHttp.readLimited(input, MAX)));
            }
        } finally { check.disconnect(); }
    }

    private boolean put(String token, Journal journal) throws IOException, JSONException {
        String suffix = "notes/" + id;
        byte[] bytes = payload();
        if (pendingEtag == null) {
            journal.prepare(bytes);
            frozen = bytes;
            pendingEtag = "sha256:" + hash(bytes);
        }
        HttpURLConnection put = open(token, "PUT", suffix);
        try {
            put.setDoOutput(true);
            put.setRequestProperty("If-None-Match", "*");
            put.setRequestProperty("Content-Type", "application/json");
            put.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = put.getOutputStream()) { out.write(bytes); }
            int status = put.getResponseCode();
            if (status == 409 || status == 412) {
                if (Boolean.TRUE.equals(existing(token))) return true;
                pendingEtag = null;
                return false;
            }
            if (status == 400 || status == 413 || status == 422) throw new Rejected(status);
            if (status != 200) throw failure(status);
            try (InputStream input = put.getInputStream()) {
                JSONObject receipt = new JSONObject(new String(BookSyncHttp.readLimited(input, 65536), StandardCharsets.UTF_8));
                if (!("study/v1/" + suffix).equals(receipt.optString("key")) || receipt.optLong("size") != bytes.length
                        || !pendingEtag.equals(receipt.optString("etag"))) throw new IOException(RETRY);
            }
            return true;
        } finally { put.disconnect(); }
    }
}
