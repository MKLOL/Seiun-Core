// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.regex.Pattern;

/** Standalone JDK 17 fixture using org.json. All HTTPS traffic is intercepted in memory. */
public final class BookSyncHttpTest {
    private static final String HASH = "a".repeat(64);
    private static final String TAG = "sha256:" + HASH;
    private static final Queue<Response> responses = new ArrayDeque<>();

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    @FunctionalInterface interface Action { void run() throws Exception; }

    private static void expect(Class<? extends Exception> type, Action action) throws Exception {
        try { action.run(); }
        catch (Exception failure) {
            if (!type.isInstance(failure)) throw failure;
            check(!failure.toString().contains("fixture-token"));
            return;
        }
        throw new AssertionError("Expected " + type.getName());
    }

    private static final class Response extends HttpURLConnection {
        final String expected, body;
        final int status;
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        OutputStream sink = output;
        String etag;
        boolean closed;

        Response(String expected, int status, String body) {
            super(null);
            this.expected = expected;
            this.status = status;
            this.body = body;
            responses.add(this);
        }

        @Override public int getResponseCode() {
            check(!getInstanceFollowRedirects() && !getUseCaches());
            check("Bearer fixture-token".equals(getRequestProperty("Authorization")));
            check("identity".equals(getRequestProperty("Accept-Encoding")));
            if (output.size() > 0) check(fixedContentLength == output.size());
            return status;
        }

        @Override public String getHeaderField(String key) { return "ETag".equals(key) ? etag : null; }
        @Override public InputStream getInputStream() {
            check(status == 200);
            return stream(body);
        }
        @Override public OutputStream getOutputStream() { return sink; }
        @Override public void connect() { throw new AssertionError(); }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() { closed = true; }
    }

