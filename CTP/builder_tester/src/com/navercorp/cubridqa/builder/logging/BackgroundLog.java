package com.navercorp.cubridqa.builder.logging;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.logging.ConsoleHandler;
import java.util.logging.ErrorManager;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * A log handler that nobody waits for: one thread writes the lines, in their order. For the logs that every thread of the
 * Builder or the tester writes to (the console, which their start scripts put into a file, and the Builder's own log): they
 * are on the disk that the tests use, where a write can take minutes, and java.util.logging's handlers write under one lock,
 * so that then every thread with something to say would stand still.
 */
public final class BackgroundLog extends Handler {
    /** The lines of one log that may wait for the disk; what is above it is counted and left out. */
    private static final long MAX_WAITING_BYTES = 32L << 20;
    /** At the end of the process: the longest wait for the last lines. */
    private static final long LAST_LINES_MS = 5_000;

    private static final class Console {
        static final Writer WRITER = new Writer(new FileOutputStream(FileDescriptor.err), MAX_WAITING_BYTES);

        static {
            WRITER.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> WRITER.await(LAST_LINES_MS), "console-log-end"));
        }
    }

    private final Writer writer;

    public BackgroundLog(OutputStream out, Formatter formatter, Level level) {
        this(new Writer(out, MAX_WAITING_BYTES), formatter, level);
        writer.start();
    }

    public BackgroundLog(Writer writer, Formatter formatter, Level level) {
        this.writer = writer;
        setFormatter(formatter);
        setLevel(level);
    }

    /** The console: all these handlers share its writer. */
    public static BackgroundLog console(Formatter formatter, Level level) {
        return new BackgroundLog(Console.WRITER, formatter, level);
    }

    /** Takes the place of java.util.logging's console, for every logger that has no handler of its own. */
    public static void install() {
        Logger root = Logger.getLogger("");
        for (Handler h : root.getHandlers()) {
            if (h instanceof ConsoleHandler) {
                root.removeHandler(h);
                root.addHandler(console(h.getFormatter(), h.getLevel()));
            }
        }
    }

    @Override
    public void publish(LogRecord record) {
        if (!isLoggable(record)) return;
        String line;
        try {
            line = getFormatter().format(record);   // here: what it names may have changed by the time it is written
        } catch (Exception e) {
            reportError(null, e, ErrorManager.FORMAT_FAILURE);
            return;
        }
        writer.add(line);
    }

    /** Waits until the lines are written, but not for a disk that hangs. */
    @Override
    public void flush() {
        writer.await(LAST_LINES_MS);
    }

    @Override
    public void close() { }

    /** Writes the lines of any number of handlers to one stream. */
    public static final class Writer implements Runnable {
        private static final int BATCH_BYTES = 64 * 1024;

        private final OutputStream out;
        private final long max;
        private final ArrayDeque<byte[]> lines = new ArrayDeque<>();
        private long bytes;       // of the lines above, and of those being written
        private long leftOut;

        public Writer(OutputStream out, long max) {
            this.out = out;
            this.max = max;
        }

        public void start() {
            Thread t = new Thread(this, "background-log");
            t.setDaemon(true);
            t.start();
        }

        void add(String line) {
            byte[] b = line.getBytes(Charset.defaultCharset());
            synchronized (lines) {
                if (bytes + b.length > max) {
                    leftOut++;
                    return;
                }
                lines.add(b);
                bytes += b.length;
                lines.notifyAll();
            }
        }

        @Override
        public void run() {
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            try {
                while (true) {
                    long taken = 0;
                    synchronized (lines) {
                        while (lines.isEmpty()) lines.wait();
                        while (!lines.isEmpty() && taken < BATCH_BYTES) {
                            byte[] b = lines.remove();
                            batch.write(b, 0, b.length);
                            taken += b.length;
                        }
                        if (lines.isEmpty() && leftOut > 0) {
                            byte[] b = ("WARNING: " + leftOut + " lines are missing here, the disk was too slow for them\n").getBytes(Charset.defaultCharset());
                            batch.write(b, 0, b.length);
                            leftOut = 0;
                        }
                    }
                    try {
                        batch.writeTo(out);
                        out.flush();
                    } catch (IOException e) {
                        // a full disk: the lines are lost, as they are with java.util.logging's handlers
                    }
                    batch.reset();
                    synchronized (lines) {
                        bytes -= taken;
                        lines.notifyAll();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Waits until everything is written; false when that takes longer. */
        public boolean await(long ms) {
            long end = System.nanoTime() + ms * 1_000_000;
            synchronized (lines) {
                try {
                    while (bytes > 0) {
                        long left = (end - System.nanoTime()) / 1_000_000;
                        if (left <= 0) return false;
                        lines.wait(left);
                    }
                    return true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }
}
