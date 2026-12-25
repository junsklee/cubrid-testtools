package com.navercorp.cubridqa.builder.scheduler.fleet;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The books of the testers that regression requests share: which cases run where, and what they may use at once.
 * Three budgets decide how many run, not a count: CPUs and memory per tester, and work per storage, which several testers can
 * have in common (docs/QAHOME_REGRESSION.md, "Who gets which case").
 *
 * <p>No network, no clock and no lock in this package: the caller says what time it is, in seconds, and holds this object's lock.
 * So the simulator (round 2 of the regression's plan) runs the very code the Builder runs.
 */
public final class Fleet {

    /** The figures of the rule; the defaults are those the simulator found best. */
    public static final class Settings {
        /** A slower tester gets a case only when it ends there this many times its expected time before the suite's end. */
        public double slowerReserve = 1.25;
        /** Of the cases at least this part as long as the longest that may start, a tester gets the one it loses least with. */
        public double alike = 0.6;
        /** ... but no more than this many are compared. */
        public int alikeMost = 48;
        /** A busy tester is this much less attractive than an idle one when a case could end on both. */
        public double crowd = 0.5;
        /** Memory: the cases' averages, and this many times the root of the sum of the squares of what each may need above it. */
        public double memoryDeviations = 1.5;
        /** The cases' CPUs, as a part of the tester's. */
        public double cpuShare = 1.0;
        /** How many of the longest waiting cases are looked at. */
        public int look = 1500;
        /** Seconds after its first case during which a tester of unknown speed gets no long ones on trust. */
        public double measureSeconds = 180;
        /** Work of a storage at once at the start, at least, and the steps down (slow) and up (quick, and used up). */
        public double storageStart = 45, storageFloor = 20, storageDown = 0.06, storageUp = 0.03;
        /** Whether the suite's expected end also counts how long the CPUs need for all the computing. */
        public boolean cpuEnd = true;
        /** The books of CPUs and memory, those of the storage, and the room kept for the case that decides the end: each can be left out. */
        public boolean budgets = true, storageBudget = true, keepRoom = true;
    }

    /** What a tester is. Testers of one kind take the same time for a case. */
    public static final class Machine {
        public final String kind;
        public final double cpus;
        public final double memMb;
        /** At most this many cases at once. */
        public final double places;
        /** The storage its cases write to; testers with the same name share it. Empty: nobody else's, and no budget for it. */
        public final String storage;

        public Machine(String kind, double cpus, double memMb, double places, String storage) {
            this.kind = kind;
            this.cpus = Math.max(1, cpus);
            this.memMb = memMb;
            this.places = places;
            this.storage = storage == null ? "" : storage;
        }
    }

    /** A case that runs, or a test of somebody else. */
    static final class Running {
        final FleetQueue queue;
        final int id;
        final double since, meanMb, aboveMb, cpus, storagePart;
        /** For a test that is in no queue: how long it takes. */
        final double seconds;

        Running(FleetQueue queue, int id, double since, double seconds, double meanMb, double aboveMb, double cpus, double storagePart) {
            this.queue = queue;
            this.id = id;
            this.since = since;
            this.seconds = seconds;
            this.meanMb = meanMb;
            this.aboveMb = aboveMb;
            this.cpus = cpus;
            this.storagePart = storagePart;
        }

        /** Seconds until its expected end; one that is overdue may end at any time. */
        double remaining(Node n, double now) {
            return Math.max(5, since + (queue == null ? seconds : queue.expected(n, id)) - now);
        }
    }

    /** A tester and what runs there. */
    static final class Node {
        final String name;
        Machine machine;
        final List<Running> running = new ArrayList<>();
        /** Set from outside: fewer places for a while (a tester kept quiet); negative: those of the machine. */
        double placesNow = -1;

        Node(String name, Machine machine) {
            this.name = name;
            this.machine = machine;
        }

        double places() {
            return placesNow >= 0 ? Math.min(placesNow, machine.places) : machine.places;
        }

        double free() {
            return places() - running.size();
        }

        double busy() {
            return running.size() / Math.max(1, machine.places);
        }

        double cpusInUse() {
            double sum = 0;
            for (Running r : running) sum += r.cpus;
            return sum;
        }
    }

    /** What is known of a storage. */
    static final class Storage {
        double limit;
        boolean slow;
        double lastStep = Double.NEGATIVE_INFINITY;

        Storage(double limit) {
            this.limit = limit;
        }
    }

    public final Settings settings;
    final Map<String, Node> nodes = new LinkedHashMap<>();
    final Map<String, Storage> storages = new LinkedHashMap<>();
    final List<FleetQueue> queues = new ArrayList<>();

    public Fleet(Settings settings) {
        this.settings = settings;
    }

    // ------------------------------------------------------------------ testers

    /** A tester says what it is; its running cases stay. */
    public void tester(String name, Machine machine) {
        Node n = nodes.get(name);
        if (n == null) nodes.put(name, new Node(name, machine));
        else n.machine = machine;
        if (!machine.storage.isEmpty()) storages.computeIfAbsent(machine.storage, k -> new Storage(settings.storageStart));
    }

    public Machine machine(String name) {
        Node n = nodes.get(name);
        return n == null ? null : n.machine;
    }

    /** At most this many at once there for now; negative: as many as the machine has places for. */
    public void placesNow(String name, double places) {
        Node n = nodes.get(name);
        if (n != null) n.placesNow = places;
    }

    public int running(String name) {
        Node n = nodes.get(name);
        return n == null ? 0 : n.running.size();
    }

    /** Whether the storage answers slowly now, as its testers measure it. */
    public void storageSlow(String storage, boolean slow) {
        Storage s = storages.get(storage);
        if (s != null) s.slow = slow;
    }

    public double storageLimit(String storage) {
        Storage s = storages.get(storage);
        return s == null ? Double.POSITIVE_INFINITY : s.limit;
    }

    /** The sum of the storage parts of what runs on it. */
    public double storageInUse(String storage) {
        double sum = 0;
        for (Node n : nodes.values()) {
            if (n.machine.storage.equals(storage)) for (Running r : n.running) sum += r.storagePart;
        }
        return sum;
    }

    /** The limit follows the storage: down while it is slow; up while it is quick and the limit is what holds cases back. */
    void stepStorages(double now) {
        for (Map.Entry<String, Storage> e : storages.entrySet()) {
            Storage s = e.getValue();
            if (now - s.lastStep < 30) continue;
            s.lastStep = now;
            if (s.slow) s.limit = Math.max(settings.storageFloor, s.limit * (1 - settings.storageDown));
            else if (storageInUse(e.getKey()) > .9 * s.limit) s.limit *= 1 + settings.storageUp;
        }
    }

    // ------------------------------------------------------------------ memory

    /** Whether the memory is enough for what runs on n and one more. */
    boolean fits(Node n, double meanMb, double aboveMb) {
        double mean = meanMb, squares = aboveMb * aboveMb;
        for (Running r : n.running) {
            mean += r.meanMb;
            squares += r.aboveMb * r.aboveMb;
        }
        return mean + settings.memoryDeviations * Math.sqrt(squares) <= n.machine.memMb;
    }

    /** In how many seconds the memory will be enough, when the running cases end as expected: at the latest when all are over, for one case alone always starts. */
    double roomIn(Node n, double meanMb, double aboveMb, double now) {
        List<Running> left = new ArrayList<>(n.running);
        left.sort((a, b) -> Double.compare(a.remaining(n, now), b.remaining(n, now)));
        double mean = meanMb, squares = aboveMb * aboveMb;
        for (Running r : left) {
            mean += r.meanMb;
            squares += r.aboveMb * r.aboveMb;
        }
        for (Running r : left) {
            mean -= r.meanMb;
            squares = Math.max(0, squares - r.aboveMb * r.aboveMb);
            if (mean + settings.memoryDeviations * Math.sqrt(squares) <= n.machine.memMb) return r.remaining(n, now);
        }
        return left.isEmpty() ? 0 : left.get(left.size() - 1).remaining(n, now);
    }

    // ------------------------------------------------------------------ what runs

    /** A test of somebody else runs there; it counts like a case. What it returns goes to {@link #ended}. */
    public Object started(String name, double now, double seconds, double meanMb, double aboveMb, double cpus, double storagePart) {
        Running r = new Running(null, -1, now, seconds, meanMb, aboveMb, cpus, storagePart);
        Node n = nodes.get(name);
        if (n != null) n.running.add(r);
        return r;
    }

    public void ended(String name, Object running) {
        Node n = nodes.get(name);
        if (n != null) n.running.remove(running);
    }

    /** Seconds of work that wait in other requests' queues: they share the places. */
    double othersWaiting(FleetQueue mine, Collection<Node> on) {
        double sum = 0;
        for (FleetQueue q : queues) {
            if (q != mine && q.sharesOneOf(on)) sum += q.waitingSeconds();
        }
        return sum;
    }
}
