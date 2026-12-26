// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.net.HttpRetryException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Sec's offset-based upload protocol for non-seekable streams. The caller owns the source. */
public final class BookSyncUpload {
    private static final String UPLOADS = "file-uploads";
    private static final int CHUNK = 4 * 1024 * 1024;
    private static final int BLOCK = 64 * 1024;
    private final BookSyncClient client;
    private final BooleanSupplier cancelled;

    public BookSyncUpload(String token, BooleanSupplier cancelled) {
        this.client = new BookSyncClient(token, null, BookSyncUpload::error);
        this.cancelled = cancelled;
    }

    private static IOException error(int code) {
        String message = code == 507 ? "The backup server is low on space."
                : code == 403 ? "Backups require an administrator’s Book Sync token."
                : code == 401 ? "Sign in to Book Sync again."
                : "File upload failed (HTTP " + code + ").";
        return new HttpRetryException(message, code);
    }

    /** Recheck the caller's overwrite policy before initiation and again before publication. */
    public void upload(String path, long size, InputStream source, LongConsumer progress,
                       BookSyncHttp.Check checkAvailable) throws IOException {
        if (source == null || size <= 0) throw new IOException("Choose a nonempty file with a known size.");
        if (path == null || path.getBytes(StandardCharsets.UTF_8).length > 512)
            throw new IOException("Invalid Sec file path.");
        for (String segment : path.split("/", -1))
            if (!BookSyncFiles.validComponent(segment)) throw new IOException("Invalid Sec file path.");
        try { send(path, size, source, progress, checkAvailable); }
        catch (JSONException invalid) { throw new IOException("Invalid response from the backup server."); }
    }

    private void checkCancelled() throws InterruptedIOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Upload cancelled.");
    }

    private void checkTarget(BookSyncHttp.Check checkAvailable) throws IOException {
        checkCancelled();
        checkAvailable.check();
        checkCancelled();
    }

    private void send(String path, long size, InputStream source, LongConsumer progress,
                      BookSyncHttp.Check checkAvailable) throws IOException, JSONException {
        checkTarget(checkAvailable);
        JSONObject start = post(UPLOADS, new JSONObject().put("path", path).put("size", size));
        String id = start.getString("uploadId");
        if (!id.matches("[A-Za-z0-9_-]{16,64}")) throw new IOException("Invalid backup upload ID.");
        String target = UPLOADS + "/" + id;
        boolean complete = false;
        try {
            long limit = start.getLong("chunkMaxBytes");
            if (limit <= 0 || start.getLong("received") != 0 || size != start.getLong("size")
                    || !path.equals(start.getString("path")))
                throw new IOException("Unexpected upload details from the backup server.");
            byte[] buffer = new byte[(int) Math.min(size, Math.min(limit, CHUNK))];
            MessageDigest sha = BookSyncClient.digest();
            long sent = 0;
            while (sent < size) {
                int count = (int) Math.min(size - sent, buffer.length);
                for (int pos = 0; pos < count;) {
                    checkCancelled();
                    int n = source.read(buffer, pos, Math.min(count - pos, BLOCK));
                    if (n <= 0) throw new IOException("File ended before its reported size.");
                    pos += n;
                }
                sha.update(buffer, 0, count);
                append(target, buffer, sent, count);
                sent += count;
                if (sent < size) progress.accept(sent);
            }
            checkCancelled();
            if (source.read() != -1) throw new IOException("File exceeds its reported size.");
            String hash = BookSyncClient.hex(sha.digest());

            // Sec replaces an existing file on completion. Check again after the long transfer.
            checkTarget(checkAvailable);
            // Clients enter the non-cancellable publication phase at 100%.
            // A document provider can still block on EOF after the last chunk.
            progress.accept(sent);
            checkCancelled();
            JSONObject result = post(target + "/complete", new JSONObject().put("sha256", hash));
            if (!path.equals(result.getString("path")) || size != result.getLong("size")
                    || !hash.equals(result.getString("sha256")))
                throw new IOException("Could not verify the uploaded backup.");
            complete = true;
        } finally {
            if (!complete) {
                try {
                    client.deletePath(target, 5000);
                } catch (IOException ignored) {
                    // Abandoned staging data expires on the server after 24 hours.
                }
            }
        }
    }

    // A document provider need not support seeking. Keep only this chunk to recover a
    // lost acknowledgement or partial PUT without re-reading or re-hashing the source.
    private void append(String target, byte[] bytes, long start, int count) throws IOException, JSONException {
        long offset = start;
        for (int attempt = 0; offset < start + count; attempt++) {
            checkCancelled();
            int skip = (int) (offset - start);
            JSONObject reply;
            try {
                reply = request("PUT", target + "?offset=" + offset, bytes, skip, count - skip);
            } catch (IOException failure) {
                checkCancelled();
                if (attempt >= 3) throw failure;
                if (failure instanceof HttpRetryException) {
                    int code = ((HttpRetryException) failure).responseCode();
                    if (code != 409 && code != 408 && code != 429 && code < 500) throw failure;
                }
                try {
                    Thread.sleep(250L << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Upload cancelled.");
                }
                checkCancelled();
                offset = request("GET", target, null, 0, 0).getLong("received");
                if (offset < start || offset > start + count) throw new IOException("Invalid backup offset.");
                continue;
            }
            if (reply.getLong("received") != start + count) throw new IOException("Incomplete backup chunk.");
            return;
        }
    }

    private JSONObject post(String path, JSONObject payload) throws IOException {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        return request("POST", path, bytes, 0, bytes.length);
    }

    private JSONObject request(String method, String path, byte[] body, int start, int count) throws IOException {
        HttpURLConnection connection = client.open(method, path, 120000);
        try {
            if (body != null) {
                String type = "PUT".equals(method) ? "application/octet-stream" : "application/json";
                try (OutputStream out = BookSyncClient.output(connection, type, count)) {
                    for (int pos = 0; pos < count; pos += BLOCK) {
                        checkCancelled();
                        out.write(body, start + pos, Math.min(BLOCK, count - pos));
                    }
                }
            }
            client.expect(connection, 200);
            try { return BookSyncClient.json(BookSyncClient.body(connection, BookSyncFiles.MAX_JSON)); }
            catch (JSONException invalid) { throw new IOException("Sec returned invalid data."); }
        } finally { connection.disconnect(); }
    }
}
