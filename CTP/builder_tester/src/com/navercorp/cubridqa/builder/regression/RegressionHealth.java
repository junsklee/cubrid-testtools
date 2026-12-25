package com.navercorp.cubridqa.builder.regression;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a tester saw of its own health while a regression case ran (docs/QAHOME_REGRESSION.md,
 * section 4): the least free space of the filesystems the case writes to, processes the kernel
 * killed for memory on the host, the longest wait for a small synced write and how much of the time the disk was slow
 * (DiskProbe). Sampled every {@code intervalMs} by a daemon thread from
 * {@link #start()} to {@link #stop()}. The container's own counters come from the script.
 */
public final class RegressionHealth {
    private static final long MB = 1024L * 1024L;
    /** A full disk in the words of the C library (ENOSPC) and of CUBRID (messages -9, -15, -80, -708); for grep -E too. */
    static final Pattern DISK_FULL = Pattern.compile("No space left on device|due to insufficient space|Insufficient space in operating system device");
    /**
     * A disk that never had less free space than this was not full: a case that says so ran into a limit of its own
     * (/dev/shm, a file system it made, a write it lets fail on purpose), and its verdict counts. All cases together write
     * less than this between two samples, half a second apart. Not more: Docker's directory may lie on a small file system.
     */
    private static final long ROOM_MB = 10 * 1024;
    /**
     * CUBRID refuses a volume larger than the free space before it writes a byte, in these words; cases add volumes of
     * 20 GB (bug_bts_9521_1, cbrd_25414). No case gets this refusal on purpose.
     */
    private static final String REFUSED = "due to insufficient space";
    private static final long REFUSED_ROOM_MB = 40 * 1024;

    /** Looked up once: finding the filesystem of a path reads /proc/mounts, asking a known one is one statvfs. */
    private final Map<Path, FileStore> stores = new LinkedHashMap<>();
    private final long intervalMs;
    private final LongSupplier hostOomKills;
    private final long oomAtStart;
    private final DiskProbe disk;
    private final long startNanos = System.nanoTime();
    private final long slowAtStart;
    private volatile long diskSyncMaxMs;
    private volatile int diskSlowPercent;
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
        this.slowAtStart = disk == null ? 0 : disk.slowTotalMs();
        for (Path p : paths) {
            try {
                if (p != null) stores.put(p, Files.getFileStore(p));
            } catch (IOException | SecurityException e) {
                // no such directory: no samples
            }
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
        if (disk != null) {
            long ms = Math.max(1, (System.nanoTime() - startNanos) / 1_000_000L);
            diskSlowPercent = (int) Math.min(100, 100 * (disk.slowTotalMs() - slowAtStart) / ms);
        }
        oomAtEnd = hostOomKills.getAsLong();
    }

    void sample() {
        if (disk != null) {
            diskSyncMaxMs = Math.max(diskSyncMaxMs, disk.maxMsSince(startNanos));
        }
        for (Map.Entry<Path, FileStore> s : stores.entrySet()) {
            try {
                long free = s.getValue().getUsableSpace() / MB;
                if (free < minFreeMb) {
                    minFreeMb = free;
                    minFreePath = s.getKey().toString();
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

    /** In how much of the time the disk was too slow for a run alone (DiskProbe.slowTotalMs); known after the end. */
    public int diskSlowPercent() {
        return diskSlowPercent;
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

    /** The line of text that tells of a full disk, or null. */
    static String diskFullLine(String text) {
        Matcher m = text == null ? null : DISK_FULL.matcher(text);
        if (m == null || !m.find()) {
            return null;
        }
        int end = text.indexOf('\n', m.end());
        return text.substring(Math.max(text.lastIndexOf('\n', m.start()) + 1, m.start() - 200),
            Math.min(end < 0 ? text.length() : end, m.end() + 100)).trim();
    }

    /** Why a case that met a full disk says nothing about the product, or null; lines: what diskFullLine found, or null. */
    static String diskFullFault(long diskFreeMinMb, String... lines) {
        for (String line : lines) {
            if (line != null && diskFreeMinMb >= 0 && diskFreeMinMb < (line.contains(REFUSED) ? REFUSED_ROOM_MB : ROOM_MB)) {
                return "the disk was full while the case ran: " + line + " (least free space seen " + diskFreeMinMb + " MB)";
            }
        }
        return null;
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
