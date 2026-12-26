// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.security.DigestInputStream;
import java.security.MessageDigest;

/** Verified KV uploads. No part is buffered in memory or published before completion. */
public final class BookSyncMultipart {
    private BookSyncMultipart() {}

    public static final class SizeLimit extends IOException {}
    public static final class SourceChanged extends IOException {}

    public static JSONObject upload(BookSyncClient client, String key, String contentType,
                                    File source, long size, String sha256, int partBytes,
                                    BookSyncHttp.Progress progress) throws IOException, JSONException {
        if (size <= 0 || partBytes <= 0) throw new SizeLimit();
        JSONObject start = client.post("kv-multipart/start",
                new JSONObject().put("key", key).put("contentType", contentType));
        String id = start.getString("uploadId");
        if (!key.equals(start.getString("key")) || !id.matches("[A-Za-z0-9_-]{8,128}"))
            throw new IOException("Book Sync returned invalid upload metadata.");
        String session = "kv-multipart/" + id;
        boolean committed = false;
        try {
            int chunk = Math.min(partBytes, start.getInt("partMaxBytes"));
            if (chunk <= 0 || size > start.getLong("maxBodyBytes")
                    || 1 + (size - 1) / chunk > start.getInt("maxParts"))
                throw new SizeLimit();

            JSONArray parts = new JSONArray();
            MessageDigest whole = BookSyncClient.digest();
            try (InputStream in = new DigestInputStream(new FileInputStream(source), whole)) {
                for (long sent = 0; sent < size;) {
                    int length = (int) Math.min(chunk, size - sent);
                    parts.put(sendPart(client, session, parts.length() + 1, in, length, sent, progress));
                    sent += length;
                }
                if (in.read() != -1 || !sha256.equals(BookSyncClient.hex(whole.digest())))
                    throw new SourceChanged();
            }
            JSONObject receipt = client.post(session + "/complete", new JSONObject().put("parts", parts));
            BookSyncClient.verifyReceipt(receipt, key, size, sha256);
            committed = true;
            return receipt;
        } finally {
            if (!committed) {
                try { client.deletePath(session, 30000); }
                catch (IOException ignored) { /* Unpublished sessions also expire on the server. */ }
            }
        }
    }

    private static JSONObject sendPart(BookSyncClient client, String session, int number, InputStream input,
                                       int length, long offset, BookSyncHttp.Progress progress)
            throws IOException, JSONException {
        HttpURLConnection connection = client.open("PUT", session + "/" + number, 30000);
        try {
            MessageDigest part = BookSyncClient.digest();
            try (OutputStream out = BookSyncClient.output(connection, "application/octet-stream", length)) {
                BookSyncHttp.copy(new DigestInputStream(input, part), out, length, false, null,
                        progress == null ? null : copied -> progress.bytes(offset + copied));
            } catch (EOFException truncated) { throw new SourceChanged(); }
            client.expect(connection, 200);
            JSONObject stored = BookSyncClient.json(BookSyncClient.body(connection, BookSyncClient.MAX_METADATA));
            String etag = "sha256:" + BookSyncClient.hex(part.digest());
            if (stored.getInt("partNumber") != number || stored.getLong("size") != length
                    || !etag.equals(stored.getString("etag")))
                throw new IOException("Book Sync did not confirm the uploaded part.");
            return new JSONObject().put("partNumber", number).put("etag", etag);
        } finally { connection.disconnect(); }
    }
}
