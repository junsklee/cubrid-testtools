package com.navercorp.cubridqa.builder.scheduler.fleet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The waiting cases of one regression request, and the rule for which of them goes to which tester next.
 *
 * <p>The longest first, by the time on the tester where a case ends soonest. A tester gets a case only when it ends there before
 * the suite is expected to end, or when no other tester would end it earlier: so a slow tester gets what it can finish in time, and
 * the fast ones are never left waiting for it. The expected end is computed again for every choice. A tester whose speed nobody
 * knows starts with cases it has time for even if it is several times slower, and is measured with them.
 */
public final class FleetQueue {
    private static final double NEVER = 1e18;

    /** A case and the tester it goes to. */
    public static final class Choice {
        public final int id;
        public final String test;
        public final String tester;
        /** For the log: how long it is expected to take there, and when the suite is expected to end, in seconds from now. */
        public final double seconds, suiteEndsIn;
        /** The suite is expected to end with it: its tester gets only small cases beside it while it runs (Fleet.Settings.quietShare). */
        public final boolean quiet;

        Choice(int id, String test, String tester, double seconds, double suiteEndsIn) {
            this(id, test, tester, seconds, suiteEndsIn, false);
        }

        Choice(int id, String test, String tester, double seconds, double suiteEndsIn, boolean quiet) {
            this.id = id;
            this.test = test;
            this.tester = tester;
            this.seconds = seconds;
            this.suiteEndsIn = suiteEndsIn;
            this.quiet = quiet;
        }
    }

    /** What this request knows of a tester: its cases' figures there, and how much longer they take than expected, waiting ones and computing ones. */
    private static final class Seen {
        final FleetCase[] cases;
        double first = Double.NaN;
        final double[] took = new double[2], expected = new double[2];
        double[] factor = {1, 1};
        double doubt;

        Seen(FleetCase[] cases, double doubt) {
            this.cases = cases;
            this.doubt = doubt;
        }
    }

    private final Fleet fleet;
    private final Set<String> testers;
    /** At most this many of its cases on one tester, whatever else runs there. */
    private final int maxPerTester;
    private final CaseTimes times;
    private final String[] tests;
    private final boolean[] waiting;
    private int waitingCount;
    private final Map<String, FleetCase[]> byKind = new HashMap<>();
    private final Map<String, Seen> seen = new HashMap<>();
    private final Map<Integer, Fleet.Running> running = new HashMap<>();

    // computed every 30 s, and when the testers change
    private double computedAt = Double.NEGATIVE_INFINITY;
    private List<String> computedFor = new ArrayList<>();
    private final double[] shortest;
    private final double[] storagePart;
    private final double[] computes;
    private int[] order;
    private boolean oneKind;
    private double learntAt = Double.NEGATIVE_INFINITY;
    /** The case that decides the end and fits nowhere: this tester keeps room for it. */
    private int keptCase = -1;
    private String keptOn;
    private double keptUntil;
    /** The last choice wants a quiet place: the case and its tester, until it has started. */
    private int quietId = -1;
    private String quietOn;
    /** Testers with a quiet case where the others cannot do the rest of this request's work before it ends: no quiet place there now. */
    private final Set<String> quietLifted = new java.util.HashSet<>();

    public FleetQueue(Fleet fleet, Collection<String> testers, List<String> tests, CaseTimes times) {
        this(fleet, testers, tests, times, 0);
    }

    /** @param maxPerTester at most this many of these cases at once on one tester; 0: as many as it has places for */
    public FleetQueue(Fleet fleet, Collection<String> testers, List<String> tests, CaseTimes times, int maxPerTester) {
        this.fleet = fleet;
        this.testers = new LinkedHashSet<>(testers);
        this.maxPerTester = maxPerTester > 0 ? maxPerTester : Integer.MAX_VALUE;
        this.times = times;
        this.tests = tests.toArray(new String[0]);
        this.waiting = new boolean[this.tests.length];
        Arrays.fill(waiting, true);
        this.waitingCount = this.tests.length;
        this.shortest = new double[this.tests.length];
        this.storagePart = new double[this.tests.length];
        this.computes = new double[this.tests.length];
        fleet.queues.add(this);
    }