    private static ByteArrayInputStream stream(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void streams() throws Exception {
        check(BookSyncHttp.readLimited(stream("日本語"), 9).length == 9);
        expect(BookSyncHttp.TooLarge.class, () -> BookSyncHttp.readLimited(stream("日本語"), 8));
        check(BookSyncHttp.readExactly(stream("a"), 2) == null);
        ByteArrayInputStream input = stream("abcdef");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        check(BookSyncHttp.copy(input, output, 3, false, null, n -> check(n == 3)) == 3);
        check("abc".equals(output.toString("UTF-8")));
        check(BookSyncHttp.copy(input, output, 3, true, null, null) == 3);
        check("abcdef".equals(output.toString("UTF-8")));
        try {
            BookSyncHttp.copy(stream("x"), output, 2, true, null, null);
            throw new AssertionError("short input accepted");
        } catch (EOFException end) {
            check(BookSyncHttp.isShortInput(end));
        }
        check(!BookSyncHttp.isShortInput(new EOFException("dropped connection")));
        expect(BookSyncHttp.TooLarge.class, () -> BookSyncHttp.copy(stream("xx"), output, 1, true, null, null));
        expect(InterruptedIOException.class, () -> BookSyncHttp.copy(stream("x"), output, -1, true,
                () -> { throw new InterruptedIOException(); }, null));
    }

    private enum Failure { SHORT_FILE, PUT_WRITE, PUT_CLOSE, PROGRESS }

    private static void multipartFailures() throws Exception {
        BookSyncClient client = BookSyncRecords.client("fixture-token", "fixture");
        File source = File.createTempFile("booksync-", ".ppst");
        try {
            byte[] data = {1, 2};
            Files.write(source.toPath(), data);
            String hash = BookSyncClient.hex(BookSyncClient.digest().digest(data));
            for (Failure failure : Failure.values()) {
                new Response("kv-multipart/start", 200, new JSONObject()
                        .put("key", "state").put("uploadId", "test-part")
                        .put("partMaxBytes", 4).put("maxBodyBytes", 4).put("maxParts", 1).toString());
                Response part = new Response("kv-multipart/test-part/1", 200, "{}");
                part.sink = new FilterOutputStream(part.output) {
                    @Override public void write(int b) throws IOException {
                        if (failure == Failure.PUT_WRITE) throw new EOFException("PUT interrupted");
                        super.write(b);
                    }
                    @Override public void close() throws IOException {
                        if (failure == Failure.PUT_CLOSE) throw new EOFException("PUT close interrupted");
                        super.close();
                    }
                };
                Response abort = new Response("kv-multipart/test-part", 204, "");
                boolean truncated = failure == Failure.SHORT_FILE;
                expect(truncated ? BookSyncMultipart.SourceChanged.class : EOFException.class,
                        () -> BookSyncMultipart.upload(client, "state", "application/octet-stream",
                                source, truncated ? data.length + 1 : data.length, hash, 4, n -> {
                                    if (failure == Failure.PROGRESS) throw new EOFException("Progress interrupted");
                                }));
                check(part.closed && abort.closed && "DELETE".equals(abort.getRequestMethod()));
            }
        } finally {
            Files.deleteIfExists(source.toPath());
        }
    }

    private static JSONObject row(String key) {
        return new JSONObject().put("key", "stats/" + key).put("etag", TAG).put("size", 2)
                .put("lastModified", "2026-11-30T12:00:00.123Z");
    }

    private static String page(String next, JSONObject... rows) {
        return new JSONObject().put("keys", new JSONArray(List.of(rows))).put("truncated", next != null)
                .put("nextCursor", next).toString();
    }

    private static void records() throws Exception {
        BookSyncRecords store = new BookSyncRecords("fixture-token", "fixture", "stats/",
                Pattern.compile("[a-z]+/[0-9]+"), 8, true);
        String list = "kv?prefix=stats%2F&limit=200";
        String cursor = "&cursor=stats%2Fmine%2F1";
        new Response(list, 200, page("stats/mine/1", row("a/bad"), row("mine/1")));
        new Response(list + cursor, 200, page(null, row("other/2")));
        BookSyncRecords.Index index = store.scan("mine", -1);
        check(index.keys.equals(Map.of("mine/1", HASH, "other/2", HASH)) && index.skipped == 1);
        check(index.modified.get("mine/1") % 1000 == 123);
        String damaged = new JSONObject().put("keys", new JSONArray().put(JSONObject.NULL))
                .put("truncated", true).put("nextCursor", "stats/mine/1").toString();
        new Response(list, 200, damaged);
        new Response(list + cursor, 200, page(null, row("other/2")));
        BookSyncRecords.Index recoverable = store.scan(null, -1);
        check(recoverable.keys.containsKey("other/2") && recoverable.skipped == 1);
        new Response(list, 200, damaged);
        expect(IOException.class, () -> store.scan("mine", -1));
        new Response(list, 200, page(null, row("mine/invalid")));
        expect(IOException.class, () -> store.scan("mine", -1));
        new Response(list, 200, page("stats/mine/9", row("mine/1")));
        expect(IOException.class, () -> store.scan("mine", -1));
        new Response(list, 200, new JSONObject(page("stats/mine/9", row("mine/1"))).put("truncated", false).toString());
        expect(IOException.class, () -> store.scan("mine", -1));
        new Response(list, 200, page("stats/mine/1", row("mine/1")));
        new Response(list + cursor, 200, page("stats/mine/1", row("mine/1")));
        expect(IOException.class, () -> store.scan("mine", -1));
        new Response(list + "&since=1970-01-01T00%3A00%3A00.001Z", 200, page(null));
        check(store.scan(null, 1).keys.isEmpty());

        String key = "kv/stats/mine/1";
        Response fresh = new Response(key, 200, "{}");
        fresh.etag = "\"" + TAG + "\"";
        check(HASH.equals(store.fetch("mine/1", "stale").hash) && fresh.closed);
        new Response(key, 200, "{}");
        check(HASH.equals(store.fetch("mine/1", HASH).hash));
        new Response(key, 200, "123456789");
        expect(BookSyncRecords.UnreadableValue.class, () -> store.get("mine/1"));
        for (int status : List.of(401, 403, 404, 410, 302)) {
            Response denied = new Response(key, status, "");
            expect(status < 400 ? IOException.class :
                    status < 404 ? BookSyncRecords.RejectedToken.class : BookSyncRecords.UnreadableValue.class,
                    () -> store.get("mine/1"));
            check(denied.closed);
        }

        Response ack = new Response(key, 200, row("mine/1").toString());
        store.put("mine/1", new byte[]{1, 2}, HASH);
        check("PUT".equals(ack.getRequestMethod()) && ack.closed && ack.output.size() == 2);
        new Response(key, 200, row("mine/2").toString());
        expect(IOException.class, () -> store.put("mine/1", new byte[]{1, 2}, HASH));
        new Response("reader-bookmarks?after=" + "f".repeat(64), 200, "{\"library\":\"" + HASH + "\"}");
        check(HASH.equals(BookSyncRecords.library("fixture-token", "fixture")));
        new Response("reader-bookmarks", 422, "");
        check(!BookSyncRecords.client("fixture-token", "fixture").bookmarks("", new byte[]{1}, 16).getBoolean("ok"));
    }

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                Response response = responses.remove();
                check(url.toString().equals("https://dragos.games/api/book_sync/v1/" + response.expected));
                return response;
            }
        });
        streams();
        multipartFailures();
        records();
        check(responses.isEmpty());
        System.out.println("Book Sync transport and record tests passed.");
    }
}
