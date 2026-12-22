package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.scheduler.Assignment;
import com.navercorp.cubridqa.builder.scheduler.GroupMix;
import com.navercorp.cubridqa.builder.scheduler.NodeDirectory;
import com.navercorp.cubridqa.builder.scheduler.NodeSnapshot;
import com.navercorp.cubridqa.builder.scheduler.ReadyQueue;
import com.navercorp.cubridqa.builder.scheduler.SchedulerService;
import com.navercorp.cubridqa.builder.scheduler.ScoreFunction;
import com.navercorp.cubridqa.builder.scheduler.TestInstance;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

/**
 * scheduling_groups_file / scheduling_order=groups: file parsing,
 * deficit arithmetic, group choice with fit fallback, recompute after each grant, in-flight residual,
 * offer-back and drain, unchanged picks with the switch off or in logging-only mode, config fallback.
 */
public class GroupMixTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== GroupMixTest ===\n");
        testLoad();
        testDeficits();
        testGroupsOrderInterleaves();
        testFitFallbackKeepsCandidates();
        testInFlightResidualAndFinish();
        testOfferBackAndDrain();
        testLoggingOnlyKeepsLongestPicks();
        testConfig();
        System.out.println("\n=== All GroupMixTest tests passed! ===");
    }

    private static void testLoad() throws Exception {
        System.out.println("Test 1: groups CSV: header columns, unknown, conflicting rows, sha256");
        File f = File.createTempFile("groups", ".csv");
        f.deleteOnExit();
        Files.write(f.toPath(), ("case,group,meanSec\n"
            + "shell/a/cases/a.sh,light,10\n"
            + "shell/b/cases/b.sh,cpu,200\n"
            + "shell/c/cases/c.sh,light,1\n"
            + "shell/c/cases/c.sh,high_peak,1\n"
            + "bad-line\n").getBytes(StandardCharsets.UTF_8));
        GroupMix mix = GroupMix.load(f.getAbsolutePath());
        assert "light".equals(mix.groupOf(t("shell/a/cases/a.sh", 1).build()));
        assert "cpu".equals(mix.groupOf(t("shell/b/cases/b.sh", 1).build()));
        assert GroupMix.UNKNOWN.equals(mix.groupOf(t("shell/c/cases/c.sh", 1).build())) : "conflict -> unknown";
        assert GroupMix.UNKNOWN.equals(mix.groupOf(t("a/cases/a.sh", 1).build())) : "exact paths only";
        assert mix.getSource().contains("sha256 ") && mix.getSource().contains("3 paths") : mix.getSource();
        Files.write(f.toPath(), "path,kind\nx,y\n".getBytes(StandardCharsets.UTF_8));
        boolean failed = false;
        try {
            GroupMix.load(f.getAbsolutePath());
        } catch (java.io.IOException e) {
            failed = true;
        }
        assert failed : "a file without case/group columns is refused";
        System.out.println("  ✓ parsed; conflict and missing path -> unknown; bad header refused\n");
    }

    private static void testDeficits() {
        System.out.println("Test 2: deficit = remaining-work share x cap - in flight");
        AtomicLong now = new AtomicLong(0);
        GroupMix mix = new GroupMix(groups("L1", "light", "L2", "light", "L3", "light", "R1", "regular"), "test", now::get);
        // light: 3 x 10 s = 30 s, regular: 1 x 90 s -> shares 0.25 / 0.75
        TestInstance l1 = t("L1", 10_000).build(), l2 = t("L2", 10_000).build(), l3 = t("L3", 10_000).build();
        TestInstance r1 = t("R1", 90_000).build();
        for (TestInstance x : new TestInstance[] {l1, l2, l3, r1}) {
            mix.pending(x);
        }
        Map<String, Double> d = mix.deficits(8);
        assert near(d.get("light"), 2.0) && near(d.get("regular"), 6.0) : d;
        assert mix.order(d).get(0).equals("regular");
        mix.dispatched(r1);  // in flight, residual 90 s at t=0: shares unchanged, regular 6 - 1
        d = mix.deficits(8);
        assert near(d.get("light"), 2.0) && near(d.get("regular"), 5.0) : d;
        assert mix.order(d).equals(Collections.singletonList("light")) : "regular has nothing pending";
        assert mix.summary().contains("light 3 tests 30 s (100.00%)") : mix.summary();
        System.out.println("  ✓ " + GroupMix.format(d) + "\n");
    }

    private static void testGroupsOrderInterleaves() {
        System.out.println("Test 3: groups order mixes light work in from the start; longest first within a group");
        SchedulerService s = scheduler(28);
        Map<String, String> g = new HashMap<>();
        List<TestInstance> tests = new ArrayList<>();
        // 10 regular cases of 300 s (3,000 s) and 30 light cases of 100 s (3,000 s): equal shares
        for (int i = 0; i < 10; i++) {
            tests.add(t(String.format("R%02d", i), 300_000 - i).build());
            g.put(String.format("R%02d", i), "regular");
        }
        for (int i = 0; i < 30; i++) {
            tests.add(t(String.format("L%02d", i), 100_000 - i).build());
            g.put(String.format("L%02d", i), "light");
        }
        s.setGroupMix(new GroupMix(g, "test", () -> 0L), true);
        s.setGroupCap(8);
        s.offer(tests);
        List<String> picked = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Optional<Assignment> a = s.assignNext();
            assert a.isPresent();
            picked.add(a.get().getTestKey());
            assert a.get().getNote() != null && a.get().getNote().contains("order=groups") : a.get();
        }
        long light = picked.stream().filter(k -> k.startsWith("L")).count();
        assert light == 4 : "8 picks at equal shares split 4/4, got " + picked;
        // regular has 0.4 s more predicted work (the -i ms offsets), so it leads; then strict alternation
        assert picked.equals(java.util.Arrays.asList("R00", "L00", "R01", "L01", "R02", "L02", "R03", "L03")) : picked;
        assert picked.contains("R00") && picked.contains("R03") && !picked.contains("R04") : "longest regular first: " + picked;
        // The same set in longest order takes all 8 regular-first
        SchedulerService c = scheduler(28);
        c.setLongestFirst(true);
        c.offer(tests);
        for (int i = 0; i < 8; i++) {
            Optional<Assignment> a = c.assignNext();
            assert a.isPresent() && a.get().getTestKey().startsWith("R") && a.get().getNote() == null : a;
        }
        System.out.println("  ✓ groups: " + picked + "; longest control: 8 regular, no note\n");
    }

    private static void testFitFallbackKeepsCandidates() {
        System.out.println("Test 4: a group with no fitting test yields to the next; nothing leaves the queue unplaced");
        SchedulerService s = scheduler(28);
        Map<String, String> g = groups("BIG1", "high_peak", "BIG2", "high_peak", "S1", "light");
        s.setGroupMix(new GroupMix(g, "test", () -> 0L), true);
        s.setGroupCap(4);
        // high_peak holds most of the work but needs more CPU than the node has
        s.offer(java.util.Arrays.asList(
            t("BIG1", 900_000).predictedCpuPct(4000.0).build(),
            t("BIG2", 800_000).predictedCpuPct(4000.0).build(),
            t("S1", 5_000).build()));
        Optional<Assignment> a = s.assignNext();
        assert a.isPresent() && a.get().getTestKey().equals("S1") : a;
        assert a.get().getNote().contains("group=light") : a.get().getNote();
        assert s.getPendingCount() == 2 : "both high_peak tests stay queued";
        assert !s.assignNext().isPresent() && s.getPendingCount() == 2 : "a failed pick loses no test";
        System.out.println("  ✓ " + a.get().getNote() + "\n");
    }

    private static void testInFlightResidualAndFinish() {
        System.out.println("Test 5: in-flight residual shrinks with time; finished() frees the group's flight");
        AtomicLong now = new AtomicLong(0);
        GroupMix mix = new GroupMix(groups("A1", "a", "A2", "a", "B1", "b", "B2", "b"), "test", now::get);
        TestInstance a1 = t("A1", 100_000).build(), a2 = t("A2", 100_000).build();
        TestInstance b1 = t("B1", 100_000).build(), b2 = t("B2", 100_000).build();
        for (TestInstance x : new TestInstance[] {a1, a2, b1, b2}) {
            mix.pending(x);
        }
        mix.dispatched(a1);
        now.set(100_000);  // a1's predicted time has passed: residual 0
        Map<String, Double> d = mix.deficits(4);
        // remaining a = 100 s (A2), b = 200 s -> shares 1/3, 2/3; a has 1 in flight
        assert near(d.get("a"), 4.0 / 3 - 1) && near(d.get("b"), 8.0 / 3) : d;
        mix.finished(a1);
        mix.finished(a1);  // repeated: ignored
        assert mix.inFlight("a") == 0;
        d = mix.deficits(4);
        assert near(d.get("a"), 4.0 / 3) : d;
        System.out.println("  ✓ " + GroupMix.format(d) + "\n");
    }

    private static void testOfferBackAndDrain() {
        System.out.println("Test 6: a test offered back after a lost placement is pending again, not in flight; drain clears");
        SchedulerService s = scheduler(28);
        AtomicLong now = new AtomicLong(0);
        GroupMix mix = new GroupMix(groups("A", "a", "B", "b"), "test", now::get);
        s.setGroupMix(mix, true);
        s.setGroupCap(2);
        TestInstance ta = t("A", 50_000).build(), tb = t("B", 10_000).build();
        s.offer(java.util.Arrays.asList(ta, tb));
        Assignment first = s.assignNext().get();
        assert mix.inFlight(mix.groupOf(first.getTest())) == 1;
        s.offer(Collections.singletonList(first.getTest()));  // SmartDispatch: placement turn lost
        assert mix.inFlight(mix.groupOf(first.getTest())) == 0 && mix.pendingCount(mix.groupOf(first.getTest())) == 1;
        assert s.getPendingCount() == 2;
        List<TestInstance> drained = s.drainPending();
        assert drained.size() == 2 && mix.pendingCount("a") == 0 && mix.pendingCount("b") == 0;
        assert !s.assignNext().isPresent();
        System.out.println("  ✓ offer-back and drain consistent\n");
    }

    private static void testLoggingOnlyKeepsLongestPicks() {
        System.out.println("Test 7: groups file with scheduling_order=longest only logs: picks identical to longest");
        List<TestInstance> tests = new ArrayList<>();
        Map<String, String> g = new HashMap<>();
        java.util.Random rnd = new java.util.Random(7);
        for (int i = 0; i < 60; i++) {
            String k = String.format("T%02d", i);
            tests.add(t(k, 1_000 + rnd.nextInt(300_000)).predictedCpuPct(rnd.nextInt(4) == 0 ? 4000.0 : 1.0).build());
            g.put(k, i % 3 == 0 ? "light" : i % 3 == 1 ? "cpu" : "regular");
        }
        SchedulerService plain = scheduler(28);
        plain.setLongestFirst(true);
        plain.offer(tests);
        SchedulerService logged = scheduler(28);
        logged.setLongestFirst(true);
        logged.setGroupMix(new GroupMix(g, "test", () -> 0L), false);
        logged.setGroupCap(28);
        logged.offer(tests);
        int n = 0;
        while (true) {
            Optional<Assignment> p = plain.assignNext();
            Optional<Assignment> q = logged.assignNext();
            assert p.isPresent() == q.isPresent();
            if (!p.isPresent()) {
                break;
            }
            assert p.get().getTestKey().equals(q.get().getTestKey()) : p + " vs " + q;
            assert p.get().getNote() == null && q.get().getNote().contains("order=longest") : q.get();
            n++;
        }
        assert n > 0 && plain.getPendingCount() == logged.getPendingCount();
        assert logged.describeGroups().contains("order longest") : logged.describeGroups();
        assert plain.describeGroups() == null : "switch off: nothing logged";
        System.out.println("  ✓ " + n + " identical picks; " + plain.getPendingCount() + " left in both (slots full or infeasible)\n");
    }

    private static void testConfig() throws Exception {
        System.out.println("Test 8: config: default off; groups with a file; groups without a file falls back to longest");
        File f = File.createTempFile("groups", ".csv");
        f.deleteOnExit();
        Files.write(f.toPath(), "case,group\nX,light\nY,regular\n".getBytes(StandardCharsets.UTF_8));
        BuilderConfig off = config(new Properties());
        assert !off.isGroupsOrder() && off.getSchedulingGroupsFile().isEmpty();
        Properties p = new Properties();
        p.setProperty("scheduling_order", "groups");
        p.setProperty("scheduling_groups_file", f.getAbsolutePath());
        BuilderConfig on = config(p);
        assert on.isGroupsOrder() && !on.isLongestFirstOrder();
        SchedulerService s = new SchedulerService(directory(28), new ScoreFunction(), new ReadyQueue(20_000), 0.8, on);
        s.offer(java.util.Arrays.asList(t("X", 1_000).build(), t("Y", 9_000).build(), t("Z", 5_000).build()));
        String d = s.describeGroups();
        assert d.contains("order groups") && d.contains("unknown 1 tests") && d.contains("2 paths") : d;
        Optional<Assignment> a = s.assignNext();
        assert a.isPresent() && a.get().getTestKey().equals("Y") : "largest deficit = regular (9 of 15 s): " + a;
        Properties q = new Properties();
        q.setProperty("scheduling_order", "groups");
        q.setProperty("scheduling_groups_file", f.getAbsolutePath() + ".missing");
        SchedulerService fb = new SchedulerService(directory(28), new ScoreFunction(), new ReadyQueue(20_000), 0.8, config(q));
        fb.offer(java.util.Arrays.asList(t("X", 1_000).build(), t("Y", 9_000).build()));
        assert fb.describeGroups().contains("longest-first instead") : fb.describeGroups();
        Optional<Assignment> b = fb.assignNext();
        assert b.isPresent() && b.get().getTestKey().equals("Y") && b.get().getNote() == null : b;
        System.out.println("  ✓ " + d + "\n  ✓ " + fb.describeGroups() + "\n");
    }

    // --- helpers ---

    private static boolean near(Double a, double b) {
        return a != null && Math.abs(a - b) < 1e-6;
    }

    private static Map<String, String> groups(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static TestInstance.Builder t(String key, long ms) {
        return TestInstance.builder()
            .testKey(key)
            .commit("c")
            .baseline("b")
            .submittedAt(Instant.now())
            .predictedDurationMs(ms)
            .predictedCpuPct(1.0)
            .predictedMemMb(10.0)
            .predictedIoMbPerSec(0.1)
            .predictedIops(1.0)
            .predictedNetMbPerSec(0.1);
    }

    private static NodeDirectory directory(int slots) {
        NodeDirectory d = new NodeDirectory(Collections.emptyList(), 5, 60);
        d.updateSnapshot("node-a", NodeSnapshot.builder()
            .nodeId("node-a").timestamp(Instant.now()).status("healthy")
            .maxConcurrentTests(slots).runningTests(0).queuedTests(0)
            .cpuPct(1600.0).usedCpuPct(0.0)
            .memMb(65_536.0).usedMemMb(0.0)
            .ioMbPerSec(600.0).ioReadMbPerSec(300.0).ioWriteMbPerSec(300.0)
            .usedIoMbPerSec(0.0).usedIoReadMbPerSec(0.0).usedIoWriteMbPerSec(0.0)
            .iops(20_000.0).usedIops(0.0)
            .netMbPerSec(125.0).usedNetMbPerSec(0.0)
            .build());
        return d;
    }

    private static SchedulerService scheduler(int slots) {
        return new SchedulerService(directory(slots), new ScoreFunction(), new ReadyQueue(20_000), 0.8);
    }

    private static BuilderConfig config(Properties props) throws Exception {
        File dir = Files.createTempDirectory("gm_cfg_").toFile();
        File src = new File(dir, "cubrid_src");
        File tc = new File(dir, "shell_tc");
        src.mkdirs();
        tc.mkdirs();
        props.setProperty("cubrid_src_dir", src.getAbsolutePath());
        props.setProperty("shell_tc_dir", tc.getAbsolutePath());
        File cf = File.createTempFile("builder_config_", ".conf");
        cf.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(cf)) {
            props.store(out, "GroupMixTest");
        }
        return new BuilderConfig(cf.getAbsolutePath());
    }
}
