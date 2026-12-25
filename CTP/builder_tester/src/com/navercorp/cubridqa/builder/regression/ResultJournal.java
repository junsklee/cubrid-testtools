package com.navercorp.cubridqa.builder.regression;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The results of a regression request, one JSON object per line. An entry is on the disk before
 * anything else happens with the result, so a Builder that stops loses none it was given, and a
 * runner that stops reads on where it was. The last entry says how the request ended.
 *
 * <p>Results that come while others are being written wait and are then written together: a disk that takes
 * seconds for a sync does so for all of them once. Readers never wait for the disk's writes.
 *
 * <p>RandomAccessFile and not FileChannel: a cancelled request interrupts its threads, and an
 * interrupt closes a channel for everybody.
 */
public final class ResultJournal implements AutoCloseable {
    private static final String END = "end";
    /** Made before it is needed: nobody may wait for a writer that had no memory left to say so. */
    private static final IOException NOT_COUNTED = new IOException("No memory to count the entry");
    /** What is written at once at most, one entry at least. */
    private static final int WRITE_BYTES = 64 << 20;

    private final File file;
    private final RandomAccessFile out;
    private final Disk disk;
    // starts[i]: where entry i + 1 begins; starts[count]: where the next one goes
    private long[] starts = new long[64];
    private int count;
    private JSONObject end;
    private final ArrayDeque<Line> waiting = new ArrayDeque<>();
    private boolean writing;

    /** Puts lines into the file at a place, and returns when they are on the disk. */
    public interface Disk {
        void put(RandomAccessFile file, long at, byte[] lines) throws IOException;
    }

    /** An entry on its way to the disk: it gets its number there, or the reason why it is not. */
    private static final class Line {
        final byte[] bytes;
        final JSONObject end;
        int number;
        IOException failed;

        Line(JSONObject entry) {
            bytes = (entry.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            end = entry.has(END) ? entry : null;
        }
    }

    /** What {@link #read} returns: entries after the one asked for, and the number of the last. */
    public static final class Page {
        public final JSONArray entries = new JSONArray();
        public int next;
        public boolean more;
    }

    private ResultJournal(File file, Disk disk) throws IOException {
        this.file = file;
        this.disk = disk;
        this.out = new RandomAccessFile(file, "rw");
    }

    /** Opens the journal in file, or a new one. A last line cut short by a crash is dropped. */
    public static ResultJournal open(File file) throws IOException {
        return open(file, (out, at, lines) -> {
            out.seek(at);
            out.write(lines);
            out.getFD().sync();
        });
    }

    /** With another way to the disk (tests: one that is slow and fails). */
    public static ResultJournal open(File file, Disk disk) throws IOException {
        ResultJournal journal = new ResultJournal(file, disk);
        try {
            journal.scan();
        } catch (IOException | RuntimeException e) {
            journal.close();
            throw e;
        }
        return journal;
    }

    private void scan() throws IOException {
        byte[] buffer = new byte[1 << 16];
        long at = 0;
        int n;
        while ((n = out.read(buffer)) > 0) {
            for (int i = 0; i < n; i++) {
                if (buffer[i] == '\n') {
                    started(at + i + 1);
                }
            }
            at += n;
        }
        if (at > starts[count]) {
            out.setLength(starts[count]);
        }
        if (count > 0) {
            JSONObject last = read(count - 1, 1).entries.getJSONObject(0);
            end = last.has(END) ? last : null;
        }
    }

    private void started(long next) {
        if (count + 1 >= starts.length) {
            starts = Arrays.copyOf(starts, starts.length * 2);
        }
        starts[++count] = next;
    }

    /** Adds an entry and returns its number (the first is 1). When this fails, nothing was added. */
    public int append(JSONObject entry) throws IOException {
        Line mine = new Line(entry);
        synchronized (this) {
            waiting.add(mine);
        }
        List<Line> lines;
        while ((lines = toWrite(mine)) != null) {
            write(lines);
        }
        if (mine.failed != null) {
            throw new IOException(mine.failed.getMessage(), mine.failed);
        }
        return mine.number;
    }

