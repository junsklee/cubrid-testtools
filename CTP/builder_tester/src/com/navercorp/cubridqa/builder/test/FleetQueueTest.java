package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.scheduler.fleet.CaseTimes;
import com.navercorp.cubridqa.builder.scheduler.fleet.Fleet;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetCase;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetQueue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;

/**
 * The rule for who gets which case: what it must do in plain situations, and in some thousand random ones that every case runs to its
 * end once, that no tester gets more than it has room for, and that something always runs while something waits.
 */
public class FleetQueueTest {
    private static int checks;

    public static void main(String[] args) {
        if (args.length > 0) {                                // one random situation, told step by step
            for (int way = 0; way < 2; way++) {
                World w = randomWorld(new Random(Integer.parseInt(args[0])));
                w.plain = way == 1;
                w.trouble = way == 0 && Integer.parseInt(args[0]) % 3 == 0 ? new Random(Integer.parseInt(args[0])) : null;
                if (way == 0 && args.length > 1) w.fleet.settings.quietShare = Double.parseDouble(args[1]);
                w.told = true;
                System.out.println((way == 0 ? "the rule: " : "the longest first to whoever is free: ") + w.unknown + " " + w.describe());
                System.out.println("over at " + w.go());
            }
            return;
        }
        longestFirst();
        slowTester();
        expectedEnd();
        alike();
        fasterTesterThatIsFull();
        unknownTester();
        learnsSpeed();
        cpusAndMemory();
        roomForTheLongOne();
        noMemoryOnTheFasterOne();
        testerThatRests();
        roomOfAnotherRequest();
        storage();
        storages();
        ownLimit();
        twoRequests();
        comesBack();
        quietPlace();
        random(3000);
        System.out.println("FleetQueueTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ plain situations

    private static void longestFirst() {
        World w = new World();
        w.tester("a", "K", 8, 16000, 1, "");
        w.cases("K", 10, 500, 30, 200);
        check(w.order(0).equals("1 3 2 0"), "one tester: the longest first");

        w = new World();
        for (String t : new String[] {"a", "b", "c"}) w.tester(t, "K", 8, 16000, 1, "");
        w.cases("K", 100, 90, 80, 70, 60, 50);
        check(w.run(0) == 150, "three equal testers, one place each: 100+50, 90+60, 80+70, not " + w.now);
        w = new World();
        w.tester("a", "K", 8, 16000, 4, "");
        w.tester("b", "K", 8, 16000, 4, "");
        w.cases("K", 100, 100, 100, 100);
        w.start(0);
        check(w.at("a").size() == 2 && w.at("b").size() == 2, "equal testers share: " + w.where);
    }

    private static void slowTester() {
        // One case of 100 s, and short ones: the slow tester (3 times slower) must not get the long one, nor anything that ends too late
        World w = new World();
        w.tester("fast", "F", 8, 16000, 1, "");
        w.tester("slow", "S", 8, 16000, 1, "");
        w.cases("F", 100, 20, 20, 20, 20, 20, 20);
        w.cases("S", 300, 60, 60, 60, 60, 60, 60);
        w.start(0);
        check(w.where.get(0).equals("fast"), "the longest case goes to the fast tester: " + w.where);
        double end = w.go();
        check(end <= 180, "and all is over after 180 s, not " + end);

        // Both free, only one case left: it waits for nobody, the fast one takes it
        w = new World();
        w.tester("slow", "S", 8, 16000, 1, "");
        w.tester("fast", "F", 8, 16000, 1, "");
        w.cases("F", 100, 90);
        w.cases("S", 300, 270);
        check(w.run(0) == 190, "two cases: the fast tester takes both one after the other (190 s), not " + w.now);

        // The shortest time recorded decides, case by case: here each tester is the faster one for one of them
        w = new World();
        w.tester("a", "A", 8, 16000, 1, "");
        w.tester("b", "B", 8, 16000, 1, "");
        w.cases("A", 100, 200);
        w.cases("B", 200, 100);
        check(w.run(0) == 100, "each case goes where it takes 100 s, not 200: " + w.now);
    }

    private static void fasterTesterThatIsFull() {
        World w = new World();
        w.tester("fast", "F", 8, 16000, 1, "");
        w.tester("slow", "S", 8, 16000, 1, "");
        w.cases("F", 30, 100);
        w.cases("S", 90, 300);
        w.queue.started(0, "fast", 0);
        FleetQueue.Choice c = w.queue.next(0, t -> !t.equals("fast"));
        check(c == null, "in 30 s the fast tester has room, and the case ends there at 130 s: the slow one (300 s) does not get it");
        w.queue.finished(0, "fast", 30);
        c = w.queue.next(30, t -> true);
        check(c != null && c.tester.equals("fast"), "then it goes to the fast one");
        c = w.queue.next(30, t -> t.equals("slow"));
        check(c != null && c.tester.equals("slow"), "when the fast one is gone, and nothing runs there, the slow one gets it: nobody waits for a tester that is not there");
    }

    /** The expected end: a slow tester gets a case of 20 s, that takes it 60 s, when the suite lasts longer than that anyway. */
    private static void expectedEnd() {
        World w = new World();
        w.tester("fast", "F", 8, 16000, 1, "");
        w.tester("slow", "S", 8, 16000, 1, "");
        w.cases("F", 10, 100, 20);
        w.cases("S", 30, 300, 60);
        w.queue.started(0, "fast", 0);
        FleetQueue.Choice c = w.queue.next(0, t -> true);
        check(c != null && c.id == 2, "a case of 100 s waits for the fast one");

        w = new World();
        w.tester("fast", "F", 8, 16000, 2, "");
        w.tester("slow", "S", 8, 16000, 1, "");
        w.cases("F", 200, 10, 20);
        w.cases("S", 600, 30, 60);
        w.queue.started(0, "fast", 0);
        w.queue.started(1, "fast", 0);
        c = w.queue.next(0, t -> true);
        check(c != null && c.id == 2, "a case of 200 s runs on the fast one");

        w = new World();
        w.tester("gone", "G", 8, 16000, 1, "");
        w.tester("fast", "F", 8, 16000, 1, "");
        w.tester("slow", "S", 8, 16000, 1, "");
        for (String kind : new String[] {"G", "F", "S"}) {
            double[] s = new double[10];
            Arrays.fill(s, kind.equals("G") ? 10 : kind.equals("F") ? 100 : 230);
            w.cases(kind, s);
        }
        w.queue.started(0, "fast", 0);
        c = w.queue.next(0, t -> !t.equals("gone"));
        check(c != null && c.tester.equals("slow"), "a third tester, that would be faster than both, is not there: the end is not what it would be with it");
    }

    /** Of cases about as long as the first one a tester gets the one it is good at. */
    private static void alike() {
        World w = new World();
        w.tester("fast", "F", 8, 16000, 1, "");
        w.tester("slow", "S", 8, 16000, 1, "");
        double[] f = new double[40], s = new double[40];
        Arrays.fill(f, 90);
        Arrays.fill(s, 270);
        f[0] = 99;
        f[1] = 98;
        f[2] = 95;
        s[2] = 100;
        w.cases("F", f);
        w.cases("S", s);
        w.start(0);
        check(w.where.get(0) != null && w.where.get(0).equals("fast") && w.at("slow").equals(Collections.singletonList(2)), "the slow tester gets the case it is not slower with: " + w.where);
    }

    private static void unknownTester() {
        World w = new World();
        w.tester("known", "K", 8, 64000, 4, "");
        w.tester("new", "N", 8, 64000, 4, "");
        w.unknown.add("N");
        double[] s = new double[60];
        Arrays.fill(s, 60);
        s[0] = 1000;
        s[1] = 900;
        s[2] = 800;
        w.cases("K", s);
        w.cases("N", s);
        w.start(0);
        check(w.where.get(0).equals("known") && w.where.get(1).equals("known") && w.where.get(2).equals("known"), "the long ones go to the tester whose speed is known");
        check(!w.at("new").isEmpty(), "the new one gets cases too, to be measured");

        for (int testers = 1; testers <= 2; testers++) {
            w = new World();
            for (int i = 0; i < testers; i++) w.tester("new" + i, "N", 8, 64000, 1, "");
            w.unknown.add("N");
            w.cases("N", 500, 10, 60, 70);
            check(w.queue.next(0, t -> true).id == 0, "nobody knows the only kind of tester there is: the longest first, there is no better one to keep it for");
            check(w.run(0) == (testers == 1 ? 640 : 500), "and they are over after " + w.now);
        }

        // Two kinds that nobody knows: neither waits for the other, and both begin with short cases
        w = new World();
        w.tester("new", "N", 8, 64000, 3, "");
        w.tester("newer", "M", 8, 64000, 3, "");
        w.unknown.add("N");
        w.unknown.add("M");
        w.cases("N", 300, 300, 300, 300, 300, 300, 300, 300, 1000, 100, 90, 80);
        w.cases("M", 300, 300, 300, 300, 300, 300, 300, 300, 1000, 100, 90, 80);
        w.start(0);
        check(w.at("new").size() == 3 && w.at("newer").size() == 3, "all places are used: " + w.where);
        check(!w.where.containsKey(8) && w.where.containsKey(9) && w.where.containsKey(10) && w.where.containsKey(11), "the short ones first, the longest later: " + w.where);
        for (int id : new int[] {9, 10, 11}) w.finish(id, 200);
        w.start(200);
        check(w.where.containsKey(8), "after three minutes they are measured: the longest one starts");

        w = new World();
        for (String kind : new String[] {"N", "M"}) {
            w.tester("a " + kind, kind, 8, 4000, 20, "");
            w.unknown.add(kind);
            for (int i = 0; i < 100; i++) w.add(kind, new FleetCase(300, 1, 390, 390, 0, true));
        }
        w.ready();
        FleetQueue.Choice one = w.queue.next(0, t -> true);
        w.queue.started(one.id, one.tester, 0);
        check(!w.queue.next(0, t -> true).tester.equals(one.tester), "they take turns");
        w.queue.back(one.id);
        w.start(0);
        check(w.at("a N").size() == 10 && w.at("a M").size() == 10, "within their memory: " + w.at("a N").size() + ", " + w.at("a M").size());

        // Only another request's cases run on two kinds that nobody knows: one of ours has to measure them
        w = new World();
        w.tester("new", "N", 8, 64000, 4, "");
        w.tester("newer", "M", 8, 64000, 4, "");
        w.unknown.add("N");
        w.unknown.add("M");
        w.cases("N", 500);
        w.cases("M", 500);
        w.fleet.started("newer", 0, 100, 400, 100, .5, 0);
        FleetQueue.Choice c = w.queue.next(0, t -> true);
        check(c != null, "a tester that nobody knows, with somebody else's test: our only case starts beside it");
    }

    private static void learnsSpeed() {
        // Two testers of the same kind, but one takes three times as long: after some cases the long one left goes to the other
        World w = new World();
        w.tester("good", "K", 8, 64000, 1, "");
        w.tester("ill", "K", 8, 64000, 1, "");
        double[] s = new double[40];
        Arrays.fill(s, 100);
        w.cases("K", s);
        double now = 0;
        for (int i = 0; i < 20; i++) {
            w.queue.started(i, "ill", now);
            w.queue.finished(i, "ill", now += 300);
        }
        for (int i = 20; i < 38; i++) {
            w.queue.started(i, "good", now);
            w.queue.finished(i, "good", now += 100);
        }
        FleetQueue.Choice c = w.queue.next(now, t -> true);
        check(c.tester.equals("good") && Math.abs(c.seconds - 100) < 5, "the first one to the good tester, expected to take 100 s: " + c.seconds);
        w.queue.started(c.id, c.tester, now);
        check(w.queue.next(now, t -> true) == null, "the last one waits for it (200 s), for the ill one would take almost 300 s");

        // ... and nobody has to wait for the end of cases that take much too long
        w = new World();
        w.tester("ill", "K", 8, 64000, 5, "");
        w.tester("good", "K", 8, 64000, 5, "");
        w.cases("K", 200, 100, 100, 100, 100, 100);
        for (int i = 1; i < 6; i++) w.queue.started(i, i < 5 ? "ill" : "good", 0);
        w.queue.finished(5, "good", 100);
        c = w.queue.next(2000, t -> t.equals("ill"));
        check(c != null && c.seconds > 600, "four cases of 100 s run for 2,000 s already: this one will not take 200 s there but " + c.seconds);

        // ... cases that compute, and cases that wait, are learnt apart
        w = new World();
        w.tester("t", "K", 8, 64000, 1, "");
        w.add("K", new FleetCase(100, 95, 400, 500, 0, true));
        w.add("K", new FleetCase(100, 95, 400, 500, 0, true));
        w.add("K", new FleetCase(100, 0, 400, 500, 0, true));
        w.ready();
        w.queue.started(0, "t", 0);
        w.queue.finished(0, "t", 5000);
        c = w.queue.next(5000, t -> true);
        check(c.id == 1 && c.seconds > 400, "computing cases take longer there: " + c.seconds);
        w.queue.started(1, "t", 5000);
        w.queue.finished(1, "t", 5600);
        c = w.queue.next(5700, t -> true);
        check(c.id == 2 && c.seconds < 110, "those that wait do not: " + c.seconds);
    }

    private static void cpusAndMemory() {
        World w = new World();
        w.tester("t", "K", 8, 1000000, 100, "");
        for (int i = 0; i < 800; i++) w.add("K", new FleetCase(100 + i % 50, 100 + i % 50, 10, 10, 0, true));
        w.ready();
        w.start(0);
        check(w.at("t").size() == 8, "cases that compute all the time: as many as there are CPUs, not " + w.at("t").size());

        // The CPUs are the limit, not the places: the end is later than those say, and a slower tester gets cases in time
        for (boolean count : new boolean[] {true, false}) {
            w = new World();
            w.fleet.settings.cpuEnd = count;
            w.tester("fast", "F", 4, 1000000, 40, "");
            w.tester("slow", "S", 4, 1000000, 40, "");
            for (int i = 0; i < 40; i++) {
                w.add("F", new FleetCase(100, 100, 10, 10, 0, true));
                w.add("S", new FleetCase(250, 250, 10, 10, 0, true));
            }
            w.ready();
            for (int i = 0; i < 4; i++) w.queue.started(i, "fast", 0);
            FleetQueue.Choice c = w.queue.next(0, t -> true);
            check(c.tester.equals(count ? "slow" : "fast"), "36 cases that need 900 s of 4 CPUs wait: the slow tester starts one that takes 250 s; without it the full one gets a fifth: " + c.tester);
        }

        w = new World();
        w.tester("t", "K", 800, 4000, 100, "");
        for (int i = 0; i < 800; i++) w.add("K", new FleetCase(100 + i % 50, 1, 400, 800, 0, true));
        w.ready();
        w.start(0);
        // 400 n + 1.5 * 400 * sqrt(n) <= 4000: n = 6 (3869)
        check(w.at("t").size() == 6, "memory: 6 cases of 400 to 800 MB in 4,000 MB, not " + w.at("t").size());

        w = new World();
        w.tester("t", "K", 8, 1000, 4, "");
        w.add("K", new FleetCase(100, 1, 5000, 6000, 0, true));
        w.ready();
        w.start(0);
        check(w.at("t").size() == 1, "a case that needs more than there is runs alone");
    }

    private static void roomForTheLongOne() {
        // A long case that needs most of the memory, and small ones that always fill it: it must not come last
        for (boolean keep : new boolean[] {true, false}) {
            World w = new World();
            w.fleet.settings.keepRoom = keep;
            w.tester("t", "K", 800, 4000, 20, "");
            w.add("K", new FleetCase(500, 1, 3000, 3000, 0, true));
            for (int i = 0; i < 60; i++) w.add("K", new FleetCase(50 + i % 7, 1, 390, 390, 0, true));
            w.ready();
            for (int i = 1; i <= 10; i++) w.queue.started(i, "t", 0);
            for (int i = 1; i <= 10; i++) w.put(i, "t", i * 5);
            double end = w.go();
            if (keep) check(end < 760, "room is kept for the long one: over after " + end);
            else check(end > 790, "(without it the end is later: " + end + ")");
        }
        // ... also for one that needs more than there is: it starts when it is alone
        World big = new World();
        big.tester("t", "K", 800, 4000, 20, "");
        big.add("K", new FleetCase(500, 1, 5000, 5000, 0, true));
        for (int i = 0; i < 60; i++) big.add("K", new FleetCase(50 + i % 7, 1, 390, 390, 0, true));
        big.ready();
        for (int i = 1; i <= 10; i++) big.queue.started(i, "t", 0);
        for (int i = 1; i <= 10; i++) big.put(i, "t", i * 5);
        while (!big.where.containsKey(0)) {
            double[] e = big.ends.poll();
            big.finish((int) e[1], e[0]);
            big.start(e[0]);
        }
        check(big.now <= 60, "it starts when those that run are over, after " + big.now);

        // Another request does not take the room away either
        World w = new World();
        w.tester("t", "K", 800, 4000, 20, "");
        w.add("K", new FleetCase(500, 1, 3000, 3000, 0, true));
        w.ready();
        FleetQueue small = new FleetQueue(w.fleet, Collections.singletonList("t"), names(100), new Same(new FleetCase(60, 1, 390, 390, 0, true)));
        for (int i = 0; i < 10; i++) small.started(i, "t", 0);
        check(w.queue.next(1, t -> true) == null, "no room yet");
        small.finished(0, "t", 30);
        check(small.next(30, t -> true) == null, "a small case of the other request would end after the room is there: it waits");
        for (int i = 1; i < 10; i++) small.finished(i, "t", 60);
        check(w.queue.next(60, t -> true) != null, "the long one starts");
        w.queue.started(0, "t", 60);
        check(small.next(61, t -> true) != null, "then the small ones go on beside it");
    }

    private static void noMemoryOnTheFasterOne() {
        // Long cases of which only one fits into a tester's memory: the one that is a little slower takes some, for the other has no room for long
        for (double slower : new double[] {1.04, 1.06, 1.15}) {
            World w = new World();
            w.tester("fast", "F", 8, 14500, 12, "");
            w.tester("slow", "S", 8, 14500, 12, "");
            for (int i = 0; i < 4; i++) {
                w.add("F", new FleetCase(1200, 20, 8000, 9500, 0, true));
                w.add("S", new FleetCase(1200 * slower, 20, 8000, 9500, 0, true));
            }
            w.ready();
            check(w.run(0) <= 2 * 1200 * slower + 60, "two on each: " + slower + " times slower, over after " + w.now);
        }
    }

    private static void testerThatRests() {
        for (String state : new String[] {"full", "rests"}) {
            World w = new World();
            w.tester("fast", "F", 8, 16000, 12, "");
            w.tester("slow", "S", 8, 16000, 12, "");
            w.cases("F", 60, 1200, 1100);
            w.cases("S", 72, 1440, 1320);
            w.queue.started(0, "fast", 0);
            FleetQueue.Choice c = w.queue.next(0, t -> !state.equals("rests") || t.equals("slow"), t -> t.equals("slow"));
            if (state.equals("full")) check(c == null, "the faster tester has a place in a minute");
            else check(c != null && c.tester.equals("slow") && c.id == 1, "nobody waits for one that rests or is gone, though a case still runs there");
        }
    }

    private static void roomOfAnotherRequest() {
        // The first request keeps the room on b for its big case; then b is no tester for it any more. The other one must get b
        World w = new World();
        w.tester("a", "K", 8, 14500, 12, "");
        w.tester("b", "K", 8, 14500, 12, "");
        w.add("K", new FleetCase(3000, 20, 9000, 9500, 0, true));
        w.add("K", new FleetCase(3000, 20, 9000, 9500, 0, true));
        w.add("K", new FleetCase(300, 20, 9000, 9500, 0, true));
        w.add("K", new FleetCase(60, 5, 300, 400, 0, true));
        w.add("K", new FleetCase(60, 5, 300, 400, 0, true));
        w.count = 5;
        FleetQueue big = new FleetQueue(w.fleet, w.testers.keySet(), Arrays.asList("0", "1"), w, 1), other = new FleetQueue(w.fleet, w.testers.keySet(), Arrays.asList("2", "3", "4"), w);
        other.started(0, "b", 0);
        FleetQueue.Choice c = big.next(0, t -> true);
        check(c.tester.equals("a"), "a has the room");
        big.started(c.id, "a", 0);
        check(big.next(0, t -> true) == null, "b has not");
        other.finished(0, "b", 250);
        check(other.next(250, t -> t.equals("b")) == null, "it is kept for the big one");
        check(big.next(251, t -> !t.equals("b"), t -> false) == null, "b is too slow for a run alone now");
        check(other.next(251, t -> t.equals("b")) != null, "nobody keeps it any more");
    }

    private static void storage() {
        for (boolean budget : new boolean[] {true, false}) {
            World w = new World();
            if (budget) w.fleet.settings.storageWork.put("disk", 10.0);
            w.tester("a", "K", 800, 1000000, 40, "disk");
            w.tester("b", "K", 800, 1000000, 40, "disk");
            w.tester("c", "K", 800, 1000000, 40, "");
            for (int i = 0; i < 400; i++) w.add("K", new FleetCase(100, 1, 1, 1, 100, true));
            w.ready();
            w.start(0);
            int shared = w.at("a").size() + w.at("b").size();
            check(shared == (budget ? 10 : 80), "cases that only wait for the storage, on two testers that share it: " + shared);
            check(w.at("c").size() == 40, "the third one has its own");
            check(w.fleet.storageInUse("disk") == shared, "the books: " + w.fleet.storageInUse("disk"));
        }
    }

    private static void storages() {
        // Two storages with a limit each, the second one's by "*", and a tester with a disk of its own
        World w = new World();
        w.fleet.settings.storageWork.put("one", 10.0);
        w.fleet.settings.storageWork.put("*", 25.0);
        w.tester("a", "K", 800, 1000000, 40, "one");
        w.tester("b", "K", 800, 1000000, 40, "one");
        w.tester("c", "K", 800, 1000000, 40, "two");
        w.tester("d", "K", 800, 1000000, 40, "two");
        w.tester("e", "K", 800, 1000000, 40, "");
        for (int i = 0; i < 400; i++) w.add("K", new FleetCase(100, 1, 1, 1, 100, true));
        for (int i = 0; i < 400; i++) w.add("K", new FleetCase(50, 1, 1, 1, 0, true));
        w.ready();
        w.start(0);
        check(w.fleet.storageInUse("one") == 10 && w.fleet.storageInUse("two") == 25, "each storage up to its own limit: " + w.fleet.storageInUse("one") + ", " + w.fleet.storageInUse("two"));
        for (String t : new String[] {"a", "b", "c", "d"}) check(w.at(t).size() == 40, "the rest of its places has cases that leave the storage alone: " + t + " " + w.at(t).size());
        int waits = 0;
        for (int i : w.at("e")) if (i < 400) waits++;
        check(waits == 40, "a disk of its own has no limit: " + waits);
        w.tester("f", "K", 800, 1000000, 40, "three");
        check(w.fleet.storageLimit("three") == 25 && w.fleet.storageLimit("") == Double.POSITIVE_INFINITY, "one that is added later has a limit at once");
    }

    private static void ownLimit() {
        // The repeats of a request have a tester nearly to themselves: one of them at a time, beside the suite's cases
        World w = new World();
        w.tester("t", "K", 8, 64000, 4, "");
        w.cases("K", 100, 100, 100, 100, 100, 100, 100, 100);
        w.start(0);
        check(w.at("t").size() == 4, "the suite fills its places");
        FleetQueue alone = new FleetQueue(w.fleet, Collections.singletonList("t"), names(3), new Same(new FleetCase(100, 1, 400, 500, 0, true)), 1);
        check(alone.next(0, t -> true) == null, "no place is free");
        w.fleet.placesNow("t", 3);
        w.finish(0, 50);
        check(alone.next(50, t -> true) == null && w.queue.next(50, t -> true) == null, "three may run now, and three do");
        w.finish(1, 60);
        FleetQueue.Choice c = alone.next(60, t -> true);
        check(c != null, "one place is free: a repeat starts beside two others");
        alone.started(c.id, "t", 60);
        w.finish(2, 70);
        check(alone.next(70, t -> true) == null, "a second one does not");
        check(w.queue.next(70, t -> true) != null, "the suite may");
        alone.close();
        check(w.fleet.running("t") == 1, "a request that is over leaves nothing in the books: " + w.fleet.running("t"));
    }

    private static void twoRequests() {
        // Another request's waiting work counts: the end is later, so a slow tester may take more
        World w = new World();
        w.tester("fast", "F", 8, 64000, 1, "");
        w.tester("slow", "S", 8, 64000, 1, "");
        w.cases("F", 100, 100);
        w.cases("S", 240, 240);
        w.start(0);
        check(w.at("slow").isEmpty(), "alone: both go to the fast one, 200 s");
        w = new World();
        w.tester("fast", "F", 8, 64000, 1, "");
        w.tester("slow", "S", 8, 64000, 1, "");
        FleetQueue other = new FleetQueue(w.fleet, Arrays.asList("fast", "slow"), names(20), new Same(new FleetCase(100, 1, 400, 500, 0, true)));
        check(other.next(0, t -> true) != null, "the other request looks for work too");
        w.cases("F", 100, 100);
        w.cases("S", 240, 240);
        w.start(0);
        check(!w.at("slow").isEmpty(), "with another request's 20 cases waiting nobody leaves the slow one idle");
    }

    private static void comesBack() {
        World w = new World();
        w.tester("a", "K", 8, 64000, 2, "");
        w.cases("K", 100, 50, 20);
        FleetQueue.Choice c = w.queue.next(0, t -> true);
        w.queue.started(c.id, c.tester, 0);
        check(w.queue.running() == 1 && w.queue.waiting() == 2 && !w.queue.waits(0), "it runs");
        w.queue.back(c.id);
        w.queue.back(c.id);
        check(w.queue.running() == 0 && w.queue.waiting() == 3 && w.queue.waits(0) && w.fleet.running("a") == 0, "it waits again, once");
        check(w.queue.next(1, t -> true).id == 0, "and is the next one");
        w.queue.dropped(0);
        w.queue.dropped(0);
        check(w.queue.waiting() == 2 && w.queue.next(1, t -> true).id == 1, "a dropped one is not");
        w.queue.started(1, "a", 1);
        try {
            w.queue.started(1, "a", 1);
            check(false, "a case cannot start twice");
        } catch (IllegalStateException e) {
            checks++;
        }
        check(w.queue.next(1, t -> false) == null, "no tester takes cases: nothing starts");
    }

    // ------------------------------------------------------------------ random situations

    /** A world with one case of 2,000 s that decides the end, 100 small ones, 50 of 200 s and 20 short ones that compute on two CPUs. */
    private static World quietWorld(double share) {
        World w = new World();
        w.fleet.settings.quietShare = share;
        w.tester("a", "K", 8, 1000000, 12, "");
        w.tester("b", "K", 8, 1000000, 12, "");
        w.add("K", new FleetCase(2000, 1900, 10, 10, 0, true));
        for (int i = 0; i < 100; i++) w.add("K", new FleetCase(30, 3, 10, 10, 0, true));
        for (int i = 0; i < 50; i++) w.add("K", new FleetCase(200, 150, 10, 10, 0, true));
        for (int i = 0; i < 20; i++) w.add("K", new FleetCase(40, 80, 10, 10, 0, true));
        w.ready();
        return w;
    }

    private static boolean small(World w, int id) {
        FleetCase c = w.figures.get("K").get(id);
        return c.seconds <= 60 && c.cpuSeconds / c.seconds < 1;
    }

    private static void quietPlace() {
        for (double share : new double[] {.6, 0}) {
            World w = quietWorld(share);
            FleetQueue.Choice c = w.queue.next(0, t -> true);
            check(c.id == 0 && c.quiet == (share > 0), "the case that decides the end comes first, and wants a quiet place when that is on: " + c.quiet);
            w.start(0);
            String on = w.where.get(0);
            int big = 0;
            for (int id : w.at(on)) if (id != 0 && !small(w, id)) big++;
            if (share > 0) {
                check(big == 0 && w.at(on).size() > 1, "while it runs only small cases beside it: " + w.at(on));
                // to the end: whenever its tester gets a case, that one is small
                while (!w.ends.isEmpty() && w.where.containsKey(0)) {
                    double[] e = w.ends.poll();
                    w.finish((int) e[1], e[0]);
                    w.start(w.now);
                    for (int id : w.at(on)) check(id == 0 || small(w, id), "beside it, at " + w.now + ": only small cases, not " + id);
                }
                w.go();
                check(w.done.size() == w.count, "every case ran: " + w.done.size());
                check(w.now <= 2000 + 60, "and the suite ends with that case: " + w.now);
            } else {
                check(big > 0, "off: big ones beside it too");
            }
        }

        // A quiet place if there is one: b runs a case of 200 s, a is empty
        World w = quietWorld(.6);
        w.queue.started(101, "b", 0);
        w.put(101, "b", 200);
        FleetQueue.Choice c = w.queue.next(0, t -> true);
        check(c.id == 0 && c.tester.equals("a"), "the long case goes to the tester without a big one: " + c.tester);
        // ... and where there is none, it starts all the same
        w = quietWorld(.6);
        w.queue.started(101, "a", 0);
        w.queue.started(102, "b", 0);
        c = w.queue.next(0, t -> true);
        check(c != null && c.id == 0, "no quiet place anywhere: it starts all the same");
        w.queue.started(c.id, c.tester, 0);
        String other = c.tester.equals("a") ? "b" : "a";
        c = w.queue.next(0, t -> true);
        check(c != null && (c.tester.equals(other) || small(w, c.id)), "the next big one goes to the other tester: " + (c == null ? null : c.tester + " " + c.id));

        // ... even when the busy one is a little faster: a runs a case of 200 s, b is empty and 4.5% slower
        w = new World();
        w.fleet.settings.quietShare = .6;
        w.tester("a", "F", 8, 1000000, 12, "");
        w.tester("b", "S", 8, 1000000, 12, "");
        w.add("F", new FleetCase(2000, 1900, 10, 10, 0, true));
        w.add("S", new FleetCase(2090, 1990, 10, 10, 0, true));
        for (int i = 0; i < 10; i++) {
            w.add("F", new FleetCase(200, 150, 10, 10, 0, true));
            w.add("S", new FleetCase(200, 150, 10, 10, 0, true));
        }
        w.ready();
        w.queue.started(1, "a", 0);
        c = w.queue.next(0, t -> true);
        check(c.id == 0 && c.tester.equals("b") && c.quiet, "the quiet place on b, not beside a big one on a: " + c.tester);

        // Too few places elsewhere for the rest: b has one, and 20 cases of 200 s wait (4,000 s of work against 2,000)
        w = new World();
        w.fleet.settings.quietShare = .6;
        w.tester("a", "K", 8, 1000000, 12, "");
        w.tester("b", "K", 8, 1000000, 1, "");
        w.add("K", new FleetCase(2000, 1900, 10, 10, 0, true));
        for (int i = 0; i < 20; i++) w.add("K", new FleetCase(200, 150, 10, 10, 0, true));
        w.ready();
        w.start(0);
        check(w.where.get(0).equals("a") && w.at("a").size() > 1, "the quiet place is lifted when the others cannot do the rest in time: " + w.at("a"));

        // A case without figures is no case for a quiet place: its time is a guess
        w = new World();
        w.fleet.settings.quietShare = .6;
        w.tester("a", "K", 8, 1000000, 12, "");
        w.tester("b", "K", 8, 1000000, 12, "");
        w.add("K", new FleetCase(2000, 1900, 10, 10, 0, false));
        for (int i = 0; i < 20; i++) w.add("K", new FleetCase(200, 150, 10, 10, 0, true));
        w.ready();
        c = w.queue.next(0, t -> true);
        check(c.id == 0 && !c.quiet, "a case without figures gets no quiet place");

        // Another request's case on the quiet tester must be small too
        w = quietWorld(.6);
        FleetQueue other2 = new FleetQueue(w.fleet, w.testers.keySet(), Arrays.asList("101", "1"), w);
        c = w.queue.next(0, t -> t.equals("a"));
        w.queue.started(c.id, "a", 0);
        w.queue.started(102, "b", 0);                         // b is full for the moment, but there
        FleetQueue.Choice o = other2.next(0, t -> true, t -> t.equals("a"));
        check(o != null && o.test.equals("1") && o.tester.equals("a"), "a request of somebody else gets only its small case there: " + (o == null ? null : o.test));
        other2.started(o.id, "a", 0);
        check(other2.next(0, t -> true, t -> t.equals("a")) == null, "and not its big one: it can wait for b");
        // with nobody else to do it, the quiet place is lifted
        o = other2.next(0, t -> t.equals("a"), t -> t.equals("a"));
        check(o != null && o.test.equals("101"), "no other tester: the big one starts beside the long case all the same");
        other2.close();
    }

    private static void random(int situations) {
        double rule = 0, plain = 0;
        for (int seed = 0; seed < situations; seed++) {
            double[] ends = new double[2];
            int unknownKinds = 0;
            for (int way = 0; way < 2; way++) {
                World w = randomWorld(new Random(seed));
                unknownKinds = w.unknown.size();
                if (way == 0 && seed % 5 == 1) w.fleet.settings.quietShare = .6;
                if (way == 1) w.plain = true;
                else w.trouble = seed % 3 == 0 ? new Random(seed) : null;
                ends[way] = w.go();
                check(w.done.size() == w.count && w.queue.waiting() == 0 && w.queue.running() == 0, "situation " + seed + ": every case ran to its end once: " + w.done.size() + " of " + w.count);
                for (String t : w.testers.keySet()) check(w.fleet.running(t) == 0, "situation " + seed + ": nothing is left on " + t);
            }
            if (seed % 3 != 0) {
                rule += ends[0];
                plain += ends[1];
                // with several kinds that nobody knows the longest case can go to the slowest one: 3.2 times slower at most
                check(ends[0] < (unknownKinds > 1 ? 3.2 : 1.6) * ends[1] + 60, "situation " + seed + ": " + ends[0] + " s, the longest first to whoever is free: " + ends[1]);
            }
        }
        System.out.println("random situations: the rule needs " + rule / plain + " of the time of the longest first to whoever is free");
        check(rule < .97 * plain, "on average the rule is better than the longest first to whoever is free: " + rule / plain);
    }

    private static World randomWorld(Random r) {
        World w = new World();
        if (r.nextBoolean()) w.fleet.settings.storageWork.put("disk", 45.0);
        int kinds = 1 + r.nextInt(3), testers = 1 + r.nextInt(8), count = 20 + r.nextInt(180);
        double[] speed = new double[kinds];
        for (int k = 0; k < kinds; k++) speed[k] = k == 0 ? 1 : .7 + 2.5 * r.nextDouble();
        for (int t = 0; t < testers; t++) {
            int k = r.nextInt(kinds);
            w.tester("t" + t, "K" + k, 4 + r.nextInt(13), 8000 + r.nextInt(24000), 1 + r.nextInt(12), r.nextInt(3) == 0 ? "" : "s" + r.nextInt(2));
        }
        boolean unknown = r.nextInt(3) == 0, all = r.nextInt(3) == 0;
        for (int k = 0; unknown && k < kinds; k++) if (all || k == kinds - 1) w.unknown.add("K" + k);
        for (int i = 0; i < count; i++) {
            double s = 5 + 40 * Math.exp(r.nextGaussian()), cpu = r.nextDouble(), mean = 100 + 600 * r.nextDouble();
            if (r.nextInt(30) == 0) s *= 10;
            for (int k = 0; k < kinds; k++) {
                double there = s * (1 - cpu) + s * cpu * speed[k];
                w.truth.computeIfAbsent("K" + k, x -> new ArrayList<>()).add(there * (.8 + .4 * r.nextDouble()));
                boolean guess = w.unknown.contains("K" + k);
                w.add("K" + k, new FleetCase(guess ? s : there, s * cpu * (guess ? 1 : speed[k]), mean, mean * (1 + r.nextDouble()), s * (1 - cpu) * r.nextDouble(), true));
            }
        }
        w.ready();
        return w;
    }

    // ------------------------------------------------------------------ a small world

    private static final class Same implements CaseTimes {
        private final FleetCase figures;

        Same(FleetCase figures) {
            this.figures = figures;
        }

        @Override
        public FleetCase on(String kind, String test) {
            return figures;
        }

        @Override
        public boolean knows(String kind) {
            return true;
        }
    }

    private static List<String> names(int n) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < n; i++) names.add(String.valueOf(i));
        return names;
    }

