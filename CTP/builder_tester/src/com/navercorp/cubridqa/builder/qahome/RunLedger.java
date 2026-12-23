package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The runner's own record of a run ({@code run.jsonl} in the run's directory): one JSON object per line,
 * appended and synced to disk before the runner acts on it. A restarted runner replays it (RunState) and
 * reaches the decisions it had taken. A last line cut short by a crash is dropped when the ledger opens.
 *
 * <p>With every case's output in it a suite's ledger is some hundred MB, so nothing here holds more than one
 * event in memory: others keep an event's position and read it again.
 */
public final class RunLedger implements Closeable {

    /** Gets the events of a ledger that is opened, in order. */
    public interface Reader {
        /** @param at the event's position, for {@link RunLedger#read} */
        void event(JSONObject event, long at) throws IOException;
    }

    private final Path file;
    private final FileChannel out;
    private long end;
    private int events;
    private int dropped;
    private String broken;

    private RunLedger(Path file, FileChannel out) {
        this.file = file;
        this.out = out;
    }

    /** Opens the ledger in file, or a new one, and gives what it holds to each. */
    public static RunLedger open(Path file, Reader each) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        RunLedger ledger = new RunLedger(file,
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE));
        try {
            ledger.scan(each);
        } catch (IOException | RuntimeException e) {
            ledger.close();
            throw e;
        }
        return ledger;
    }

    private void scan(Reader each) throws IOException {
        long size = out.size();
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        ByteBuffer buf = ByteBuffer.allocate(1 << 16);
        long pos = 0;
        while (pos < size) {
            buf.clear();
            if (out.read(buf, pos) <= 0) break;
            buf.flip();
            while (buf.hasRemaining()) {
                byte b = buf.get();
                pos++;
                if (b != '\n') {
                    line.write(b);
                    continue;
                }
                JSONObject event = null;
                try {
                    event = new JSONObject(new String(line.toByteArray(), StandardCharsets.UTF_8));
                } catch (JSONException e) {
                    dropped++;     // a broken line in the middle is skipped, not cut
                }
                line = new ByteArrayOutputStream();
                long at = end;
                end = pos;
                if (event != null) {
                    events++;
                    each.event(event, at);
                }
            }
        }
        if (end < size) {
            dropped++;
            out.truncate(end);     // the unfinished last line of a crash
        }
    }

    /** Events it held when it was opened. */
    public int events() {
        return events;
    }

    /** Lines that could not be read when it was opened. */
    public int dropped() {
        return dropped;
    }

    /**
     * Appends an event, syncs it to disk and returns its position. When this throws, the event may or may not
     * be there, and the ledger takes nothing more (a half-written line must stay the last): the runner stops
     * and a restart goes on from what is on disk.
     */
    public synchronized long append(JSONObject event) throws IOException {
        if (broken != null) {
            throw new IOException("the ledger could not be written before: " + broken);
        }
        ByteBuffer buf = ByteBuffer.wrap((event.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        long at = end;
        try {
            while (buf.hasRemaining()) {
                end += out.write(buf, end);
            }
            out.force(false);
            return at;
        } catch (IOException | RuntimeException e) {
            broken = String.valueOf(e.getMessage());
            throw e;
        }
    }

    /** The event at a position. From any thread, also while others append. */
    public JSONObject read(long at) throws IOException {
        // A file of its own: an interrupt closes a channel for everybody
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            in.seek(at);
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    if (buf[i] == '\n') {
                        line.write(buf, 0, i);
                        return new JSONObject(new String(line.toByteArray(), StandardCharsets.UTF_8));
                    }
                }
                line.write(buf, 0, n);
            }
        } catch (JSONException e) {
            throw new IOException("no event at " + at + " of " + file + ": " + e.getMessage(), e);
        }
        throw new IOException("no event at " + at + " of " + file);
    }

    @Override
    public synchronized void close() throws IOException {
        out.close();
    }
}
