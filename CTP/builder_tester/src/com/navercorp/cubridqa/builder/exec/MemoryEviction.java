package com.navercorp.cubridqa.builder.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/**
 * Memory eviction of shell cases (switch {@code shell_evict_mem_avail_floor_mb}, 0 = off).
 *
 * <p>When the host's MemAvailable falls under the floor, the tester stops one running shell case
 * (its container is removed) instead of letting the host run out of memory, and later runs that
 * case again from the start in a new container. The rest of the request keeps running; the
 * stopped run's verdict and statistics are discarded.
 *
 * <p>Which case: among the running Docker shell containers that use at least
 * {@link #MIN_VICTIM_MB}, the one that frees the most memory per minute of work thrown away,
 * memory / max(1, minutes running). A burst of new cases that grow fast goes first; a large case
 * that has run for half an hour goes last. Never the only running case, never a case already
 * stopped {@code shell_evict_max_per_case} times, at most one every
 * {@code shell_evict_gap_seconds} (memory needs a few seconds to come back), except when
 * MemAvailable is under half the floor, or when, {@link #FALLING_AFTER_MS} or more after the last
 * stop, it is still lower than when that stop was made (the stop did not free enough: func45,
 * 16 December 21:20, fell from 4,200 to 3,951 MiB within the gap).
 *
 * <p>Running it again: the stopped case keeps its slot, so one case fewer runs, and waits until
 * MemAvailable is at least the resume level plus the case's memory (the larger of what it used
 * when stopped and its observed peak) plus a margin (10% of the resume level, at least 256 MiB),
 * and has been for {@link #ROOM_WINDOW_MS}: the lowest reading of that window counts, not one
 * sample (on func45 MemAvailable swings by 5 GiB within seconds; two large cases restarted on
 * single high readings and were back at 3.4 and 2.8 GiB two minutes later).
 * The resume level is the larger of this floor and {@code admission_mem_avail_floor_mb}. It also
 * starts when no other case runs in a container, or after {@code shell_evict_wait_max_minutes}.
 * Stopped cases restart one at a time, {@link #RESTART_SPACING_MS} apart. While the host stays
 * busy, a stopped case therefore waits until the load drops or the request's last cases run.
 *
 * <p>Restart first ({@code shell_evict_restart_first_after_seconds}, 0 = off): new cases take the
 * memory a stopped case waits for, so on func45 (M4, M5) 9 of 13-15 stopped cases ran again only
 * after the 30 minute wait, without room, and one of them was stopped again 46 s later and ended
 * the run 140 s after every other case. With the switch, once a stopped case has waited that long,
 * the tester admits no new case ({@link #holdsAdmission}) until it has started again; the room rule
 * above is unchanged. And a case that was already stopped is chosen again only when no case that
 * was never stopped can be (a case just started again scores high: it is new and large).
 *
 * <p>Pausing ({@code docker pause}) instead was rejected: a frozen container keeps all its
 * memory, so it frees nothing, and the case's timers (HA heartbeats, lock and wait timeouts) see
 * the frozen minutes on resume and can fail it.
 *
 * <p>Wiring: the tester calls {@link #begin} before a shell run and {@link #end} after it, on the
 * same thread; the Docker executor calls {@link #attach} on that thread once the container runs.
 * A run that never attaches (SQL, VM, keep-alive, a standard-executor fallback, stats off) is
 * never stopped.
 */
public final class MemoryEviction {
    private static final Logger LOG = Logger.getLogger(MemoryEviction.class.getName());

    /** A case using less than this is never stopped: it would not free enough to matter. */
    public static final double MIN_VICTIM_MB = 256;
    /** Two stopped cases do not restart closer together than this. */
    public static final long RESTART_SPACING_MS = 15_000;
    /** Room for a restart must have held this long (lowest MemAvailable reading of the window). */
    public static final long ROOM_WINDOW_MS = 60_000;
    /** After this long, a MemAvailable still under the last stop's reading lifts the gap. */
    public static final long FALLING_AFTER_MS = 3_000;

    private static volatile MemoryEviction active;
    private static final ThreadLocal<Run> CURRENT = new ThreadLocal<>();

    /** One shell run the tester has started; stoppable once its container is attached. */
    public static final class Run {
        private final MemoryEviction owner;
        private final String testKey;
        private final int priorEvictions;
        private volatile String container;
        private volatile DoubleSupplier memMb;
        private volatile long attachedMs = -1;
        private volatile boolean evicted;
        private volatile long evictedAtMs = -1;
        private volatile double memAtEvictMb = -1;
        private volatile long availAtEvictMb = -1;
        private volatile long runningAtEvictMs = -1;

