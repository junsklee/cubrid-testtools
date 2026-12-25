package com.navercorp.cubridqa.builder.qahome;

import java.util.EnumMap;
import java.util.Map;

/**
 * How long a run goes on without a case getting its result (infra_wait_minutes), and how long it waits
 * before the next request of a phase after one that brought nothing.
 *
 * <p>A request at the Builder may be silent for a good reason: it waits in the Builder's queue, or a case takes
 * an hour. So its time counts only once it turns out to be lost: the request ends, or a case comes back with
 * a system fault, before any result. Waiting in the queue has a limit of its own, {@link #QUEUE_LIMITS} times as long.
 *
 * <p>Each phase has its own count. Time in which nobody could run anything counts for both, but what a request
 * loses counts for its own phase only: the last cases of a suite may fill a disk again and again, and the failed
 * cases, which wait for them, still get their run alone. A result of either phase says that testers work: both
 * counts start again. The caller gives the time, in ms of a clock that only goes forward.
 */
public final class Patience {
    /** What the Builder is doing for the run. */
    public enum Builder {
        /** Nothing: no request, or it does not answer. */
        IDLE,
        /** Nothing, for the cases wait for a quiet disk: that has a limit of its own. */
        HELD,
        /** The request waits for others at the Builder. */
        QUEUED,
        RUNNING
    }

    /** A queue at the Builder that lets nothing in for this many times the limit (a day for two hours) is broken. */
    static final int QUEUE_LIMITS = 12;
    /** A fault takes at most this part of the limit, however long the case had run: so a long case gets its tries too. */
    static final int FAULT_PART = 4;

    private final long limitMs;
    private final long firstPauseMs;
    private final long maxPauseMs;
    private long last;
    private final Map<Judge.Phase, Long> lost = new EnumMap<>(Judge.Phase.class);
    private long running;
    private long queued;
    private final Map<Judge.Phase, Integer> inVain = new EnumMap<>(Judge.Phase.class);
    private final Map<Judge.Phase, Long> pauseUntil = new EnumMap<>(Judge.Phase.class);

    public Patience(long now, long limitMs, long firstPauseMs, long maxPauseMs) {
        this.last = now;
        this.limitMs = limitMs;
        this.firstPauseMs = firstPauseMs;
        this.maxPauseMs = maxPauseMs;
    }

    /** Time went by since the last call: how much. */
    public long passed(long now, Builder doing) {
        long ms = Math.max(0, now - last);
        last = now;
        if (doing == Builder.IDLE) {
            for (Judge.Phase phase : Judge.Phase.values()) lost.merge(phase, ms, Long::sum);
        } else if (doing == Builder.RUNNING) {
            running += ms;
        } else if (doing == Builder.QUEUED) {
            queued += ms;
        }
        return ms;
    }

    /** A case of this phase got its result. */
    public void result(Judge.Phase phase) {
        lost.clear();
        running = 0;
        queued = 0;
        inVain.remove(phase);
        pauseUntil.remove(phase);
    }

    /** A case of this phase came back with a system fault. */
    public void fault(Judge.Phase phase) {
        lose(phase, FAULT_PART);
    }

    /** A request ended, or was refused; gave: whether a case got its result from it. */
    public void ended(long now, Judge.Phase phase, boolean gave) {
        lose(phase, 2);   // so a second request gets its try
        if (!gave) vain(now, phase);
    }

    /** A request gave no result: the next one of its phase waits. */
    public void vain(long now, Judge.Phase phase) {
        inVain.merge(phase, 1, Integer::sum);
        pauseUntil.put(phase, now + pauseMs(phase));
    }

    private void lose(Judge.Phase phase, int part) {
        lost.merge(phase, Math.min(running, limitMs / part), Long::sum);
        running = 0;
    }

    private long pauseMs(Judge.Phase phase) {
        int n = inVain.getOrDefault(phase, 0);
        return n == 0 ? 0 : Math.min(maxPauseMs, firstPauseMs << Math.min(n - 1, 20));
    }

    /** Whether to wait before the next request of this phase. */
    public boolean pausing(long now, Judge.Phase phase) {
        return now < pauseUntil.getOrDefault(phase, 0L);
    }

    /** Whether requests of this phase brought nothing so often that the pause between them is the longest. */
    public boolean stuck(Judge.Phase phase) {
        return pauseMs(phase) >= maxPauseMs;
    }

    /** How long the request at the Builder has been running without any result. */
    public long silentMs() {
        return running;
    }

    /** The time without a result, as far as it counts for this phase. */
    public long lostMs(Judge.Phase phase) {
        long ms = lost.getOrDefault(phase, 0L);
        return ms >= limitMs ? ms : Math.max(ms, queued);
    }

    /** Whether the open cases of this phase are to be given up. */
    public boolean over(Judge.Phase phase) {
        return lost.getOrDefault(phase, 0L) >= limitMs || queued >= QUEUE_LIMITS * limitMs;
    }
}
