package com.navercorp.cubridqa.builder.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One request's smart-scheduling dispatch loop: its scheduler picks which of its tests goes to
 * which tester (by the tests' profiles, as before); the shared {@link SlotArbiter} decides when the
 * request may place, so tester capacity is shared fairly with the other requests running.
 */
public final class SmartDispatch {

    /** Runs one assigned test to its end (blocking) and records its result. */
    public interface Runner {
        void run(Assignment assignment) throws Exception;
    }

    /** Tests no tester could take for the stall timeout. */
    public interface Unplaced {
        void report(List<TestInstance> tests, String reason);
    }

    /** What the loop did. */
    public static final class Result {
        public final int assigned;
        public final int unplaced;

        Result(int assigned, int unplaced) {
            this.assigned = assigned;
            this.unplaced = unplaced;
        }
    }

    private final String requestId;
    private final List<String> nodes;
    private final SchedulerService scheduler;
    private final SlotArbiter arbiter;
    private final int threads;
    private final long stallTimeoutMs;
    private final long miceThresholdMs;
    private final BooleanSupplier cancelled;
    private final Logger log;
    private final java.util.function.Consumer<SlotArbiter.Lease> releaser;

    /**
     * @param nodes           the request's testers ("host:port")
     * @param threads         most tests of this request in flight at once (its share can be no larger)
     * @param stallTimeoutMs  how long nothing may fit while none of the request's testers runs
     *                        anything before the remaining tests are reported unplaced
     * @param miceThresholdMs tests predicted longer count as elephants on their node (load penalty)
     */
    public SmartDispatch(String requestId, List<String> nodes, SchedulerService scheduler, SlotArbiter arbiter,
                         int threads, long stallTimeoutMs, long miceThresholdMs, BooleanSupplier cancelled, Logger log) {
        this(requestId, nodes, scheduler, arbiter, threads, stallTimeoutMs, miceThresholdMs, cancelled, log, null);
    }

    /**
     * @param releaser gives a slot back when its test is over (default: at once); the Builder holds
     *                 a cancelled request's slots until its testers were told to stop its tests
     */
    public SmartDispatch(String requestId, List<String> nodes, SchedulerService scheduler, SlotArbiter arbiter,
                         int threads, long stallTimeoutMs, long miceThresholdMs, BooleanSupplier cancelled, Logger log,
                         java.util.function.Consumer<SlotArbiter.Lease> releaser) {
        this.releaser = releaser != null ? releaser : SlotArbiter.Lease::release;
        this.requestId = requestId;
        this.nodes = new ArrayList<>(nodes);
        this.scheduler = scheduler;
        this.arbiter = arbiter;
        this.threads = Math.max(1, threads);
        this.stallTimeoutMs = stallTimeoutMs;
        this.miceThresholdMs = miceThresholdMs;
        this.cancelled = cancelled != null ? cancelled : () -> false;
        this.log = log != null ? log : Logger.getLogger(SmartDispatch.class.getName());
    }

    /**
     * Places every pending test of the scheduler and waits for all of them to end.
     *
     * @param heavyCandidates how many of the request's tests are heavy (they keep testers at their
     *                        heavy limit until placed)
     */
    public Result run(int heavyCandidates, int total, Runner runner, Unplaced unplaced) {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> inflight = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger running = new AtomicInteger();
        AtomicInteger heavyAssigned = new AtomicInteger();
        // Slots taken and not yet released: a test cancelled before it started never releases its own
        java.util.Set<SlotArbiter.Lease> taken = java.util.concurrent.ConcurrentHashMap.newKeySet();
        int assigned = 0;
        int unplacedCount = 0;
        long idleSinceMs = -1L;
        scheduler.setGroupCap(threads);
        String groups = scheduler.describeGroups();
        if (groups != null) {
            log.info("[Smart Scheduling] " + groups);
        }
        try {
            while (scheduler.hasPending()) {
                if (cancelled.getAsBoolean()) {
                    log.warning("Cancellation requested; stopping scheduler loop");
                    break;
                }
                arbiter.setHeavyBacklog(requestId, heavyAssigned.get() < heavyCandidates);
                // Our own in-flight tests bound what we may hold (threads), whatever the fair share
                if (running.get() >= threads) {
                    sleepQuietly(200L);
                    continue;
                }
                SlotArbiter.Turn turn;
                try {
                    turn = arbiter.awaitTurn(requestId, nodes, cancelled, 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                Optional<Assignment> assignment = Optional.empty();
                if (turn != null) {
                    try {
                        assignment = scheduler.assignNext();
                    } catch (RuntimeException | Error e) {
                        turn.pass();
                        throw e;
                    }
                    if (!assignment.isPresent()) {
                        turn.pass();
                    }
                }
                if (!assignment.isPresent()) {
                    // Stalled only when nothing of ours runs and the testers are idle as far as this
                    // Builder knows: busy testers (other requests' tests included) will free up, and
                    // a tester held back for a while (a compile on its host, a VM kept for another
                    // request) will take tests again.
                    if (running.get() > 0 || arbiter.inflight(nodes) > 0 || arbiter.anyHeldBack(nodes, requestId)) {
                        idleSinceMs = -1L;
                    } else if (idleSinceMs < 0) {
                        idleSinceMs = System.currentTimeMillis();
                    } else if (System.currentTimeMillis() - idleSinceMs > stallTimeoutMs) {
                        List<TestInstance> left = scheduler.drainPending();
                        String reason = String.format(
                            "Not run: no tester could take this test for %d minutes (testers %s unavailable, or the test needs more resources than any of them has)",
                            TimeUnit.MILLISECONDS.toMinutes(stallTimeoutMs), nodes);
                        log.severe("[Smart Scheduling] " + left.size() + " test(s) could not be placed; " + reason);
                        unplaced.report(left, reason);
                        unplacedCount += left.size();
                        break;
                    }
                    continue;
                }
                idleSinceMs = -1L;
                Assignment a = assignment.get();
                if (a.getTest().isHeavy()) {
                    heavyAssigned.incrementAndGet();
                }
                boolean elephant = a.getTest().getPredictedDurationMs() > miceThresholdMs;
                SlotArbiter.Lease lease;
                try {
                    lease = turn.place(a.getTargetNodeId(), elephant);
                } catch (IllegalStateException reclaimed) {
                    // The turn was taken back (held too long): the test goes back to the queue
                    log.warning("[Smart Scheduling] Placement turn lost; " + a.getTestKey() + " goes back to the queue");
                    scheduler.offer(Collections.singletonList(a.getTest()));
                    continue;
                }
                taken.add(lease);
                assigned++;
                log.info(String.format("[Smart Scheduling] Assignment %d/%d: %s", assigned, total, a));
                running.incrementAndGet();
                try {
                    inflight.add(pool.submit(() -> {
                        try {
                            runner.run(a);
                        } catch (Exception e) {
                            log.log(Level.WARNING, "[Smart Scheduling] Test execution error", e);
                        } finally {
                            scheduler.finished(a.getTest());
                            running.decrementAndGet();
                            taken.remove(lease);
                            releaser.accept(lease);
                        }
                    }));
                } catch (RuntimeException rejected) {
                    scheduler.finished(a.getTest());
                    running.decrementAndGet();
                    taken.remove(lease);
                    releaser.accept(lease);
                    throw rejected;
                }
            }
        } finally {
            arbiter.setHeavyBacklog(requestId, false);
            if (cancelled.getAsBoolean()) {
                pool.shutdownNow();
            } else {
                pool.shutdown();
            }
            List<Future<?>> copy;
            synchronized (inflight) {
                copy = new ArrayList<>(inflight);
            }
            for (Future<?> f : copy) {
                while (true) {
                    if (cancelled.getAsBoolean()) {
                        f.cancel(true);
                        break;
                    }
                    try {
                        f.get(1, TimeUnit.SECONDS);
                        break;
                    } catch (TimeoutException e) {
                        // poll until done or cancelled
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception e) {
                        log.log(Level.WARNING, "[Smart Scheduling] Test task interrupted", e);
                        break;
                    }
                }
            }
        }
        // Tests cancelled before they started (or still running when the loop gave up on them on a
        // cancel) leave their slots here: give them back
        for (SlotArbiter.Lease lease : taken) {
            releaser.accept(lease);
        }
        return new Result(assigned, unplacedCount);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
