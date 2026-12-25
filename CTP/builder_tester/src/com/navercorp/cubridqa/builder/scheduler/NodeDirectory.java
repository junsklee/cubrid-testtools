package com.navercorp.cubridqa.builder.scheduler;

import com.navercorp.cubridqa.builder.BuilderConfig;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiPredicate;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Maintains a directory of tester nodes by polling /health endpoints.
 *
 * <p>Runs a background thread that periodically polls each configured tester,
 * updates the cluster state map, and expires stale entries. Provides methods
 * to query healthy nodes and filter by resource availability.</p>
 *
 * <p>Thread-safe for concurrent reads/updates.</p>
 */
public class NodeDirectory {

    private static final Logger logger = Logger.getLogger(NodeDirectory.class.getName());
    private static final long DEFAULT_POLL_INTERVAL_SECONDS = 5;
    private static final long DEFAULT_STALE_THRESHOLD_SECONDS = 30;

    // "host:port" of the testers polled. One directory serves every request of the Builder: nodes
    // join while a request uses them (useNodes) and stop being polled when none does.
    private final List<String> testerNodes;
    private final Map<String, Integer> nodeRefs = new HashMap<>();
    private final List<Runnable> pollListeners = new CopyOnWriteArrayList<>();
    private volatile boolean started;
    private final long pollIntervalSeconds;
    private final long staleThresholdSeconds;
    private final BuilderConfig config;  // Optional config for margins/weights (null for tests)

    private final ConcurrentHashMap<String, NodeSnapshot> nodeMap;
    // When each snapshot arrived, by the Builder's clock (testers' clocks may be skewed)
    private final ConcurrentHashMap<String, Long> receivedAtMillis = new ConcurrentHashMap<>();
    // Tests assigned to each node, newest last; those newer than the node's last snapshot (minus a
    // grace period for the tester to admit them) are not in its usage figures yet.
    private final ConcurrentHashMap<String, Deque<Dispatch>> recentDispatches = new ConcurrentHashMap<>();
    private static final long DISPATCH_GRACE_MS = 10_000L;
    // scheduling_slot_accounting=exact: this Builder's own tests in flight per node (incremented on
    // dispatch, decremented when the tester's response returns), returned tests not yet reflected
    // in a snapshot, and when each node's last snapshot was requested.
    private final ConcurrentHashMap<String, AtomicInteger> ownInflight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Dispatch>> recentCompletions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> requestedAtMillis = new ConcurrentHashMap<>();
    private static final long EXACT_DISPATCH_GRACE_MS = 1_000L;
    private volatile boolean exactAccounting;

    private static final class Dispatch {
        final long atMillis;
        final double cpuPct;
        final double memMb;

        Dispatch(long atMillis, double cpuPct, double memMb) {
            this.atMillis = atMillis;
            this.cpuPct = cpuPct;
            this.memMb = memMb;
        }
    }
    private final ScheduledExecutorService pollScheduler;

    public NodeDirectory(List<String> testerNodes) {
        this(testerNodes, DEFAULT_POLL_INTERVAL_SECONDS, DEFAULT_STALE_THRESHOLD_SECONDS, null);
    }

    public NodeDirectory(List<String> testerNodes, long pollIntervalSeconds, long staleThresholdSeconds) {
        this(testerNodes, pollIntervalSeconds, staleThresholdSeconds, null);
    }

