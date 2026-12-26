package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.scheduler.Assignment;
import com.navercorp.cubridqa.builder.scheduler.NodeSnapshot;
import com.navercorp.cubridqa.builder.scheduler.TestInstance;
import com.navercorp.cubridqa.builder.scheduler.fleet.CaseTimes;
import com.navercorp.cubridqa.builder.scheduler.fleet.Fleet;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetCase;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetScheduler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The scheduler between SmartDispatch and the rule: what it makes of the testers' words, and of cases that come back. */
public class FleetSchedulerTest {
    private static int checks;
    private static long ms = 1_000_000;
    private static final Map<String, NodeSnapshot> SAID = new HashMap<>();
    private static final Map<String, Integer> LIMIT = new HashMap<>();
    private static final Set<String> NOT_NOW = new HashSet<>(), RESTS = new HashSet<>();

    private static final FleetScheduler.Testers TESTERS = new FleetScheduler.Testers() {
        @Override
        public NodeSnapshot healthy(String tester) {
            return SAID.get(tester);
        }

        @Override
        public boolean takes(String tester) {
            return !NOT_NOW.contains(tester);
        }

        @Override
        public boolean rests(String tester) {
            return RESTS.contains(tester);
        }

        @Override
        public int limit(String tester) {
            return LIMIT.getOrDefault(tester, -1);
        }
    };

    /** Case tN takes N seconds, everywhere, and waits for the storage all the time. */
    private static final CaseTimes TIMES = new CaseTimes() {
        @Override
        public FleetCase on(String kind, String test) {
            double s = Integer.parseInt(test.substring(1));
            return new FleetCase(s, .1, 100, 100, s, true);
        }

        @Override
        public boolean knows(String kind) {
            return true;
        }
    };

    public static void main(String[] args) throws IOException {
        order();
        refused();
        lost();
        drained();
        testers();
        storage();
        storageSetting();
        quietSetting();
        rests();
        twoRequests();
        ruleFails();
        System.out.println("FleetSchedulerTest: " + checks + " checks passed");
    }

    private static void order() {
        FleetScheduler s = scheduler(0, "a", "b");
        check(!s.hasPending() && s.getPendingCount() == 0 && !s.assignNext().isPresent() && s.drainPending().isEmpty(), "nothing yet");
        List<TestInstance> t = tests(30, 90, 60);
        s.offer(t);
        check(s.hasPending() && s.getPendingCount() == 3, "three wait");
        Assignment one = s.assignNext().get(), two = s.assignNext().get();
        check(one.getTest() == t.get(1) && two.getTest() == t.get(2) && !one.getTargetNodeId().equals(two.getTargetNodeId()), "the longest first, each to another tester: " + one + " " + two);
        check(one.toString().contains("expected 90 s") && one.getScore() == 90, "the log says what was expected: " + one);
        Assignment three = s.assignNext().get();
        check(!s.assignNext().isPresent() && s.getPendingCount() == 0 && s.hasPending(), "none waits, but they run and may come back");
        for (Assignment a : Arrays.asList(one, two, three)) {
            s.over(a.getTest());
            check(s.hasPending(), "until it is over");
            s.finished(a.getTest());
        }
        check(!s.hasPending(), "all are over");
        s.finished(one.getTest());
        check(!s.hasPending(), "over twice is over");
        check(s.describeGroups().contains("a (K, 2 places, 16000 MB)"), "the testers in the log: " + s.describeGroups());
        s.close();
    }

