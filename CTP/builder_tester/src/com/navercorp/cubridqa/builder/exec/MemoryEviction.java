package com.navercorp.cubridqa.builder.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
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
 * <p>The check waits for nothing: neither for Docker nor for the disk nor for a log file. The stop (the killer,
 * {@code docker kill} on a tester) and every log line run on threads of their own, and what a case holds comes from
 * the kernel's files where its executor gives them ({@link CgroupMemory}), for {@code docker stats} stands still while
 * Docker waits for the disk. On busy storage a {@code docker rm -f} inside the check held it for 6 to 115 s, and three
 * full runs on func45 ran out of memory meanwhile (17 and 18 December: fullN3c, fullP3pinRF, fullC28late).
 *
 * <p>Memory that comes back in a moment: what the cases stopped before still hold counts as free, or a slow stop
 * would let the rules below stop another case every 3 s (7 of 8 cases in 19 s, review of 22 December). It counts as
 * long as they really hold it, not until {@code docker kill} returns: that waits until Docker has unmounted the
 * container, which writes out the whole file system, long after the processes and their memory are gone. After
 * {@link #STOP_PENDING_MAX_MS} it counts no longer, and with MemAvailable under a quarter of the floor another case
 * goes every {@link #FALLING_AFTER_MS} whatever the others still hold.
 *
 * <p>Pages that wait to be written count as available for the kernel, but on a slow disk nobody gets them soon (5.5 GB
 * on func45, 25 December, 02:00). MemAvailable without them must stay above half the floor.
 *
 * <p>Pausing ({@code docker pause}) instead was rejected: a frozen container keeps all its
 * memory, so it frees nothing, and the case's timers (HA heartbeats, lock and wait timeouts) see
 * the frozen minutes on resume and can fail it.
 *
 * <p>Wiring: the tester calls {@link #begin} before a shell run and {@link #end} after it, on the
 * same thread; the Docker executor calls {@link #attach} on that thread once the container runs.
 * A run that never attaches (SQL, VM, keep-alive, a standard-executor fallback, a plain shell run
 * with the statistics off) is never stopped.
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
    /** What a stopped case still holds after this long no longer counts as free. */
    public static final long STOP_PENDING_MAX_MS = 30_000;
    /** The same where what it holds is not known: a stop normally needs less. */
    public static final long STOP_USUAL_MS = 5_000;
    /** A stopped case that holds less than this has given its memory back. */
    static final double GONE_MB = 32;
    /** A stop that takes longer than this is logged with its time. */
    public static final long STOP_SLOW_MS = 5_000;

    private static volatile MemoryEviction active;
    private static final ThreadLocal<Run> CURRENT = new ThreadLocal<>();

    /** One shell run the tester has started; stoppable once its container is attached. */
    public static final class Run {
        private final MemoryEviction owner;
        private final String testKey;
        private final int priorEvictions;
        private volatile String container;
        private volatile DoubleSupplier memMb;
        private volatile DoubleSupplier heldMb;
        private volatile Runnable endAll;
        private volatile boolean stopEnded;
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

        double currentMemMb() { return ask(memMb); }
        /** What the container holds now (MiB), 0 when it is gone, -1 when nobody knows. */
        double heldMb() { return ask(heldMb); }

        private static double ask(DoubleSupplier s) {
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
    private final Executor stopRunner;
    /** Stopped cases that may still hold memory. */
    private final Map<Run, Long> holding = new LinkedHashMap<>();
    private int stopsUnderWay;
    private long stopsEnded, slowStops, longestStopMs, longestFreeMs;
    private long lastCheckMs = -1, longestCheckGapMs, lastUnwrittenMb;
    private volatile LongSupplier unwrittenMb = () -> 0;
    private volatile boolean quiet;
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
        this(floorMb, resumeBaseMb, maxPerCase, gapMs, waitMaxMs, waitPollMs, logOnly, memAvailMb, killer, clock, Runnable::run);
    }

    /**
     * As above; stopRunner runs each stop (the killer) and each log line. A tester gives one that does it on a
     * thread of its own ({@link #ownThread}); the other constructor does it in the check.
     */
    public MemoryEviction(long floorMb, long resumeBaseMb, int maxPerCase, long gapMs, long waitMaxMs, long waitPollMs,
                          boolean logOnly, LongSupplier memAvailMb, Consumer<String> killer, LongSupplier clock,
                          Executor stopRunner) {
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
        this.stopRunner = stopRunner;
    }

    /** Runs each task on a new daemon thread of this name (stops are few: one every few seconds at most). */
    public static Executor ownThread(String name) {
        return task -> {
            Thread t = new Thread(task, name);
            t.setDaemon(true);
            t.start();
        };
    }

    /** Pages that wait to be written, in MiB (see the class comment); without it none do. */
    public void setUnwrittenMb(LongSupplier mb) {
        unwrittenMb = mb;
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
    public boolean holdsAdmission(int running, String testKey) {
        long after = restartFirstAfterMs;
        if (after <= 0 || logOnly) return false;
        Run starved = null;
        String line = null;
        synchronized (this) {
            long now = clock.getAsLong();
            for (Run r : waitingRuns) {
                if (now - r.evictedAtMs >= after && (starved == null || r.evictedAtMs < starved.evictedAtMs)) starved = r;
            }
            if (starved != null && holdStartMs < 0) {
                holdStartMs = now;
                holds++;
                holdCase = starved.testKey;
                line = String.format("restart first: hold %d start: running %d, head %s waits for %s (stopped %.0f s ago)",
                    holds, running, testKey, starved.testKey, (now - starved.evictedAtMs) / 1000.0);
            } else if (starved == null && holdStartMs >= 0) {
                long d = now - holdStartMs;
                heldMs += d;
                holdStartMs = -1;
                line = String.format("restart first: hold %d end after %.1f s (%s runs again): running %d, head %s",
                    holds, d / 1000.0, holdCase, running, testKey);
            }
        }
        if (line != null) say(line);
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
        Long since = holding.remove(r);   // its container is gone, or the housekeeping's business
        double held = since == null ? -1 : r.heldMb();
        if (held >= 0 && held < GONE_MB) longestFreeMs = Math.max(longestFreeMs, clock.getAsLong() - since);
        if (CURRENT.get() == r) CURRENT.remove();
        return r.evicted;
    }

    /**
     * Called by the Docker executor once the run's container is started, on the thread that
     * called {@link #begin}; does nothing on any other thread.
     */
    public static void attach(String container, DoubleSupplier memMb) {
        attach(container, memMb, null, null);
    }

    /**
     * As above. The first two are asked by the check, so they must answer at once.
     *
     * @param memMb  what a stop would free (MiB); negative while the case must not be stopped, or when it is not known
     * @param heldMb what the container holds, also after the stop: 0 once it is gone, negative when not known; or null
     * @param endAll ends the container's processes without Docker, which may first wait for the disk; or null. A stop begins
     *               with it, and the killer comes next in any case
     */
    public static void attach(String container, DoubleSupplier memMb, DoubleSupplier heldMb, Runnable endAll) {
        Run r = CURRENT.get();
        if (r == null || container == null || container.isEmpty() || memMb == null) return;
        r.container = container;
        r.heldMb = heldMb;
        r.endAll = endAll;
        r.memMb = memMb;
        r.attachedMs = r.owner.clock.getAsLong();
    }

    /** Memory per minute of work lost; higher is stopped first. */
    static double score(double memMb, long runningMs) {
        return memMb / Math.max(1.0, runningMs / 60_000.0);
    }

    /**
     * One check: when memory is short, stops the chosen case and returns it (in log-only mode returns it without
     * stopping it); otherwise null. See the class comment for the rules.
     */
    public Run check() {
        Run victim = null;
        String line = null;
        synchronized (this) {
            long now = clock.getAsLong();
            if (lastCheckMs >= 0) longestCheckGapMs = Math.max(longestCheckGapMs, now - lastCheckMs);
            lastCheckMs = now;
            long avail = memAvailMb.getAsLong();
            noteAvail(now, avail);
            long freeing = stillHeldMb(now);
            if (avail < 0) return null;
            long seen = avail + freeing;
            long unwritten = lastUnwrittenMb = Math.max(0, unwrittenMb.getAsLong());
            boolean critical = avail < floorMb / 4;
            if (seen >= floorMb && seen - unwritten >= floorMb / 2 && !critical) return null;
            boolean emergency = seen < floorMb / 2
                || (now - lastEvictMs >= FALLING_AFTER_MS && (critical || (lastEvictAvailMb >= 0 && seen < lastEvictAvailMb)));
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
            String state = String.format("MemAvailable %d MiB%s%s, floor %d MiB, %d cases running", avail,
                freeing > 0 ? " + " + freeing + " MiB that stopped cases still hold" : "",
                seen >= floorMb && !critical ? ", of it " + unwritten + " MiB not yet written to the disk" : "", floorMb, live.size());
            if (victim == null) {
                if (now - lastNoVictimLogMs < 60_000) return null;
                lastNoVictimLogMs = now;
                line = state + ", but none can be stopped (each under " + (long) MIN_VICTIM_MB + " MiB, over already, or stopped "
                    + maxPerCase + " times before)";
            } else {
                lastEvictMs = now;
                lastEvictAvailMb = seen;
                long running = now - victim.attachedMs;
                line = String.format("%s: %s %s (container %s, %.0f MiB, running %.0f s; stop %d of at most %d for this case)", state,
                    logOnly ? "would stop (log only)" : "stopping", victim.testKey, victim.container,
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
                    stopsUnderWay++;
                    holding.put(victim, now);
                }
            }
        }
        if (victim != null && !logOnly) {
            Run stopped = victim;
            aside(() -> stop(stopped));
        }
        say(line);
        return victim;
    }

    /** Runs it beside the check; in it when there is no thread to be had. */
    private void aside(Runnable task) {
        try {
            stopRunner.execute(task);
        } catch (RuntimeException | OutOfMemoryError e) {
            task.run();
        }
    }

    private void say(String line) {
        aside(() -> {
            if (!quiet) LOG.warning("[MemoryEviction] " + line);
        });
    }

    /** Runs the killer for a stopped case and records when the stop has ended. */
    private void stop(Run r) {
        String failed = null;
        try {
            try {
                if (r.endAll != null) r.endAll.run();
            } finally {
                killer.accept(r.container);
            }
        } catch (Throwable e) {   // an Error too: the stop is over for the check
            failed = e.toString();
        }
        long took;
        synchronized (this) {
            took = clock.getAsLong() - r.evictedAtMs;
            r.stopEnded = true;
            stopsUnderWay--;
            stopsEnded++;
            longestStopMs = Math.max(longestStopMs, took);
            if (took > STOP_SLOW_MS) slowStops++;
        }
        if (failed != null || took > STOP_SLOW_MS) {
            LOG.warning(String.format("[MemoryEviction] the stop of %s (container %s) took %.1f s%s", r.testKey, r.container,
                took / 1000.0, failed == null ? "" : " and failed: " + failed));
        }
    }

    /** MiB that the cases stopped before still hold, and that will be free in a moment. */
    private long stillHeldMb(long now) {
        double mb = 0;
        for (Iterator<Map.Entry<Run, Long>> i = holding.entrySet().iterator(); i.hasNext();) {
            Map.Entry<Run, Long> e = i.next();
            Run r = e.getKey();
            long since = now - e.getValue();
            double held = r.heldMb();
            if (held >= 0 && held < GONE_MB) {
                longestFreeMs = Math.max(longestFreeMs, since);
                i.remove();
            } else if (held < 0 && (r.stopEnded || since > STOP_USUAL_MS)) {
                i.remove();
            } else if (since <= STOP_PENDING_MAX_MS) {
                mb += held >= 0 ? held : Math.max(0, r.memAtEvictMb);
            }
        }
        return (long) mb;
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

    /**
     * Stops a made-up case once, so that everything a stop needs is loaded: the first real one comes when memory is
     * short, and reading a class from a busy disk could take it longer than the memory lasts.
     */
    static void rehearse() {
        MemoryEviction e = new MemoryEviction(1024, 1024, 1, 0, 0, 1, false, () -> 100, c -> { }, System::currentTimeMillis, ownThread("memory-eviction-rehearsal"));
        e.quiet = true;
        e.setUnwrittenMb(() -> 0);
        List<Run> made = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Run r = new Run(e, "rehearsal", 0);
            r.container = "none";
            r.memMb = () -> 1024;
            r.heldMb = new CgroupMemory()::heldMb;
            r.attachedMs = 0;
            e.runs.add(r);
            made.add(r);
        }
        e.check();
        e.check();
        for (Run r : made) e.end(r);
    }

    /** Starts the daemon thread that checks every pollMs. */
    public Thread startMonitor(long pollMs) {
        rehearse();
        synchronized (this) {
            lastCheckMs = clock.getAsLong();
        }
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(pollMs);
                    check();
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    try {
                        say("check failed: " + e);
                    } catch (Throwable again) {
                        // no memory for the line either: the next check counts
                    }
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
    /** Stops made and not yet ended. */
    public synchronized int stopsUnderWay() { return stopsUnderWay; }
    /** Stops that have ended. */
    public synchronized long stopsEnded() { return stopsEnded; }
    /** Stops that took longer than STOP_SLOW_MS. */
    public synchronized long slowStops() { return slowStops; }
    /** The longest stop so far (ms), until docker kill returned. */
    public synchronized long longestStopMs() { return longestStopMs; }
    /** The longest time until a stopped case had given its memory back (ms), where that is known. */
    public synchronized long longestFreeMs() { return longestFreeMs; }
    /** Pages that waited to be written to the disk at the last check (MiB). */
    public synchronized long lastUnwrittenMb() { return lastUnwrittenMb; }
    /** The longest time between two checks (ms), and since the last one: much more than a second means that something held them up. */
    public synchronized long longestCheckGapMs() {
        return lastCheckMs < 0 ? 0 : Math.max(longestCheckGapMs, clock.getAsLong() - lastCheckMs);
    }

    /** MemAvailable from /proc/meminfo in MiB, -1 when unreadable. */
    public static long systemMemAvailMb() {
        return meminfoMb("MemAvailable:");
    }

    /** Pages of files that wait to be written or are being written, in MiB; 0 when unreadable. */
    public static long systemUnwrittenMb() {
        return Math.max(0, meminfoMb("Dirty:", "Writeback:"));
    }

    /** The sum of these lines of /proc/meminfo in MiB, -1 when one cannot be read. */
    private static long meminfoMb(String... keys) {
        long kb = 0;
        int found = 0;
        try {
            for (String line : Files.readAllLines(Paths.get(System.getProperty("bt.proc.root", "/proc"), "meminfo"))) {
                for (String key : keys) {
                    if (line.startsWith(key)) {
                        kb += Long.parseLong(line.trim().split("\\s+")[1]);
                        found++;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return -1;
        }
        return found == keys.length ? kb / 1024 : -1;
    }
}
