package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The runner's own record of a run ({@code run.jsonl} in the run's directory): one JSON object per line,
 * appended and synced to disk before the runner acts on it. A restarted runner replays it (RunState) and
 * reaches the decisions it had taken. A last line cut short by a crash is dropped when the ledger opens.
 */
public final class RunLedger implements Closeable {
    private final FileChannel out;
    private final List<JSONObject> read;
    private int dropped;
    private String broken;

    private RunLedger(FileChannel out, List<JSONObject> read) {
        this.out = out;
        this.read = read;
    }

    /** Opens the ledger in file, or a new one. */
    public static RunLedger open(Path file) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        List<JSONObject> entries = new ArrayList<>();
        long size = ch.size();
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        long good = 0;
        long pos = 0;
        int bad = 0;
        ByteBuffer buf = ByteBuffer.allocate(1 << 16);
        ch.position(0);
        while (pos < size) {
            buf.clear();
            int n = ch.read(buf);
            if (n <= 0) break;
            buf.flip();
            while (buf.hasRemaining()) {
                byte b = buf.get();
                pos++;
                if (b == '\n') {
                    try {
                        entries.add(new JSONObject(new String(line.toByteArray(), StandardCharsets.UTF_8)));
                        good = pos;
                    } catch (JSONException e) {
                        bad++;
                        good = pos;   // a broken line in the middle is skipped, not cut
                    }
                    line.reset();
                } else {
                    line.write(b);
                }
            }
        }
        if (good < size) {
            ch.truncate(good);   // the unfinished last line of a crash
        }
        ch.position(good);
        RunLedger ledger = new RunLedger(ch, entries);
        ledger.dropped = bad + (good < size ? 1 : 0);
        return ledger;
    }

    /** What the ledger held when it was opened. */
    public List<JSONObject> entries() {
        return Collections.unmodifiableList(read);
    }

    /** Lines that could not be read when it was opened. */
    public int dropped() {
        return dropped;
    }

    /**
     * Appends an event and syncs it to disk. When this throws, the event may or may not be there, and the
     * ledger takes nothing more (a half-written line must stay the last): the runner stops and a restart
     * goes on from what is on disk.
     */
    public synchronized void append(JSONObject event) throws IOException {
        if (broken != null) {
            throw new IOException("the ledger could not be written before: " + broken);
        }
        byte[] b = (event.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.wrap(b);
        try {
            while (buf.hasRemaining()) {
                out.write(buf);
            }
            out.force(false);
        } catch (IOException | RuntimeException e) {
            broken = String.valueOf(e.getMessage());
            throw e;
        }
    }

    @Override
    public synchronized void close() throws IOException {
        out.close();
    }
}
