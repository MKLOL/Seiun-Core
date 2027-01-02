// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.anki;

import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** Run with java -ea in a separate JVM. The fake URL handler never opens a network socket. */
public final class GameStudyQueueTest {
    private static final String PREFIX = "/api/book_sync/v1/kv/study/v1/";
    private static final String OWNER = StudyNote.id("first test library");
    private static final Map<String, byte[]> server = new HashMap<>();
    private static final GameStudyQueue.Session OK = () -> "fixture-only";
    private static final GameStudyQueue.Session OFFLINE = () -> { throw new IOException("offline"); };
    private static int puts;
    private static boolean loseReceipt, conflictAfterCommit, disconnectBeforeCommit, failRead;
    private static class Mock extends HttpURLConnection {
        final ByteArrayOutputStream request = new ByteArrayOutputStream();
        byte[] response;
        Mock(URL url) { super(url); }
        public void connect() {}
        public void disconnect() {}
        public boolean usingProxy() { return false; }
        public OutputStream getOutputStream() { return request; }
        public InputStream getInputStream() { return new ByteArrayInputStream(response); }
        public int getResponseCode() throws IOException {
            assert url.getHost().equals("seiun.moe") && !getInstanceFollowRedirects();
            assert "Bearer fixture-only".equals(getRequestProperty("Authorization"));
            String path = url.getPath();
            if (getRequestMethod().equals("GET")) {
                if (failRead) { failRead = false; throw new IOException("ambiguous read"); }
                response = server.get(path);
                return response == null ? 404 : 200;
            }
            assert "*".equals(getRequestProperty("If-None-Match"));
            assert !server.containsKey(path) : "The client replaced an existing card.";
            byte[] body = request.toByteArray();
            if (disconnectBeforeCommit) {
                disconnectBeforeCommit = false;
                throw new IOException("disconnected before commit");
            }
            server.put(path, body);
            puts++;
            if (loseReceipt) { loseReceipt = false; throw new IOException("lost receipt"); }
            if (conflictAfterCommit) { conflictAfterCommit = false; return 412; }
            response = new JSONObject().put("key", path.substring(path.indexOf("study/v1")))
                    .put("size", body.length).put("etag", "sha256:" + StudyNote.hash(body))
                    .toString().getBytes(StandardCharsets.UTF_8);
            return 200;
        }
    }

    private static StudyNote note(String word) throws Exception {
        StudyNote note = new StudyNote("readerkit", "test", "test", word, "ご", "word", "語。", new JSONObject());
        note.attach(new byte[]{-1,-40,-1,0}, false, Base64.getEncoder()::encodeToString);
        note.attach(new byte[]{0,0,0,8,102,116,121,112}, true, Base64.getEncoder()::encodeToString);
        return note;
    }

    private static void manualConflict(File root, String word, boolean imported, boolean sameReceipt) throws Exception {
        GameStudyQueue queue = new GameStudyQueue(root, OWNER);
        server.remove(PREFIX + "duplicates");
        int before = puts;
        StudyNote local = note(word);
        String key = PREFIX + "notes/" + local.id();
        disconnectBeforeCommit = true;
        assert queue.add(local, OK) == GameStudyQueue.Result.QUEUED;
        assert !server.containsKey(key) && puts == before;
        byte[] remote = new JSONObject(new String(local.payload(), StandardCharsets.UTF_8))
                .put("sentence", "another device").toString().getBytes(StandardCharsets.UTF_8);
        if (imported) server.put(PREFIX + "known", ("[\"" + local.id() + "\"]").getBytes(StandardCharsets.UTF_8));
        else server.put(key, remote);

        // A manual flush that also visits ordinary pending files may not rekey them.
        server.put(PREFIX + "duplicates", "true".getBytes(StandardCharsets.UTF_8));
        assert queue.flush(OK, true).conflicts == 1 && puts == before;
        assert queue.flush(OK, false).conflicts == 1 && puts == before;
        server.remove(PREFIX + "duplicates");
        assert queue.flush(OK, true).conflicts == 1 && puts == before;
        server.put(PREFIX + "duplicates", "true".getBytes(StandardCharsets.UTF_8));
        failRead = true;
        assert queue.flush(OK, true).pending == 1 && puts == before;
        assert queue.flush(OK, false).conflicts == 1 && puts == before;
        if (sameReceipt) {
            server.put(key, local.payload());
            assert queue.flush(OK, true).empty() && puts == before;
        } else {
            Set<String> prior = new HashSet<>(server.keySet());
            loseReceipt = true;
            assert queue.flush(OK, true).pending == 1 && puts == before + 1;
            Set<String> created = new HashSet<>(server.keySet());
            created.removeAll(prior);
            assert created.size() == 1;
            String alternate = created.iterator().next();
            JSONObject uploaded = new JSONObject(new String(server.get(alternate), StandardCharsets.UTF_8));
            assert !key.equals(alternate) && alternate.equals(PREFIX + "notes/" + uploaded.getString("id"));
            assert uploaded.getString("word").equals(word);
            assert uploaded.getJSONArray("media").toString().equals(local.json().getJSONArray("media").toString());
            assert imported ? !server.containsKey(key) : Arrays.equals(remote, server.get(key));
            if (imported) {
                // A secondary ID chosen and journaled before a lost reply must never move again.
                byte[] original = server.put(alternate, remote);
                assert new GameStudyQueue(root, OWNER).flush(OK, false).conflicts == 1;
                assert queue.flush(OK, true).conflicts == 1 && puts == before + 1;
                server.put(alternate, original);
                assert queue.flush(OK, true).empty() && puts == before + 1;
            } else {
                assert new GameStudyQueue(root, OWNER).flush(OK, false).empty() && puts == before + 1;
            }
        }
        server.remove(PREFIX + "known");
        server.remove(PREFIX + "duplicates");
    }