    private static void refused() {
        FleetScheduler s = scheduler(0, "a", "b");
        List<TestInstance> t = tests(90);
        s.offer(t);
        Assignment a = s.assignNext().get();
        String first = a.getTargetNodeId();
        s.refused(a.getTest(), "the disk is busy");
        check(!s.assignNext().isPresent(), "the case is still on its way back");
        s.finished(a.getTest());
        check(s.hasPending() && s.getPendingCount() == 1, "it waits again");
        a = s.assignNext().get();
        check(a.getTest() == t.get(0) && !a.getTargetNodeId().equals(first), "the other tester gets it at once");
        s.refused(a.getTest(), "the disk is busy");
        s.finished(a.getTest());
        check(!s.assignNext().isPresent(), "both refused: nobody is asked for a while");
        ms += 9_000;
        check(!s.assignNext().isPresent(), "not after 9 s");
        ms += 2_000;
        a = s.assignNext().get();
        check(a != null, "after 10 s they are asked again");
        check(s.refusals().toString().equals("{a=1, b=1}"), "the refusals: " + s.refusals());
        s.close();

        // when one of its cases ends there is room again
        s = scheduler(0, "a");
        s.offer(tests(90, 80));
        Assignment runs = s.assignNext().get(), no = s.assignNext().get();
        s.refused(no.getTest(), "CPUs or memory in use");
        s.finished(no.getTest());
        check(!s.assignNext().isPresent(), "it refused one");
        s.over(runs.getTest());
        s.finished(runs.getTest());
        check(s.assignNext().get().getTest() == no.getTest(), "one of its cases ended: it gets the other one now");
        s.close();
    }

    private static void lost() {
        FleetScheduler s = scheduler(0, "a");
        List<TestInstance> t = tests(90, 80);
        s.offer(t);
        Assignment a = s.assignNext().get();
        s.offer(Collections.singletonList(a.getTest()));
        check(s.getPendingCount() == 2, "its placement was lost: it waits again");
        s.finished(a.getTest());
        check(s.getPendingCount() == 2, "and nothing else happens to it");
        a = s.assignNext().get();
        s.finished(a.getTest());
        check(s.getPendingCount() == 1 && s.assignNext().get().getTest() == t.get(1), "a case that ended without a word is over");
        s.close();
    }

    private static void drained() {
        FleetScheduler s = scheduler(0, "a");
        List<TestInstance> t = tests(90, 80, 70, 60);
        s.offer(t);
        Assignment a = s.assignNext().get();
        List<TestInstance> left = s.drainPending();
        check(left.equals(t.subList(1, 4)), "what waits, not what runs: " + left.size());
        check(s.hasPending() && s.getPendingCount() == 0, "one still runs");
        s.over(a.getTest());
        s.finished(a.getTest());
        check(!s.hasPending(), "that was all");
        s.close();
    }

    private static void testers() {
        FleetScheduler s = scheduler(0, "a", "b");
        SAID.remove("a");
        NOT_NOW.add("b");
        s.offer(tests(90, 80, 70, 60));
        check(!s.assignNext().isPresent(), "one tester is gone, the other takes nothing");
        check(s.describeGroups().contains("a (not there)"), "the log says so: " + s.describeGroups());
        NOT_NOW.clear();
        check(s.assignNext().get().getTargetNodeId().equals("b") && s.assignNext().get().getTargetNodeId().equals("b") && !s.assignNext().isPresent(), "two places on the one that is there");
        SAID.put("a", tester("a", "K", 2, ""));
        check(s.assignNext().get().getTargetNodeId().equals("a"), "the other one is back");
        LIMIT.put("a", 1);
        check(!s.assignNext().isPresent(), "it is kept quiet: one at a time");
        LIMIT.clear();
        check(s.assignNext().isPresent(), "no longer");
        s.close();

        // an older tester says less
        SAID.put("old", NodeSnapshot.builder().nodeId("old").status("healthy").maxConcurrentTests(1).cpuPct(800).memMb(16000).build());
        s = new FleetScheduler(new Fleet(new Fleet.Settings()), Arrays.asList("old", "b"), TESTERS, TIMES, 0, () -> ms);
        s.offer(tests(90, 80));
        check(s.assignNext().isPresent() && s.describeGroups().contains("old (old, 1 places"), "it is one of its own kind: " + s.describeGroups());
        s.close();

        // one that says neither CPUs nor memory refuses by itself what is too much
        SAID.put("silent", NodeSnapshot.builder().nodeId("silent").status("healthy").maxConcurrentTests(3).cpuPct(0).build());
        CaseTimes computing = new CaseTimes() {
            @Override
            public FleetCase on(String kind, String test) {
                double s = Integer.parseInt(test.substring(1));
                return new FleetCase(s, 2 * s, 100, 100, 0, true);
            }

            @Override
            public boolean knows(String kind) {
                return true;
            }
        };
        s = new FleetScheduler(new Fleet(new Fleet.Settings()), Collections.singletonList("silent"), TESTERS, computing, 0, () -> ms);
        s.offer(tests(90, 80, 70, 60));
        check(all(s) == 3, "all its places are used");
        s.close();
    }

