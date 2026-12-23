package moe.sui.study;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Bounded streaming for recommended dictionary ZIPs. The caller owns the input and staging file. */
public final class DictionaryArchiveCopy {
    public static final long RECOMMENDED_LIMIT = 256L * 1024 * 1024;
    public interface Progress { void transferred(long bytes); }

    public static final class TooLarge extends IOException {
        private TooLarge(long limit) { super("The dictionary ZIP exceeds " + limit + " bytes."); }
    }

    private DictionaryArchiveCopy() {}

    public static void write(InputStream input, File target, long limit, Progress progress) throws IOException {
        try (FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[65536];
            long total = 0;
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > limit - total) throw new TooLarge(limit);
                output.write(buffer, 0, count);
                long previous = total;
                total += count;
                if (progress != null && total / 1048576 != previous / 1048576) progress.transferred(total);
            }
        }
    }
}
