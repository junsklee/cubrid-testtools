package com.navercorp.cubridqa.builder.scheduler.fleet;

import com.navercorp.cubridqa.builder.scheduler.Assignment;
import com.navercorp.cubridqa.builder.scheduler.NodeSnapshot;
import com.navercorp.cubridqa.builder.scheduler.SchedulerService;
import com.navercorp.cubridqa.builder.scheduler.TestInstance;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The scheduler of one regression request with regression_scheduling=fleet: it lets a {@link FleetQueue} choose, and keeps the
 * books of the testers, which all requests share, in step with what happens. Unlike the other scheduler's its cases can come back:
 * a tester that has no room refuses a case at once, and it goes to another one.
 */
public final class FleetScheduler extends SchedulerService {
    private static final Logger LOG = Logger.getLogger(FleetScheduler.class.getName());
    /** A tester that refused a case gets none for so long, unless one of its cases ends before. */
    static final long REFUSED_MS = 10_000;
    /** Less than the time after which SmartDispatch gives cases up that nobody takes. */
    static final long STUCK_MS = 180_000;

    /** What the Builder knows of the testers now. */
    public interface Testers {
        /** What a tester said last; null: it is not healthy. */
        NodeSnapshot healthy(String tester);

        /** Whether it takes one more case of this request now: a slot is free, it does not rest, no other tester goes before it. */
        boolean takes(String tester);

        /** At most this many tests at once there for now; negative: no limit of its own. */
        int limit(String tester);
    }

    private final Fleet fleet;
    private final List<String> nodes;
    private final Testers testers;
    private final CaseTimes times;
    private final int maxPerTester;
    private final long slowStorageMs;
    private final LongSupplier clock;

    private FleetQueue queue;
    private final List<TestInstance> cases = new ArrayList<>();
    private final Map<TestInstance, Integer> ids = new IdentityHashMap<>();
    /** The cases that run: on which tester, and what became of them; empty: a result. */
    private final Map<Integer, String> where = new HashMap<>(), said = new HashMap<>();
    private final Map<String, Long> refusedUntil = new HashMap<>();
    private final Map<String, Integer> refusals = new TreeMap<>();
    /** The rule failed once. */
    private boolean plain;
    /** Since when nothing of this request runs although a tester would take a case; negative: that is not so. */
    private long idleSince = -1;

    /**
     * @param fleet         the books all requests of the Builder share
     * @param maxPerTester  at most this many of the request's cases on one tester; 0: as many as it takes
     * @param slowStorageMs a storage is slow when a small synced write takes this long on half of its testers
     * @param clock         milliseconds
     */
    public FleetScheduler(Fleet fleet, List<String> nodes, Testers testers, CaseTimes times, int maxPerTester, long slowStorageMs, LongSupplier clock) {
        super(null, null, null);
        this.fleet = fleet;
        this.nodes = new ArrayList<>(nodes);
        this.testers = testers;
        this.times = times;
        this.maxPerTester = maxPerTester;
        this.slowStorageMs = slowStorageMs;
        this.clock = clock;
    }

    private double now() {
        return clock.getAsLong() / 1000.0;
    }

    // ------------------------------------------------------------------ the queue, as SmartDispatch sees it

    /** The request's cases, or one whose placement was lost. */
    @Override
    public void offer(List<TestInstance> tests) {
        synchronized (fleet) {
            if (queue != null) {
                for (TestInstance t : tests) back(ids.get(t));
                return;
            }
            List<String> names = new ArrayList<>();
            for (TestInstance t : tests) {
                ids.put(t, cases.size());
                cases.add(t);
                names.add(t.getTestKey());
            }
            refresh();
            queue = new FleetQueue(fleet, nodes, names, times, maxPerTester);
        }
    }

    /** A case that runs may come back, so the queue is empty only when none waits and none runs. */
    @Override
    public boolean hasPending() {
        synchronized (fleet) {
            return queue != null && queue.waiting() + queue.running() > 0;
        }
    }

    @Override
    public int getPendingCount() {
        synchronized (fleet) {
            return queue == null ? 0 : queue.waiting();
        }
    }