    private static final class World implements CaseTimes {
        final Fleet fleet = new Fleet(new Fleet.Settings());
        final Map<String, Fleet.Machine> testers = new LinkedHashMap<>();
        final Map<String, List<FleetCase>> figures = new HashMap<>();
        /** What the cases really take, when it is not what the figures say. */
        final Map<String, List<Double>> truth = new HashMap<>();
        final Set<String> unknown = new HashSet<>();
        final Map<Integer, String> where = new HashMap<>();
        final Set<Integer> done = new HashSet<>();
        final PriorityQueue<double[]> ends = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        final Map<Integer, Integer> tries = new HashMap<>();
        FleetQueue queue;
        int count;
        double now;
        /** The longest first to whoever is free, for comparison. */
        boolean plain;
        /** Testers refuse cases, lose them and go away for a while. */
        Random trouble;
        final Map<String, Double> awayUntil = new HashMap<>();

        boolean told;

        String describe() {
            StringBuilder b = new StringBuilder();
            for (Map.Entry<String, Fleet.Machine> t : testers.entrySet()) {
                Fleet.Machine m = t.getValue();
                b.append(String.format("%n   %s: %s, %.0f CPUs, %.0f MB, %.0f places, storage '%s'", t.getKey(), m.kind, m.cpus, m.memMb, m.places, m.storage));
            }
            return b.toString();
        }