        private Run(MemoryEviction owner, String testKey, int priorEvictions) {
            this.owner = owner;
            this.testKey = testKey;
            this.priorEvictions = priorEvictions;
        }

        double currentMemMb() {
            DoubleSupplier s = memMb;
            if (s == null) return -1;
            try {
                return s.getAsDouble();
            } catch (RuntimeException e) {
                return -1;
            }
        }

        boolean attached() { return container != null && memMb != null && attachedMs >= 0; }
        public String testKey() { return testKey; }
        public String container() { return container; }
        public int priorEvictions() { return priorEvictions; }
        public boolean evicted() { return evicted; }
        public long evictedAtMs() { return evictedAtMs; }
        /** The container's memory when it was stopped (MiB). */
        public double memAtEvictMb() { return memAtEvictMb; }
        /** MemAvailable when it was stopped (MiB). */
        public long availAtEvictMb() { return availAtEvictMb; }
        /** How long the container had run when it was stopped (ms). */
        public long runningAtEvictMs() { return runningAtEvictMs; }
    }

    private final long floorMb, resumeBaseMb, gapMs, waitMaxMs, waitPollMs;
    private final int maxPerCase;
    private final boolean logOnly;
    private final LongSupplier memAvailMb, clock;
    private final Consumer<String> killer;
    private final Set<Run> runs = ConcurrentHashMap.newKeySet();

    private long lastEvictMs = Long.MIN_VALUE / 2;
    private long lastRestartMs = Long.MIN_VALUE / 2;
    private long lastNoVictimLogMs = Long.MIN_VALUE / 2;
    private long evictions, logOnlyChoices, restarts, lastAvailMb = -1;
    private long lastEvictAvailMb = -1;
    /** Recent MemAvailable readings: {time ms, MiB}, oldest first, at most ROOM_WINDOW_MS old. */
    private final Deque<long[]> recentAvail = new ArrayDeque<>();
    private int waiting;
    /** Stopped cases waiting to run again (restart first). */
    private final Set<Run> waitingRuns = ConcurrentHashMap.newKeySet();
    private volatile long restartFirstAfterMs;
    private long holdStartMs = -1, holds, heldMs;
    private String holdCase;

    /**
     * @param floorMb      MemAvailable under which a case is stopped (MiB, &gt; 0)
     * @param resumeBaseMb resume level for stopped cases (MiB); raised to floorMb when lower
     * @param maxPerCase   how often one case may be stopped (at least 1)
     * @param gapMs        least time between two stops, except under half the floor
     * @param waitMaxMs    a stopped case starts again after this wait whatever the memory
     * @param waitPollMs   how often a stopped case looks again
     * @param logOnly      true: log the case that would be stopped, stop nothing
     * @param memAvailMb   MemAvailable in MiB, -1 when unknown
     * @param killer       removes a container by name
     * @param clock        milliseconds
     */
    public MemoryEviction(long floorMb, long resumeBaseMb, int maxPerCase, long gapMs, long waitMaxMs, long waitPollMs,
                          boolean logOnly, LongSupplier memAvailMb, Consumer<String> killer, LongSupplier clock) {
        if (floorMb <= 0) throw new IllegalArgumentException("shell_evict_mem_avail_floor_mb must be positive");
        if (maxPerCase < 1) throw new IllegalArgumentException("shell_evict_max_per_case must be at least 1");
        this.floorMb = floorMb;
        this.resumeBaseMb = Math.max(floorMb, resumeBaseMb);
        this.maxPerCase = maxPerCase;
        this.gapMs = Math.max(0, gapMs);
        this.waitMaxMs = Math.max(0, waitMaxMs);
        this.waitPollMs = Math.max(1, waitPollMs);
        this.logOnly = logOnly;
        this.memAvailMb = memAvailMb;
        this.killer = killer;
        this.clock = clock;
    }

    /**
     * Restart first: after this wait a stopped case goes before new cases (0 = off, the default).
     * See the class comment.
     */
    public void setRestartFirstAfterMs(long ms) {
        restartFirstAfterMs = Math.max(0, ms);
    }

    public long restartFirstAfterMs() { return restartFirstAfterMs; }

