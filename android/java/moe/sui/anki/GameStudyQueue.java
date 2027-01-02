// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.anki;

import moe.sui.booksync.BookSyncHttp;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** One private directory per verified library. No token, account name or endpoint is persisted. */
public final class GameStudyQueue {
    public enum Result { SAVED, QUEUED, DUPLICATE }
    /** Revalidate the current credential and the server library immediately before transferring. */
    public interface Session { String verifiedToken() throws Exception; }

    public static final class Status {
        public int pending, conflicts, failed;
        public boolean empty() { return pending + conflicts + failed == 0; }
    }

    // POSIX locks belong to the process. Do not open and close a second descriptor
    // for a lock already held here, since that can release the first process lock.
    private static final Set<File> active = new HashSet<>();
    private final File folder;
    private boolean enter() { synchronized (active) { return active.add(folder); } }
    private void leave() { synchronized (active) { active.remove(folder); } }

    public GameStudyQueue(File privateRoot, String library) throws IOException {
        if (library == null || !library.matches("[0-9a-f]{64}"))
            throw new IOException("Connect Book Sync to verify your library.");
        folder = new File(new File(privateRoot, "game-study-outbox"), library);
        if (!folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory())
            throw new IOException("Could not create the card queue.");
    }

    /** A successful /me result can route offline taps for this same verified library. */
    public Boolean cachedDefault() throws IOException {
        File file = new File(folder, "default");
        if (!file.exists()) return null;
        try (FileInputStream input = new FileInputStream(file)) {
            int mode = input.read();
            if ((mode != 0 && mode != 1) || input.read() != -1) return null;
            return mode == 1;
        }
    }

    public boolean defaultBookSync(Session session) throws Exception {
        Boolean cached = cachedDefault();
        if (cached != null) return cached;
        boolean use = StudyNote.defaultBookSync(session.verifiedToken());
        replace(new File(folder, "default"), out -> out.writeByte(use ? 1 : 0));
        return use;
    }

    private interface Writer { void write(DataOutputStream out) throws IOException; }
    private static void replace(File target, Writer writer) throws IOException {
        File temp = File.createTempFile("stage-", ".tmp", target.getParentFile());
        try {
            try (FileOutputStream stream = new FileOutputStream(temp);
                 DataOutputStream out = new DataOutputStream(stream)) {
                writer.write(out);
                out.flush();
                stream.getFD().sync();
            }
            // Both targets are Unix and support atomic replacement in the same directory.
            if (!temp.renameTo(target)) throw new IOException("Could not commit the card on this device.");
        } finally { temp.delete(); }
    }

    private static String header(boolean prepared, byte[] body) {
        String state = prepared ? "1:" : "0:";
        return state + StudyNote.hash((state + StudyNote.hash(body)).getBytes(StandardCharsets.US_ASCII));
    }

    private static void write(File file, boolean prepared, byte[] body) throws IOException {
        replace(file, out -> {
            out.writeUTF(header(prepared, body));
            out.write(body);
        });
    }

    private static StudyNote read(File file) throws Exception {
        try (DataInputStream input = new DataInputStream(new FileInputStream(file))) {
            String header = input.readUTF();
            byte[] body = BookSyncHttp.readLimited(input, StudyNote.MAX);
            if (!header.equals(header(header.startsWith("1:"), body)))
                throw new IOException("Damaged card in local storage.");
            return new StudyNote(body, header.startsWith("1:"));
        }
    }

    private File[] entries() throws IOException {
        File[] files = folder.listFiles();
        if (files == null) throw new IOException("Cannot read the saved cards.");
        return files;
    }

    public Status status() throws IOException {
        Status result = new Status();
        for (File entry : entries()) {
            String name = entry.getName();
            if (name.endsWith(".pending")) result.pending++;
            if (name.endsWith(".conflict")) result.conflicts++;
            if (name.endsWith(".failed")) result.failed++;
        }
        return result;
    }

    private static File mark(File file, String extension) throws IOException {
        String stem = file.getName().substring(0, file.getName().lastIndexOf('.'));
        File target = new File(file.getParentFile(), stem + extension);
        if (!file.equals(target) && !file.renameTo(target)) throw new IOException("Could not update card status.");
        return target;
    }

    // ReaderKit may have several app processes. Never wait for another app's HTTP request on a tap.
    private static FileLock acquire(RandomAccessFile channel) throws IOException {
        try { return channel.getChannel().tryLock(); }
        catch (OverlappingFileLockException busy) { return null; }
    }

    public Result add(StudyNote card, Session session) throws IOException {
        File file = new File(folder, System.currentTimeMillis() + "-" + UUID.randomUUID() + ".pending");
        if (!enter()) {
            write(file, false, card.payload());
            return Result.QUEUED;
        }
        try (RandomAccessFile lock = new RandomAccessFile(new File(folder, "lock"), "rw");
             FileLock held = acquire(lock)) {
            write(file, false, card.payload());
            if (held == null) return Result.QUEUED;
            try {
                boolean saved = card.send(session.verifiedToken(), bytes -> write(file, true, bytes), false);
                if (!file.delete() && file.exists()) return Result.QUEUED;
                return saved ? Result.SAVED : Result.DUPLICATE;
            } catch (Exception offline) {
                // The complete record was committed before the first network request.
                return Result.QUEUED;
            }
        } finally { leave(); }
    }

    /** Do not spend battery retrying known duplicate conflicts until explicitly requested. */
    public Status flush(Session session, boolean retryConflicts) throws IOException {
        if (!enter()) return status();
        try (RandomAccessFile lock = new RandomAccessFile(new File(folder, "lock"), "rw");
             FileLock held = acquire(lock)) {
            if (held == null) return status();
            File[] files = entries();
            Arrays.sort(files);
            for (File file : files) {
                boolean retryConflict = retryConflicts && file.getName().endsWith(".conflict");
                if (!file.getName().endsWith(".pending") && !retryConflict) continue;
                StudyNote note;
                try { note = read(file); }
                catch (Exception damaged) { mark(file, ".failed"); continue; }
                File pending = mark(file, ".pending");
                boolean saved;
                try {
                    saved = note.send(session.verifiedToken(), bytes -> write(pending, true, bytes), retryConflict);
                } catch (StudyNote.Rejected invalid) { mark(pending, ".failed"); continue; }
                catch (Exception offline) { break; }
                if (saved) {
                    if (!pending.delete() && pending.exists()) break;
                } else mark(pending, ".conflict");
            }
            return status();
        } finally { leave(); }
    }
}
