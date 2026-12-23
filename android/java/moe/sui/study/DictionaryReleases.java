// Adapted from a PPSSPP-based app by the same author. SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.study;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** A release can contain an index but no terms. Fall back through published ZIPs, newest first. */
public final class DictionaryReleases {
    private DictionaryReleases() {}
    public interface Open { InputStream open(URL url) throws IOException; }
    public interface Fetch { void download(URL url, File target) throws IOException; }
    private static final Pattern BANK = Pattern.compile("term_bank_[0-9]{1,8}\\.json");

    public static boolean hasTermBank(File archive) throws IOException {
        try (ZipFile zip = new ZipFile(archive)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                if (BANK.matcher(entries.nextElement().getName()).matches()) return true;
            }
            return false;
        }
    }

    public static boolean ensureTerms(File archive, String repo, String asset, Open metadata, Fetch fetch) throws IOException {
        if (hasTermBank(archive)) return true;
        URL releases = new URL("https://api.github.com/repos/" + repo + "/releases?per_page=8");
        List<String> tags = new ArrayList<>();
        try (JsonReader reader = new JsonReader(new InputStreamReader(
                new LimitedInputStream(metadata.open(releases), 4 * 1024 * 1024), StandardCharsets.UTF_8))) {
            reader.beginArray();
            while (reader.hasNext()) {
                String tag = releaseTag(reader, asset);
                if (tag != null) tags.add(tag);
            }
            reader.endArray();
        } catch (IllegalStateException | NumberFormatException invalid) {
            throw new IOException("Invalid dictionary release list", invalid);
        }
        for (String tag : tags) {
            fetch.download(new URL("https://github.com/" + repo + "/releases/download/" + tag + "/" + asset), archive);
            if (hasTermBank(archive)) return true;
        }
        return false;
    }
    // Reads one release. Returns its tag if it is a full release that publishes the asset.
    private static String releaseTag(JsonReader reader, String asset) throws IOException {
        String tag = null;
        boolean prerelease = false;
        boolean published = false;
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("tag_name".equals(name) && reader.peek() == JsonToken.STRING) {
                tag = reader.nextString();
            } else if ("prerelease".equals(name) && reader.peek() == JsonToken.BOOLEAN) {
                prerelease = reader.nextBoolean();
            } else if ("assets".equals(name) && reader.peek() == JsonToken.BEGIN_ARRAY) {
                reader.beginArray();
                while (reader.hasNext()) {
                    published |= asset.equals(assetName(reader));
                }
                reader.endArray();
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();
        return published && !prerelease && tag != null && isTag(tag) ? tag : null;
    }

    private static String assetName(JsonReader reader) throws IOException {
        String assetName = null;
        reader.beginObject();
        while (reader.hasNext()) {
            if ("name".equals(reader.nextName()) && reader.peek() == JsonToken.STRING) {
                assetName = reader.nextString();
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();
        return assetName;
    }

    public static boolean isTag(String tag) {
        return tag.matches("[A-Za-z0-9._-]+") && !tag.equals(".") && !tag.equals("..");
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private long remaining;

        LimitedInputStream(InputStream source, long limit) {
            super(source);
            remaining = limit;
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            if (value >= 0) {
                count(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int size = in.read(buffer, offset, length);
            if (size > 0) {
                count(size);
            }
            return size;
        }

        private void count(int size) throws IOException {
            remaining -= size;
            if (remaining < 0) {
                throw new IOException("The dictionary release list is too large.");
            }
        }
    }
}