    /**
     * Restart first: true while a stopped case has waited at least the switch's time, so the
     * tester admits no new case (the stopped case keeps its own slot). Logs each hold.
     */
    public synchronized boolean holdsAdmission(int running, String testKey) {
        long after = restartFirstAfterMs;
        if (after <= 0 || logOnly) return false;
        long now = clock.getAsLong();
        Run starved = null;
        for (Run r : waitingRuns) {
            if (now - r.evictedAtMs >= after && (starved == null || r.evictedAtMs < starved.evictedAtMs)) starved = r;
        }
        if (starved != null && holdStartMs < 0) {
            holdStartMs = now;
            holds++;
            holdCase = starved.testKey;
            LOG.warning(String.format("[MemoryEviction] restart first: hold %d start: running %d, head %s waits for %s (stopped %.0f s ago)",
                holds, running, testKey, starved.testKey, (now - starved.evictedAtMs) / 1000.0));
        } else if (starved == null && holdStartMs >= 0) {
            long d = now - holdStartMs;
            heldMs += d;
            holdStartMs = -1;
            LOG.warning(String.format("[MemoryEviction] restart first: hold %d end after %.1f s (%s runs again): running %d, head %s",
                holds, d / 1000.0, holdCase, running, testKey));
        }
        return starved != null;
    }

    public synchronized long admissionHolds() { return holds; }
    public synchronized long admissionHeldMs() { return heldMs + (holdStartMs >= 0 ? clock.getAsLong() - holdStartMs : 0); }

    /** The tester's instance, or null when the switch is off. */
    public static MemoryEviction active() {
        return active;
    }

    public static void install(MemoryEviction eviction) {
        active = eviction;
    }

    /** Registers a shell run of the calling thread. Pair with {@link #end} in a finally block. */
    public Run begin(String testKey, int priorEvictions) {
        Run r = new Run(this, testKey, priorEvictions);
        runs.add(r);
        CURRENT.set(r);
        return r;
    }

    /** Ends the run; true when it was stopped by this class (its result must be discarded). */
    public synchronized boolean end(Run r) {
        runs.remove(r);
        if (CURRENT.get() == r) CURRENT.remove();
        return r.evicted;
    }

    /**
     * Called by the Docker executor once the run's container is started, on the thread that
     * called {@link #begin}; does nothing on any other thread.
     */
    public static void attach(String container, DoubleSupplier memMb) {
        Run r = CURRENT.get();
        if (r == null || container == null || container.isEmpty() || memMb == null) return;
        r.container = container;
        r.memMb = memMb;
        r.attachedMs = r.owner.clock.getAsLong();
    }

    /** Memory per minute of work lost; higher is stopped first. */
    static double score(double memMb, long runningMs) {
        return memMb / Math.max(1.0, runningMs / 60_000.0);
    }

    /**
     * One check: when MemAvailable is under the floor, stops the chosen case and returns it
     * (in log-only mode returns it without stopping it); otherwise null.
     */
    public Run check() {
        Run victim = null;
        String line;
        synchronized (this) {
            long avail = memAvailMb.getAsLong();
            long now = clock.getAsLong();
            noteAvail(now, avail);
            if (avail < 0 || avail >= floorMb) return null;
            boolean emergency = avail < floorMb / 2
                || (lastEvictAvailMb >= 0 && now - lastEvictMs >= FALLING_AFTER_MS && avail < lastEvictAvailMb);
            if (now - lastEvictMs < gapMs && !emergency) return null;
            List<Run> live = new ArrayList<>();
            for (Run r : runs) {
                if (r.attached() && !r.evicted) live.add(r);
            }
            if (live.size() < 2) return null;   // never the only running case
            double best = -1, victimMem = -1;
            boolean fewerStopsFirst = restartFirstAfterMs > 0;
            for (Run r : live) {
                if (r.priorEvictions >= maxPerCase) continue;
                double mem = r.currentMemMb();
                if (mem < MIN_VICTIM_MB) continue;
                long running = now - r.attachedMs;
                double s = score(mem, running);
                boolean pick;
                if (victim == null) pick = true;
                else if (fewerStopsFirst && r.priorEvictions != victim.priorEvictions) pick = r.priorEvictions < victim.priorEvictions;
                else pick = s > best || (s == best && r.attachedMs > victim.attachedMs);
                if (pick) {
                    best = s;
                    victim = r;
                    victimMem = mem;
                }
            }
            if (victim == null) {
                if (now - lastNoVictimLogMs >= 60_000) {
                    lastNoVictimLogMs = now;
                    LOG.warning("[MemoryEviction] MemAvailable " + avail + " MiB < floor " + floorMb + " MiB, " + live.size()
                        + " cases running, but none can be stopped (each under " + (long) MIN_VICTIM_MB
                        + " MiB or already stopped " + maxPerCase + " times)");
                }
                return null;
            }
            lastEvictMs = now;
            lastEvictAvailMb = avail;
            long running = now - victim.attachedMs;
            line = String.format("MemAvailable %d MiB < floor %d MiB, %d cases running: %s %s (container %s, %.0f MiB, running %.0f s; stop %d of at most %d for this case)",
                avail, floorMb, live.size(), logOnly ? "would stop (log only)" : "stopping", victim.testKey, victim.container,
                victimMem, running / 1000.0, victim.priorEvictions + 1, maxPerCase);
            if (logOnly) {
                logOnlyChoices++;
            } else {
                victim.evicted = true;
                victim.evictedAtMs = now;
                victim.memAtEvictMb = victimMem;
                victim.availAtEvictMb = avail;
                victim.runningAtEvictMs = running;
                evictions++;
            }
        }
        LOG.warning("[MemoryEviction] " + line);
        if (!logOnly) {
            killer.accept(victim.container);
        }
        return victim;
    }

