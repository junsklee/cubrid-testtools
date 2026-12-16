package com.navercorp.cubridqa.builder.tester;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Opt-in admission gate on the block device that holds the shell work directories
 * (admission_io_device). Below a floor of running tests it never holds; above it, the queue
 * head waits while the device is saturated (busy time and write latency over a short window
 * both at or above their limits) and, after each admission above the floor while the device is
 * warm (busy time and write latency at or above the lower settle limits), for a settle
 * interval so that the signal reflects the test just admitted. Every pause is logged when it
 * starts and when it ends. The I/O counterpart of the CPU and memory circuit breaker.
 */
public final class DevicePressure {
    private static final Logger LOG = Logger.getLogger(DevicePressure.class.getName());

    /** Cumulative counters of one device, from /proc/diskstats. */
    public static final class Sample {
        final long atMs, writes, writeMs, busyMs;
        public Sample(long atMs, long writes, long writeMs, long busyMs) {
            this.atMs = atMs; this.writes = writes; this.writeMs = writeMs; this.busyMs = busyMs;
        }
    }

    private final String device;
    private final int floor;
    private final double utilPct, awaitMs;
    private final double settleUtilPct, settleAwaitMs;
    private final long windowMs, settleMs;
    private final Supplier<Sample> source;
    private final LongSupplier clock;
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();

    private long lastAdmitAboveFloorMs = Long.MIN_VALUE / 2;
    private long pauseStartMs = -1;
    private String pauseReason;
    private long pauses, pausedMs;

    public DevicePressure(String device, int floor, double utilPct, double awaitMs, long windowMs, long settleMs,
                          double settleUtilPct, double settleAwaitMs) {
        this(device, floor, utilPct, awaitMs, windowMs, settleMs, settleUtilPct, settleAwaitMs,
             diskstats(device), System::currentTimeMillis);
    }

    /** With an injected counter source and clock (tests). */
    public DevicePressure(String device, int floor, double utilPct, double awaitMs, long windowMs, long settleMs,
                   double settleUtilPct, double settleAwaitMs, Supplier<Sample> source, LongSupplier clock) {
        if (floor < 1) throw new IllegalArgumentException("admission_io_floor must be at least 1");
        if (windowMs < 1000) throw new IllegalArgumentException("admission_io_window_s must be at least 1");
        if (settleMs < 0 || utilPct <= 0 || awaitMs <= 0) throw new IllegalArgumentException("admission_io limits must be positive");
        this.device = device; this.floor = floor; this.utilPct = utilPct; this.awaitMs = awaitMs;
        if (settleUtilPct < 0 || settleAwaitMs < 0) throw new IllegalArgumentException("admission_io settle limits must not be negative");
        this.settleUtilPct = settleUtilPct; this.settleAwaitMs = settleAwaitMs;
        this.windowMs = windowMs; this.settleMs = settleMs; this.source = source; this.clock = clock;
        if (source.get() == null) throw new IllegalArgumentException("admission_io_device " + device + " not found in /proc/diskstats");
    }

    /** Reads the named device's counters; null when it cannot be read. */
    static Supplier<Sample> diskstats(String device) {
        Path p = Paths.get("/proc/diskstats");
        return () -> {
            try {
                for (String line : Files.readAllLines(p)) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length >= 13 && f[2].equals(device)) {
                        return new Sample(System.currentTimeMillis(), Long.parseLong(f[7]), Long.parseLong(f[10]), Long.parseLong(f[12]));
                    }
                }
            } catch (IOException | RuntimeException e) {
                // fall through
            }
            return null;
        };
    }

    /** Takes one sample; call about once a second. Drops samples older than the window. */
    public synchronized void sample() {
        Sample s = source.get();
        if (s == null) return; // the window ages out, and the gate opens (see saturated)
        samples.addLast(new Sample(clock.getAsLong(), s.writes, s.writeMs, s.busyMs));
        long keepAfter = clock.getAsLong() - windowMs - 1500;
        for (Iterator<Sample> it = samples.iterator(); it.hasNext(); ) {
            if (samples.size() > 2 && it.next().atMs < keepAfter) it.remove(); else break;
        }
    }

    /** {utilPct, writeAwaitMs} over the window, or null without a full window of samples. */
    public synchronized double[] window() {
        if (samples.size() < 2) return null;
        Sample last = samples.peekLast();
        if (clock.getAsLong() - last.atMs > 3000) return null; // stale: the sampler stopped
        Sample first = null;
        for (Sample s : samples) {
            if (last.atMs - s.atMs >= windowMs) first = s; else break;
        }
        if (first == null) return null;
        double dt = last.atMs - first.atMs;
        long writes = last.writes - first.writes;
        double util = (last.busyMs - first.busyMs) * 100.0 / dt;
        double await = writes > 0 ? (double) (last.writeMs - first.writeMs) / writes : 0.0;
        return new double[] {util, await};
    }

    /**
     * Whether the queue head must wait. Never below the floor. Without a full window (sampler
     * stopped, device unreadable) the gate does not hold: the floor and the slot cap still bound
     * concurrency, and the caller's own breakers still apply.
     */
    public synchronized boolean holds(int running, String testKey) {
        long now = clock.getAsLong();
        String reason = null;
        if (running >= floor) {
            double[] w = window();
            if (w != null && w[0] >= utilPct && w[1] >= awaitMs) {
                reason = String.format("device %s saturated: util %.0f%%, write await %.1f ms over %d s",
                    device, w[0], w[1], windowMs / 1000);
            } else if (now - lastAdmitAboveFloorMs < settleMs && w != null && w[0] >= settleUtilPct && w[1] >= settleAwaitMs) {
                // Healthy devices are warm in 3-6% of seconds at cap 8, degraded ones in 69-87%:
                // settling only when warm keeps a healthy device's refills immediate.
                reason = String.format("settling %d s after the last admission above the floor: device %s warm, util %.0f%%, write await %.1f ms",
                    settleMs / 1000, device, w[0], w[1]);
            }
        }
        if (reason != null && pauseStartMs < 0) {
            pauseStartMs = now; pauseReason = reason; pauses++;
            LOG.warning("[DevicePressure] pause " + pauses + " start: running " + running + ", head " + testKey + ": " + reason);
        } else if (reason == null && pauseStartMs >= 0) {
            long d = now - pauseStartMs;
            pausedMs += d;
            LOG.warning(String.format("[DevicePressure] pause %d end after %.1f s (%s): running %d, head %s",
                pauses, d / 1000.0, pauseReason, running, testKey));
            pauseStartMs = -1;
        }
        return reason != null;
    }

    /** Records an admission (the settle interval starts at admissions at or above the floor). */
    public synchronized void admitted(int runningBefore) {
        if (runningBefore >= floor) lastAdmitAboveFloorMs = clock.getAsLong();
    }

    public synchronized long pauses() { return pauses; }
    public synchronized long pausedMs() { return pausedMs + (pauseStartMs >= 0 ? clock.getAsLong() - pauseStartMs : 0); }
    public int floor() { return floor; }
}