    private static void exercise(File root) throws Exception {
        GameStudyQueue first = new GameStudyQueue(root, OWNER);
        GameStudyQueue other = new GameStudyQueue(root, StudyNote.id("second test library"));
        server.put("/api/book_sync/v1/me", "{\"username\":\"dragos\"}".getBytes(StandardCharsets.UTF_8));
        assert first.defaultBookSync(OK);
        assert new GameStudyQueue(root, OWNER).defaultBookSync(OFFLINE);
        assert other.cachedDefault() == null;
        server.put("/api/book_sync/v1/me", "{\"username\":\"other\"}".getBytes(StandardCharsets.UTF_8));
        assert !other.defaultBookSync(OK) && !other.defaultBookSync(OFFLINE);
        StudyNote original = note("語");
        String key = PREFIX + "notes/" + original.id();
        assert first.add(original, OFFLINE) == GameStudyQueue.Result.QUEUED;
        assert first.status().pending == 1;
        assert other.flush(OK, false).empty() && puts == 0;
        assert new GameStudyQueue(root, OWNER).flush(OFFLINE, false).pending == 1;
        assert new GameStudyQueue(root, OWNER).flush(OK, false).empty() && puts == 1;
        byte[] saved = server.get(key);
        assert Arrays.equals(saved, original.payload());
        assert new JSONObject(new String(saved, StandardCharsets.UTF_8)).getJSONArray("media").length() == 2;
        assert first.add(note("語"), OK) == GameStudyQueue.Result.DUPLICATE;
        assert first.add(note("語"), OFFLINE) == GameStudyQueue.Result.QUEUED;
        assert first.flush(OK, false).conflicts == 1 && puts == 1;
        server.put(PREFIX + "duplicates", "true".getBytes(StandardCharsets.UTF_8));
        assert first.flush(OK, false).conflicts == 1;
        loseReceipt = true;
        assert first.flush(OK, true).pending == 1 && puts == 2;
        assert new GameStudyQueue(root, OWNER).flush(OK, false).empty() && puts == 2;
        assert Arrays.equals(saved, server.get(key));
        StudyNote duplicate = note("語");
        loseReceipt = true;
        assert first.add(duplicate, OK) == GameStudyQueue.Result.QUEUED;
        assert !duplicate.id().equals(original.id()) && puts == 3;
        server.remove(PREFIX + "duplicates");
        assert new GameStudyQueue(root, OWNER).flush(OK, false).empty() && puts == 3;
        assert Arrays.equals(duplicate.payload(), server.get(PREFIX + "notes/" + duplicate.id()));
        conflictAfterCommit = true;
        assert first.add(note("空"), OK) == GameStudyQueue.Result.SAVED && puts == 4;
        manualConflict(root, "歌", false, false);
        manualConflict(root, "絵", true, false);
        manualConflict(root, "星", false, true);
        assert first.add(note("氷"), OFFLINE) == GameStudyQueue.Result.QUEUED;
        File folder = new File(root, "game-study-outbox/" + OWNER);
        File pending = folder.listFiles((dir, name) -> name.endsWith(".pending"))[0];
        assert !new String(Files.readAllBytes(pending.toPath()), StandardCharsets.UTF_8).contains("fixture-only");
        Files.write(pending.toPath(), new byte[]{0});
        assert first.add(note("棚"), OFFLINE) == GameStudyQueue.Result.QUEUED;
        GameStudyQueue.Status status = first.flush(OK, false);
        assert status.pending == 0 && status.failed == 1 && puts == 7;
        System.out.println("PASS offline queue and manual conflicts, imported words, unchanged receipts, ambiguous reads and lost acknowledgements");
    }

    public static void main(String[] args) throws Exception {
        if (!GameStudyQueueTest.class.desiredAssertionStatus()) throw new AssertionError("Use java -ea");
        URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
            protected URLConnection openConnection(URL url) { return new Mock(url); }
        });
        File root = Files.createTempDirectory("study-queue-test").toFile();
        try { exercise(root); }
        finally {
            try (var paths = Files.walk(root.toPath())) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
