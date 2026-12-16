package com.navercorp.cubridqa.builder.concurrency;

import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One CUBRID compile at a time on this Builder, whichever request (or /build-single) asks.
 *
 * <p>Compiles share one workspace and one ccache, and a compile takes most of the host's CPU and
 * disk; two at once were slower than one after the other and lost the ccache hits. Requests now
 * run concurrently, so the compile is the part that stays one at a time: a request waits here for
 * its turn (first come, first served) while the others keep testing.
 *
 * <p>Listeners hear when a compile starts and ends: the tester slot limits shrink on testers that
 * share this host while a compile runs (see {@code TesterLimits}).
 */
public final class BuildGate {

    private static final Logger LOG = Logger.getLogger(BuildGate.class.getName());
    private static final BuildGate INSTANCE = new BuildGate();

    /** The Builder's gate (one per process). */
    public static BuildGate get() {
        return INSTANCE;
    }

    private final ReentrantLock lock = new ReentrantLock(true);
    private final AtomicInteger waiting = new AtomicInteger();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile String holder;
    private volatile long heldSinceMs;

    /** A held build slot; closing it lets the next compile start. Close it on the thread that took it. */
    public final class Permit implements AutoCloseable {
        private boolean closed;

        private Permit() {
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            boolean last = lock.getHoldCount() == 1;
            if (last) {
                holder = null;
                heldSinceMs = 0L;
            }
            lock.unlock();
            if (last) {
                fire();
            }
        }
    }

    /** For tests: a separate gate. */
    public BuildGate() {
    }

    /**
     * Waits for the build slot.
     *
     * @param who       what compiles (request ID and commit), for /status and the log
     * @param cancelled polled while waiting; when it turns true the wait ends without the slot
     * @param log       where "waiting for ..." is written once
     * @return the slot, or null when cancelled while waiting
     */
    public Permit acquire(String who, BooleanSupplier cancelled, Logger log) throws InterruptedException {
        Logger out = log != null ? log : LOG;
        waiting.incrementAndGet();
        boolean logged = false;
        try {
            while (!lock.tryLock(2, TimeUnit.SECONDS)) {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    return null;
                }
                if (!logged) {
                    out.info("Waiting for the build slot: " + holder + " is compiling (one compile at a time)");
                    logged = true;
                }
            }
        } finally {
            waiting.decrementAndGet();
        }
        boolean first = lock.getHoldCount() == 1;
        if (first) {
            holder = who;
            heldSinceMs = System.currentTimeMillis();
        }
        if (cancelled != null && cancelled.getAsBoolean()) {
            if (first) {
                holder = null;
                heldSinceMs = 0L;
            }
            lock.unlock();
            return null;
        }
        if (first) {
            if (logged) {
                out.info("Got the build slot for " + who);
            }
            fire();
        }
        return new Permit();
    }

    /** Whether a compile runs right now. */
    public boolean isBuilding() {
        return lock.isLocked();
    }

    /** Requests waiting for the slot. */
    public int getWaiting() {
        return waiting.get();
    }

    public String getHolder() {
        return holder;
    }

    /** Runs whenever a compile starts or ends (on the thread that started or ended it). */
    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    public JSONObject toJSON() {
        String who = holder;
        JSONObject json = new JSONObject()
            .put("building", isBuilding())
            .put("waiting", waiting.get());
        if (who != null) {
            json.put("holder", who).put("heldMs", Math.max(0L, System.currentTimeMillis() - heldSinceMs));
        }
        return json;
    }

    private void fire() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Build gate listener failed", e);
            }
        }
    }
}
