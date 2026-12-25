package com.navercorp.cubridqa.builder.tester.stats;

import java.io.BufferedWriter;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPOutputStream;

/**
 * Thin append-only writer that stores {@link TestObservation} entries
 * as gzipped JSON lines. The gzip stream is opened per append which
 * produces concatenated gzip members – this is supported by the format
 * and keeps the implementation simple while still providing compression.
 *
 * <p>A thread of its own writes them: every test hands its observation over before it gives its
 * slot back and is answered, and on a busy disk an append can take minutes.
 */
public final class TestObservationWriter {

    private static final int QUEUE_CAPACITY = 10_000;

    private final Path walPath;
    private final Logger logger;
    private final ThreadPoolExecutor queue;
    private final boolean enabled;

    public TestObservationWriter(Path walPath, Logger logger) {
        this(walPath, logger, true);
    }

    public TestObservationWriter(Path walPath, Logger logger, boolean enabled) {
        this.walPath = Objects.requireNonNull(walPath, "walPath");
        this.logger = logger != null ? logger : Logger.getLogger(TestObservationWriter.class.getName());
        this.enabled = enabled;
        this.queue = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(QUEUE_CAPACITY), r -> {
            Thread t = new Thread(r, "observation-writer");
            t.setDaemon(true);
            return t;
        }, (r, pool) -> this.logger.warning("Failed to record test observation: too many wait for the disk"));
    }

    public void recordObservation(TestObservation observation) {
        if (!enabled || observation == null) {
            return;
        }
        try {
            queue.execute(() -> write(observation));
        } catch (Throwable e) {   // as "unable to create new native thread": the test must get its answer all the same
            logger.warning("Failed to record test observation: " + e);
        }
    }

    /** Waits until the file has what was recorded so far, but not longer than this. */
    public void flush(int seconds) {
        try {
            queue.submit(() -> { }).get(seconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            logger.warning("Test observations are not written yet: " + e);
        }
    }

    private void write(TestObservation observation) {
        try {
            ensureParentDirectory();
            try (FileOutputStream fos = new FileOutputStream(walPath.toFile(), true);
                 GZIPOutputStream gzos = new GZIPOutputStream(fos) {{
                     this.def.setLevel(java.util.zip.Deflater.BEST_SPEED);
                 }};
                 OutputStreamWriter osw = new OutputStreamWriter(gzos, StandardCharsets.UTF_8);
                 BufferedWriter writer = new BufferedWriter(osw)) {
                writer.write(observation.toJsonLine());
                writer.newLine();
            }
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to record test observation: " + e.getMessage(), e);
        }
    }

    private void ensureParentDirectory() throws Exception {
        Path parent = walPath.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }
    }
}

