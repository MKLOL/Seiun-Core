// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Sec's file store. Each target must have a private staging directory per remote revision. */
public final class BookSyncFiles {
    private static final int RANGE = 32 * 1024 * 1024;
    private static final int RESERVE = 64 * 1024 * 1024;
    public static final int MAX_JSON = 4 * 1024 * 1024;
    private final BookSyncClient client;

    public BookSyncFiles(String token) {
        client = new BookSyncClient(token, null, BookSyncFiles::error);
    }

    // Match Sec's portable path rules, including the UTF-8 byte limit on each component.
    public static boolean validComponent(String name) {
        return name != null && !name.isEmpty() && !name.startsWith(".") && !name.endsWith(".")
                && name.getBytes(StandardCharsets.UTF_8).length <= 200
                && !name.matches("(?s).*[\\p{C}<>:\"|?*/\\\\].*")
                && !name.matches("(?s)(\\p{Z}.*|.*\\p{Z})");
    }

    public JSONObject list(String prefix) throws IOException {
        HttpURLConnection request = client.open("GET", "files?prefix=" + URLEncoder.encode(prefix, "UTF-8"), 30000);
        try {
            client.expect(request, 200);
            try { return BookSyncClient.json(BookSyncClient.body(request, MAX_JSON)); }
            catch (JSONException malformed) { throw new IOException("Sec returned invalid data."); }
        } finally { request.disconnect(); }
    }

    public byte[] get(String path, int limit) throws IOException {
        HttpURLConnection request = client.open("GET", "files/" + BookSyncClient.encodePath(path), 30000);
        try {
            client.expect(request, 200);
            if (request.getContentLength() > limit) throw new BookSyncHttp.TooLarge();
            try (InputStream in = request.getInputStream()) {
                return BookSyncHttp.readLimited(in, limit, () -> {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                });
            }
        } finally { request.disconnect(); }
    }

    public static final class AccessDenied extends IOException {
        private AccessDenied() { super("Sec requires an administrator's Book Sync token."); }
    }

    private static IOException error(int status) {
        if (status == 401 || status == 403) return new AccessDenied();
        return new IOException("Sec returned HTTP " + status + ".");
    }

    private static boolean local(File path) throws IOException {
        return path.getCanonicalFile().equals(new File(path.getParentFile().getCanonicalFile(), path.getName()));
    }

    private static boolean strong(String tag) {
        return tag != null && tag.length() <= 512 && tag.matches("\"[!#-~]+\"");
    }

