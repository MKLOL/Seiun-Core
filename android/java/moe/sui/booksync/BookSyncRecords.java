// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Bounded JSON record transport for stats, settings, and device snapshots. */
public class BookSyncRecords {
    private static final Pattern ETAG = Pattern.compile("sha256:[a-f0-9]{64}");
    private static final String LAST_BOOKMARK = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
    private final BookSyncClient client;
    private final String prefix;
    private final Pattern keys;
    private final int limit;
    private final boolean includeTime;

    public BookSyncRecords(String token, String userAgent, String prefix, Pattern keys, int limit, boolean includeTime) {
        this.client = client(token, userAgent);
        this.prefix = prefix;
        this.keys = keys;
        this.limit = limit;
        this.includeTime = includeTime;
    }

    public static BookSyncClient client(String token, String userAgent) {
        return new BookSyncClient(token, userAgent, status -> {
            if (status == 401 || status == 403) return new RejectedToken();
            if (status == 404 || status == 410)
                return new UnreadableValue("Book Sync returned HTTP " + status + ". This record is unavailable.");
            return new IOException("Book Sync returned HTTP " + status + ". Try again.");
        });
    }

    // Asking after the last possible bookmark ID yields only the library ID and an empty page.
    public static String library(String token, String userAgent) throws IOException, JSONException {
        String id = client(token, userAgent).bookmarks("?after=" + LAST_BOOKMARK, null, BookSyncClient.MAX_METADATA)
                .getString("library");
        if (!id.matches("[a-f0-9]{64}")) throw new IOException("Book Sync returned an invalid library.");
        return id;
    }

    public static final class RejectedToken extends IOException {
        public RejectedToken() { super("Book Sync rejected the token. Reconnect with your current token."); }
    }

    public static final class UnreadableValue extends IOException {
        public UnreadableValue(String message) { super(message); }
    }

    public static final class Index {
        public final Map<String, String> keys = new LinkedHashMap<>();
        public final Map<String, Long> modified = new LinkedHashMap<>();
        public int skipped;
    }

    public static final class Fetched {
        public final byte[] bytes;
        public final String hash;

        Fetched(byte[] bytes, String hash) {
            this.bytes = bytes;
            this.hash = hash;
        }
    }

    public Index scan(String localDevice, long after) throws IOException, JSONException {
        Index index = new Index();
        String cursor = "";
        do {
            JSONObject page = client.listPage(prefix, cursor, after);
            JSONArray rows = page.getJSONArray("keys");
            for (int i = 0; i < rows.length(); ++i) {
                JSONObject row = rows.optJSONObject(i);
                try {
                    if (row == null) throw invalid();
                    addListedKey(index, row, after >= 0);
                } catch (JSONException | IOException invalidRow) {
                    // Corrupt local rows must not make existing sessions look absent during upload.
                    String full = row == null ? "" : row.optString("key");
                    if (localDevice != null && (!full.startsWith(prefix)
                            || full.startsWith(prefix + localDevice + "/"))) throw invalidRow;
                    index.skipped++;
                }
            }
            cursor = BookSyncClient.nextCursor(page, prefix, cursor);
        } while (cursor != null);
        return index;
    }

    private void addListedKey(Index index, JSONObject row, boolean timed) throws JSONException, IOException {
        String full = row.getString("key");
        if (!full.startsWith(prefix)) throw invalid();
        String key = full.substring(prefix.length());
        if (!keys.matcher(key).matches()) throw invalid();
        String tag = row.getString("etag");
        long size = row.getLong("size");
        if (!ETAG.matcher(tag).matches() || size < 1 || size > limit) throw invalid();
        if (includeTime || (timed && row.has("lastModified")))
            index.modified.put(key, BookSyncClient.parseTimestamp(row.getString("lastModified")));
        index.keys.put(key, tag.substring(7));
    }

    public byte[] get(String key) throws IOException {
        try { return client.get(prefix + key, limit); }
        catch (BookSyncHttp.TooLarge oversized) { throw new UnreadableValue(oversized.getMessage()); }
    }

    public Fetched fetch(String key, String listedHash) throws IOException {
        return client.read(prefix + key, (in, etag, length) -> {
            byte[] bytes;
            try { bytes = BookSyncHttp.readLimited(in, limit); }
            catch (BookSyncHttp.TooLarge oversized) { throw new UnreadableValue(oversized.getMessage()); }
            // A playing device can publish again between LIST and GET. Prefer the returned ETag.
            if (etag == null) return new Fetched(bytes, listedHash);
            if (etag.startsWith("\"") && etag.endsWith("\"") && etag.length() >= 2)
                etag = etag.substring(1, etag.length() - 1);
            if (!ETAG.matcher(etag).matches()) throw new UnreadableValue("Book Sync returned an invalid record ETag.");
            return new Fetched(bytes, etag.substring(7));
        });
    }

    public void put(String key, byte[] body, String hash) throws IOException, JSONException {
        client.put(prefix + key, "application/json", body, hash);
    }

    private static IOException invalid() {
        return new IOException("Book Sync returned invalid backup metadata. Try again.");
    }
}