    /** The request is over. */
    public void close() {
        for (Map.Entry<Integer, Fleet.Running> r : new ArrayList<>(running.entrySet())) forget(r.getKey());
        fleet.queues.remove(this);
    }

    public int waiting() {
        return waitingCount;
    }

    /** Whether this case waits. */
    public boolean waits(int id) {
        return waiting[id];
    }

    public int running() {
        return running.size();
    }

    boolean sharesOneOf(Collection<Fleet.Node> nodes) {
        for (Fleet.Node n : nodes) if (testers.contains(n.name)) return true;
        return false;
    }

    double waitingSeconds() {
        double sum = 0;
        for (int i = 0; i < tests.length; i++) if (waiting[i]) sum += shortest[i];
        return sum;
    }

    /** The places this queue may use on a tester, and those free for it now. */
    private double places(Fleet.Node n) {
        return Math.max(1, Math.min(maxPerTester, n.places()));
    }

    private double free(Fleet.Node n) {
        if (maxPerTester == Integer.MAX_VALUE) return n.free();
        int mine = 0;
        for (Fleet.Running r : n.running) if (r.queue == this) mine++;
        return Math.min(n.free(), maxPerTester - mine);
    }

    // ------------------------------------------------------------------ expected times

    private Seen seen(Fleet.Node n) {
        Seen s = seen.get(n.name);
        if (s == null) {
            FleetCase[] cases = byKind.get(n.machine.kind);
            if (cases == null) {
                cases = new FleetCase[tests.length];
                for (int i = 0; i < tests.length; i++) cases[i] = times.on(n.machine.kind, tests[i]);
                byKind.put(n.machine.kind, cases);
            }
            seen.put(n.name, s = new Seen(cases, times.knows(n.machine.kind) ? .15 : 3.15));
        }
        return s;
    }

    double expected(Fleet.Node n, int id) {
        return expected(seen(n), id);
    }

    /** How long a case takes there: its profile, times what this request has seen there until now. */
    private static double expected(Seen s, int id) {
        FleetCase c = s.cases[id];
        double computing = c.computing();
        return c.seconds * (s.factor[0] * (1 - computing) + s.factor[1] * computing);
    }

    /** The CPUs a case keeps busy there, on average: on a slow one it computes for a larger part of its time. */
    private static double cpus(Seen s, int id, double expected) {
        return Math.min(4, s.cases[id].cpuSeconds * s.factor[1] / Math.max(1, expected));
    }

    private void learn(List<Fleet.Node> there, double now) {
        if (now - learntAt < 30) return;
        learntAt = now;
        for (Fleet.Node n : there) {
            Seen s = seen(n);
            boolean known = times.knows(n.machine.kind);
            double prior = known ? 600 : 60;
            double[] took = s.took.clone(), expected = s.expected.clone();
            for (Fleet.Running r : n.running) {
                if (r.queue != this) continue;
                FleetCase c = s.cases[r.id];
                double age = now - r.since;
                if (age > c.seconds) {                       // it takes longer than expected already
                    int g = c.computing() > .5 ? 1 : 0;
                    took[g] += age;
                    expected[g] += c.seconds;
                }
            }
            s.factor = new double[] {(took[0] + prior) / (expected[0] + prior), (took[1] + prior) / (expected[1] + prior)};
            s.doubt = .15 + (known ? 0 : 3.0 / (1 + (s.expected[0] + s.expected[1]) / 300));
        }
    }

    // ------------------------------------------------------------------ the rule

