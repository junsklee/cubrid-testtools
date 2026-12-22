package com.navercorp.cubridqa.builder.scheduler;

import java.util.Comparator;
import java.util.HashSet;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Two-tier ready queue for test scheduling with makespan optimization.
 *
 * <p>Separates tests into "mice" (short tests) and "elephants" (long/heavy tests)
 * based on predicted duration threshold and heavy classification. Tests are classified
 * as elephants if either:
 * <ul>
 *   <li>Duration exceeds the threshold (default 60s, configurable)</li>
 *   <li>Test is classified as HEAVY or EXTREME in its {@link TestProfile}</li>
 * </ul>
 * </p>
 *
 * <p>Mice are prioritized using a min-heap by predicted duration with aging boost
 * (shortest first). Elephants are prioritized using a max-heap by predicted duration
 * (longest first) to minimize overall makespan.</p>
 *
 * <p><b>Key Optimization:</b> Elephants use longest-job-first (LJF) scheduling to ensure
 * the critical path (longest and heaviest tests) starts early in parallel execution,
 * minimizing the time for all tests to complete.</p>
 *
 * <p>Thread-safety: Caller must synchronize access.</p>
 */
public class ReadyQueue {

    private static final long DEFAULT_MICE_THRESHOLD_MS = 20_000L;  // 20 seconds

    private final long miceThresholdMs;

    // Mice: Priority queue sorted by (predicted_duration - age_boost)
    private final PriorityQueue<TestInstance> miceQueue;

    // Elephants: Priority queue sorted by predicted duration (descending - longest first)
    private final PriorityQueue<TestInstance> elephantsQueue;

    // Every pending test (both queues) in LONGEST_FIRST order, kept in step with the queues so
    // longest-first selection neither copies nor sorts per pick. The arrival sequence breaks ties
    // between equal keys so no pending test is ever collapsed out of the set.
    private final java.util.IdentityHashMap<TestInstance, Long> arrival = new java.util.IdentityHashMap<>();
    private long nextArrival;
    private final java.util.TreeSet<TestInstance> byLength = new java.util.TreeSet<>(
        LONGEST_FIRST.thenComparingLong(t -> arrival.getOrDefault(t, Long.MAX_VALUE)));

    public ReadyQueue() {
        this(DEFAULT_MICE_THRESHOLD_MS);
    }

    public ReadyQueue(long miceThresholdMs) {
        this.miceThresholdMs = miceThresholdMs;

        // Mice comparator: sort by effective duration (predicted - age boost)
        this.miceQueue = new PriorityQueue<>(Comparator.comparingLong(this::effectiveDuration));
//        this.miceQueue = new PriorityQueue<>(Comparator.comparingLong(this::effectiveDuration).reversed());

        // Elephants comparator: sort by predicted duration (descending - longest first)
        this.elephantsQueue = new PriorityQueue<>(
            Comparator.comparingLong(TestInstance::getPredictedDurationMs).reversed()
        );
    }

    /**
     * Adds a test to the appropriate queue (mice or elephants).
     *
     * <p>A test goes to the elephants queue if either:
     * <ul>
     *   <li>Its predicted duration exceeds the threshold</li>
     *   <li>It is classified as HEAVY or EXTREME (regardless of duration)</li>
     * </ul>
     * All other tests go to the mice queue.</p>
     */
    public void offer(TestInstance test) {
        boolean isElephantByDuration = test.getPredictedDurationMs() > miceThresholdMs;
        boolean isElephantByHeavy = test.isHeavy();  // HEAVY or EXTREME
        
        if (isElephantByDuration || isElephantByHeavy) {
            elephantsQueue.offer(test);
        } else {
            miceQueue.offer(test);
        }
        if (!arrival.containsKey(test)) {
            arrival.put(test, nextArrival++);
            byLength.add(test);
        }
    }

    private TestInstance forget(TestInstance test) {
        if (test != null && arrival.containsKey(test)) {
            byLength.remove(test);
            arrival.remove(test);
        }
        return test;
    }

    /**
     * Returns the next mouse test (shortest predicted duration with aging),
     * or null if mice queue is empty.
     */
    public TestInstance pollMouse() {
        return forget(miceQueue.poll());
    }

    /**
     * Returns the next elephant test (longest predicted duration),
     * or null if elephants queue is empty.
     */
    public TestInstance pollElephant() {
        return forget(elephantsQueue.poll());
    }

    /**
     * Removes up to {@code limit} elephants in priority order (longest first). The caller must
     * offer back every test it does not assign.
     */
    public java.util.List<TestInstance> pollElephants(int limit) {
        return pollUpTo(elephantsQueue, limit);
    }