        void tester(String name, String kind, double cpus, double mem, double places, String storage) {
            Fleet.Machine m = new Fleet.Machine(kind, cpus, mem, places, storage);
            testers.put(name, m);
            fleet.tester(name, m);
        }

        void add(String kind, FleetCase c) {
            figures.computeIfAbsent(kind, k -> new ArrayList<>()).add(c);
        }

        /** Cases that take so long, need little, and compute hardly. */
        void cases(String kind, double... seconds) {
            for (double s : seconds) add(kind, new FleetCase(s, .1, 100, 100, 0, true));
            Set<String> kinds = new HashSet<>();
            for (Fleet.Machine m : testers.values()) kinds.add(m.kind);
            if (figures.keySet().containsAll(kinds)) ready();
        }

        void ready() {
            count = figures.values().iterator().next().size();
            queue = new FleetQueue(fleet, testers.keySet(), names(count), this);
        }

        @Override
        public FleetCase on(String kind, String test) {
            return figures.get(kind).get(Integer.parseInt(test));
        }

        @Override
        public boolean knows(String kind) {
            return !unknown.contains(kind);
        }

        List<Integer> at(String tester) {
            List<Integer> there = new ArrayList<>();
            for (Map.Entry<Integer, String> e : where.entrySet()) if (e.getValue().equals(tester)) there.add(e.getKey());
            return there;
        }

