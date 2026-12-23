package com.navercorp.cubridqa.builder.regression;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * What a tester saw of its own health while a regression case ran (docs/QAHOME_REGRESSION.md,
 * section 4): the least free space of the filesystems the case writes to, processes the kernel
 * killed for memory on the host, and the longest wait for a small synced write (DiskProbe). Sampled every {@code intervalMs} by a daemon thread from
 * {@link #start()} to {@link #stop()}. The container's own counters come from the script.
 */
public final class RegressionHealth {
    private static final long MB = 1024L * 1024L;

    private final List<Path> paths;
    private final long intervalMs;
    private final LongSupplier hostOomKills;
    private final long oomAtStart;
    private final DiskProbe disk;
    private final long startNanos = System.nanoTime();
    private volatile long diskSyncMaxMs;
    private volatile long minFreeMb = Long.MAX_VALUE;
    private volatile long oomAtEnd = -1;
    private volatile String minFreePath;
    private Thread thread;
    private volatile boolean stopped;

    public RegressionHealth(List<Path> paths, long intervalMs, LongSupplier hostOomKills) {
        this(paths, intervalMs, hostOomKills, null);
    }

    public RegressionHealth(List<Path> paths, long intervalMs, LongSupplier hostOomKills, DiskProbe disk) {
        this.disk = disk;
        this.paths = new ArrayList<>();
        for (Path p : paths) {
            if (p != null) this.paths.add(p);
        }
        this.intervalMs = Math.max(10, intervalMs);
        this.hostOomKills = hostOomKills;
        this.oomAtStart = hostOomKills.getAsLong();
    }

    /** The host's count of processes killed for memory (/proc/vmstat oom_kill), -1 when unknown. */
    public static long vmstatOomKills() {
        try {
            for (String l : Files.readAllLines(Paths.get("/proc/vmstat"), StandardCharsets.US_ASCII)) {
                if (l.startsWith("oom_kill ")) {
                    return Long.parseLong(l.substring(9).trim());
                }
            }
        } catch (IOException | NumberFormatException | SecurityException e) {
            // not Linux, or an old kernel
        }
        return -1;
    }

    public synchronized void start() {
        sample();
        thread = new Thread(() -> {
            while (!stopped) {
                try {
                    Thread.sleep(intervalMs);
                } catch (InterruptedException e) {
                    return;
                }
                sample();
            }
        }, "regression-health");
        thread.setDaemon(true);
        thread.start();
    }

    /** Ends the sampling, with one sample more. What happens after the first call no longer counts. */
    public synchronized void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        if (thread != null) {
            thread.interrupt();
        }
        sample();
        oomAtEnd = hostOomKills.getAsLong();
    }

    void sample() {
        if (disk != null) {
            diskSyncMaxMs = Math.max(diskSyncMaxMs, disk.maxMsSince(startNanos));
        }
        for (Path p : paths) {
            try {
                long free = Files.getFileStore(p).getUsableSpace() / MB;
                if (free < minFreeMb) {
                    minFreeMb = free;
                    minFreePath = p.toString();
                }
            } catch (IOException | SecurityException e) {
                // gone (the case ended) or not readable: no sample
            }
        }
    }

    /** The least free space seen, in MiB; -1 without a sample. */
    public long diskFreeMinMb() {
        return minFreeMb == Long.MAX_VALUE ? -1 : minFreeMb;
    }

    /** The filesystem of that sample. */
    public String diskFreeMinPath() {
        return minFreePath;
    }

    /** The longest wait for a synced 4 KB write while the case ran, in ms. */
    public long diskSyncMaxMs() {
        return diskSyncMaxMs;
    }

    /** Processes the host's kernel killed for memory while the case ran; 0 when unknown. */
    public long hostOomKills() {
        long end = oomAtEnd >= 0 ? oomAtEnd : hostOomKills.getAsLong();
        return oomAtStart < 0 || end < 0 ? 0 : Math.max(0, end - oomAtStart);
    }

    /**
     * The container's own counters, as the script writes them: "memory oom_kill N" and "pids max N".
     * Returns {oom kills, times the process limit was hit}.
     */
    public static long[] containerCounters(String text) {
        long[] c = new long[2];
        if (text == null) return c;
        for (String l : text.split("\n")) {
            String[] w = l.trim().split("\\s+");
            if (w.length != 3) continue;
            try {
                if ("memory".equals(w[0]) && "oom_kill".equals(w[1])) c[0] = Long.parseLong(w[2]);
                if ("pids".equals(w[0]) && "max".equals(w[1])) c[1] = Long.parseLong(w[2]);
            } catch (NumberFormatException ignore) {
                // not a counter
            }
        }
        return c;
    }

    /** Why the host was not healthy while the case ran, or null. */
    public static String fault(long diskFreeMinMb, long floorMb, long oomKills, long pidsLimitHits) {
        if (diskFreeMinMb >= 0 && diskFreeMinMb < floorMb) {
            return "free disk space fell to " + diskFreeMinMb + " MB (floor " + floorMb + " MB) while the case ran";
        }
        if (oomKills > 0) {
            return "the kernel killed " + oomKills + " process(es) for memory while the case ran";
        }
        if (pidsLimitHits > 0) {
            return "the container hit its process limit " + pidsLimitHits + " time(s)";
        }
        return null;
    }
}
