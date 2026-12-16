package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.concurrency.BuildGate;
import com.navercorp.cubridqa.builder.scheduler.ClusterScheduler;
import com.navercorp.cubridqa.builder.scheduler.NodeDirectory;
import com.navercorp.cubridqa.builder.scheduler.ReadyQueue;
import com.navercorp.cubridqa.builder.scheduler.SchedulerService;
import com.navercorp.cubridqa.builder.scheduler.ScoreFunction;
import com.navercorp.cubridqa.builder.scheduler.SlotArbiter;
import com.navercorp.cubridqa.builder.scheduler.SmartDispatch;
import com.navercorp.cubridqa.builder.scheduler.TestInstance;
import com.navercorp.cubridqa.builder.scheduler.TestProfile;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Several requests placing tests at once through the Builder-wide scheduler (ClusterScheduler:
 * one tester directory polled over HTTP, one slot ledger), against two fake testers:
 * a tester never gets more than its limit from all requests together, a small request arriving
 * during a big one gets slots at once instead of waiting for it to end, and while a compile runs a
 * tester on the Builder's host takes fewer and no heavy tests.
 */
public class ConcurrentDispatchTest {

    private static final int CAP = 4;
    private static int passed;

    /** A tester that only answers /health, reporting the tests the test harness runs "on" it. */
    private static final class FakeTester {
        final HttpServer server;
        final String node;
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger maxRunning = new AtomicInteger();

        FakeTester() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            node = "127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/health", ex -> {
                JSONObject json = new JSONObject()
                    .put("nodeId", node).put("ts", Instant.now().toString()).put("status", "healthy")
                    .put("concurrency", new JSONObject().put("max", CAP).put("maxWhileHeavy", CAP)
                        .put("maxAfterHeavy", CAP).put("activeLimit", CAP).put("running", running.get()).put("queued", 0))
                    .put("capacity", new JSONObject().put("cpu_millicores", 16_000L).put("mem_bytes", 32L << 30)
                        .put("io_read_bytes_per_sec", 500L << 20).put("io_write_bytes_per_sec", 500L << 20)
                        .put("iops", 20_000L).put("net_bytes_per_sec", 125L << 20))
                    .put("utilization_reserved", new JSONObject().put("cpu_millicores", 0L).put("mem_bytes", 0L)
                        .put("io_read_bytes_per_sec", 0L).put("io_write_bytes_per_sec", 0L).put("iops", 0L)
                        .put("net_bytes_per_sec", 0L));
                byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            // Answers concurrent polls in parallel (the default runs them one by one on one thread)
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-tester");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }
    }

    /** A test started on a node (for the assertions). */
    private static final class Start {
        final String request;
        final String node;
        final boolean heavy;
        final long atMs;
        final int runningAfter;
        final boolean duringCompile;

        Start(String request, String node, boolean heavy, long atMs, int runningAfter, boolean duringCompile) {
            this.request = request;
            this.node = node;
            this.heavy = heavy;
            this.atMs = atMs;
            this.runningAfter = runningAfter;
            this.duringCompile = duringCompile;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== ConcurrentDispatchTest ===\n");
        Logger.getLogger("com.navercorp.cubridqa.builder.scheduler").setLevel(Level.WARNING);
        FakeTester t1 = new FakeTester();
        FakeTester t2 = new FakeTester();
        Map<String, FakeTester> testers = new ConcurrentHashMap<>();
        testers.put(t1.node, t1);
        testers.put(t2.node, t2);
        // A JVM's first HTTP call here takes seconds (name lookups); not what is measured
        warmUp(t1);
        warmUp(t2);
        BuildGate gate = new BuildGate();
        // t1 plays the tester on the Builder's host
        ClusterScheduler cluster = new ClusterScheduler(null, gate, node -> node.equals(t1.node));
        cluster.limits().recordCaps(t1.node, CAP, CAP);
        cluster.limits().recordCaps(t2.node, CAP, CAP);
        List<String> nodes = Arrays.asList(t1.node, t2.node);
        List<Start> starts = new CopyOnWriteArrayList<>();
        try {
            twoRequestsShareTheTesters(cluster, nodes, testers, gate, starts);
            starts.clear();
            compileThrottlesTheColocatedTester(cluster, nodes, testers, gate, starts, t1);
            starts.clear();
            longCompileIsNotAStall(cluster, testers, gate, starts, t1);
        } finally {
            t1.server.stop(0);
            t2.server.stop(0);
            cluster.directory().stop();
        }
        System.out.println("\n=== ConcurrentDispatchTest: " + passed + " checks passed ===");
    }