    /**
     * The next case and its tester, or null when nothing may start now. The caller sends it there and says so with {@link #started}.
     *
     * @param here   whether a tester is there for these cases: it is healthy and does not rest. One that is not counts for nothing, also
     *               while cases still run there
     * @param usable whether it takes a case now. One that is there and does not is full
     */
    public Choice next(double now, Predicate<String> here, Predicate<String> usable) {
        if (waitingCount == 0) return null;
        Fleet.Settings set = fleet.settings;
        List<Fleet.Node> there = new ArrayList<>(), free = new ArrayList<>();
        for (String t : testers) {
            Fleet.Node n = fleet.nodes.get(t);
            if (n == null || !here.test(t)) continue;
            boolean takes = usable.test(t);
            if (!takes && n.running.isEmpty()) continue;     // nobody knows when it will: nobody waits for it
            there.add(n);
            if (takes && free(n) >= .5) free.add(n);
        }
        if (keptCase >= 0 && (!waiting[keptCase] || there.stream().noneMatch(n -> n.name.equals(keptOn)))) keptCase = -1;
        if (free.isEmpty()) return null;
        oneKind = true;
        for (Fleet.Node n : there) oneKind &= n.machine.kind.equals(there.get(0).machine.kind);
        learn(there, now);
        order(there, now);

        double end = suiteEnd(there, now);
        keepRoom(there, now, end);
        liftQuiet(there, now);

        int look = Math.min(set.look, waitingCount);
        int[] ids = new int[look];
        int count = 0;
        for (int i = 0; i < order.length && count < look; i++) if (waiting[order[i]]) ids[count++] = order[i];

        int f = free.size();
        double[] inUse = new double[f], used = new double[f], limit = new double[f];
        Seen[] freeSeen = new Seen[f];
        boolean[] known = new boolean[f];
        for (int a = 0; a < f; a++) {
            Fleet.Node n = free.get(a);
            freeSeen[a] = seen(n);
            inUse[a] = n.cpusInUse();
            known[a] = known(n, now);
            limit[a] = fleet.storageLimit(n.machine.storage);
            used[a] = limit[a] < Double.POSITIVE_INFINITY ? fleet.storageInUse(n.machine.storage) : 0;
        }
        List<Fleet.Node> full = new ArrayList<>(there);
        full.removeAll(free);
        double[] soon = new double[full.size()];
        Seen[] fullSeen = new Seen[soon.length];
        for (int q = 0; q < soon.length; q++) {
            fullSeen[q] = seen(full.get(q));
            soon[q] = nextEnd(full.get(q), now);
        }

        double[] takes = new double[f], room = new double[f];
        for (int a = 0; a < f; a++) room[a] = nextEnd(free.get(a), now);
        int at = -1;
        double longest = 0, bestLoss = NEVER;
        List<double[]> alike = new ArrayList<>();             // the cases about as long as the first one that may start there: id, loss
        for (int c = 0; c < count; c++) {
            int id = ids[c];
            double best = shortest[id];
            if (at >= 0 && (best < set.alike * longest || alike.size() >= set.alikeMost)) break;
            double least = NEVER;
            for (int a = 0; a < f; a++) {
                takes[a] = expected(freeSeen[a], id);
                if (takes[a] < least) least = Math.min(least, takes[a] + (memoryFor(free.get(a), freeSeen[a], id) ? 0 : room[a]));
            }
            double other = least;                             // when it would end on the best tester: one without room for it has some after its next case
            for (int q = 0; q < soon.length; q++) other = Math.min(other, soon[q] + expected(fullSeen[q], id));
            boolean decides = now + best >= end - .1 * (end - now);
            int chosen = -1;
            double chosenCost = NEVER;
            for (int a = at >= 0 ? at : 0; a < (at >= 0 ? at + 1 : f); a++) {
                Fleet.Node n = free.get(a);
                double careful = takes[a] * (1 + freeSeen[a].doubt) * (takes[a] > 1.2 * best ? set.slowerReserve : 1);
                boolean kept = id == keptCase && n.name.equals(keptOn);
                if (now + careful > end && !kept && !(known[a] && takes[a] <= other * 1.05)) continue;
                if (quietBlocks(n, freeSeen[a], id, takes[a], now) && !nobodyElse(a, id, takes, freeSeen, known, soon, fullSeen, quietEnd(n, now))) continue;
                if (!mayStart(n, freeSeen[a], id, takes[a], inUse[a], used[a], limit[a], decides, now)) continue;
                double cost = takes[a] * (1 + set.crowd * n.busy());
                if (wantsQuiet(freeSeen[a], id, takes[a], end, now) && !quietThere(n, now)) cost += 1e12;   // a quiet place if there is one
                if (cost < chosenCost) {
                    chosenCost = cost;
                    chosen = a;
                }
            }
            if (chosen < 0) continue;
            if (at < 0) {
                at = chosen;
                longest = best;
            }
            double loss = takes[at] / best;
            bestLoss = Math.min(bestLoss, loss);
            alike.add(new double[] {id, loss});
        }
        if (at < 0) {
            // Nobody knows any of these testers, so there is none to keep the cases for: short ones show what each of them can do
            for (Fleet.Node n : there) if (known(n, now)) return null;
            int id = shortestWaiting();
            for (int a = 0; a < f; a++) {
                if (!quietBlocks(free.get(a), freeSeen[a], id, expected(freeSeen[a], id), now)
                    && mayStart(free.get(a), freeSeen[a], id, expected(freeSeen[a], id), inUse[a], used[a], limit[a], false, now)
                    && (at < 0 || free.get(a).busy() < free.get(at).busy())) at = a;
            }
            return at < 0 ? null : choice(id, free.get(at), end, now);
        }
        for (double[] x : alike) {
            if (x[1] <= bestLoss * 1.2) return choice((int) x[0], free.get(at), end, now);
        }
        throw new IllegalStateException("no case");
    }