    @Override
    public Optional<Assignment> assignNext() {
        synchronized (fleet) {
            if (queue == null || queue.waiting() == 0) return Optional.empty();
            Map<String, Boolean> healthy = refresh();
            long ms = clock.getAsLong();
            Predicate<String> takes = t -> healthy.get(t) && refusedUntil.getOrDefault(t, 0L) <= ms && testers.takes(t);
            FleetQueue.Choice c = null;
            try {
                if (!plain) c = queue.next(now(), takes);
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "The rule for who gets which case failed; the rest go to the testers one after the other", e);
                plain = true;
            }
            if (c == null && !plain) stuck(takes, ms);
            if (plain) c = plain(takes);
            if (c == null) return Optional.empty();
            idleSince = -1;
            queue.started(c.id, c.tester, now());
            where.put(c.id, c.tester);
            Assignment a = new Assignment(cases.get(c.id), c.tester, c.seconds);
            a.setNote(String.format("expected %.0f s, the suite's end in %.1f min, %d wait", c.seconds, c.suiteEndsIn / 60, queue.waiting()));
            return Optional.of(a);
        }
    }

    /** The rule keeps every case back although a tester takes some and none of ours runs: it never does so for long. */
    private void stuck(Predicate<String> takes, long ms) {
        if (!where.isEmpty() || nodes.stream().noneMatch(takes)) {
            idleSince = -1;
        } else if (idleSince < 0) {
            idleSince = ms;
        } else if (ms - idleSince >= STUCK_MS) {
            LOG.severe("The rule for who gets which case has started none for " + STUCK_MS / 1000 + " s; the rest go to the testers one after the other");
            plain = true;
        }
    }

    /** A mistake in the rule must not cost a run: the next case that waits, for the tester with the fewest of this request. */
    private FleetQueue.Choice plain(Predicate<String> takes) {
        String to = null;
        for (String t : nodes) {
            if (fleet.machine(t) == null || !takes.test(t) || maxPerTester > 0 && held(t) >= maxPerTester) continue;
            if (to == null || held(t) < held(to)) to = t;
        }
        if (to == null) return null;
        int id = 0;
        while (!queue.waits(id)) id++;
        return new FleetQueue.Choice(id, cases.get(id).getTestKey(), to, 0, 0);
    }

    private int held(String tester) {
        return Collections.frequency(where.values(), tester);
    }

    @Override
    public List<TestInstance> drainPending() {
        synchronized (fleet) {
            List<TestInstance> left = new ArrayList<>();
            if (queue == null) return left;
            for (int id = 0; id < cases.size(); id++) {
                if (queue.waits(id)) {
                    left.add(cases.get(id));
                    queue.dropped(id);
                }
            }
            return left;
        }
    }

    /** The testers, as one line for the log. */
    @Override
    public String describeGroups() {
        synchronized (fleet) {
            StringBuilder b = new StringBuilder("Fleet:");
            for (String node : nodes) {
                Fleet.Machine m = fleet.machine(node);
                b.append(' ').append(node).append(m == null ? " (not there)" : String.format(" (%s%s, %.0f places, %.0f MB%s)", m.kind,
                    times.knows(m.kind) ? "" : ", its speed is not known", m.places, m.memMb, m.storage.isEmpty() ? "" : ", storage " + m.storage)).append(';');
            }
            return b.toString();
        }
    }

    // ------------------------------------------------------------------ what became of a case

    /** The case has a result, and its time there says how fast the tester is. Takes effect with {@link #finished}. */
    public void over(TestInstance test) {
        said(test, "");
    }

    /** The tester did not start the case; why: what it said. Takes effect with {@link #finished}: the case waits again. */
    public void refused(TestInstance test, String why) {
        said(test, "refused: " + why);
    }

    private void said(TestInstance test, String what) {
        synchronized (fleet) {
            Integer id = ids.get(test);
            if (id != null && where.containsKey(id)) said.put(id, what);
        }
    }

    /**
     * SmartDispatch is through with the case. When nobody said how it ended, it says nothing about the tester. All of it happens
     * here, in one step: a case that waits again can be on its way to the next tester a moment later.
     */
    @Override
    public void finished(TestInstance test) {
        synchronized (fleet) {
            Integer id = ids.get(test);
            String node = id == null ? null : where.remove(id);
            if (node == null) return;
            String what = said.remove(id);
            if (what != null && !what.isEmpty()) {
                queue.back(id);
                refusedUntil.put(node, clock.getAsLong() + REFUSED_MS);
                LOG.info(node + " did not start " + test.getTestKey() + ", " + what + "; it waits again. Refusals there: " + refusals.merge(node, 1, Integer::sum));
                return;
            }
            if (what == null) queue.dropped(id);
            else queue.finished(id, node, now());
            refusedUntil.remove(node);
        }
    }

    private void back(int id) {
        where.remove(id);
        queue.back(id);
    }

    /** How often each tester refused a case. */
    public Map<String, Integer> refusals() {
        synchronized (fleet) {
            return new TreeMap<>(refusals);
        }
    }

    /** The request is over; its books go. */
    public void close() {
        synchronized (fleet) {
            if (queue != null) queue.close();
        }
    }

    // ------------------------------------------------------------------ the testers

    /** Takes over what the testers said last; which of them are healthy. */
    private Map<String, Boolean> refresh() {
        Map<String, Boolean> healthy = new HashMap<>();
        Map<String, List<Long>> writes = new HashMap<>();
        for (String node : nodes) {
            NodeSnapshot s = testers.healthy(node);
            healthy.put(node, s != null);
            if (s == null) continue;
            double places = Math.max(1, s.getMaxConcurrentTests());
            // an older tester does not say what it is: then it is one of its kind, and its CPUs are what it offers
            String kind = s.getMachineKind().isEmpty() ? node : s.getMachineKind();
            double cpus = s.getHostCpus() > 0 ? s.getHostCpus() : s.getCpuPct() / 100;
            // what it does not say is no limit here; it refuses by itself what is too much
            fleet.tester(node, new Fleet.Machine(kind, cpus > 0 ? cpus : 4 * places, s.getMemMb() > 0 ? s.getMemMb() : Double.MAX_VALUE, places, s.getStorage()));
            fleet.placesNow(node, testers.limit(node));
            if (!s.getStorage().isEmpty() && s.getDiskSyncMs() >= 0) writes.computeIfAbsent(s.getStorage(), k -> new ArrayList<>()).add(s.getDiskSyncMs());
        }
        for (Map.Entry<String, List<Long>> e : writes.entrySet()) fleet.storageSlow(e.getKey(), slow(e.getValue()));
        return healthy;
    }

    private boolean slow(Collection<Long> writes) {
        int slow = 0;
        for (long ms : writes) if (ms >= slowStorageMs) slow++;
        return slow * 2 >= writes.size();
    }
}
