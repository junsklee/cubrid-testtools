package com.navercorp.cubridqa.builder.scheduler;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * The tester slots of every request this Builder runs, in one ledger.
 *
 * <p>Each request used to size its dispatch from the testers' capacity as if it were alone, which
 * was true while requests ran one at a time. With several requests at once that sends each tester
 * a multiple of what it can run: the extra calls wait in the tester's queue holding its HTTP
 * threads, and a busy tester stops answering /health and /cancel-request. Here every placement of
 * every request takes a slot of the node it goes to, and a node never has more slots taken than
 * its limit ({@link Limits#limit}), whoever took them.
 *
 * <p><b>Who places next.</b> Placing is a turn: one request at a time decides which of its tests
 * goes where (its own scheduler picks by the tests' profiles, as before), then takes the slot or
 * passes. When a turn is free it goes to the waiting request that holds the fewest slots for its
 * weight (max-min fair share), ties to the request that came first. A one-case request arriving
 * while a full suite fills the cluster gets the next slot that frees instead of waiting hours
 * behind it; two big requests split the cluster evenly. A request that passes (none of its tests
 * fits a free slot right now) is skipped until something changes (a slot frees, a tester reports
 * new usage, a compile starts or ends), so a request that cannot place does not hold up one that
 * can.
 *
 * <p>The tester itself does not know about requests: it admits by the case's predicted demand.
 */
public final class SlotArbiter {

    private static final Logger LOG = Logger.getLogger(SlotArbiter.class.getName());
    /** A turn not ended within this long is taken back (a bug in a caller must not stop everyone). */
    private static final long TURN_TIMEOUT_MS = 120_000L;

    /** What a node may take right now. Called with the arbiter's lock held: must not block. */
    public interface Limits {
        /** Most tests this Builder may have in flight on node now (0 stops new placements). */
        int limit(String node);

        /**
         * Whether node may take this placement now (e.g. no heavy test on a tester that shares the
         * host with a running compile; a single-slot tester kept for the request it is serving).
         *
         * @param test  the test (null for legacy and batch slots)
         * @param heavy whether the placement counts as heavy (I/O-heavy test or a CTP batch shard)
         */
        boolean admits(String node, String requestId, TestInstance test, boolean heavy);

        /** A placement was made (affinity bookkeeping). */
        default void placed(String node, String requestId) {
        }

        /** A placement ended (affinity bookkeeping). */
        default void released(String node, String requestId) {
        }

        /**
         * Whether node is held back from requestId for a while (a compile on its host, a VM kept
         * for another request): the request is waiting, not stalled.
         */
        default boolean isHeldBack(String node, String requestId) {
            return false;
        }

        /** No request uses node any more (its ramp history ends with them). */
        default void nodeIdle(String node) {
        }
    }

    private static final class Req {
        final String id;
        final long seq;
        double weight = 1.0;
        long blockedAt = -1L;     // passed at this change count: skipped until changes moves on
        boolean heavyBacklog;     // has heavy tests not placed yet
        boolean unregistered;
        int held;
        long lastPlacedSeq;      // when it last placed (0: never): ties go to the one that waited longest
        long lastWaitMs;         // when it last waited for a turn
        final Set<String> nodes = new LinkedHashSet<>();
        final Set<Lease> leases = new LinkedHashSet<>();

        Req(String id, long seq) {
            this.id = id;
            this.seq = seq;
        }
    }

    private static class Waiter {
        final Req req;
        final List<String> nodes;
        final long seq;

        Waiter(Req req, List<String> nodes, long seq) {
            this.req = req;
            this.nodes = nodes;
            this.seq = seq;
        }
    }

    /** Waits for one fixed node and places on it at once (legacy and batch slots). */
    private static final class FixedWaiter extends Waiter {
        final boolean heavy;

        FixedWaiter(Req req, List<String> nodes, long seq, boolean heavy) {
            super(req, nodes, seq);
            this.heavy = heavy;
        }
    }

    private final Limits limits;
    private final Map<String, Req> requests = new LinkedHashMap<>();
    private final Map<String, Integer> inflight = new HashMap<>();
    private final Map<String, Integer> inflightHeavy = new HashMap<>();
    private final List<Waiter> waiters = new ArrayList<>();
    private Waiter turnHolder;
    private Turn currentTurn;
    private long turnGrantedAtMs;
    private long changes;
    private long seq;

    public SlotArbiter(Limits limits) {
        this.limits = limits;
    }

    // ------------------------------------------------------------------ requests

    /** Adds a request (or updates its weight). */
    public synchronized void register(String requestId, double weight) {
        Req r = req(requestId);
        r.unregistered = false;
        r.weight = weight > 0 ? weight : 1.0;
        changedLocked();
    }

    /** Removes a request; slots it still holds stay counted until released. */
    public synchronized void unregister(String requestId) {
        Req r = requests.get(key(requestId));
        if (r == null) {
            return;
        }
        r.unregistered = true;
        r.heavyBacklog = false;
        if (r.held <= 0) {
            requests.remove(r.id);
        }
        for (String node : r.nodes) {
            boolean used = false;
            for (Req other : requests.values()) {
                if (other != r && !other.unregistered && other.nodes.contains(node)) {
                    used = true;
                    break;
                }
            }
            if (!used) {
                limits.nodeIdle(node);
            }
        }
        changedLocked();
    }

    /** Whether one of nodes is held back from the request now (see {@link Limits#isHeldBack}). */
    public synchronized boolean anyHeldBack(Collection<String> nodes, String requestId) {
        for (String node : nodes) {
            if (limits.isHeldBack(node, key(requestId))) {
                return true;
            }
        }
        return false;
    }

    /** Whether the request still has heavy tests to place (keeps testers at their heavy limit). */
    public synchronized void setHeavyBacklog(String requestId, boolean backlog) {
        Req r = req(requestId);
        if (r.heavyBacklog != backlog) {
            r.heavyBacklog = backlog;
            changedLocked();
        }
    }

    /** Whether any request that uses node still has heavy tests to place. */
    public synchronized boolean heavyBacklog(String node) {
        for (Req r : requests.values()) {
            if (r.heavyBacklog && r.nodes.contains(node)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Releases every slot the request still holds, and returns how many (0 when all its tests
     * released theirs). A request that ends must leave no slot taken: the ledger lives as long as
     * the Builder, and a slot lost here would be lost until a restart. A late release of one of
     * these leases does nothing.
     */
    public synchronized int releaseAll(String requestId) {
        Req r = requests.get(key(requestId));
        if (r == null || r.leases.isEmpty()) {
            return 0;
        }
        List<Lease> left = new ArrayList<>(r.leases);
        for (Lease lease : left) {
            lease.releaseLocked();
        }
        return left.size();
    }

    /** How many slots of node the request holds now. */
    public synchronized int held(String requestId, String node) {
        Req r = requests.get(key(requestId));
        int slots = 0;
        if (r != null) {
            for (Lease lease : r.leases) {
                if (lease.node.equals(node)) {
                    slots++;
                }
            }
        }
        return slots;
    }

    /** Whether the request is registered and has not ended. */
    public synchronized boolean isActive(String requestId) {
        Req r = requests.get(key(requestId));
        return r != null && !r.unregistered;
    }

    /** Something outside changed (new tester snapshots, a compile started or ended). */
    public synchronized void kick() {
        changedLocked();
    }

    // ------------------------------------------------------------------ turns

    /** One request's right to place one test now. End it with {@link #place} or {@link #pass}. */
    public final class Turn implements AutoCloseable {
        private final Waiter waiter;
        // The change count when the turn was granted: a change while the request decides (a slot
        // released meanwhile) must still wake it after a pass
        private final long grantedAtChange;
        private boolean ended;

        private Turn(Waiter waiter) {
            this.waiter = waiter;
            this.grantedAtChange = changes;
        }

        /** Whether the turn is still this request's to use (false after place/pass or a reclaim). */
        public boolean isOpen() {
            synchronized (SlotArbiter.this) {
                return !ended;
            }
        }

        /** Takes a slot on node and ends the turn. */
        public Lease place(String node, boolean heavy) {
            synchronized (SlotArbiter.this) {
                endLocked();
                Req r = waiter.req;
                inflight.merge(node, 1, Integer::sum);
                if (heavy) {
                    inflightHeavy.merge(node, 1, Integer::sum);
                }
                r.held++;
                r.nodes.add(node);
                r.lastPlacedSeq = ++seq;
                limits.placed(node, r.id);
                Lease lease = new Lease(r, node, heavy);
                r.leases.add(lease);
                SlotArbiter.this.notifyAll();
                return lease;
            }
        }

        /** Nothing of this request fits a free slot now: skip it until something changes. */
        public void pass() {
            synchronized (SlotArbiter.this) {
                if (ended) {
                    return;
                }
                waiter.req.blockedAt = grantedAtChange;
                endLocked();
                SlotArbiter.this.notifyAll();
            }
        }

        /** Passes unless the turn already ended. */
        @Override
        public void close() {
            pass();
        }

        private void endLocked() {
            if (ended) {
                throw new IllegalStateException("turn already ended");
            }
            ended = true;
            if (currentTurn == this) {
                turnHolder = null;
                currentTurn = null;
            }
        }
    }

    /** A taken slot. Release it when the test is over (idempotent). */
    public final class Lease {
        private final Req req;
        private final String node;
        private final boolean heavy;
        private boolean released;

        private Lease(Req req, String node, boolean heavy) {
            this.req = req;
            this.node = node;
            this.heavy = heavy;
        }

        public String getNode() {
            return node;
        }

        public void release() {
            synchronized (SlotArbiter.this) {
                releaseLocked();
            }
        }

        private void releaseLocked() {
            if (released) {
                return;
            }
            released = true;
            req.leases.remove(this);
            inflight.merge(node, -1, Integer::sum);
            if (heavy) {
                inflightHeavy.merge(node, -1, Integer::sum);
            }
            req.held--;
            limits.released(node, req.id);
            if (req.unregistered && req.held <= 0) {
                requests.remove(req.id);
            }
            changedLocked();
        }
    }

    /**
     * Waits until it is this request's turn to place a test on one of nodes.
     *
     * @param maxWaitMs how long to wait at most (the caller re-checks cancellation and stalls)
     * @return the turn, or null when stop says so or maxWaitMs passed
     */
    public Turn awaitTurn(String requestId, Collection<String> nodes, BooleanSupplier stop, long maxWaitMs)
            throws InterruptedException {
        synchronized (this) {
            Req r = req(requestId);
            r.nodes.addAll(nodes);
            return waitForTurnLocked(new Waiter(r, new ArrayList<>(nodes), ++seq), stop, maxWaitMs);
        }
    }

    /**
     * Takes a slot on one fixed node, waiting for a turn (legacy and batch slots, which have their
     * node already). Null when stop says so.
     */
    public Lease acquire(String requestId, String node, boolean heavy, BooleanSupplier stop) throws InterruptedException {
        while (stop == null || !stop.getAsBoolean()) {
            Turn turn;
            synchronized (this) {
                Req r = req(requestId);
                r.nodes.add(node);
                turn = waitForTurnLocked(new FixedWaiter(r, Collections.singletonList(node), ++seq, heavy), stop, 1000L);
            }
            if (turn != null) {
                return turn.place(node, heavy);
            }
        }
        return null;
    }

    private Turn waitForTurnLocked(Waiter w, BooleanSupplier stop, long maxWaitMs) throws InterruptedException {
        waiters.add(w);
        long deadline = System.currentTimeMillis() + Math.max(0L, maxWaitMs);
        try {
            while (true) {
                w.req.lastWaitMs = System.currentTimeMillis();
                if (stop != null && stop.getAsBoolean()) {
                    return null;
                }
                reclaimStuckTurnLocked();
                if (turnHolder == null && chooseLocked() == w) {
                    turnHolder = w;
                    currentTurn = new Turn(w);
                    turnGrantedAtMs = System.currentTimeMillis();
                    return currentTurn;
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                wait(Math.min(left, 1000L));
            }
        } finally {
            waiters.remove(w);
            // The next in line may be able to go now
            notifyAll();
        }
    }

    private void reclaimStuckTurnLocked() {
        if (turnHolder != null && System.currentTimeMillis() - turnGrantedAtMs > TURN_TIMEOUT_MS) {
            LOG.severe("Request " + turnHolder.req.id + " held its placement turn over " + (TURN_TIMEOUT_MS / 1000)
                + "s without placing or passing; taking it back");
            if (currentTurn != null) {
                currentTurn.ended = true;  // its late place() fails instead of going over a limit
            }
            turnHolder = null;
            currentTurn = null;
        }
    }

    // ------------------------------------------------------------------ queries

    /** Whether node has a free slot now. */
    public synchronized boolean hasFreeSlot(String node) {
        return hasFreeSlotLocked(node);
    }

    /** Whether node has a free slot and takes this placement now. */
    public synchronized boolean canPlace(String node, String requestId, TestInstance test, boolean heavy) {
        return hasFreeSlotLocked(node) && limits.admits(node, key(requestId), test, heavy);
    }

    /** Tests in flight on node (all requests of this Builder). */
    public synchronized int inflight(String node) {
        return inflight.getOrDefault(node, 0);
    }

    /** Heavy tests in flight on node. */
    public synchronized int inflightHeavy(String node) {
        return inflightHeavy.getOrDefault(node, 0);
    }

    /** Tests in flight on any of nodes. */
    public synchronized int inflight(Collection<String> nodes) {
        int n = 0;
        for (String node : new TreeSet<>(nodes)) {
            n += inflight.getOrDefault(node, 0);
        }
        return n;
    }

    /** Slots the request holds. */
    public synchronized int held(String requestId) {
        Req r = requests.get(key(requestId));
        return r == null ? 0 : r.held;
    }

    public synchronized int limit(String node) {
        return limits.limit(node);
    }

    /** For /status and /health: nodes (in flight / limit) and requests (slots held). */
    public synchronized JSONObject toJSON() {
        Set<String> all = new TreeSet<>(inflight.keySet());
        for (Req r : requests.values()) {
            all.addAll(r.nodes);
        }
        JSONObject nodes = new JSONObject();
        for (String n : all) {
            nodes.put(n, new JSONObject()
                .put("inflight", inflight.getOrDefault(n, 0))
                .put("heavy", inflightHeavy.getOrDefault(n, 0))
                .put("limit", limits.limit(n)));
        }
        JSONArray reqs = new JSONArray();
        for (Req r : requests.values()) {
            reqs.put(new JSONObject().put("requestId", r.id).put("slots", r.held)
                .put("weight", r.weight).put("heavyBacklog", r.heavyBacklog));
        }
        Set<String> waiting = new LinkedHashSet<>();
        for (Waiter w : waiters) {
            waiting.add(w.req.id);
        }
        return new JSONObject().put("nodes", nodes).put("requests", reqs).put("waitingRequests", waiting.size());
    }

    // ------------------------------------------------------------------ internals

    private static String key(String requestId) {
        return requestId == null ? "" : requestId;
    }

    private Req req(String requestId) {
        String id = key(requestId);
        Req r = requests.get(id);
        if (r == null) {
            r = new Req(id, ++seq);
            requests.put(id, r);
        }
        return r;
    }

    private void changedLocked() {
        changes++;
        notifyAll();
    }

    private boolean hasFreeSlotLocked(String node) {
        return inflight.getOrDefault(node, 0) < limits.limit(node);
    }

    /**
     * The waiter whose turn it is: fewest slots for its weight first; among equals the request
     * that placed least recently (so equals take turns: on a single-slot tester both hold 0 whenever
     * it frees, and ties going to the older request gave it the tester every time), then the older
     * request, then the earlier waiter.
     */
    private Waiter chooseLocked() {
        Waiter best = null;
        double bestShare = Double.MAX_VALUE;
        for (Waiter w : waiters) {
            Req r = w.req;
            if (r.blockedAt >= changes || !hasUsableNodeLocked(w)) {
                continue;
            }
            double share = r.held / r.weight;
            if (best == null || share < bestShare || (share == bestShare && before(w, best))) {
                best = w;
                bestShare = share;
            }
        }
        return best;
    }

    private static boolean before(Waiter w, Waiter other) {
        if (w.req.lastPlacedSeq != other.req.lastPlacedSeq) {
            return w.req.lastPlacedSeq < other.req.lastPlacedSeq;
        }
        if (w.req.seq != other.req.seq) {
            return w.req.seq < other.req.seq;
        }
        return w.seq < other.seq;
    }

    /** How recently a request must have waited to count as waiting between two of its waits. */
    private static final long WAITING_RECENTLY_MS = 2_000L;

    /**
     * Whether a request other than requestId waits for node now, or waited for it in the last two
     * seconds (a dispatch loop asks again within a second of each wait).
     */
    public synchronized boolean othersWaitFor(String node, String requestId) {
        String self = key(requestId);
        for (Waiter w : waiters) {
            if (!w.req.id.equals(self) && w.nodes.contains(node)) {
                return true;
            }
        }
        long now = System.currentTimeMillis();
        for (Req r : requests.values()) {
            if (!r.id.equals(self) && !r.unregistered && r.nodes.contains(node) && now - r.lastWaitMs < WAITING_RECENTLY_MS) {
                return true;
            }
        }
        return false;
    }

    private boolean hasUsableNodeLocked(Waiter w) {
        for (String n : w.nodes) {
            if (!hasFreeSlotLocked(n)) {
                continue;
            }
            if (w instanceof FixedWaiter && !limits.admits(n, w.req.id, null, ((FixedWaiter) w).heavy)) {
                continue;
            }
            return true;
        }
        return false;
    }
}