    private boolean mayStart(Fleet.Node n, Seen s, int id, double takes, double cpusInUse, double storageUsed, double storageLimit, boolean decides, double now) {
        Fleet.Settings set = fleet.settings;
        for (FleetQueue q : fleet.queues) {                   // room kept for a case, ours or another request's
            if (q.keptCase >= 0 && n.name.equals(q.keptOn) && !(q == this && id == keptCase) && now + takes > q.keptUntil) return false;
        }
        if (!memoryFor(n, s, id)) return false;
        if (!set.budgets || n.running.isEmpty()) return true;
        if (decides) return true;                             // the end of the suite waits for it: the other budgets do not hold it back
        if (storageUsed + storagePart[id] > storageLimit && storagePart[id] >= .1) return false;
        return cpusInUse + cpus(s, id, takes) <= n.machine.cpus * set.cpuShare;
    }

    /** The same when every tester that takes none is only full. */
    public Choice next(double now, Predicate<String> usable) {
        return next(now, t -> true, usable);
    }

    /** Whether the memory is enough for one more; one case alone always starts. */
    private boolean memoryFor(Fleet.Node n, Seen s, int id) {
        FleetCase c = s.cases[id];
        return !fleet.settings.budgets || n.running.isEmpty() || fleet.fits(n, c.meanMb, c.peakMb - c.meanMb);
    }

    /** In how many seconds the next of its cases is expected to end. */
    private static double nextEnd(Fleet.Node n, double now) {
        double least = NEVER;
        for (Fleet.Running r : n.running) least = Math.min(least, r.remaining(n, now));
        return least;
    }

    /** Whether a tester may get long cases: its speed is known well enough, or there is no other kind to keep them for. */
    private boolean known(Fleet.Node n, double now) {
        Seen s = seen(n);
        return oneKind || s.doubt <= .5 || !Double.isNaN(s.first) && now - s.first >= fleet.settings.measureSeconds;
    }

    private Choice choice(int id, Fleet.Node n, double end, double now) {
        double takes = expected(n, id);
        boolean quiet = wantsQuiet(seen(n), id, takes, end, now);
        quietId = quiet ? id : -1;
        quietOn = n.name;
        return new Choice(id, tests[id], n.name, takes, end - now, quiet);
    }

    /** Whether the suite is expected to end with this case: its figures are known and it takes most of the time the suite has left. */
    private boolean wantsQuiet(Seen s, int id, double takes, double end, double now) {
        double share = fleet.settings.quietShare;
        return share > 0 && s.cases[id].known && end > now && takes >= share * (end - now);
    }