    private static void storage() {
        Fleet.Settings settings = new Fleet.Settings();
        settings.storageWork.put("disk", 10.0);
        Fleet fleet = new Fleet(settings);
        for (String t : new String[] {"a", "b", "c"}) SAID.put(t, tester(t, "K", 100, "disk"));
        SAID.put("d", tester("d", "K", 7, "other"));
        FleetScheduler s = new FleetScheduler(fleet, Arrays.asList("a", "b", "c", "d"), TESTERS, TIMES, 0, () -> ms);
        int[] long1 = new int[400];
        Arrays.fill(long1, 90);
        s.offer(tests(long1));
        check(all(s) == 17, "ten at once on the storage of three testers, and all places of the one whose storage has no limit");
        s.close();
        check(fleet.running("a") + fleet.running("b") + fleet.running("c") + fleet.running("d") == 0, "the request is over: nothing is left in the books");
    }

    private static void storageSetting() throws IOException {
        Map<String, Double> want = new HashMap<>();
        check(storageSetting("").equals(want) && storageSetting("regression_storage_work=\n").equals(want), "no storage has a limit");
        want.put("one", 45.0);
        check(storageSetting("regression_storage_work=one:45\n").equals(want), "one storage");
        want.put("the:second", 7.5);
        check(storageSetting("regression_storage_work= one:45, the:second : 7.5 ,\n").equals(want), "two, the last colon counts");
        want.put("*", 45.0);
        check(storageSetting("regression_storage_work=one:45,the:second:7.5,*:45\n").equals(want), "and every other one");
        want.remove("*");
        check(storageSetting("regression_storage_work=one:45,the:second:7.5,three,four:,five:x,six:0,seven:-1,eight:NaN,:9, :9\n").equals(want), "what is no limit is left out");
    }

    /** regression_long_case_quiet and regression_long_case_share reach the books of the testers; the log names the quiet case. */
    private static void quietSetting() throws IOException {
        String[][] cases = {{"", "0.0"}, {"regression_long_case_quiet=true\n", "0.6"}, {"regression_long_case_quiet=TRUE\nregression_long_case_share=.8\n", "0.8"},
            {"regression_long_case_quiet=yes\nregression_long_case_share=.8\n", "0.0"}, {"regression_long_case_quiet=true\nregression_long_case_share=0\n", "0.6"},
            {"regression_long_case_quiet=true\nregression_long_case_share=1.5\n", "0.6"}, {"regression_long_case_quiet=true\nregression_long_case_share=x\n", "0.6"},
            {"regression_long_case_quiet=false\nregression_long_case_share=1\n", "0.0"}, {"regression_long_case_quiet=true\nregression_long_case_share=1\n", "1.0"}};
        for (String[] c : cases) {
            Path f = Files.createTempFile("fleet_scheduler_test", ".conf");
            try {
                Files.write(f, ("cubrid_src_dir=" + f + ".src\nshell_tc_dir=" + f.getParent() + "\n" + c[0]).getBytes(StandardCharsets.UTF_8));
                double share = new com.navercorp.cubridqa.builder.scheduler.ClusterScheduler(new BuilderConfig(f.toString()), null, x -> false).fleet().settings.quietShare;
                check(share == Double.parseDouble(c[1]), c[0] + ": " + share);
            } finally {
                Files.delete(f);
            }
        }
        Fleet.Settings set = new Fleet.Settings();
        set.quietShare = .6;
        FleetScheduler s = new FleetScheduler(new Fleet(set), Arrays.asList("a", "b"), TESTERS, new CaseTimes() {
            @Override
            public FleetCase on(String kind, String test) {
                return new FleetCase(test.equals("t900") ? 900 : 30, 1, 10, 10, 0, true);
            }

            @Override
            public boolean knows(String kind) {
                return true;
            }
        }, 0, () -> 0);
        List<TestInstance> t = tests(900, 30, 31);
        s.offer(t);
        Assignment one = s.assignNext().get(), two = s.assignNext().get();
        check(one.toString().contains("only small cases beside it") && !two.toString().contains("beside it"), "the log names the quiet case: " + one + " / " + two);
    }