        /** Starts whatever may start now. */
        void start(double at) {
            now = at;
            while (true) {
                FleetQueue.Choice c = plain ? plainChoice() : queue.next(now, t -> awayUntil.getOrDefault(t, 0.0) <= now);
                if (c == null) break;
                check(!where.containsKey(c.id) && !done.contains(c.id), "a case that runs or is over does not start again: " + c.id);
                check(awayUntil.getOrDefault(c.tester, 0.0) <= now, "a tester that takes no cases gets none");
                roomFor(c);
                if (told) System.out.printf("%6.0f  case %d to %s, expected %.0f s, takes %.0f s, the end in %.0f s; %d wait%n", now, c.id, c.tester, c.seconds, took(c.id, c.tester), c.suiteEndsIn, queue.waiting());
                queue.started(c.id, c.tester, now);
                put(c.id, c.tester, took(c.id, c.tester));
            }
            boolean somebody = false;
            for (String t : testers.keySet()) somebody |= awayUntil.getOrDefault(t, 0.0) <= now;
            check(!where.isEmpty() || queue.waiting() == 0 || !somebody, "something runs while something waits");
        }

        /** The budgets, computed here once more. */
        private void roomFor(FleetQueue.Choice c) {
            Fleet.Machine m = testers.get(c.tester);
            List<Integer> there = at(c.tester);
            check(there.size() + 1 <= m.places, "a place is free on " + c.tester);
            if (there.isEmpty()) return;
            there.add(c.id);
            double mean = 0, squares = 0;
            for (int id : there) {
                FleetCase f = figures.get(m.kind).get(id);
                mean += f.meanMb;
                squares += (f.peakMb - f.meanMb) * (f.peakMb - f.meanMb);
            }
            check(mean + 1.5 * Math.sqrt(squares) <= m.memMb + 1e-6, "the memory of " + c.tester + " is enough");
        }