    /**
     * A quiet place costs the places beside the case: it holds only while the other testers can do the rest of the work before that
     * case ends. When they cannot, the suite would wait for the work held back, and its tester takes any case again.
     */
    private void liftQuiet(List<Fleet.Node> there, double now) {
        quietLifted.clear();
        if (fleet.settings.quietShare <= 0) return;
        double waitingWork = waitingSeconds();
        for (Fleet.Node q : there) {
            double ends = -1;
            for (Fleet.Running r : q.running) if (r.quiet) ends = Math.max(ends, r.remaining(q, now));
            if (ends < 0) continue;
            double places = 0, work = waitingWork;
            for (Fleet.Node n : there) {
                if (n == q) continue;
                places += places(n);
                for (Fleet.Running r : n.running) work += r.remaining(n, now);
            }
            if (places <= 0 || work / places > ends) quietLifted.add(q.name);
        }
    }

    /** Whether a quiet place holds this case back there: the case the suite ends with runs there, and this one is no small case. */
    private boolean quietBlocks(Fleet.Node n, Seen s, int id, double takes, double now) {
        Fleet.Settings set = fleet.settings;
        if (set.quietShare <= 0 || takes <= set.quietSeconds && cpus(s, id, takes) < set.quietCpus || quietLifted.contains(n.name)) return false;
        return quietEnd(n, now) >= 0;
    }

    /** In how many seconds the quiet case there is expected to end; -1 if none runs there. */
    private static double quietEnd(Fleet.Node n, double now) {
        double ends = -1;
        for (Fleet.Running r : n.running) if (r.quiet) ends = Math.max(ends, r.remaining(n, now));
        return ends;
    }

    /** Whether no other tester would end this case before the quiet case on tester a ends (one of unknown speed: with its doubt). */
    private static boolean nobodyElse(int a, int id, double[] takes, Seen[] freeSeen, boolean[] known, double[] soon, Seen[] fullSeen, double quietEnds) {
        for (int b = 0; b < takes.length; b++) {
            if (b != a && takes[b] * (known[b] ? 1 : 1 + freeSeen[b].doubt) <= quietEnds) return false;
        }
        for (int q = 0; q < soon.length; q++) if (soon[q] + expected(fullSeen[q], id) <= quietEnds) return false;
        return true;
    }

    /** Whether only small cases run there, or none: a quiet place. */
    private boolean quietThere(Fleet.Node n, double now) {
        Fleet.Settings set = fleet.settings;
        for (Fleet.Running r : n.running) {
            if (r.quiet || r.cpus >= set.quietCpus || r.remaining(n, now) > set.quietSeconds) return false;
        }
        return true;
    }

    private int shortestWaiting() {
        for (int i = order.length - 1; i >= 0; i--) if (waiting[order[i]]) return order[i];
        throw new IllegalStateException("nothing waits");
    }

    private void order(List<Fleet.Node> there, double now) {
        List<String> names = new ArrayList<>();
        for (Fleet.Node n : there) names.add(n.name);
        if (order != null && now - computedAt < 30 && names.equals(computedFor)) return;
        computedAt = now;
        computedFor = names;
        List<Seen> all = new ArrayList<>();
        for (Fleet.Node n : there) all.add(seen(n));
        Integer[] by = new Integer[tests.length];
        for (int i = 0; i < tests.length; i++) {
            by[i] = i;
            double least = NEVER, part = 0;
            for (Seen s : all) {
                double takes = expected(s, i);
                if (takes < least) {
                    least = takes;
                    computes[i] = cpus(s, i, takes) * takes;
                    part = Math.min(1, s.cases[i].storageSeconds / Math.max(1, s.cases[i].seconds));
                }
            }
            shortest[i] = least;
            storagePart[i] = part;
        }
        Arrays.sort(by, (a, b) -> Double.compare(shortest[b], shortest[a]));
        order = new int[by.length];
        for (int i = 0; i < by.length; i++) order[i] = by[i];
    }