    private static Map<String, Double> storageSetting(String conf) throws IOException {
        Path f = Files.createTempFile("fleet_scheduler_test", ".conf");
        try {
            Files.write(f, ("cubrid_src_dir=" + f + ".src\nshell_tc_dir=" + f.getParent() + "\n" + conf).getBytes(StandardCharsets.UTF_8));
            return new BuilderConfig(f.toString()).getRegressionStorageWork();
        } finally {
            Files.delete(f);
        }
    }

    /** The faster tester takes no case now. When it is only full, the long case waits for its next place; when it rests, for nothing. */
    private static void rests() {
        CaseTimes slower = new CaseTimes() {
            @Override
            public FleetCase on(String kind, String test) {
                double s = Integer.parseInt(test.substring(1)) * (kind.equals("S") ? 1.2 : 1);
                return new FleetCase(s, .1, 100, 100, 0, true);
            }

            @Override
            public boolean knows(String kind) {
                return true;
            }
        };
        for (boolean rests : new boolean[] {false, true}) {
            SAID.clear();
            NOT_NOW.clear();
            LIMIT.clear();
            SAID.put("a", tester("a", "F", 1, ""));
            SAID.put("b", tester("b", "S", 1, ""));
            FleetScheduler s = new FleetScheduler(new Fleet(new Fleet.Settings()), Arrays.asList("a", "b"), TESTERS, slower, 0, () -> ms);
            s.offer(tests(1200, 1100));
            NOT_NOW.add("b");
            check(s.assignNext().get().getTargetNodeId().equals("a"), "the longest goes to the faster one");
            ms += 1_190_000;
            NOT_NOW.clear();
            NOT_NOW.add("a");
            if (rests) RESTS.add("a");
            check(s.assignNext().isPresent() == rests, rests ? "nobody waits for a tester that rests" : "in ten seconds the faster one has a place");
            RESTS.clear();
            NOT_NOW.clear();
            s.close();
        }
    }

    private static void twoRequests() {
        Fleet fleet = new Fleet(new Fleet.Settings());
        SAID.clear();
        SAID.put("a", tester("a", "K", 3, ""));
        FleetScheduler suite = new FleetScheduler(fleet, Collections.singletonList("a"), TESTERS, TIMES, 0, () -> ms);
        FleetScheduler alone = new FleetScheduler(fleet, Collections.singletonList("a"), TESTERS, TIMES, 1, () -> ms);
        suite.offer(tests(90, 80, 70));
        alone.offer(tests(50, 40));
        suite.assignNext();
        suite.assignNext();
        check(alone.assignNext().isPresent(), "a repeat gets the place that is free");
        check(!suite.assignNext().isPresent(), "the suite none: the two share the tester's places");
        SAID.put("a", tester("a", "K", 5, ""));
        check(!alone.assignNext().isPresent(), "one repeat at a time there, though there is room");
        check(suite.assignNext().isPresent(), "for the suite");
        alone.close();
        suite.close();
    }