    private static void twoRequestsShareTheTesters(ClusterScheduler cluster, List<String> nodes, Map<String, FakeTester> testers,
                                                   BuildGate gate, List<Start> starts) throws Exception {
        long t0 = System.currentTimeMillis();
        AtomicInteger doneA = new AtomicInteger();
        AtomicInteger doneB = new AtomicInteger();
        long[] endA = new long[1];
        long[] endB = new long[1];
        Thread a = request(cluster, nodes, testers, gate, starts, "req_big", tests("big", 24, 1200, 0), doneA, endA);
        a.start();
        Thread.sleep(1000);
        long bStart = System.currentTimeMillis();
        Thread b = request(cluster, nodes, testers, gate, starts, "req_small", tests("small", 3, 300, 0), doneB, endB);
        b.start();
        a.join(120_000);
        b.join(120_000);

        check(doneA.get() == 24 && doneB.get() == 3, "every test of both requests ran (24 + 3)");
        for (FakeTester t : testers.values()) {
            check(t.maxRunning.get() <= CAP, "tester " + t.node + " never had more than its limit " + CAP
                + " from both requests together (max " + t.maxRunning.get() + ")");
        }
        long firstSmall = Long.MAX_VALUE;
        long lastBigStart = 0;
        for (Start s : starts) {
            if ("req_small".equals(s.request)) {
                firstSmall = Math.min(firstSmall, s.atMs);
            } else {
                lastBigStart = Math.max(lastBigStart, s.atMs);
            }
        }
        long waited = firstSmall - bStart;
        check(firstSmall < lastBigStart, "the small request got slots while the big one still had tests to place "
            + "(its first test started " + waited + " ms after it arrived, " + (lastBigStart - firstSmall)
            + " ms before the big request's last)");
        check(endB[0] < endA[0], "the small request finished (" + (endB[0] - t0) + " ms) before the big one ("
            + (endA[0] - t0) + " ms)");
        check(cluster.arbiter().inflight(nodes) == 0, "no slot left taken");
    }

    private static void compileThrottlesTheColocatedTester(ClusterScheduler cluster, List<String> nodes,
                                                           Map<String, FakeTester> testers, BuildGate gate,
                                                           List<Start> starts, FakeTester local) throws Exception {
        local.maxRunning.set(0);
        AtomicInteger done = new AtomicInteger();
        long[] end = new long[1];
        List<TestInstance> mixed = new ArrayList<>(tests("light", 30, 800, 0));
        mixed.addAll(tests("heavy", 6, 800, 6));
        AtomicBoolean compiling = new AtomicBoolean(true);
        // The compile lasts until the request started 10 tests (at most 15 s): the remote tester holds
        // 4 at a time, so the co-located one must take some while the compile runs, however slow
        // this machine is
        Thread compile = new Thread(() -> {
            try (BuildGate.Permit p = gate.acquire("req_build compile", null, null)) {
                long until = System.currentTimeMillis() + 15_000L;
                while (starts.size() < 10 && System.currentTimeMillis() < until) {
                    Thread.sleep(20);
                }
                compiling.set(false);
            } catch (InterruptedException ignore) {
            }
        });
        compile.start();
        while (!gate.isBuilding()) {
            Thread.sleep(10);
        }
        Thread c = request(cluster, nodes, testers, gate, starts, "req_mixed", mixed, done, end);
        c.start();
        c.join(120_000);
        compile.join(10_000);

        check(done.get() == 36, "all 36 tests ran");
        int localDuring = 0;
        int localAfter = 0;
        int maxLocalDuring = 0;
        boolean heavyOnLocalDuring = false;
        int heavyRemoteDuring = 0;
        for (Start s : starts) {
            if (s.node.equals(local.node)) {
                if (s.duringCompile) {
                    localDuring++;
                    maxLocalDuring = Math.max(maxLocalDuring, s.runningAfter);
                    heavyOnLocalDuring |= s.heavy;
                } else {
                    localAfter++;
                }
            } else if (s.duringCompile && s.heavy) {
                heavyRemoteDuring++;
            }
        }
        check(localDuring > 0, "the co-located tester still took tests during the compile (" + localDuring + ")");
        check(maxLocalDuring <= CAP / 2, "at most half its limit while the compile ran (max " + maxLocalDuring + ")");
        check(!heavyOnLocalDuring, "no heavy test started on it while the compile ran");
        check(heavyRemoteDuring > 0, "heavy tests went to the other tester meanwhile (" + heavyRemoteDuring + ")");
        check(localAfter > 0, "after the compile it took tests again (" + localAfter + ")");
    }

