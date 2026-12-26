// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** Worker-thread Book Sync v1 operations. The application chooses how to present HTTP failures. */
public final class BookSyncClient {
    private static final String API = "https://dragos.games/api/book_sync/v1/";
    static final int MAX_METADATA = 256 * 1024;
    private final String token, userAgent;
    private final Errors errors;

    @FunctionalInterface public interface Errors { IOException status(int code); }

    public BookSyncClient(String token, String userAgent, Errors errors) {
        this.token = token;
        this.userAgent = userAgent;
        this.errors = errors;
    }

    HttpURLConnection open(String method, String path, int timeout) throws IOException {
        if (token == null || token.isEmpty()) throw errors.status(401);
        if (token.length() > 1024 || !token.matches("[!-~]+"))
            throw new IOException("Enter a valid Book Sync token.");
        if (!path.matches("(kv|kv-multipart|reader-bookmarks|files|file-uploads)([/?][!-~]*)?")
                || path.contains("/../") || path.endsWith("/..") || path.contains("#") || path.contains("\\"))
            throw new IOException("Invalid Book Sync request.");
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + token);
        headers.put("Accept-Encoding", "identity");
        if (userAgent != null) headers.put("User-Agent", userAgent);
        return BookSyncHttp.open(new URL(API + path), method, headers, 12000, timeout);
    }

    void expect(HttpURLConnection connection, int expected) throws IOException {
        int status = connection.getResponseCode();
        if (status != expected) throw errors.status(status);
    }

    static String encodePath(String path) throws IOException {
        if (path == null || path.startsWith("/") || path.contains("//") || path.contains("\\"))
            throw new IOException("Invalid Book Sync path.");
        for (String segment : path.split("/", -1))
            if (segment.isEmpty() || segment.equals(".") || segment.equals(".."))
                throw new IOException("Invalid Book Sync path.");
        return URLEncoder.encode(path, "UTF-8").replace("+", "%20").replace("%2F", "/");
    }

    @FunctionalInterface public interface Reader<T> {
        T read(InputStream in, String etag, long declaredBytes) throws IOException;
    }

    /** Streaming GET. The input is closed even if a verifier or progress callback fails. */
    public <T> T read(String key, Reader<T> reader) throws IOException {
        HttpURLConnection connection = open("GET", "kv/" + encodePath(key), 30000);
        try {
            expect(connection, 200);
            String etag = connection.getHeaderField("ETag");
            long length = connection.getContentLength();
            String header = connection.getHeaderField("Content-Length");
            if (header != null) {
                try { length = Long.parseLong(header); }
                catch (NumberFormatException invalid) { throw new IOException("Invalid Book Sync content length."); }
            }
            try (InputStream in = connection.getInputStream()) {
                return reader.read(in, etag, length);
            }
        } finally { connection.disconnect(); }
    }

    public byte[] get(String key, int limit) throws IOException {
        return read(key, (in, etag, length) -> BookSyncHttp.readLimited(in, limit));
    }

    /** Verify the complete payload against trusted metadata before the caller publishes the file. */
    public void download(String key, File target, long size, String hash, BookSyncHttp.Progress progress)
            throws IOException {
        read(key, (in, etag, length) -> {
            try (FileOutputStream out = new FileOutputStream(target)) {
                copyVerified(in, out, size, hash, progress);
            }
            return null;
        });
    }

    public static void copyVerified(InputStream in, OutputStream out, long size, String hash,
                                    BookSyncHttp.Progress progress) throws IOException {
        MessageDigest digest = digest();
        BookSyncHttp.copy(new DigestInputStream(in, digest), out, size, true, null, progress);
        if (!hex(digest.digest()).equals(hash)) throw new ChecksumError();
    }

    public static final class ChecksumError extends IOException {
        ChecksumError() { super("The download is incomplete or its checksum differs. Retry the download."); }
    }

    static JSONObject json(byte[] bytes) throws IOException, JSONException {
        try { return new JSONObject(new String(bytes, StandardCharsets.UTF_8)); }
        catch (StackOverflowError malformed) { throw new IOException("Book Sync returned invalid metadata."); }
    }

    static byte[] body(HttpURLConnection connection, int limit) throws IOException {
        try (InputStream in = connection.getInputStream()) {
            return BookSyncHttp.readLimited(in, limit);
        }
    }

    static OutputStream output(HttpURLConnection connection, String type, int size) throws IOException {
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", type);
        connection.setFixedLengthStreamingMode(size);
        return connection.getOutputStream();
    }

    private JSONObject request(String method, String path, String type, byte[] body, int timeout, int limit)
            throws IOException, JSONException {
        HttpURLConnection connection = open(method, path, timeout);
        try {
            if (body != null) {
                try (OutputStream out = output(connection, type, body.length)) { out.write(body); }
            }
            if ("POST".equals(method) && "reader-bookmarks".equals(path)) {
                int status = connection.getResponseCode();
                if (status == 400 || status == 413 || status == 422)
                    return new JSONObject().put("ok", false);
            }
            expect(connection, 200);
            return json(body(connection, limit));
        } finally { connection.disconnect(); }
    }

    JSONObject post(String path, JSONObject data) throws IOException, JSONException {
        return request("POST", path, "application/json", data.toString().getBytes(StandardCharsets.UTF_8),
                120000, MAX_METADATA);
    }

    public JSONObject bookmarks(String suffix, byte[] body, int limit) throws IOException, JSONException {
        return request(body == null ? "GET" : "POST", "reader-bookmarks" + suffix,
                "application/json", body, 30000, limit);
    }

    public JSONObject put(String key, String type, byte[] data, String sha256) throws IOException, JSONException {
        JSONObject ack = request("PUT", "kv/" + encodePath(key), type, data, 30000, MAX_METADATA);
        verifyReceipt(ack, key, data.length, sha256);
        return ack;
    }

    static void verifyReceipt(JSONObject ack, String key, long size, String sha256) throws IOException, JSONException {
        if (!key.equals(ack.getString("key")) || size != ack.getLong("size")
                || !("sha256:" + sha256).equals(ack.getString("etag")))
            throw new IOException("Book Sync did not verify the uploaded file.");
    }

    public JSONObject listPage(String prefix, String cursor, long since) throws IOException, JSONException {
        String path = "kv?prefix=" + URLEncoder.encode(prefix, "UTF-8") + "&limit=200";
        if (since > 0) {
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
            iso.setTimeZone(TimeZone.getTimeZone("UTC"));
            path += "&since=" + URLEncoder.encode(iso.format(new Date(since)), "UTF-8");
        }
        if (!cursor.isEmpty()) path += "&cursor=" + URLEncoder.encode(cursor, "UTF-8");
        return request("GET", path, null, null, 30000, MAX_METADATA);
    }

    public static String nextCursor(JSONObject page, String prefix, String cursor) throws IOException, JSONException {
        if (!(page.opt("truncated") instanceof Boolean))
            throw new IOException("Missing Book Sync pagination status.");
        if (!page.getBoolean("truncated")) {
            if (!page.isNull("nextCursor")) throw new IOException("Unexpected Book Sync listing cursor.");
            return null;
        }
        JSONArray rows = page.getJSONArray("keys");
        JSONObject last = rows.optJSONObject(rows.length() - 1);
        String next = page.getString("nextCursor");
        // The server resumes strictly after the final key, so a jump loses records.
        // Read-only backup pickers can skip a damaged row. Scans that may write
        // have already rejected unidentified keys before reaching this point.
        boolean mismatched = last != null && last.opt("key") instanceof String && !next.equals(last.opt("key"));
        if (rows.length() == 0 || mismatched || !next.startsWith(prefix)
                || next.length() > 512 || next.compareTo(cursor) <= 0)
            throw new IOException("Book Sync returned invalid pagination metadata.");
        return next;
    }

    public void delete(String key) throws IOException { deletePath("kv/" + encodePath(key), 30000); }

    void deletePath(String path, int timeout) throws IOException {
        HttpURLConnection connection = open("DELETE", path, timeout);
        try { expect(connection, 204); } finally { connection.disconnect(); }
    }

    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException missing) { throw new AssertionError(missing); }
    }

    static String hex(byte[] bytes) {
        StringBuilder hash = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) hash.append(Character.forDigit((b & 255) >> 4, 16))
                .append(Character.forDigit(b & 15, 16));
        return hash.toString();
    }

    public static long parseTimestamp(String text) throws IOException {
        if (!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})"))
            throw new IOException("Invalid Book Sync timestamp.");
        int zone = text.endsWith("Z") ? text.length() - 1 : text.length() - 6;
        String fraction = zone == 19 ? "000" : (text.substring(20, zone) + "000").substring(0, 3);
        String offset = text.endsWith("Z") ? "+0000" : text.substring(zone).replace(":", "");
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
        iso.setLenient(false);
        try { return iso.parse(text.substring(0, 19) + "." + fraction + offset).getTime(); }
        catch (ParseException error) { throw new IOException("Invalid Book Sync timestamp."); }
    }
}