    /** The rule fails, or keeps everything back: each case still goes to a tester once, and comes back when it is refused. */
    private static void ruleFails() {
        for (boolean fails : new boolean[] {true, false}) {
            scheduler(0, "a", "b");
            boolean[] now = new boolean[1];
            CaseTimes nonsense = new CaseTimes() {
                @Override
                public FleetCase on(String kind, String test) {
                    if (fails && !now[0]) {
                        now[0] = true;
                        throw new IllegalStateException("a mistake");
                    }
                    return new FleetCase(Double.NaN, .1, 100, 100, 0, true);
                }

                @Override
                public boolean knows(String kind) {
                    return true;
                }
            };
            FleetScheduler s = new FleetScheduler(new Fleet(new Fleet.Settings()), Arrays.asList("a", "b", "gone"), TESTERS, nonsense, 1, () -> ms);
            s.offer(tests(90, 80, 70));
            if (!fails) {
                check(!s.assignNext().isPresent(), "it keeps all back");
                ms += 179_000;
                check(!s.assignNext().isPresent(), "for a while");
                NOT_NOW.addAll(Arrays.asList("a", "b"));
                ms += 60_000;
                check(!s.assignNext().isPresent(), "and nobody takes one");
                NOT_NOW.clear();
                check(!s.assignNext().isPresent(), "that time does not count");
                ms += 180_000;
            }
            if (fails) {
                FleetScheduler many = new FleetScheduler(new Fleet(new Fleet.Settings()), Arrays.asList("a", "b"), TESTERS, nonsense, 0, () -> ms);
                many.offer(tests(9, 8, 7, 6));
                Set<String> on = new HashSet<>();
                for (int i = 0; i < 2; i++) on.add(many.assignNext().get().getTargetNodeId());
                check(on.size() == 2, "the tester with the fewest gets the next one: " + on);
                many.close();
                now[0] = false;
            }
            Assignment one = s.assignNext().get(), two = s.assignNext().get();
            check(!one.getTargetNodeId().equals(two.getTargetNodeId()) && !s.assignNext().isPresent(), "one on each, as the request asks");
            s.refused(one.getTest(), "full");
            s.finished(one.getTest());
            check(!s.assignNext().isPresent(), "the tester that refused is left alone for a while");
            s.over(two.getTest());
            s.finished(two.getTest());
            Set<String> went = new HashSet<>();
            for (int i = 0; i < 2; i++) {
                Assignment a = s.assignNext().get();
                check(a.getTargetNodeId().equals(two.getTargetNodeId()), "the other one goes on");
                went.add(a.getTestKey());
                s.over(a.getTest());
                s.finished(a.getTest());
            }
            check(!s.hasPending() && went.contains(one.getTestKey()) && went.size() == 2 && !went.contains(two.getTestKey()), "each has its run: " + went);
            s.close();
        }
    }

    // ------------------------------------------------------------------

    private static int all(FleetScheduler s) {
        int n = 0;
        while (s.assignNext().isPresent()) n++;
        return n;
    }

    private static FleetScheduler scheduler(int maxPerTester, String... testers) {
        SAID.clear();
        NOT_NOW.clear();
        LIMIT.clear();
        for (String t : testers) SAID.put(t, tester(t, "K", 2, ""));
        return new FleetScheduler(new Fleet(new Fleet.Settings()), Arrays.asList(testers), TESTERS, TIMES, maxPerTester, () -> ms);
    }

    private static NodeSnapshot tester(String name, String kind, int places, String storage) {
        return NodeSnapshot.builder().nodeId(name).status("healthy").maxConcurrentTests(places).cpuPct(800).memMb(16000).machine(kind, 8, storage).build();
    }

    private static List<TestInstance> tests(int... seconds) {
        List<TestInstance> t = new ArrayList<>();
        for (int s : seconds) t.add(TestInstance.builder().testKey("t" + s).commit("c").baseline("b").build());
        return t;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
