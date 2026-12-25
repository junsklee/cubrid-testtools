package com.navercorp.cubridqa.builder.tester;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Opt-in admission pause while the host is short of memory (GHA safety item 2). The queue head
 * waits, it is not cancelled, while any configured limit is crossed: MemAvailable under
 * {@code admission_mem_avail_floor_mb}, the shell scratch RAM device over
 * {@code admission_ram_device_max_pct} of its memory limit, the work directory's file system
 * under {@code admission_disk_free_min_gb} free, SwapFree under {@code admission_swap_free_min_mb}.
 * Every limit is 0 (off) by default; with all of them 0 the gate is not created. It resumes when
 * every reading is back past its limit by the hysteresis (memory and swap: 10% of the limit, at
 * least 256 MiB; device: 5 points; disk: 10%, at least 1 GiB).
 *
 * Below {@code admission_host_floor} running tests (default 1) it never holds, so a paused
 * tester always has a case running: the Builder's stall rule (nothing in flight for N minutes)
 * cannot fire, and the tester's own wait ends with the running cases. With
 * {@code admission_host_log_only=true} the gate logs the pauses it would make and never holds.
 * An unreadable value counts as not crossed.
 */
public final class HostPressure {
    private static final Logger LOG = Logger.getLogger(HostPressure.class.getName());

    /** One set of readings; -1 = unknown. */
    public static final class Reading {
        public final long memAvailMb, swapFreeMb, diskFreeMb;
        public final int ramDevicePct;
        public Reading(long memAvailMb, long swapFreeMb, int ramDevicePct, long diskFreeMb) {
            this.memAvailMb = memAvailMb; this.swapFreeMb = swapFreeMb;
            this.ramDevicePct = ramDevicePct; this.diskFreeMb = diskFreeMb;
        }
        @Override
        public String toString() {
            return String.format("MemAvailable %d MiB, SwapFree %d MiB, RAM device %d%%, disk free %d MiB",
                memAvailMb, swapFreeMb, ramDevicePct, diskFreeMb);
        }
    }

    private final long memFloorMb, swapFloorMb, diskFloorMb;
    private final int devicePct, floor;
    private final boolean logOnly;
    private final Supplier<Reading> source;
    private final LongSupplier clock;

    private long pauseStartMs = -1;
    private String pauseReason;
    private long pauses, pausedMs;
    private Reading last;

    public HostPressure(long memFloorMb, int devicePct, long diskFloorGb, long swapFloorMb, int floor, boolean logOnly,
                        Supplier<Reading> source, LongSupplier clock) {
        if (floor < 1) throw new IllegalArgumentException("admission_host_floor must be at least 1");
        if (memFloorMb < 0 || devicePct < 0 || devicePct > 100 || diskFloorGb < 0 || swapFloorMb < 0) {
            throw new IllegalArgumentException("admission host limits must be 0 (off) or positive; device percent at most 100");
        }
        this.memFloorMb = memFloorMb; this.devicePct = devicePct; this.diskFloorMb = diskFloorGb * 1024;
        this.swapFloorMb = swapFloorMb; this.floor = floor; this.logOnly = logOnly;
        this.source = source; this.clock = clock;
    }

    /** True when at least one limit is set. */
    /**
     * A warning when a MemAvailable floor (MiB) is over half of this host's memory, else null. The floors are
     * absolute, so a value tuned on a larger host leaves a smaller one paused nearly all the time: it then runs
     * one case at a time, with nothing else to show why.
     */
    public static String floorTooHigh(String key, long floorMb, long memTotalMb) {
        if (floorMb <= 0 || memTotalMb <= 0 || floorMb * 2 <= memTotalMb) return null;
        return String.format("%s=%d MiB is %d%% of this host's %d MiB of memory: the tester will rarely run more than one case at"
            + " a time. Set it for this host (func45: 11264 of 31884 MiB for admission, 7168 for eviction)",
            key, floorMb, floorMb * 100 / memTotalMb, memTotalMb);
    }

