package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.tester.ActualSampler;
import com.navercorp.cubridqa.builder.tester.NodeCapacity;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.demand.PredictedDemand;
import com.navercorp.cubridqa.builder.tester.demand.UtilizationSnapshot;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * A tester with a case that has to start at once (regression_scheduling=fleet): it starts or is refused with what kept it, and while
 * only such cases run the tester's own bookkeeping does not count, for the Builder has counted already.
 */
public class StartAtOnceTest {
    private static int checks;
    private static final Logger LOG = Logger.getAnonymousLogger();
    private static Path dir;

    public static void main(String[] args) throws Exception {
        LOG.setUseParentHandlers(false);
        dir = QahomeRunnerTest.scratch("start_at_once").toPath();
        try {
            books();
            slots();
            breaker();
            answer();
        } finally {
            SafeIo.deleteDirectory(dir.toFile());
        }
        System.out.println("StartAtOnceTest: " + checks + " checks passed");
        System.exit(0);
    }

    /** Each case claims 40 % of the tester's memory: two by its own books. */
    private static void books() throws Exception {
        TestOrchestrator t = tester("", 8);
        check(take(t, "a", false, 100) == null && take(t, "b", false, 100) == null, "two cases that nobody counted");
        check("CPUs or memory in use".equals(take(t, "c", false, 100)), "a third one waits");
        check("CPUs or memory in use".equals(take(t, "c", true, 100)), "also one that the Builder has counted: it did not count those two");

        t = tester("", 8);
        for (int i = 1; i <= 5; i++) check(take(t, "case " + i, true, 100) == null, "the Builder counted all of them: the tester's books do not count, case " + i);
        check(take(t, "other", false, 100) != null, "a test of somebody else has to fit in the tester's books");
    }

    private static void slots() throws Exception {
        TestOrchestrator t = tester("", 2);
        take(t, "a", true, 100);
        take(t, "b", true, 100);
        long start = System.nanoTime();
        check("all slots are taken".equals(take(t, "c", true, 300)), "no slot is free");
        long ms = (System.nanoTime() - start) / 1_000_000;
        check(ms >= 290 && ms < 5_000, "the answer comes when its time is over: " + ms + " ms");
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return;
            }
            t.releaseSlot(false);
        }).start();
        start = System.nanoTime();
        check(take(t, "d", true, 10_000) == null, "a slot gets free in that time: it starts");
        check((System.nanoTime() - start) / 1_000_000 < 5_000, "as soon as it is");
    }

    private static void breaker() throws Exception {
        TestOrchestrator t = tester("scheduling_circuit_breaker_cpu=-1\n", 8);
        check(take(t, "a", true, 100) == null, "an idle tester starts it whatever is in use");
        check("CPUs or memory in use".equals(take(t, "b", true, 100)), "too much is really in use: no second one, whoever has counted");
    }

    /** The answer to the Builder. */
    private static void answer() throws Exception {
        TestOrchestrator t = tester("", 1);
        take(t, "a", true, 100);
        JSONObject request = new JSONObject().put("testPath", "shell/_1/x/cases/x.sh").put("testKey", "shell/_1/x/cases/x.sh").put("testType", "shell").put("requestId", "r")
            .put("buildPackage", "p").put("timeout", 1).put("regression", new JSONObject().put("startWithinMs", 200));
        JSONObject a = t.runTestWithRetry(request, LOG);
        check("rejected".equals(a.optString("status")) && "all slots are taken".equals(a.optString("noRoom")), "refused, with what kept it: " + a);
        request.getJSONObject("regression").remove("startWithinMs");
        a = t.runTestWithRetry(request, LOG);
        check("rejected".equals(a.optString("status")) && !a.has("noRoom"), "one that may wait waits for its whole time, and is refused as ever: " + a);
    }

    /** What kept the case from starting; null: it runs. */
    private static String take(TestOrchestrator t, String name, boolean placed, long ms) throws Exception {
        Method reserve = TestOrchestrator.class.getDeclaredMethod("waitForReservation", String.class, String.class, boolean.class,
            boolean.class, PredictedDemand.class, boolean.class, Logger.class, long.class, String.class, boolean.class, String[].class);
        reserve.setAccessible(true);
        PredictedDemand demand = PredictedDemand.fromRequest(new JSONObject().put("predicted", new JSONObject().put("durationMs", 1000).put("cpuPct", 10).put("memMb", 6000).put("confidence", 1.0)), null);
        String[] why = new String[1];
        return (Boolean) reserve.invoke(t, name, name, true, false, demand, false, LOG, ms, "r", placed, why) ? null : String.valueOf(why[0]);
    }

    private static TestOrchestrator tester(String more, int slots) throws Exception {
        Path file = dir.resolve("tester.conf");
        Files.write(file, ("cubrid_src_dir=" + dir + "\nshell_tc_dir=" + dir + "\nwork_dir=" + dir + "\nmax_concurrent_tests=" + slots
            + "\nnode_cpu_capacity=16000\nnode_mem_mb_capacity=16000\nnode_io_mb_capacity=5000.0\nnode_iops_capacity=50000\nnode_net_mb_capacity=1000.0\n"
            + "scheduling_overcommit_cpu=1.5\nscheduling_overcommit_mem=0.9\n" + more).getBytes(StandardCharsets.UTF_8));
        Config config = new Config(file.toString());
        NodeCapacity capacity = NodeCapacity.measure(config.getWorkDir(), config);
        ActualSampler nothing = new ActualSampler(config) {
            @Override
            public UtilizationSnapshot sampleCurrentUtilization() {
                return UtilizationSnapshot.empty();
            }
        };
        return new TestOrchestrator(config, null, null, null, false, null, null, null, null, capacity, nothing);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