        private FleetQueue.Choice plainChoice() {
            String on = null;
            for (String t : testers.keySet()) if (on == null || at(t).size() / testers.get(t).places < at(on).size() / testers.get(on).places) on = t;
            if (at(on).size() + 1 > testers.get(on).places) return null;
            FleetQueue one = new FleetQueue(fleet, Collections.singletonList(on), names(count), this);
            for (int i = 0; i < count; i++) if (!queue.waits(i)) one.dropped(i);
            String t = on;
            FleetQueue.Choice c = one.next(now, x -> x.equals(t));
            one.close();
            return c;
        }

        private double took(int id, String tester) {
            String kind = testers.get(tester).kind;
            return truth.containsKey(kind) ? truth.get(kind).get(id) : figures.get(kind).get(id).seconds;
        }

        void put(int id, String tester, double seconds) {
            where.put(id, tester);
            int what = 0;
            if (trouble != null && tries.merge(id, 1, Integer::sum) < 4) {
                int dice = trouble.nextInt(40);
                if (dice == 0) {
                    what = 1;                                 // the tester has no room after all
                    seconds = 2;
                } else if (dice == 1) {
                    what = 2;                                 // the tester goes away, and the case with it
                    seconds *= trouble.nextDouble();
                }
            }
            ends.add(new double[] {now + seconds, id, what});
        }

