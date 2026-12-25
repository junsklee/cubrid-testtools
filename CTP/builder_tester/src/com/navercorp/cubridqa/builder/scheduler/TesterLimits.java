package com.navercorp.cubridqa.builder.scheduler;

import com.navercorp.cubridqa.builder.concurrency.BuildGate;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * How many tests each tester may have in flight from this Builder, and which it may take now.
 * The rules, all applied across requests:
 *
 * <ol>
 *   <li><b>Capacity.</b> A tester starts at its heavy limit (max_concurrent_tests_heavy_queue) and
 *       goes up to its post-heavy limit only once heavies were seen, none runs, it is full at the
 *       heavy limit, and no request still has heavy tests to place there (the rule each request
 *       applied to itself before, now over all of them, and no longer one-way: a new request with
 *       heavy tests brings the tester back to its heavy limit).</li>
 *   <li><b>Compiles.</b> While a compile runs on this Builder, a tester on the same host takes at
 *       most build_colocated_tester_share of its heavy limit (0 stops it) and no new heavy test
 *       (I/O-heavy case or CTP batch shard) unless build_colocated_heavy_tests=true. Running tests
 *       are left alone.</li>
 *   <li><b>Single-slot testers</b> (VM mode, one case at a time) stay with the request they serve
 *       while it keeps them busy: switching requests reinstalls CUBRID, CTP and the databases on the
 *       VM (minutes each). Another request gets the tester once the current one has left it idle for
 *       vm_tester_affinity_idle_seconds, or after vm_tester_affinity_max_minutes.</li>
 *   <li><b>Quiet testers.</b> A request may ask that its testers run few tests at once while it runs,
 *       whoever sent them ({@link #keepQuiet}): a regression run's failed cases run again at low load.
 *       Running tests are left alone; the tester drains to that number.</li>
 * </ol>
 */
public final class TesterLimits implements SlotArbiter.Limits {

    /** A tester's limits as its /health reported them: heavy (while heavies run) and peak. */
    public static final class Caps {
        public final int heavy;
        public final int peak;

        public Caps(int heavy, int peak) {
            this.heavy = Math.max(1, heavy);
            this.peak = Math.max(this.heavy, peak);
        }
    }

    private static final Caps DEFAULT_CAPS = new Caps(4, 4);

    private static final class Affinity {
        final String owner;
        final long sinceMs;
        volatile long lastActiveMs;
        // Since when the owner steps aside (its time is up and another request waits), or 0
        volatile long yieldSinceMs;

        Affinity(String owner, long now) {
            this.owner = owner;
            this.sinceMs = now;
            this.lastActiveMs = now;
        }
    }

    private final Map<String, Caps> caps = new ConcurrentHashMap<>();
    // Whether each node shares this host, decided when its caps are recorded: the decision may
    // resolve a host name, which must not happen under the arbiter's lock
    private final Map<String, Boolean> colocatedNodes = new ConcurrentHashMap<>();
    private final Set<String> sawHeavy = ConcurrentHashMap.newKeySet();
    private final Map<String, Affinity> affinity = new ConcurrentHashMap<>();
    // node -> request -> most tests at once on the node while the request runs
    private final Map<String, Map<String, Integer>> quiet = new ConcurrentHashMap<>();
    // The highest ramped limit while the node stays in use: as before, a tester that ramped up
    // for a request stays up for it (unless a request with heavy tests to place comes)
    private final Map<String, Integer> ramped = new ConcurrentHashMap<>();
    // Nodes no request is kept on (the QA consumer VMs: one queue of many VMs, not one VM)
    private final Set<String> noAffinity = ConcurrentHashMap.newKeySet();
    private final BuildGate gate;
    private final Predicate<String> colocated;
    private final double buildShare;
    private final boolean heavyWhileBuilding;
    private final long affinityIdleMs;
    private final long affinityMaxMs;
    private volatile NodeDirectory directory;
    private volatile SlotArbiter arbiter;

    /**
     * @param colocated          whether a node shares this Builder's host
     * @param buildShare         share of the heavy limit a co-located tester keeps during a compile
     * @param heavyWhileBuilding whether co-located testers take heavy tests during a compile
     */
    public TesterLimits(BuildGate gate, Predicate<String> colocated, double buildShare, boolean heavyWhileBuilding,
                        long affinityIdleMs, long affinityMaxMs) {
        this.gate = gate;
        this.colocated = colocated;
        this.buildShare = Math.max(0.0, Math.min(1.0, buildShare));
        this.heavyWhileBuilding = heavyWhileBuilding;
        this.affinityIdleMs = Math.max(0L, affinityIdleMs);
        this.affinityMaxMs = Math.max(0L, affinityMaxMs);
    }

    void attach(NodeDirectory directory, SlotArbiter arbiter) {
        this.directory = directory;
        this.arbiter = arbiter;
    }

    /** Records a tester's limits (each request asks its testers' /health when it starts). */
    public void recordCaps(String node, int heavy, int peak) {
        recordCaps(node, heavy, peak, true);
    }

    /** @param affinity whether a single-slot node stays with the request it serves (VM testers) */
    public void recordCaps(String node, int heavy, int peak, boolean affinity) {
        recordCaps(node, new Caps(heavy, peak), affinity);
    }

    /** @param named null: the tester did not answer, and what it named before stays */
    public void recordCaps(String node, Caps named, boolean affinity) {
        if (named != null) {
            caps.put(node, named);
        }
        if (affinity) {
            noAffinity.remove(node);
        } else {
            noAffinity.add(node);
        }
        if (!colocatedNodes.containsKey(node)) {
            colocatedNodes.put(node, colocated != null && colocated.test(node));
        }
    }

    /** From now on nodes run at most maxTests tests at once, until {@link #quietEnds} for requestId. */
    public void keepQuiet(String requestId, Collection<String> nodes, int maxTests) {
        for (String node : nodes) {
            quiet.computeIfAbsent(node, n -> new ConcurrentHashMap<>()).put(requestId, Math.max(1, maxTests));
        }
    }

    public void quietEnds(String requestId) {
        for (Map<String, Integer> requests : quiet.values()) {
            requests.remove(requestId);
        }
    }

    /** The lowest number a running request asked for on node, or -1. */
    public int quietLimit(String node) {
        int least = -1;
        Map<String, Integer> requests = quiet.get(node);
        if (requests != null) {
            for (int n : requests.values()) {
                least = least < 0 ? n : Math.min(least, n);
            }
        }
        return least;
    }

    public Caps caps(String node) {
        Caps c = caps.get(node);
        if (c != null) {
            return c;
        }
        // No request had an answer from it yet, but the directory goes on asking
        NodeDirectory dir = directory;
        NodeSnapshot snap = dir != null ? dir.getSnapshot(node) : null;
        return snap != null ? new Caps(snap.getMaxWhileHeavy(), snap.getMaxAfterHeavy()) : DEFAULT_CAPS;
    }

    /** Whether node shares this Builder's host. */
    public boolean isColocated(String node) {
        Boolean known = colocatedNodes.get(node);
        return known != null && known;
    }

    /** Whether node is held back right now because a compile runs on its host. */
    public boolean isThrottledByBuild(String node) {
        return gate != null && gate.isBuilding() && isColocated(node);
    }

    @Override
    public int limit(String node) {
        Caps c = caps(node);
        int limit = c.heavy;
        NodeDirectory dir = directory;
        NodeSnapshot snap = dir != null ? dir.getSnapshot(node) : null;
        SlotArbiter a = arbiter;
        boolean backlog = a != null && a.heavyBacklog(node);
        if (snap != null && c.peak > c.heavy) {
            if (snap.getHeavyRunning() > 0) {
                sawHeavy.add(node);
            }
            boolean heaviesRunning = snap.getHeavyRunning() > 0 || snap.getActiveLimit() <= snap.getMaxWhileHeavy();
            if (sawHeavy.contains(node) && !heaviesRunning && snap.getRunningTests() >= snap.getMaxWhileHeavy() && !backlog) {
                limit = Math.max(c.heavy, Math.min(c.peak, snap.getActiveLimit()));
                ramped.merge(node, limit, Math::max);
            }
        }
        if (!backlog) {
            limit = Math.max(limit, ramped.getOrDefault(node, 0));
        } else {
            ramped.remove(node);
        }
        if (isThrottledByBuild(node)) {
            int during = buildShare <= 0.0 ? 0 : Math.max(1, (int) Math.floor(c.heavy * buildShare));
            limit = Math.min(limit, during);
        }
        int most = quietLimit(node);
        if (most >= 0) {
            limit = Math.min(limit, most);
        }
        return Math.max(0, limit);
    }

    @Override
    public void nodeIdle(String node) {
        // A new request on this tester starts from its heavy limit, as each request did before
        sawHeavy.remove(node);
        ramped.remove(node);
    }

    @Override
    public boolean isHeldBack(String node, String requestId) {
        if (isThrottledByBuild(node)) {
            return true;
        }
        Affinity aff = affinity.get(node);
        if (aff == null || !isSingleSlot(node)) {
            return false;
        }
        if (aff.owner.equals(requestId)) {
            SlotArbiter a = arbiter;
            return aff.yieldSinceMs > 0 && a != null && a.othersWaitFor(node, requestId);
        }
        return isKept(aff);
    }

    /**
     * Whether the owner of a single-slot tester must leave it to another request now: its time is
     * up (vm_tester_affinity_max_minutes, or it left the tester idle) and another request waits for
     * it. It steps aside until another request places there, at most
     * vm_tester_affinity_idle_seconds (a request that waits but never places, e.g. its tests do not
     * fit, must not keep the tester idle); then it starts a new period. Without this, the owner,
     * asking again the moment its case ended, took the tester straight back every time.
     */
    private boolean mustYield(String node, Affinity aff) {
        SlotArbiter a = arbiter;
        if (isKept(aff) || a == null || !a.othersWaitFor(node, aff.owner)) {
            aff.yieldSinceMs = 0L;
            return false;
        }
        long now = System.currentTimeMillis();
        if (aff.yieldSinceMs == 0L) {
            aff.yieldSinceMs = now;
            return true;
        }
        if (now - aff.yieldSinceMs < Math.max(1L, affinityIdleMs)) {
            return true;
        }
        affinity.put(node, new Affinity(aff.owner, now));
        return false;
    }

    private boolean isKept(Affinity aff) {
        long now = System.currentTimeMillis();
        SlotArbiter a = arbiter;
        boolean ownerActive = a == null || a.isActive(aff.owner);
        return ownerActive && now - aff.lastActiveMs < affinityIdleMs && now - aff.sinceMs < affinityMaxMs;
    }

    @Override
    public boolean admits(String node, String requestId, TestInstance test, boolean heavy) {
        boolean isHeavy = heavy || (test != null && test.isHeavy());
        if (isHeavy && !heavyWhileBuilding && isThrottledByBuild(node)) {
            return false;
        }
        Affinity aff = affinity.get(node);
        if (aff == null || !isSingleSlot(node)) {
            return true;
        }
        if (!aff.owner.equals(requestId)) {
            return !isKept(aff);
        }
        return !mustYield(node, aff);
    }

    @Override
    public void placed(String node, String requestId) {
        if (!isSingleSlot(node)) {
            return;
        }
        long now = System.currentTimeMillis();
        Affinity aff = affinity.get(node);
        if (aff == null || !aff.owner.equals(requestId)) {
            affinity.put(node, new Affinity(requestId, now));
        } else {
            aff.lastActiveMs = now;
        }
    }

    @Override
    public void released(String node, String requestId) {
        Affinity aff = affinity.get(node);
        if (aff != null && aff.owner.equals(requestId)) {
            aff.lastActiveMs = System.currentTimeMillis();
        }
    }

    /** The request a single-slot tester is kept for, or null. */
    public String affinityOwner(String node) {
        Affinity aff = affinity.get(node);
        return aff == null ? null : aff.owner;
    }

    private boolean isSingleSlot(String node) {
        return caps(node).peak <= 1 && !noAffinity.contains(node);
    }
}
