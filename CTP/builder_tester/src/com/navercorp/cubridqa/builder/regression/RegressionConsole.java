package com.navercorp.cubridqa.builder.regression;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads a regression container's output (RegressionScript): what comes before the start marker
 * (the set-up), the case's console between the start and the end marker, and what comes after
 * it up to the done marker. Memory is bounded whatever the case prints: of the console the first
 * and the last {@code maxConsoleBytes / 2} bytes are kept, of the rest only the last 64 KiB. The first line that tells
 * of a full disk is kept wherever it is.
 * Thread-safe for one feeding thread and any number of readers.
 */
public final class RegressionConsole {
    private static final int SIDE_BYTES = 64 * 1024;
    private static final int MARKER_LINE_MAX = 200;
    private static final int SCAN_MAX = 4096;

    private enum Part { SETUP, CASE, AFTER, DONE }

    private final byte[] start;
    private final byte[] endPrefix;
    private final byte[] done;
    private final int headMax;
    private final int tailMax;

    private Part part = Part.SETUP;
    private final Tail setup = new Tail(SIDE_BYTES);
    private final ByteArrayOutputStream head = new ByteArrayOutputStream();
    private final Tail tail;
    private long caseBytes;
    private long caseChars;
    private final Tail after = new Tail(SIDE_BYTES);
    // the beginning of the current line while it may still be a marker
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private boolean lineStart = true;
    private boolean lineIsText;
    // the current line, or its last part, to be searched for the error of a full disk
    private final byte[] scan = new byte[SCAN_MAX];
    private int scanned;
    private String diskFullLine;
    // the console's last newline, held back: the script prints one before the end marker
    private boolean heldNewline;
    private Integer exitCode;
    private volatile boolean closed;
    private long startedNanos;
    private long endedNanos;
    private long doneNanos;

    public RegressionConsole(String token, int maxConsoleBytes) {
        this.start = ("@@QDR-START " + token + "@@").getBytes(StandardCharsets.US_ASCII);
        this.endPrefix = ("@@QDR-END " + token + " ").getBytes(StandardCharsets.US_ASCII);
        this.done = ("@@QDR-DONE " + token + "@@").getBytes(StandardCharsets.US_ASCII);
        this.headMax = Math.max(1, maxConsoleBytes / 2);
        this.tailMax = Math.max(1, maxConsoleBytes - headMax);
        this.tail = new Tail(tailMax);
    }