    public NodeDirectory(List<String> testerNodes, long pollIntervalSeconds, long staleThresholdSeconds, BuilderConfig config) {
        this.testerNodes = new CopyOnWriteArrayList<>(testerNodes);
        this.pollIntervalSeconds = pollIntervalSeconds;
        this.staleThresholdSeconds = staleThresholdSeconds;
        this.config = config;
        this.exactAccounting = config != null && config.isExactSlotAccounting();
        this.nodeMap = new ConcurrentHashMap<>();
        this.pollScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "NodeDirectory-Poller");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Starts the background polling thread.
     */
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        pollScheduler.scheduleAtFixedRate(
                this::pollAllNodes,
                0,  // initial delay
                pollIntervalSeconds,
                TimeUnit.SECONDS
        );
        logger.info("NodeDirectory started, polling " + testerNodes.size() + " nodes every " + pollIntervalSeconds + "s");
    }

    /**
     * Synchronously poll all nodes once. Useful when we need fresh snapshots before scheduling.
     */
    public void pollNow() {
        pollAllNodes();
    }

    /**
     * Stops the background polling thread.
     */
    /**
     * Starts polling nodes for a request (they stay polled until every request that asked for them
     * called {@link #releaseNodes}).
     */
    public synchronized void useNodes(Collection<String> nodes) {
        for (String node : nodes) {
            int refs = nodeRefs.getOrDefault(node, 0);
            nodeRefs.put(node, refs + 1);
            if (!testerNodes.contains(node)) {
                testerNodes.add(node);
            }
        }
    }

    /** A request no longer uses nodes; a node no request uses is no longer polled. */
    public synchronized void releaseNodes(Collection<String> nodes) {
        for (String node : nodes) {
            int refs = nodeRefs.getOrDefault(node, 0) - 1;
            if (refs > 0) {
                nodeRefs.put(node, refs);
            } else {
                nodeRefs.remove(node);
                testerNodes.remove(node);
            }
        }
    }

    /** Nodes polled now. */
    public List<String> getPolledNodes() {
        return new ArrayList<>(testerNodes);
    }

    /** Runs after every poll round (the slot arbiter re-checks who can place). */
    public void addPollListener(Runnable listener) {
        pollListeners.add(listener);
    }

    /**
     * This directory as one request sees it: only its nodes, and only nodes that may take a test
     * now by admits (a free slot in the Builder's ledger, the compile and affinity rules), which then
     * decides free slots instead of the snapshots. Snapshots, polling and the dispatch accounting of
     * resources stay shared, so a dispatch of one request counts against the node for all of them.
     */
    public NodeDirectory view(Collection<String> nodes, BiPredicate<String, TestInstance> admits) {
        return new View(this, nodes, admits);
    }

    public void stop() {
        pollScheduler.shutdown();
        try {
            if (!pollScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                pollScheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            pollScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        logger.info("NodeDirectory stopped");
    }

    /**
     * Manually updates a node snapshot (for push-based heartbeats).
     */
    public void updateSnapshot(String nodeId, NodeSnapshot snapshot) {
        nodeMap.put(nodeId, snapshot);
        // Injected snapshots (tests, pull mode) are aged by their own timestamp
        receivedAtMillis.put(nodeId, snapshot.getTimestamp().toEpochMilli());
    }

    /**
     * Records that a test was just assigned to a node. Until a snapshot taken after the tester
     * admitted it arrives, its demand is subtracted from the node's free capacity, so one /health
     * snapshot cannot be filled many times over between polls.
     */
    public void recordDispatch(String nodeId, TestInstance test) {
        ownInflight.computeIfAbsent(nodeId, k -> new AtomicInteger()).incrementAndGet();
        recentDispatches.computeIfAbsent(nodeId, k -> new ConcurrentLinkedDeque<>())
            .addLast(new Dispatch(System.currentTimeMillis(), test.getPredictedCpuPct(), test.getPredictedMemMb()));
    }

    /**
     * A test this Builder dispatched to the node has returned (passed, failed or errored). The tester
     * releases its slot and reservation before it responds, so with exact accounting the slot and
     * the test's predicted CPU/memory are free from now until a snapshot requested later arrives.
     */
    public void recordCompletion(String nodeId, TestInstance test) {
        recordCompletion(nodeId, test, true);
    }

    /**
     * As {@link #recordCompletion(String, TestInstance)}; {@code released} is false when the tester
     * never answered (transport error, cancellation): the test may still run there, so no completion
     * credit is given and the tester's own snapshot stays authoritative for its slot and reservation.
     */
    public void recordCompletion(String nodeId, TestInstance test, boolean released) {
        AtomicInteger n = ownInflight.get(nodeId);
        if (n != null) {
            n.updateAndGet(v -> Math.max(0, v - 1));
        }
        if (exactAccounting && released) {
            recentCompletions.computeIfAbsent(nodeId, k -> new ConcurrentLinkedDeque<>())
                .addLast(new Dispatch(System.currentTimeMillis(), test.getPredictedCpuPct(), test.getPredictedMemMb()));
        }
    }

    /** For tests and diagnostics; normally set from scheduling_slot_accounting. */
    public void setExactAccounting(boolean exactAccounting) {
        this.exactAccounting = exactAccounting;
    }

    public boolean isExactAccounting() {
        return exactAccounting;
    }

    /** Snapshot injection for tests, with the time the snapshot was requested. */
    public void updateSnapshot(String nodeId, NodeSnapshot snapshot, long requestedAt) {
        updateSnapshot(nodeId, snapshot);
        requestedAtMillis.put(nodeId, requestedAt);
    }

    /** Dispatches not yet reflected in the node's latest snapshot: {count, cpuPct, memMb}. */
    private double[] pendingDispatches(String nodeId) {
        Deque<Dispatch> dispatches = recentDispatches.get(nodeId);
        if (dispatches == null) {
            return new double[] {0, 0, 0};
        }
        long reflectedBefore = exactAccounting
            ? requestedAtMillis.getOrDefault(nodeId, 0L) - EXACT_DISPATCH_GRACE_MS
            : receivedAtMillis.getOrDefault(nodeId, 0L) - DISPATCH_GRACE_MS;
        while (!dispatches.isEmpty() && dispatches.peekFirst().atMillis < reflectedBefore) {
            dispatches.pollFirst();
        }
        double count = 0, cpu = 0, mem = 0;
        for (Dispatch d : dispatches) {
            count++;
            cpu += Math.max(0, d.cpuPct);
            mem += Math.max(0, d.memMb);
        }
        if (exactAccounting) {
            // Returned tests the snapshot still shows: credit their slot and reservation.
            Deque<Dispatch> done = recentCompletions.get(nodeId);
            if (done != null) {
                long requested = requestedAtMillis.getOrDefault(nodeId, 0L);
                while (!done.isEmpty() && done.peekFirst().atMillis < requested) {
                    done.pollFirst();
                }
                for (Dispatch d : done) {
                    count--;
                    cpu -= Math.max(0, d.cpuPct);
                    mem -= Math.max(0, d.memMb);
                }
            }
        }
        return new double[] {count, cpu, mem};
    }

    /**
     * Returns the current snapshot for a node, or null if not present/stale.
     */
    public NodeSnapshot getSnapshot(String nodeId) {
        NodeSnapshot snapshot = nodeMap.get(nodeId);
        if (snapshot == null) {
            return null;
        }
        if (isStale(snapshot)) {
            nodeMap.remove(nodeId);
            return null;
        }
        return snapshot;
    }

    /**
     * Returns all healthy (non-stale, non-degraded) nodes.
     */
    public List<NodeSnapshot> getHealthyNodes() {
        return nodeMap.values().stream()
                .filter(this::isHealthy)
                .collect(Collectors.toList());
    }

    /** The current snapshot of one of them, or null. */
    public NodeSnapshot getHealthyNode(String nodeId) {
        NodeSnapshot snapshot = nodeMap.get(nodeId);
        return snapshot != null && isHealthy(snapshot) ? snapshot : null;
    }

    private boolean isHealthy(NodeSnapshot s) {
        return !isStale(s) && "healthy".equalsIgnoreCase(s.getStatus()) && !s.isDegraded() && !s.isDiskPressure();
    }

    /**
     * Returns nodes eligible to run a test (has concurrency AND resource headroom).
     */
    public List<NodeSnapshot> getEligibleNodes(TestInstance test) {
        return getEligibleNodes(test, true);
    }

    /**
     * @param checkConcurrency whether to take free slots from the snapshot (its free slots minus the
     *        dispatches since). A request's {@link #view} leaves that to the Builder's slot ledger,
     *        which counts every test in flight exactly: the snapshot's count already holds the tests
     *        a tester admitted in the 10 s grace, so counting them as pending too left free slots
     *        unused for up to a poll interval plus 10 s after each burst of dispatches.
     */
    List<NodeSnapshot> getEligibleNodes(TestInstance test, boolean checkConcurrency) {
        List<NodeSnapshot> eligible = new ArrayList<>();
        for (NodeSnapshot s : getHealthyNodes()) {
            double[] pending = pendingDispatches(s.getNodeId());
            boolean idle = test.takesIdleNode() && s.getRunningTests() == 0 && pending[0] == 0;
            if ((!checkConcurrency || freeSlots(s, pending) > 0)
                    && (idle || hasResourceHeadroom(s, test, pending[1], pending[2]))) {
                eligible.add(s);
            }
        }
        return eligible;
    }

    private double freeSlots(NodeSnapshot s, double[] pending) {
        double free = s.getAvailableConcurrency() - pending[0];
        if (exactAccounting) {
            // Credits may lift the snapshot's count, never above the node's limit less this
            // Builder's own tests in flight (some may still wait in the tester's queue).
            AtomicInteger own = ownInflight.get(s.getNodeId());
            free = Math.min(s.getMaxConcurrentTests() - s.getRunningTests() - pending[0],
                s.getMaxConcurrentTests() - (own == null ? 0 : own.get()));
        }
        return free;
    }

    /**
     * True if some healthy node has a free slot, whatever the test: when false no test is eligible,
     * so a scheduler may skip scanning its queue.
     */
    public boolean anyFreeSlot() {
        for (NodeSnapshot s : getHealthyNodes()) {
            if (freeSlots(s, pendingDispatches(s.getNodeId())) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if a node has sufficient resource headroom for a test.
     * Uses dimension-specific and confidence-aware safety margins to prevent oversubscription.
     *
     * CRITICAL FIX: Always applies resource gating, even for unknown predictions (confidence=0).
     * Unknown tests are conservatively estimated rather than bypassing checks entirely.
     *
     * @param node the node to check
     * @param test the test instance with predicted resource demands
     * @return true if node has enough free resources
     */
    boolean hasResourceHeadroom(NodeSnapshot node, TestInstance test) {
        return hasResourceHeadroom(node, test, 0.0, 0.0);
    }

    /** @param pendingCpuPct, pendingMemMb demand dispatched to the node but not yet in its snapshot */
    boolean hasResourceHeadroom(NodeSnapshot node, TestInstance test, double pendingCpuPct, double pendingMemMb) {
        // Use config if available, otherwise fall back to hardcoded production-safe defaults
        final double baseCpu = config != null ? config.getSchedulingMarginCpuBase() : 0.10;
        final double baseMem = config != null ? config.getSchedulingMarginMemBase() : 0.20;
        final double baseIoRead = config != null ? config.getSchedulingMarginIoReadBase() : 0.35;
        final double baseIoWrite = config != null ? config.getSchedulingMarginIoWriteBase() : 0.35;
        final double baseNet = config != null ? config.getSchedulingMarginNetBase() : 0.25;
        final double baseIops = config != null ? config.getSchedulingMarginIopsBase() : 0.25;
        final double k = config != null ? config.getSchedulingMarginConfidenceFactor() : 0.50;
        final double ioSafetyHeadroom = config != null ? config.getIoSafetyHeadroomRatio() : 0.15;

        // Use scalar confidence for all dimensions
        // Note: TestInstance only has scalar confidence. Per-dimension confidence
        // is available in PredictedDemand (tester-side) but not yet in TestInstance (builder-side).
        final double conf = Math.max(0.0, Math.min(1.0, test.getConfidence()));

        // Compute dimension-specific margins with confidence scaling
        double mCpu = baseCpu + k * (1.0 - conf);
        double mMem = baseMem + k * (1.0 - conf);
        double mIoRead = baseIoRead + k * (1.0 - conf);
        double mIoWrite = baseIoWrite + k * (1.0 - conf);
        double mNet = baseNet + k * (1.0 - conf);
        double mIops = baseIops + k * (1.0 - conf);

        // Compute required resources with margin
        // IMPORTANT: Memory floor is 100MB in BYTES (104857600), not MB
        double requiredCpu = test.getPredictedCpuPct() * (1.0 + mCpu);
        double requiredMem = test.getPredictedMemMb() + Math.max(test.getPredictedMemMb() * mMem, 100.0); // +100MB floor
        double requiredIoRead = test.getPredictedIoReadMbPerSec() * (1.0 + mIoRead);
        double requiredIoWrite = test.getPredictedIoWriteMbPerSec() * (1.0 + mIoWrite);
        // IOPS: honor only if explicitly enabled and prediction present
        boolean enforceIops = config != null && config.useIopsPredictions()
                && test.getPredictedIops() > 0 && node.getIops() > 0;
        double requiredIops = enforceIops ? test.getPredictedIops() * (1.0 + mIops) : 0.0;
        // Clamp unrealistic IOPS ask to a fraction of node capacity to avoid rejecting all nodes
        if (enforceIops) {
            requiredIops = Math.min(requiredIops, node.getIops() * 0.9);
        }
        double requiredNet = test.getPredictedNetMbPerSec() * (1.0 + mNet);

        // Get free capacity (accounting for safety headroom)
        double freeIoRead = node.getFreeIoReadMbPerSec();
        double freeIoWrite = node.getFreeIoWriteMbPerSec();
        long keepFreeRead = (long) (node.getIoReadCapacityBytesPerSec() * ioSafetyHeadroom) / (1024 * 1024);
        long keepFreeWrite = (long) (node.getIoWriteCapacityBytesPerSec() * ioSafetyHeadroom) / (1024 * 1024);

        // Check headroom across all dimensions
        // I/O-first: Enforce per-direction headroom; also honor global IO keep-free
        // TEMPORARY: Skip IOPS check entirely until predictions are calibrated (node capacity too low)
        // Skip network checks if node reports 0 capacity (not yet implemented/measured)
        boolean hasHeadroom = node.getFreeCpuPct() - pendingCpuPct >= requiredCpu
                && node.getFreeMemMb() - pendingMemMb >= requiredMem
                && (requiredIoRead <= 0 || (freeIoRead - keepFreeRead >= requiredIoRead))
                && (requiredIoWrite <= 0 || (freeIoWrite - keepFreeWrite >= requiredIoWrite))
                && (!enforceIops || node.getFreeIops() >= requiredIops)
                && (node.getNetMbPerSec() <= 0 || node.getFreeNetMbPerSec() >= requiredNet);

        if (!hasHeadroom) {
            logger.fine(String.format(
                    "Node %s lacks headroom for test %s (conf=%.2f, margins: cpu=%.0f%% mem=%.0f%% io_r=%.0f%% io_w=%.0f%%): " +
                            "CPU %.1f < %.1f, Mem %.0f < %.0f, IO_R %.1f < %.1f (keep_free=%.0f), IO_W %.1f < %.1f (keep_free=%.0f), IOPS %s< %.0f, Net %.1f < %.1f",
                    node.getNodeId(), test.getTestKey(),
                    conf,
                    mCpu * 100, mMem * 100, mIoRead * 100, mIoWrite * 100,
                    node.getFreeCpuPct(), requiredCpu,
                    node.getFreeMemMb(), requiredMem,
                    freeIoRead, requiredIoRead, (double) keepFreeRead,
                    freeIoWrite, requiredIoWrite, (double) keepFreeWrite,
                    enforceIops ? node.getFreeIops() : -1.0, requiredIops,
                    node.getFreeNetMbPerSec(), requiredNet));
        }

        return hasHeadroom;
    }

    /**
     * Returns the number of tracked nodes (including stale).
     */
    public int getNodeCount() {
        return nodeMap.size();
    }

    /**
     * Polls all configured tester nodes and updates snapshots.
     */
    private void pollAllNodes() {
        for (String nodeAddr : testerNodes) {
            try {
                long requested = System.currentTimeMillis();
                NodeSnapshot snapshot = pollNode(nodeAddr);
                if (snapshot != null) {
                    requestedAtMillis.put(nodeAddr, requested);
                    // Keyed by the polled address (what the Builder reaches the tester on), not the
                    // tester's self-reported nodeId, which may be a container address, 127.0.1.1,
                    // or the same for several testers.
                    nodeMap.put(nodeAddr, snapshot);
                    receivedAtMillis.put(nodeAddr, System.currentTimeMillis());
                }
            } catch (Exception e) {
                logger.warning("Failed to poll node " + nodeAddr + ": " + e.getMessage());
            }
        }

        // Remove stale entries
        nodeMap.values().removeIf(this::isStale);
        for (Runnable listener : pollListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                logger.warning("Poll listener failed: " + e.getMessage());
            }
        }
    }

    /**
     * Polls a single node's /health endpoint.
     */
    private NodeSnapshot pollNode(String nodeAddr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + nodeAddr + "/health");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);  // 5 seconds
            conn.setReadTimeout(5000);

            int responseCode = conn.getResponseCode();
            if (responseCode != 200) {
                logger.warning("Non-200 response from " + nodeAddr + ": " + responseCode);
                return null;
            }

            BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            StringBuilder response = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                response.append(line);
            }
            reader.close();

            JSONObject json = new JSONObject(response.toString());
            String reported = json.optString("nodeId", "");
            if (!nodeAddr.equals(reported)) {
                logger.fine("Tester " + nodeAddr + " reports nodeId '" + reported + "'; using the polled address");
            }
            json.put("nodeId", nodeAddr);
            return NodeSnapshot.fromJSON(json);

        } catch (Exception e) {
            logger.warning("Error polling " + nodeAddr + ": " + e.getMessage());
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * Checks if a snapshot is stale (timestamp too old).
     */
    private boolean isStale(NodeSnapshot snapshot) {
        // Age by the Builder's clock: comparing the tester's own timestamp with ours made a tester
        // whose clock lags look dead, and kept a dead one whose clock runs ahead looking alive.
        Long received = receivedAtMillis.get(snapshot.getNodeId());
        if (received == null) {
            Duration age = Duration.between(snapshot.getTimestamp(), Instant.now());
            return age.getSeconds() > staleThresholdSeconds;
        }
        return System.currentTimeMillis() - received > staleThresholdSeconds * 1000L;
    }

    /** A request's view of a shared directory (see {@link #view}). */
    private static final class View extends NodeDirectory {
        private final NodeDirectory parent;
        private final Set<String> nodes;
        private final BiPredicate<String, TestInstance> admits;

        View(NodeDirectory parent, Collection<String> nodes, BiPredicate<String, TestInstance> admits) {
            super(Collections.<String>emptyList(), 1, 1, parent.config);
            this.parent = parent;
            this.nodes = new LinkedHashSet<>(nodes);
            this.admits = admits;
        }

        @Override
        public void start() {
            // polling belongs to the shared directory
        }

        @Override
        public void stop() {
            // polling belongs to the shared directory
        }

        @Override
        public void pollNow() {
            parent.pollNow();
        }

        @Override
        public void updateSnapshot(String nodeId, NodeSnapshot snapshot) {
            parent.updateSnapshot(nodeId, snapshot);
        }

        @Override
        public void recordDispatch(String nodeId, TestInstance test) {
            parent.recordDispatch(nodeId, test);
        }

        // scheduling_slot_accounting=exact keeps its counts in the shared directory, like dispatches
        @Override
        public void recordCompletion(String nodeId, TestInstance test, boolean released) {
            parent.recordCompletion(nodeId, test, released);
        }

        @Override
        public void setExactAccounting(boolean exactAccounting) {
            parent.setExactAccounting(exactAccounting);
        }

        @Override
        public boolean isExactAccounting() {
            return parent.isExactAccounting();
        }

        @Override
        public void updateSnapshot(String nodeId, NodeSnapshot snapshot, long requestedAt) {
            parent.updateSnapshot(nodeId, snapshot, requestedAt);
        }

        /**
         * With admits, free slots are the slot ledger's, and a request asks for a test only once
         * the ledger gave it a turn with a free slot (SmartDispatch): never skip that scan.
         */
        @Override
        public boolean anyFreeSlot() {
            if (admits != null) {
                return true;
            }
            for (NodeSnapshot s : getHealthyNodes()) {
                if (parent.freeSlots(s, parent.pendingDispatches(s.getNodeId())) > 0) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public NodeSnapshot getSnapshot(String nodeId) {
            return nodes.contains(nodeId) ? parent.getSnapshot(nodeId) : null;
        }

        @Override
        public List<NodeSnapshot> getHealthyNodes() {
            List<NodeSnapshot> mine = new ArrayList<>();
            for (NodeSnapshot s : parent.getHealthyNodes()) {
                if (nodes.contains(s.getNodeId())) {
                    mine.add(s);
                }
            }
            return mine;
        }

        @Override
        public List<NodeSnapshot> getEligibleNodes(TestInstance test) {
            // Free slots come from admits (the slot ledger); resources from the shared snapshots
            List<NodeSnapshot> mine = new ArrayList<>();
            for (NodeSnapshot s : parent.getEligibleNodes(test, admits == null)) {
                if (nodes.contains(s.getNodeId()) && (admits == null || admits.test(s.getNodeId(), test))) {
                    mine.add(s);
                }
            }
            return mine;
        }

        @Override
        boolean hasResourceHeadroom(NodeSnapshot node, TestInstance test) {
            return parent.hasResourceHeadroom(node, test);
        }

        @Override
        public int getNodeCount() {
            int n = 0;
            for (String node : nodes) {
                if (parent.getSnapshot(node) != null) {
                    n++;
                }
            }
            return n;
        }

        @Override
        public List<String> getPolledNodes() {
            return new ArrayList<>(nodes);
        }
    }
}