    /** When the suite will be over as things stand: the largest of what the places, the CPUs, the longest case, the storage and the running cases allow. */
    private double suiteEnd(List<Fleet.Node> there, double now) {
        double places = 0, cpus = 0, computing = 0, work = fleet.othersWaiting(this, there), longest = 0, runs = 0;
        Map<String, Double> stored = new HashMap<>();
        for (Fleet.Node n : there) {
            places += places(n);
            cpus += n.machine.cpus * fleet.settings.cpuShare;
            if (!n.machine.storage.isEmpty()) stored.merge(n.machine.storage, places(n), Double::sum);
            for (Fleet.Running r : n.running) {
                double left = r.remaining(n, now);
                work += left;
                computing += left * r.cpus;
                runs = Math.max(runs, left);
            }
        }
        double storageWork = 0;
        for (int i = 0; i < tests.length; i++) {
            if (!waiting[i]) continue;
            work += shortest[i];
            computing += computes[i];
            storageWork += shortest[i] * storagePart[i];
            longest = Math.max(longest, shortest[i]);
        }
        double end = Math.max(Math.max(work / places, longest), runs);
        if (fleet.settings.budgets && fleet.settings.cpuEnd) end = Math.max(end, computing / cpus);
        if (fleet.settings.budgets) {
            for (Map.Entry<String, Double> s : stored.entrySet()) {
                end = Math.max(end, storageWork * s.getValue() / places / fleet.storageLimit(s.getKey()));
            }
        }
        return now + end;
    }

    /**
     * A case that decides the end and fits into no tester's memory now would be passed for ever by smaller ones: one tester keeps its
     * room for it, and starts only what is over before the room is there.
     */
    private void keepRoom(List<Fleet.Node> there, double now, double end) {
        if (keptCase >= 0 || !fleet.settings.keepRoom || !fleet.settings.budgets) return;
        for (int i = 0; i < order.length; i++) {
            int id = order[i];
            if (!waiting[id]) continue;
            if (now + shortest[id] < end - .1 * (end - now)) return;
            Fleet.Node on = null;
            double ends = NEVER, in = 0;
            for (Fleet.Node n : there) {
                FleetCase c = seen(n).cases[id];
                double above = c.peakMb - c.meanMb;
                if (free(n) >= .5 && fleet.fits(n, c.meanMb, above)) return;
                double takes = expected(n, id), room = fleet.roomIn(n, c.meanMb, above, now);
                if (known(n, now) && takes <= 1.2 * shortest[id] && room + takes < ends) {
                    on = n;
                    in = room;
                    ends = room + takes;
                }
            }
            if (on != null) {
                keptCase = id;
                keptOn = on.name;
                keptUntil = now + in;
            }
            return;
        }
    }

    // ------------------------------------------------------------------ what happens to a case

    /** The case went to this tester. */
    public void started(int id, String tester, double now) {
        if (!waiting[id]) throw new IllegalStateException(tests[id] + " does not wait");
        Fleet.Node n = fleet.nodes.get(tester);
        Seen s = seen(n);
        FleetCase c = s.cases[id];
        if (Double.isNaN(s.first)) s.first = now;
        waiting[id] = false;
        waitingCount--;
        if (id == keptCase) keptCase = -1;
        Fleet.Running r = new Fleet.Running(this, id, now, 0, c.meanMb, c.peakMb - c.meanMb, cpus(s, id, expected(s, id)), order == null ? 0 : storagePart[id]);
        r.quiet = id == quietId && tester.equals(quietOn);
        quietId = -1;
        n.running.add(r);
        running.put(id, r);
    }

    /** The case has its result: what it took there says how fast the tester is. */
    public void finished(int id, String tester, double now) {
        Fleet.Running r = running.get(id);
        Fleet.Node n = fleet.nodes.get(tester);
        forget(id);
        if (r == null || n == null) return;
        Seen s = seen(n);
        FleetCase c = s.cases[id];
        int g = c.computing() > .5 ? 1 : 0;
        s.took[g] += now - r.since;
        s.expected[g] += c.seconds;
    }

    /** The case waits again: the tester had no room, or it was lost. Its time there says nothing. */
    public void back(int id) {
        forget(id);
        if (!waiting[id]) {
            waiting[id] = true;
            waitingCount++;
        }
    }

    /** The case is over without a result that this queue should wait for. */
    public void dropped(int id) {
        forget(id);
        if (waiting[id]) {
            waiting[id] = false;
            waitingCount--;
        }
        if (id == keptCase) keptCase = -1;
    }

    private void forget(int id) {
        Fleet.Running r = running.remove(id);
        if (r != null) for (Fleet.Node n : fleet.nodes.values()) n.running.remove(r);
    }
}