    /**
     * Removes up to {@code limit} mice in priority order (shortest first). The caller must offer
     * back every test it does not assign.
     */
    public java.util.List<TestInstance> pollMice(int limit) {
        return pollUpTo(miceQueue, limit);
    }

    /**
     * Longest-first selection over every pending test, mice and elephants alike: tries each in
     * LONGEST_FIRST order and removes and returns the first that {@code place} accepts. No lookahead
     * window, so a feasible test is never hidden behind any number of infeasible longer ones.
     */
    public <R> java.util.Optional<R> takeLongestFitting(java.util.function.Function<TestInstance, java.util.Optional<R>> place) {
        for (TestInstance t : byLength) {
            java.util.Optional<R> r = place.apply(t);
            if (r.isPresent()) {
                remove(t);
                return r;
            }
        }
        return java.util.Optional.empty();
    }

    /** Longest predicted duration first, then test key: a deterministic total order. */
    public static final Comparator<TestInstance> LONGEST_FIRST =
        Comparator.comparingLong(TestInstance::getPredictedDurationMs).reversed()
            .thenComparing(TestInstance::getTestKey);

    /** Removes and returns every pending test. */
    public java.util.List<TestInstance> drainAll() {
        java.util.List<TestInstance> all = new java.util.ArrayList<>(miceQueue);
        all.addAll(elephantsQueue);
        miceQueue.clear();
        elephantsQueue.clear();
        byLength.clear();
        arrival.clear();
        return all;
    }

    private java.util.List<TestInstance> pollUpTo(PriorityQueue<TestInstance> queue, int limit) {
        java.util.List<TestInstance> polled = new java.util.ArrayList<>();
        while (polled.size() < limit && !queue.isEmpty()) {
            polled.add(forget(queue.poll()));
        }
        return polled;
    }

    /**
     * Removes the given test from either queue.
     */
    public boolean remove(TestInstance test) {
        boolean removed = miceQueue.remove(test) || elephantsQueue.remove(test);
        if (removed) {
            forget(test);
        }
        return removed;
    }

    /**
     * Returns a snapshot view of all pending tests (across mice and elephants).
     */
    public Set<TestInstance> snapshot() {
        Set<TestInstance> all = new HashSet<>(miceQueue);
        all.addAll(elephantsQueue);
        return all;
    }

    /**
     * Returns true if both queues are empty.
     */
    public boolean isEmpty() {
        return miceQueue.isEmpty() && elephantsQueue.isEmpty();
    }

    /**
     * Returns true if the mice queue is empty.
     */
    public boolean isMiceEmpty() {
        return miceQueue.isEmpty();
    }

    /**
     * Returns true if the elephants queue is empty.
     */
    public boolean isElephantsEmpty() {
        return elephantsQueue.isEmpty();
    }

    /**
     * Returns the total number of pending tests.
     */
    public int size() {
        return miceQueue.size() + elephantsQueue.size();
    }

    /**
     * Returns the number of mice tests.
     */
    public int getMiceCount() {
        return miceQueue.size();
    }

    /**
     * Returns the number of elephant tests.
     */
    public int getElephantsCount() {
        return elephantsQueue.size();
    }

    /**
     * Returns the number of heavy tests (HEAVY or EXTREME) in the elephants queue.
     */
    public int getHeavyCount() {
        return (int) elephantsQueue.stream().filter(TestInstance::isHeavy).count();
    }

    /**
     * Returns the number of EXTREME tests in the elephants queue.
     */
    public int getExtremeCount() {
        return (int) elephantsQueue.stream().filter(TestInstance::isExtreme).count();
    }

    /**
     * Returns the configured threshold for mice/elephants classification.
     */
    public long getMiceThresholdMs() {
        return miceThresholdMs;
    }

    /**
     * Computes effective duration for mice queue ordering.
     * Applies age boost to reduce effective duration for long-waiting tests.
     */
    private long effectiveDuration(TestInstance test) {
        long waitSeconds = test.getWaitTimeSeconds();
        double ageCap = 300.0;  // 5 minutes cap
        double ageBoost = Math.min(1.0, waitSeconds / ageCap);

        // Reduce effective duration by up to 50% for aged tests
        double reduction = ageBoost * 0.5 * test.getPredictedDurationMs();
        return Math.max(0, test.getPredictedDurationMs() - (long) reduction);
    }

    @Override
    public String toString() {
        int heavy = getHeavyCount();
        int extreme = getExtremeCount();
        String heavyInfo = (heavy > 0) ? ", heavy=" + heavy + " (extreme=" + extreme + ")" : "";
        return "ReadyQueue{mice=" + miceQueue.size() + ", elephants=" + elephantsQueue.size() + heavyInfo + "}";
    }
}