    /**
     * A request whose only tester shares the host with a compile that lasts longer than the stall
     * timeout waits for it instead of reporting its tests "Not run".
     */
    private static void longCompileIsNotAStall(ClusterScheduler cluster, Map<String, FakeTester> testers, BuildGate gate,
                                               List<Start> starts, FakeTester local) throws Exception {
        AtomicInteger done = new AtomicInteger();
        long[] end = new long[1];
        CountDownLatch building = new CountDownLatch(1);
        Thread compile = new Thread(() -> {
            try (BuildGate.Permit p = gate.acquire("req_build long compile", null, null)) {
                building.countDown();
                Thread.sleep(2500);
            } catch (InterruptedException ignore) {
            }
        });
        compile.start();
        building.await();
        // Heavy tests only, on the co-located tester only, stall timeout 0.5 s
        Thread r = request(cluster, Collections.singletonList(local.node), testers, gate, starts, "req_waits",
            tests("wait", 4, 300, 4), done, end, 500L);
        r.start();
        r.join(60_000);
        compile.join(10_000);
        check(done.get() == 4, "all 4 heavy tests ran after the 2.5 s compile, none reported unplaced at the 0.5 s stall timeout");
        boolean during = false;
        for (Start st : starts) {
            during |= st.duringCompile;
        }
        check(!during, "none started on the co-located tester while the compile ran");
    }

    private static Thread request(ClusterScheduler cluster, List<String> nodes, Map<String, FakeTester> testers,
                                  BuildGate gate, List<Start> starts, String requestId, List<TestInstance> tests,
                                  AtomicInteger done, long[] end) {
        return request(cluster, nodes, testers, gate, starts, requestId, tests, done, end, 60_000L);
    }

    private static Thread request(ClusterScheduler cluster, List<String> nodes, Map<String, FakeTester> testers,
                                  BuildGate gate, List<Start> starts, String requestId, List<TestInstance> tests,
                                  AtomicInteger done, long[] end, long stallTimeoutMs) {
        return new Thread(() -> {
            SlotArbiter arbiter = cluster.arbiter();
            arbiter.register(requestId, 1.0);
            cluster.useNodes(nodes);
            try {
                cluster.directory().pollNow();
                NodeDirectory view = cluster.directory().view(nodes, (node, test) -> arbiter.canPlace(node, requestId, test, false));
                SchedulerService scheduler = new SchedulerService(view, new ScoreFunction(), new ReadyQueue(20_000), 0.5);
                scheduler.offer(tests);
                int heavy = 0;
                for (TestInstance t : tests) {
                    heavy += t.isHeavy() ? 1 : 0;
                }
                SmartDispatch dispatch = new SmartDispatch(requestId, nodes, scheduler, arbiter, 2 * CAP, stallTimeoutMs, 60_000L,
                    () -> false, Logger.getLogger("ConcurrentDispatchTest"));
                dispatch.run(heavy, tests.size(), assignment -> {
                    FakeTester t = testers.get(assignment.getTargetNodeId());
                    int now = t.running.incrementAndGet();
                    t.maxRunning.accumulateAndGet(now, Math::max);
                    starts.add(new Start(requestId, t.node, assignment.getTest().isHeavy(), System.currentTimeMillis(), now,
                        gate.isBuilding()));
                    try {
                        Thread.sleep(assignment.getTest().getPredictedDurationMs());
                    } finally {
                        t.running.decrementAndGet();
                        done.incrementAndGet();
                    }
                }, (left, reason) -> {
                    throw new AssertionError(requestId + ": " + left.size() + " test(s) unplaced: " + reason);
                });
            } finally {
                end[0] = System.currentTimeMillis();
                cluster.releaseNodes(nodes);
                arbiter.unregister(requestId);
            }
        }, requestId);
    }

    private static void warmUp(FakeTester t) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("http://" + t.node + "/health").openConnection();
        c.setConnectTimeout(30_000);
        c.setReadTimeout(30_000);
        try (java.io.InputStream in = c.getInputStream()) {
            while (in.read() >= 0) {
                // drain
            }
        } finally {
            c.disconnect();
        }
    }

    private static List<TestInstance> tests(String prefix, int n, long durationMs, int heavyCount) {
        List<TestInstance> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(TestInstance.builder().testKey("shell/" + prefix + "_" + i + ".sh").commit("c" + prefix).baseline("b")
                .buildPackage("/p_" + prefix + ".tar.gz").submittedAt(Instant.now()).predictedDurationMs(durationMs)
                .predictedCpuPct(50).predictedMemMb(256).confidence(0.9)
                .heavyClass(i < heavyCount ? TestProfile.HeavyClass.HEAVY : TestProfile.HeavyClass.NORMAL).build());
        }
        return Collections.unmodifiableList(list);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        passed++;
        System.out.println("  ✓ " + what);
    }
}