        void finish(int id, double at) {
            now = at;
            queue.finished(id, where.remove(id), at);
            done.add(id);
        }

        /** Until everything is over; when that was. */
        double go() {
            start(now);
            while (!ends.isEmpty() || queue.waiting() > 0) {
                double tick = now + 30;
                if (ends.isEmpty() || ends.peek()[0] > tick) {
                    start(tick);
                } else {
                    double[] e = ends.poll();
                    int id = (int) e[1];
                    if (e[2] == 0) {
                        finish(id, e[0]);
                    } else {
                        String t = where.remove(id);
                        queue.back(id);
                        if (e[2] == 2) awayUntil.put(t, e[0] + 100);
                        else awayUntil.put(t, e[0] + 10);
                        now = e[0];
                    }
                    start(now);
                }
                check(now < 1e6, "it ends");
            }
            return now;
        }

        double run(double at) {
            now = at;
            return go();
        }

        /** The cases in the order in which they end on one tester with one place. */
        String order(double at) {
            now = at;
            StringBuilder b = new StringBuilder();
            for (FleetQueue.Choice c; (c = queue.next(now, t -> true)) != null; ) {
                queue.started(c.id, c.tester, now);
                queue.finished(c.id, c.tester, now += took(c.id, c.tester));
                b.append(b.length() == 0 ? "" : " ").append(c.id);
            }
            return b.toString();
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