    /** Waits while another thread writes. Null once mine is through; else what this thread has to write now. */
    private synchronized List<Line> toWrite(Line mine) {
        boolean interrupted = false;
        while (writing && mine.number == 0 && mine.failed == null) {
            try {
                wait();
            } catch (InterruptedException e) {
                interrupted = true;  // a cancelled request's: its result is on its way all the same
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (mine.number > 0 || mine.failed != null) {
            return null;
        }
        if (end != null) {
            waiting.remove(mine);
            throw new IllegalStateException("The request has ended: " + end);
        }
        List<Line> lines = new ArrayList<>();
        long bytes = 0;
        Line next;
        while ((next = waiting.peek()) != null && (lines.isEmpty() || bytes + next.bytes.length <= WRITE_BYTES)) {
            lines.add(waiting.poll());
            bytes += next.bytes.length;
            if (next.end != null) {
                break;  // whether anything may come after it shows when it is on the disk
            }
        }
        writing = true;
        return lines;
    }

    /** One thread at a time, and without the lock: only here do starts, count and end change. */
    private void write(List<Line> lines) {
        long at = starts[count];
        IOException failed = new IOException("The entry was not written");
        try {
            if (out.length() > at) {
                out.setLength(at);  // what a failed write left and could not be cut then
            }
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (Line line : lines) {
                all.write(line.bytes);
            }
            disk.put(out, at, all.toByteArray());
            failed = null;
        } catch (IOException e) {
            failed = e;
            try {
                out.setLength(at);
            } catch (IOException again) {
                e.addSuppressed(again);
            }
        } finally {
            through(lines, failed);
        }
    }

    private synchronized void through(List<Line> lines, IOException failed) {
        try {
            for (Line line : lines) {
                if (failed != null) {
                    line.failed = failed;
                    continue;
                }
                started(starts[count] + line.bytes.length);
                line.number = count;
                if (line.end != null) {
                    end = line.end;
                }
            }
        } finally {
            for (Line line : lines) {
                if (line.number == 0 && line.failed == null) {
                    line.failed = NOT_COUNTED;   // the next write overwrites it
                }
            }
            writing = false;
            notifyAll();
        }
    }

    /** Writes how the request ended, once. */
    public void end(String state, String message) throws IOException {
        if (endState() != null) {
            return;
        }
        try {
            append(new JSONObject().put(END, state).put("message", message == null ? "" : message)
                .put("at", System.currentTimeMillis()));
        } catch (IllegalStateException e) {
            // another thread's end came first
        }
    }

    /** How the request ended ("done", "error", "cancelled", "interrupted"), or null. */
    public synchronized String endState() {
        return end == null ? null : end.optString(END);
    }

    public synchronized String endMessage() {
        return end == null ? "" : end.optString("message");
    }

    /** Entries so far, the end included. */
    public synchronized int size() {
        return count;
    }

    /** Waits until there is an entry after number {@code after}, at most waitMs. */
    public synchronized void await(int after, long waitMs) throws InterruptedException {
        long until = System.nanoTime() + waitMs * 1_000_000L;
        while (count <= after && end == null) {
            long left = (until - System.nanoTime()) / 1_000_000L;
            if (left <= 0) {
                return;
            }
            wait(left);
        }
    }

    /**
     * The entries after number {@code after}: at least one if there is any, then up to maxBytes.
     * An entry a disk error made unreadable comes as {"unreadable": reason}: its case has no result.
     */
    public Page read(int after, long maxBytes) throws IOException {
        Page page = new Page();
        long[] at;
        synchronized (this) {
            int first = Math.max(0, Math.min(after, count));
            int last = first;
            while (last < count && (last == first || starts[last + 1] - starts[first] <= maxBytes)) {
                last++;
            }
            at = Arrays.copyOfRange(starts, first, last + 1);
            page.next = last;
            page.more = last < count;
        }
        if (at.length > 1) {
            try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
                in.seek(at[0]);
                for (int i = 0; i + 1 < at.length; i++) {
                    byte[] line = new byte[(int) (at[i + 1] - at[i])];
                    in.readFully(line);
                    page.entries.put(parse(line));
                }
            }
        }
        return page;
    }

    private static JSONObject parse(byte[] line) {
        try {
            return new JSONObject(new String(line, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            return new JSONObject().put("unreadable", String.valueOf(e.getMessage()));
        }
    }

    @Override
    public void close() throws IOException {
        out.close();
    }
}