    private static String validator(File meta) {
        if (!meta.isFile() || meta.length() > 514) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(meta))) {
            String tag = in.readUTF();
            return strong(tag) && in.read() == -1 ? tag : null;
        } catch (IOException invalid) {
            return null;
        }
    }

    public static long partial(File target, long sizeBytes) {
        File folder = target.getParentFile();
        File part = new File(folder, ".part"), meta = new File(folder, ".etag");
        long size = part.length();
        try {
            // A process can stop between the last write and publication. Validate the last
            // byte again with If-Range before installing such a file.
            return size > 0 && size <= sizeBytes && part.isFile() && local(folder) && local(part)
                    && local(meta) && validator(meta) != null ? Math.min(size, sizeBytes - 1) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    /** Only remove the staging files for this revision. The published target is never touched. */
    public static void discardPartial(File target) throws IOException {
        File folder = target.getParentFile();
        if (target.exists() || !local(folder)) throw new IOException("The download changed. Refresh the list.");
        for (String name : new String[] {".part", ".etag"}) {
            File file = new File(folder, name);
            if (file.exists() && (!local(file) || !file.isFile() || !file.delete()))
                throw new IOException("Could not discard this download.");
        }
    }

    private static boolean stagingFile(File file) throws IOException {
        // Exclusive creation also rejects dangling symlinks, which can pass a canonical path check.
        return local(file) && (file.isFile() || file.createNewFile());
    }

    private static void check(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Download paused.");
    }

    public File download(String path, long sizeBytes, File target, LongConsumer progress,
                         BooleanSupplier cancelled) throws IOException {
        return download(path, sizeBytes, target, progress, cancelled, () -> {});
    }

    @FunctionalInterface public interface BeforePublish { void check() throws IOException; }

    /** A size match alone cannot identify a revision selected from a stale catalog. */
    public File download(String path, long sizeBytes, File target, LongConsumer progress,
                         BooleanSupplier cancelled, BeforePublish beforePublish) throws IOException {
        check(cancelled);
        if (sizeBytes <= 0 || sizeBytes > Long.MAX_VALUE - RESERVE) throw new IOException("Invalid download size.");
        String relative = "files/" + BookSyncClient.encodePath(path);
        File folder = target.getParentFile();
        if (target.exists()) throw new IOException("A different local file already exists.");
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Cannot create the download folder.");
        File part = new File(folder, ".part"), meta = new File(folder, ".etag");
        if (!local(folder) || !stagingFile(part) || !stagingFile(meta)) throw new IOException("Invalid download folder.");
        int retries = 0;
        for (;;) {
            check(cancelled);
            long start = partial(target, sizeBytes);
            if (folder.getUsableSpace() < sizeBytes - Math.min(sizeBytes, part.length()) + RESERVE)
                throw new IOException("Free more storage to download this file.");
            String tag = start > 0 ? validator(meta) : null;
            if (start > 0 && tag == null) throw new IOException("Cannot resume this download.");
            try {
                if (range(relative, sizeBytes, start, tag, part, meta, progress, cancelled)) break;
                retries = 0;
            } catch (Retry e) {
                check(cancelled);
                if (++retries > 2) throw new IOException("Download interrupted. Try again to resume.");
                try {
                    Thread.sleep(250L * retries);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Download paused.");
                }
            }
        }
        check(cancelled);
        beforePublish.check();
        check(cancelled);
        if (part.length() != sizeBytes || target.exists() || !part.renameTo(target))
            throw new IOException("Could not finish saving the file.");
        meta.delete();
        return target;
    }

    private static final class Retry extends IOException {}

    private boolean range(String relative, long size, long start, String expected,
                          File part, File meta, LongConsumer progress, BooleanSupplier cancelled)
            throws IOException {
        HttpURLConnection request = client.open("GET", relative, 30000);
        long end = start + Math.min(RANGE, size - start);
        request.setRequestProperty("Range", "bytes=" + start + "-" + (end - 1));
        if (expected != null) request.setRequestProperty("If-Range", expected);
        try {
            int status;
            try {
                status = request.getResponseCode();
            } catch (IOException e) {
                throw new Retry();
            }
            if (status == 200) {
                // If-Range failed or the origin only serves whole files. Never append a full body.
                start = 0;
                end = size;
            } else if (status != 206) {
                if (status >= 500 && status < 600) throw new Retry();
                throw error(status);
            }
            String tag = request.getHeaderField("ETag");
            // A full response to If-Range may be a same-size replacement. Keep the
            // original partial intact until the caller has selected the new revision.
            if (!strong(tag) || (expected != null && !expected.equals(tag)) || (status == 206
                    ? !BookSyncHttp.validRange(request, start, end, size, start > 0 ? expected : tag)
                    : request.getHeaderField("Content-Range") != null || !BookSyncHttp.validBody(request, size)))
                throw new IOException("The file changed or Sec sent an invalid range. Refresh the list.");
            check(cancelled);
            InputStream body;
            try {
                body = request.getInputStream();
            } catch (IOException e) {
                throw new Retry();
            }
            try (InputStream in = body; RandomAccessFile out = new RandomAccessFile(part, "rw")) {
                if (start == 0) {
                    out.setLength(0);
                    try (DataOutputStream state = new DataOutputStream(new FileOutputStream(meta))) {
                        state.writeUTF(tag);
                    }
                } else if (start == size - 1 && out.length() == size) {
                    out.setLength(start);
                } else if (out.length() != start) {
                    throw new IOException("The partial download changed.");
                }
                out.seek(start);
                progress.accept(start);
                byte[] buffer = new byte[128 * 1024];
                for (long pos = start; pos < end; ) {
                    check(cancelled);
                    int n;
                    try {
                        n = in.read(buffer, 0, (int) Math.min(buffer.length, end - pos));
                    } catch (IOException e) {
                        throw new Retry();
                    }
                    if (n == -1) throw new Retry();
                    out.write(buffer, 0, n);
                    pos += n;
                    progress.accept(pos);
                }
                if (in.read() != -1) {
                    out.setLength(start);
                    throw new IOException("Sec sent more bytes than requested.");
                }
                out.getFD().sync();
                return end == size;
            }
        } finally {
            request.disconnect();
        }
    }
}