    /** Reads in until the end of the stream; the stream is not closed. */
    public void readAll(InputStream in) throws IOException {
        byte[] buf = new byte[16 * 1024];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                feed(buf, 0, n);
            }
        } finally {
            close();
        }
    }

    public synchronized void feed(byte[] buf, int off, int len) {
        for (int i = off; i < off + len; i++) {
            byte b = buf[i];
            if (lineStart) {
                lineStart = false;
                lineIsText = false;
                line.reset();
            }
            if (!lineIsText) {
                if (b == '\n') {
                    endOfCandidate(true);
                    continue;
                }
                line.write(b);
                if (line.size() > MARKER_LINE_MAX || !couldBeMarker(line.toByteArray())) {
                    flushCandidate();
                }
                continue;
            }
            text(b);
            if (b == '\n') {
                lineStart = true;
            }
        }
    }

    /** No more input. A line without a newline at the end is taken as it is. */
    public synchronized void close() {
        if (!lineStart && !lineIsText) {
            endOfCandidate(false);
        }
        if (diskFullLine == null) {
            diskFullLine = inScan();
        }
        if (heldNewline) {
            // the stream ended without the end marker: the newline was the case's
            heldNewline = false;
            console((byte) '\n');
        }
        closed = true;
    }

    private void endOfCandidate(boolean newline) {
        byte[] l = line.toByteArray();
        lineStart = true;
        if (part == Part.SETUP && equal(l, start)) {
            part = Part.CASE;
            startedNanos = System.nanoTime();
            return;
        }
        if (part == Part.CASE && startsWith(l, endPrefix) && l.length > endPrefix.length + 2
                && l[l.length - 1] == '@' && l[l.length - 2] == '@') {
            String code = new String(l, endPrefix.length, l.length - endPrefix.length - 2, StandardCharsets.US_ASCII);
            if (code.matches("-?[0-9]{1,9}")) {
                exitCode = Integer.valueOf(code);
                heldNewline = false;   // printed by the script, not by the case
                part = Part.AFTER;
                endedNanos = System.nanoTime();
                return;
            }
        }
        if (part == Part.AFTER && equal(l, done)) {
            part = Part.DONE;
            doneNanos = System.nanoTime();
            return;
        }
        for (byte b : l) {
            text(b);
        }
        if (newline) {
            text((byte) '\n');
        }
    }

    private void flushCandidate() {
        lineIsText = true;
        byte[] l = line.toByteArray();
        for (byte b : l) {
            text(b);
        }
    }

    private boolean couldBeMarker(byte[] l) {
        switch (part) {
            case SETUP: return startsWith(start, l);
            case CASE: return startsWith(endPrefix, l) || startsWith(l, endPrefix);
            case AFTER: return startsWith(done, l);
            default: return false;
        }
    }

    private void text(byte b) {
        if (diskFullLine == null) {
            scan[scanned++] = b;
            if (b == '\n' || scanned == SCAN_MAX) {
                diskFullLine = inScan();
                // the parts of a long line overlap by more than such an error is long
                int again = b == '\n' ? 0 : 100;
                System.arraycopy(scan, scanned - again, scan, 0, again);
                scanned = again;
            }
        }
        switch (part) {
            case SETUP: setup.write(b); break;
            case CASE:
                if (heldNewline) {
                    heldNewline = false;
                    console((byte) '\n');
                }
                if (b == '\n') {
                    heldNewline = true;
                } else {
                    console(b);
                }
                break;
            case AFTER: after.write(b); break;
            default: break;   // after the done marker: the set-up's clean-up, not needed
        }
    }

    private String inScan() {
        for (int i = 4; i < scanned; i++) {
            // every such error has the word "space"
            if (scan[i] == 'e' && scan[i - 1] == 'c' && scan[i - 2] == 'a' && scan[i - 3] == 'p' && scan[i - 4] == 's') {
                return RegressionHealth.diskFullLine(new String(scan, 0, scanned, StandardCharsets.UTF_8));
            }
        }
        return null;
    }

    private void console(byte b) {
        caseBytes++;
        // UTF-8: one for the first byte of a character, two (a surrogate pair) when it has four bytes
        if ((b & 0xC0) != 0x80) caseChars += (b & 0xF8) == 0xF0 ? 2 : 1;
        if (head.size() < headMax) {
            head.write(b);
        } else {
            tail.write(b);
        }
    }

    // ------------------------------------------------------------------ results

    public synchronized boolean started() { return part != Part.SETUP; }
    public synchronized boolean ended() { return part == Part.AFTER || part == Part.DONE; }
    public synchronized boolean done() { return part == Part.DONE; }
    public boolean closed() { return closed; }
    /** The case's exit code, from the end marker; null without it. */
    public synchronized Integer exitCode() { return exitCode; }
    /** When the start marker was read (System.nanoTime), 0 before. */
    public synchronized long startedNanos() { return startedNanos; }
    /** When the end marker was read (System.nanoTime), 0 before. */
    public synchronized long endedNanos() { return endedNanos; }
    /** When the done marker was read (System.nanoTime), 0 before. */
    public synchronized long doneNanos() { return doneNanos; }
    /** Bytes of console the case printed. */
    public synchronized long consoleBytes() { return caseBytes + (heldNewline ? 1 : 0); }
    /** Console bytes not kept. */
    public synchronized long consoleBytesLeftOut() { return tail.dropped(); }
    /** By how many characters the whole console is longer than {@link #console()}: CTP writes the whole length into a row. */
    public synchronized long consoleCharsLeftOut() {
        return tail.dropped() == 0 ? 0 : Math.max(0, caseChars + (heldNewline ? 1 : 0) - console().length());
    }

    /** The case's console, as CTP would have read it; with a note in the middle when it was too long. */
    public synchronized String console() {
        StringBuilder s = new StringBuilder(utf8(head.toByteArray()));
        if (tail.dropped() > 0) {
            s.append("\n... [").append(tail.dropped()).append(" bytes of console left out by the tester] ...\n");
        }
        s.append(utf8(tail.bytes()));
        if (heldNewline) {
            s.append('\n');
        }
        return s.toString();
    }

    /** The first line of all, the set-up's and the script's too, that tells of a full disk, or null. */
    public synchronized String diskFullLine() { return diskFullLine; }

    /** The end of what the set-up printed (why a case did not start). */
    public synchronized String setupTail() { return utf8(setup.bytes()); }

    /** What the script printed after the case (normally nothing). */
    public synchronized String afterText() { return utf8(after.bytes()); }

    private static String utf8(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private static boolean equal(byte[] a, byte[] b) {
        return java.util.Arrays.equals(a, b);
    }

    /** Whether a starts with p. */
    private static boolean startsWith(byte[] a, byte[] p) {
        if (p.length > a.length) return false;
        for (int i = 0; i < p.length; i++) {
            if (a[i] != p[i]) return false;
        }
        return true;
    }

    /** The last bytes written, in a ring. */
    private static final class Tail {
        private final byte[] ring;
        private long written;

        Tail(int size) {
            ring = new byte[size];
        }

        void write(byte b) {
            ring[(int) (written % ring.length)] = b;
            written++;
        }

        long dropped() {
            return Math.max(0, written - ring.length);
        }

        byte[] bytes() {
            int n = (int) Math.min(written, ring.length);
            byte[] out = new byte[n];
            long first = written - n;
            for (int i = 0; i < n; i++) {
                out[i] = ring[(int) ((first + i) % ring.length)];
            }
            return out;
        }
    }
}