    /**
     * Whether a stopped case may start again now; null when it must wait, else the reason.
     * Records the restart when it returns a reason.
     */
    public synchronized String mayRestart(double needMb, long evictedAtMs) {
        long now = clock.getAsLong();
        if (now - lastRestartMs < RESTART_SPACING_MS) return null;
        long avail = memAvailMb.getAsLong();
        noteAvail(now, avail);
        long low = lowestRecentAvail();
        long want = resumeBaseMb + (long) Math.ceil(Math.max(0, needMb)) + Math.max(256, resumeBaseMb / 10);
        String reason = null;
        if (avail >= 0 && low >= want) {
            reason = "MemAvailable " + avail + " MiB, lowest " + low + " MiB in " + ROOM_WINDOW_MS / 1000 + " s >= " + want + " MiB";
        } else if (noOtherContainerRuns()) {
            reason = "no other case runs in a container";
        } else if (now - evictedAtMs >= waitMaxMs) {
            reason = "waited " + (now - evictedAtMs) / 1000 + " s (the most a stopped case waits)";
        }
        if (reason != null) {
            lastRestartMs = now;
            restarts++;
        }
        return reason;
    }

    /** Records a reading (the monitor reads every second) and drops readings older than the window. */
    private void noteAvail(long now, long avail) {
        lastAvailMb = avail;
        if (avail < 0) return;
        recentAvail.addLast(new long[] {now, avail});
        while (!recentAvail.isEmpty() && now - recentAvail.peekFirst()[0] > ROOM_WINDOW_MS) recentAvail.removeFirst();
    }

    /** Lowest reading of the window; the window starts with the first reading, so a fresh start counts. */
    private long lowestRecentAvail() {
        long low = Long.MAX_VALUE;
        for (long[] r : recentAvail) low = Math.min(low, r[1]);
        return low == Long.MAX_VALUE ? -1 : low;
    }

    private boolean noOtherContainerRuns() {
        for (Run r : runs) {
            if (r.attached() && !r.evicted) return false;
        }
        return true;
    }

    /**
     * Blocks a stopped case until it may start again (see the class comment). Returns the reason,
     * or null when cancelled says stop waiting.
     */
    public String awaitRestart(Run stopped, double needMb, BooleanSupplier cancelled) throws InterruptedException {
        synchronized (this) {
            waiting++;
            waitingRuns.add(stopped);
        }
        try {
            while (true) {
                if (cancelled != null && cancelled.getAsBoolean()) return null;
                String reason = mayRestart(needMb, stopped.evictedAtMs);
                if (reason != null) return reason;
                Thread.sleep(waitPollMs);
            }
        } finally {
            synchronized (this) {
                waiting--;
                waitingRuns.remove(stopped);
            }
        }
    }

    /** Starts the daemon thread that checks every pollMs. */
    public Thread startMonitor(long pollMs) {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(pollMs);
                    check();
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    LOG.warning("[MemoryEviction] check failed: " + e);
                }
            }
        }, "memory-eviction");
        t.setDaemon(true);
        t.start();
        return t;
    }

    public long floorMb() { return floorMb; }
    public long resumeBaseMb() { return resumeBaseMb; }
    public int maxPerCase() { return maxPerCase; }
    public boolean logOnly() { return logOnly; }
    public synchronized long evictions() { return evictions; }
    public synchronized long logOnlyChoices() { return logOnlyChoices; }
    public synchronized long restarts() { return restarts; }
    public synchronized int waiting() { return waiting; }
    public synchronized long lastAvailMb() { return lastAvailMb; }

    /** MemAvailable from /proc/meminfo in MiB, -1 when unreadable. */
    public static long systemMemAvailMb() {
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/meminfo"))) {
                if (line.startsWith("MemAvailable:")) {
                    String[] f = line.trim().split("\\s+");
                    return Long.parseLong(f[1]) / 1024;
                }
            }
        } catch (IOException | RuntimeException e) {
            // unknown
        }
        return -1;
    }
}
