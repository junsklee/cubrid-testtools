package com.navercorp.cubridqa.builder.scheduler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tester slots shared between the requests one Builder runs side by side
 * (request_slot_sharing=fair; off by default).
 *
 * Without it each request schedules for itself. A suite refills a slot in the instant one of its
 * own tests returns, while a request that arrived later sees a free slot only in a /health
 * snapshot taken every few seconds, which is almost never: measured locally, a 5-second request
 * submitted beside a 48-case suite on 2 slots waited 6.5 minutes for its first slot.
 *
 * With it, a request that already holds its share (slots / requests that have work, at least 1)
 * leaves a freed slot alone while another request with tests waiting holds less than its share,
 * and every returned test wakes the schedulers of the other requests.
 */
public final class RequestSlotShare {

    private static final class Entry {
        final Semaphore wake;
        final AtomicInteger inflight = new AtomicInteger();
        volatile boolean pending = true;

        Entry(Semaphore wake) {
            this.wake = wake;
        }
    }

    private final Map<String, Entry> active = new ConcurrentHashMap<>();

    /** The requests of this JVM's Builder. */
    public static final RequestSlotShare SHARED = new RequestSlotShare();

    /** A request starts scheduling; wake is released when another request's test returns. */
    public void join(String requestId, Semaphore wake) {
        active.put(requestId, new Entry(wake));
    }

    public void leave(String requestId) {
        active.remove(requestId);
    }

    /** The request has (no) tests left that are not dispatched yet. */
    public void setPending(String requestId, boolean pending) {
        Entry e = active.get(requestId);
        if (e != null) {
            e.pending = pending;
        }
    }

    public void dispatched(String requestId) {
        Entry e = active.get(requestId);
        if (e != null) {
            e.inflight.incrementAndGet();
        }
    }

    /** A test of this request returned: its slot is free, the other requests are woken. */
    public void returned(String requestId) {
        Entry own = active.get(requestId);
        if (own != null) {
            own.inflight.decrementAndGet();
        }
        for (Map.Entry<String, Entry> other : active.entrySet()) {
            if (!other.getKey().equals(requestId)) {
                other.getValue().wake.release();
            }
        }
    }

    /**
     * True if another request has tests running: the testers are busy, not unavailable, so a
     * request that waits with nothing of its own running is not stalled.
     */
    public boolean othersRunning(String requestId) {
        for (Map.Entry<String, Entry> other : active.entrySet()) {
            if (!other.getKey().equals(requestId) && other.getValue().inflight.get() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * True if this request should leave a free slot to another one: it holds at least its share
     * and a request with tests waiting holds less than its share.
     */
    public boolean shouldYield(String requestId, int totalSlots) {
        Entry own = active.get(requestId);
        if (own == null) {
            return false;
        }
        int withWork = 0;
        for (Entry e : active.values()) {
            if (e.pending || e.inflight.get() > 0) {
                withWork++;
            }
        }
        if (withWork < 2) {
            return false;
        }
        int share = Math.max(1, totalSlots / withWork);
        if (own.inflight.get() < share) {
            return false;
        }
        for (Map.Entry<String, Entry> other : active.entrySet()) {
            Entry e = other.getValue();
            if (!other.getKey().equals(requestId) && e.pending && e.inflight.get() < share) {
                return true;
            }
        }
        return false;
    }
}
