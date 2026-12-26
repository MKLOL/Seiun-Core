// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;

/** Blocking I/O shared by the Android clients. Callers own streams and cancellation. */
public final class BookSyncHttp {
    private BookSyncHttp() {}

    @FunctionalInterface public interface Check { void check() throws IOException; }
    @FunctionalInterface public interface Progress { void bytes(long copied) throws IOException; }
    public static final class TooLarge extends IOException {
        public TooLarge() { super("Book Sync returned more data than allowed."); }
    }

    // Only an early end of the input proves truncation. A network write can also throw EOFException.
    static final class ShortInput extends EOFException {
        private ShortInput() { super("Incomplete transfer"); }
    }

    /** True only for a clean end of input before the requested byte count. */
    public static boolean isShortInput(IOException error) {
        return error instanceof ShortInput;
    }

    /** Open one already authorized URL. Never let HttpURLConnection replay a token on a redirect. */
    public static HttpURLConnection open(URL url, String method, Map<String, String> headers,
                                         int connectTimeoutMs, int readTimeoutMs) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(connectTimeoutMs);
            connection.setReadTimeout(readTimeoutMs);
            connection.setRequestMethod(method);
            for (Map.Entry<String, String> header : headers.entrySet())
                connection.setRequestProperty(header.getKey(), header.getValue());
            return connection;
        } catch (IOException | RuntimeException failure) {
            connection.disconnect();
            throw failure;
        }
    }

    public static byte[] readLimited(InputStream in, int limit) throws IOException {
        return readLimited(in, limit, null);
    }

    public static byte[] readLimited(InputStream in, int limit, Check check) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        for (;;) {
            if (check != null) check.check();
            int count = in.read(buffer);
            if (count < 0) return out.toByteArray();
            if (count > limit - out.size()) throw new TooLarge();
            out.write(buffer, 0, count);
        }
    }

    /** Return null on early EOF, leaving any later bytes for the caller. */
    public static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] body = new byte[length];
        for (int offset = 0; offset < length;) {
            int count = in.read(body, offset, length - offset);
            if (count < 0) return null;
            offset += count;
        }
        return body;
    }

    /**
     * Copy exactly length bytes, or to EOF for -1. A multipart slice must not consume
     * the next part's first byte. A complete response must end at its declared size.
     */
    public static long copy(InputStream in, OutputStream out, long length, boolean requireEof,
                            Check check, Progress progress) throws IOException {
        if (length < -1) throw new IllegalArgumentException("Invalid transfer length");
        byte[] buffer = new byte[64 * 1024];
        long copied = 0;
        while (length < 0 || copied < length) {
            if (check != null) check.check();
            int request = length < 0 ? buffer.length : (int) Math.min(buffer.length, length - copied);
            int count = in.read(buffer, 0, request);
            if (count < 0) {
                if (length >= 0) throw new ShortInput();
                return copied;
            }
            out.write(buffer, 0, count);
            copied += count;
            if (progress != null) progress.bytes(copied);
        }
        if (requireEof) {
            if (check != null) check.check();
            if (in.read() != -1) throw new TooLarge();
        }
        return copied;
    }

    static boolean validBody(HttpURLConnection response, long bytes) {
        String length = response.getHeaderField("Content-Length");
        String encoding = response.getHeaderField("Content-Encoding");
        return (length == null || Long.toString(bytes).equals(length))
                && (encoding == null || encoding.trim().isEmpty() || "identity".equalsIgnoreCase(encoding));
    }

    /** A 206 can only be appended at the requested offset for the same version. */
    public static boolean validRange(HttpURLConnection response, long start, long endExclusive,
                                     long total, String etag) {
        return start >= 0 && start < endExclusive && endExclusive <= total
                && etag != null && !etag.trim().isEmpty() && !etag.startsWith("W/")
                && etag.equals(response.getHeaderField("ETag"))
                && ("bytes " + start + "-" + (endExclusive - 1) + "/" + total)
                    .equals(response.getHeaderField("Content-Range"))
                && validBody(response, endExclusive - start);
    }
}
