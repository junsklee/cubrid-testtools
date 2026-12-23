package com.navercorp.cubridqa.builder.qahome;

import java.util.EnumMap;
import java.util.Map;

/**
 * How long a run goes on without a case getting its result (infra_wait_minutes), and how long it waits
 * before the next request of a phase after one that brought nothing.
 *
 * <p>A request at the Builder may be silent for a good reason: it waits in the Builder's queue, or a case takes
 * an hour. So its time counts only once it turns out to be lost: the request ends, or a case comes back with
 * a system fault, before any result. The caller gives the time, in ms of a clock that only goes forward.
 */
public final class Patience {
    /** What the Builder is doing for the run. */
    public enum Builder {
        /** Nothing: no request, or it does not answer. */
        IDLE,
        /** The request waits for others at the Builder. */
        QUEUED,
        RUNNING
    }

    private final long limitMs;
    private final long firstPauseMs;
    private final long maxPauseMs;
    private long last;
    private long lost;
    private long running;
    private final Map<Judge.Phase, Integer> inVain = new EnumMap<>(Judge.Phase.class);
    private final Map<Judge.Phase, Long> pauseUntil = new EnumMap<>(Judge.Phase.class);

    public Patience(long now, long limitMs, long firstPauseMs, long maxPauseMs) {
        this.last = now;
        this.limitMs = limitMs;
        this.firstPauseMs = firstPauseMs;
        this.maxPauseMs = maxPauseMs;
    }

    /** Time went by since the last call. */
    public void passed(long now, Builder doing) {
        long ms = Math.max(0, now - last);
        last = now;
        if (doing == Builder.IDLE) {
            lost += ms;
        } else if (doing == Builder.RUNNING) {
            running += ms;
        }
    }

    /** A case of this phase got its result. */
    public void result(Judge.Phase phase) {
        lost = 0;
        running = 0;
        inVain.remove(phase);
        pauseUntil.remove(phase);
    }

    /** A case came back with a system fault. */
    public void fault() {
        lose();
    }

    /** A request ended, or was refused; gave: whether a case got its result from it. */
    public void ended(long now, Judge.Phase phase, boolean gave) {
        lose();
        if (!gave) {
            int n = inVain.merge(phase, 1, Integer::sum);
            pauseUntil.put(phase, now + Math.min(maxPauseMs, firstPauseMs << Math.min(n - 1, 20)));
        }
    }

    /** One request takes at most half of the patience, so a second one gets its try. */
    private void lose() {
        lost += Math.min(running, limitMs / 2);
        running = 0;
    }

    /** Whether to wait before the next request of this phase. */
    public boolean pausing(long now, Judge.Phase phase) {
        return now < pauseUntil.getOrDefault(phase, 0L);
    }

    /** How long the request at the Builder has been running without any result. */
    public long silentMs() {
        return running;
    }

    /** The time without a result, as far as it counts. */
    public long lostMs() {
        return lost;
    }

    public boolean over() {
        return lost >= limitMs;
    }
}