    /** MemTotal of this host in MiB, or -1 when unreadable. */
    public static long memTotalMb() {
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/meminfo"))) {
                if (line.startsWith("MemTotal:")) return kbToMb(line);
            }
        } catch (IOException | RuntimeException e) {
            // unknown
        }
        return -1;
    }

    public static boolean anyLimit(long memFloorMb, int devicePct, long diskFloorGb, long swapFloorMb) {
        return memFloorMb > 0 || devicePct > 0 || diskFloorGb > 0 || swapFloorMb > 0;
    }

    private static long margin(long limit, long min) {
        return Math.max(min, limit / 10);
    }

    /** The crossed limits, empty when none; resuming=true applies the hysteresis. */
    List<String> crossed(Reading r, boolean resuming) {
        List<String> out = new ArrayList<>();
        if (r == null) return out;
        if (memFloorMb > 0 && r.memAvailMb >= 0
                && r.memAvailMb < memFloorMb + (resuming ? margin(memFloorMb, 256) : 0)) {
            out.add("MemAvailable " + r.memAvailMb + " MiB < " + memFloorMb + " MiB");
        }
        if (swapFloorMb > 0 && r.swapFreeMb >= 0
                && r.swapFreeMb < swapFloorMb + (resuming ? margin(swapFloorMb, 256) : 0)) {
            out.add("SwapFree " + r.swapFreeMb + " MiB < " + swapFloorMb + " MiB");
        }
        if (devicePct > 0 && r.ramDevicePct >= 0
                && r.ramDevicePct >= devicePct - (resuming ? 5 : 0)) {
            out.add("RAM device " + r.ramDevicePct + "% >= " + devicePct + "%");
        }
        if (diskFloorMb > 0 && r.diskFreeMb >= 0
                && r.diskFreeMb < diskFloorMb + (resuming ? margin(diskFloorMb, 1024) : 0)) {
            out.add("disk free " + r.diskFreeMb + " MiB < " + diskFloorMb + " MiB");
        }
        return out;
    }

    /** Whether the queue head must wait. Never below the floor of running tests. */
    public boolean holds(int running, String testKey) {
        // The reading comes before the lock: it asks the file system for its free space, and /health needs the lock
        return holds(running, testKey, running >= floor ? source.get() : null);
    }

    private synchronized boolean holds(int running, String testKey, Reading r) {
        long now = clock.getAsLong();
        String reason = null;
        if (r != null) {
            last = r;
            List<String> c = crossed(r, pauseStartMs >= 0);
            if (!c.isEmpty()) reason = String.join(", ", c);
        }
        String mode = logOnly ? " (log only: admitting)" : "";
        if (reason != null && pauseStartMs < 0) {
            pauseStartMs = now; pauseReason = reason; pauses++;
            LOG.warning("[HostPressure] pause " + pauses + " start" + mode + ": running " + running + ", head " + testKey
                + ": " + reason + " [" + last + "]");
        } else if (reason == null && pauseStartMs >= 0) {
            long d = now - pauseStartMs;
            pausedMs += d;
            LOG.warning(String.format("[HostPressure] pause %d end after %.1f s%s (%s): running %d, head %s [%s]",
                pauses, d / 1000.0, mode, pauseReason, running, testKey, last));
            pauseStartMs = -1;
        }
        return reason != null && !logOnly;
    }

    public synchronized long pauses() { return pauses; }
    public synchronized long pausedMs() { return pausedMs + (pauseStartMs >= 0 ? clock.getAsLong() - pauseStartMs : 0); }
    public synchronized boolean paused() { return pauseStartMs >= 0; }
    public synchronized Reading lastReading() { return last; }
    public int floor() { return floor; }
    public boolean logOnly() { return logOnly; }

    /** Readings from /proc/meminfo, the RAM device's mm_stat line, and the work directory's file system. */
    public static Supplier<Reading> system(Supplier<String> ramDeviceMmStat, String workDir) {
        return () -> {
            long avail = -1, swap = -1;
            try {
                for (String line : Files.readAllLines(Paths.get("/proc/meminfo"))) {
                    if (line.startsWith("MemAvailable:")) avail = kbToMb(line);
                    else if (line.startsWith("SwapFree:")) swap = kbToMb(line);
                }
            } catch (IOException | RuntimeException e) {
                // unknown
            }
            int pct = -1;
            try {
                String mm = ramDeviceMmStat == null ? null : ramDeviceMmStat.get();
                pct = com.navercorp.cubridqa.builder.exec.ShellScratch.percentUsed(mm);
            } catch (RuntimeException e) {
                // unknown
            }
            long disk = -1;
            if (workDir != null && !workDir.isEmpty()) {
                try {
                    Path p = Paths.get(workDir);
                    disk = Files.getFileStore(p).getUsableSpace() / (1024 * 1024);
                } catch (IOException | RuntimeException e) {
                    // unknown
                }
            }
            return new Reading(avail, swap, pct, disk);
        };
    }

    static long kbToMb(String meminfoLine) {
        String[] f = meminfoLine.trim().split("\\s+");
        return Long.parseLong(f[1]) / 1024;
    }
}
