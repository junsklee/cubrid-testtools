package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.concurrency.BuildGate;
import com.navercorp.cubridqa.builder.scheduler.NodeDirectory;
import com.navercorp.cubridqa.builder.scheduler.NodeSnapshot;
import com.navercorp.cubridqa.builder.scheduler.SlotArbiter;
import com.navercorp.cubridqa.builder.scheduler.TestInstance;
import com.navercorp.cubridqa.builder.scheduler.TestProfile;
import com.navercorp.cubridqa.builder.scheduler.TesterLimits;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The slot ledger shared by concurrent requests (SlotArbiter), the tester limits it applies
 * (TesterLimits: capacity, compile on the same host, VM affinity) and the one-compile gate
 * (BuildGate).
 */
public class SlotArbiterTest {

    private static int passed;

    public static void main(String[] args) throws Exception {
        System.out.println("=== SlotArbiterTest ===\n");
        limitHoldsAcrossRequests();
        limitsOfATesterThatDoesNotAnswer();
        freedSlotGoesToTheRequestHoldingFewest();
        passingRequestDoesNotBlockOthers();
        turnMustEndOnce();
        endedRequestLeavesNoSlot();
        changeDuringTurnIsNotLost();
        waitEndsWhenWorkRunsOut();
        consumerVmsHaveNoAffinity();
        singleSlotTieAlternates();
        vmHandsOverAfterMaxTime();
        shippedConfMatchesTheDoc();
        compileThrottlesColocatedTester();
        compileShareZeroStopsColocatedTester();
        singleSlotTesterStaysWithItsRequest();
        heavyBacklogKeepsHeavyLimit();
        quietTesterDrains();
        buildGateOneAtATime();
        buildGateCancelWhileWaiting();
        System.out.println("\n=== SlotArbiterTest: " + passed + " checks passed ===");
    }

    private static TesterLimits limits(BuildGate gate, String colocatedNode, double share) {
        return new TesterLimits(gate, n -> n.equals(colocatedNode), share, false, 60_000L, 3_600_000L);
    }

    /** A tester's limits are every request's: one that starts while the tester is slow must not put a guess in their place. */
    private static void limitsOfATesterThatDoesNotAnswer() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "t2:8090", 0.5);
        SlotArbiter arbiter = new SlotArbiter(limits);
        NodeDirectory dir = new NodeDirectory(Collections.<String>emptyList(), 5, 120);
        attach(limits, dir, arbiter);
        limits.recordCaps("t1:8090", 24, 28);
        limits.recordCaps("t1:8090", null, true);
        check(arbiter.limit("t1:8090") == 24 && limits.caps("t1:8090").peak == 28, "no answer: what it named before holds");
        limits.recordCaps("t2:8090", null, true);
        check(arbiter.limit("t2:8090") == 4 && limits.isColocated("t2:8090"), "it never named any: 4");
        dir.updateSnapshot("t2:8090", snapshot("t2:8090", 24, 24, 0, 0));
        check(arbiter.limit("t2:8090") == 24, "until the directory hears from it");
        limits.recordCaps("t2:8090", 12, 12);
        check(arbiter.limit("t2:8090") == 12, "a request's answer counts");
    }

    /** Two requests on one tester never hold more than its limit together. */
    private static void limitHoldsAcrossRequests() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 2, 2);
        SlotArbiter arbiter = new SlotArbiter(limits);
        SlotArbiter.Lease a = arbiter.acquire("req_a", "t1:8090", false, null);
        SlotArbiter.Lease b = arbiter.acquire("req_b", "t1:8090", false, null);
        check(arbiter.inflight("t1:8090") == 2, "two slots taken by two requests");

        AtomicReference<SlotArbiter.Lease> third = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                third.set(arbiter.acquire("req_a", "t1:8090", false, null));
            } catch (InterruptedException ignore) {
            }
        });
        t.start();
        Thread.sleep(300);
        check(third.get() == null && arbiter.inflight("t1:8090") == 2, "a third waits: the tester's limit is for all requests");
        b.release();
        t.join(3000);
        check(third.get() != null && arbiter.inflight("t1:8090") == 2, "it gets the slot the other request released");
        b.release();
        check(arbiter.inflight("t1:8090") == 2, "a release is counted once");
        a.release();
        third.get().release();
        check(arbiter.inflight("t1:8090") == 0, "all released");
    }

    /** A slot that frees goes to the waiting request with the fewest slots, not the first in line. */
    private static void freedSlotGoesToTheRequestHoldingFewest() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 3, 3);
        SlotArbiter arbiter = new SlotArbiter(limits);
        arbiter.register("req_big", 1.0);
        arbiter.register("req_small", 1.0);
        SlotArbiter.Lease b1 = arbiter.acquire("req_big", "t1:8090", false, null);
        SlotArbiter.Lease b2 = arbiter.acquire("req_big", "t1:8090", false, null);
        SlotArbiter.Lease b3 = arbiter.acquire("req_big", "t1:8090", false, null);

        // The big request asks first, the small one after it
        AtomicReference<String> firstGranted = new AtomicReference<>();
        CountDownLatch bigWaiting = new CountDownLatch(1);
        Thread big = new Thread(() -> {
            try {
                bigWaiting.countDown();
                SlotArbiter.Lease l = arbiter.acquire("req_big", "t1:8090", false, null);
                firstGranted.compareAndSet(null, "req_big");
                l.release();
            } catch (InterruptedException ignore) {
            }
        });
        big.start();
        bigWaiting.await();
        Thread.sleep(200);
        Thread small = new Thread(() -> {
            try {
                SlotArbiter.Lease l = arbiter.acquire("req_small", "t1:8090", false, null);
                firstGranted.compareAndSet(null, "req_small");
                Thread.sleep(100);
                l.release();
            } catch (InterruptedException ignore) {
            }
        });
        small.start();
        Thread.sleep(200);
        b1.release();
        small.join(3000);
        big.join(3000);
        check("req_small".equals(firstGranted.get()),
            "the freed slot went to the request holding none (small), not the one that asked first: " + firstGranted.get());
        b2.release();
        b3.release();
    }

    /** A request that cannot place passes; the next request gets the turn, and the first waits for a change. */
    private static void passingRequestDoesNotBlockOthers() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 4, 4);
        SlotArbiter arbiter = new SlotArbiter(limits);
        arbiter.register("req_x", 1.0);
        arbiter.register("req_y", 1.0);
        List<String> nodes = Collections.singletonList("t1:8090");
        SlotArbiter.Turn x = arbiter.awaitTurn("req_x", nodes, null, 1000);
        check(x != null, "x (older) gets the first turn");
        x.pass();
        SlotArbiter.Turn x2 = arbiter.awaitTurn("req_x", nodes, null, 300);
        check(x2 == null, "x passed: no new turn for it until something changes");
        SlotArbiter.Turn y = arbiter.awaitTurn("req_y", nodes, null, 1000);
        check(y != null, "y gets a turn although x holds no more slots than y");
        SlotArbiter.Lease ly = y.place("t1:8090", false);
        ly.release();  // a change
        SlotArbiter.Turn x3 = arbiter.awaitTurn("req_x", nodes, null, 1000);
        check(x3 != null, "after a slot was released, x is asked again");
        x3.pass();
    }

    private static void turnMustEndOnce() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 1, 1);
        SlotArbiter arbiter = new SlotArbiter(limits);
        SlotArbiter.Turn t = arbiter.awaitTurn("req", Collections.singletonList("t1:8090"), null, 1000);
        SlotArbiter.Lease l = t.place("t1:8090", false);
        boolean threw = false;
        try {
            t.place("t1:8090", false);
        } catch (IllegalStateException e) {
            threw = true;
        }
        check(threw, "a turn places at most once");
        t.close();  // no-op after place
        check(arbiter.inflight("t1:8090") == 1, "close after place changes nothing");
        SlotArbiter.Turn none = arbiter.awaitTurn("other", Collections.singletonList("t1:8090"), null, 200);
        check(none == null, "a full tester gives no turn");
        l.release();
    }

    /** A request that ends with slots still taken (a test cancelled before it started) gives them back. */
    private static void endedRequestLeavesNoSlot() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 4, 4);
        SlotArbiter arbiter = new SlotArbiter(limits);
        arbiter.register("req_c", 1.0);
        SlotArbiter.Lease a = arbiter.acquire("req_c", "t1:8090", false, null);
        SlotArbiter.Lease b = arbiter.acquire("req_c", "t1:8090", true, null);
        a.release();
        check(arbiter.releaseAll("req_c") == 1, "the one slot still held is released when the request ends");
        check(arbiter.inflight("t1:8090") == 0 && arbiter.inflightHeavy("t1:8090") == 0, "nothing left on the tester");
        b.release();
        check(arbiter.inflight("t1:8090") == 0, "a late release of that lease does not count twice");
        arbiter.unregister("req_c");
        check(arbiter.held("req_c") == 0 && arbiter.toJSON().getJSONArray("requests").length() == 0, "the request is gone from the ledger");
    }

    /** A slot released while a request decides still wakes it after it passes. */
    private static void changeDuringTurnIsNotLost() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 2, 2);
        SlotArbiter arbiter = new SlotArbiter(limits);
        List<String> nodes = Collections.singletonList("t1:8090");
        SlotArbiter.Lease other = arbiter.acquire("req_o", "t1:8090", false, null);
        SlotArbiter.Turn t = arbiter.awaitTurn("req_w", nodes, null, 1000);
        check(t != null, "w has a turn (one slot free)");
        other.release();  // a change while w decides
        t.pass();
        SlotArbiter.Turn again = arbiter.awaitTurn("req_w", nodes, null, 300);
        check(again != null, "w is asked again at once: the release during its turn was not lost");
        again.pass();
    }

    /** A legacy or batch slot thread stops waiting once the other threads took the last jobs. */
    private static void waitEndsWhenWorkRunsOut() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("busy:8090", 1, 1);
        SlotArbiter arbiter = new SlotArbiter(limits);
        SlotArbiter.Lease busy = arbiter.acquire("req_q", "busy:8090", false, null);
        AtomicBoolean noWorkLeft = new AtomicBoolean();
        AtomicReference<Object> got = new AtomicReference<>("unset");
        Thread t = new Thread(() -> {
            try {
                got.set(arbiter.acquire("req_r", "busy:8090", false, noWorkLeft::get));
            } catch (InterruptedException ignore) {
            }
        });
        t.start();
        Thread.sleep(300);
        noWorkLeft.set(true);
        t.join(3000);
        check(!t.isAlive() && got.get() == null, "the wait ends without a slot when no job is left");
        check(arbiter.inflight("busy:8090") == 1, "and takes nothing from the busy tester");
        busy.release();
    }

    /** The QA consumer VMs are one queue of many VMs: no request is kept on them, even at one slot. */
    private static void consumerVmsHaveNoAffinity() throws Exception {
        TesterLimits limits = new TesterLimits(new BuildGate(), n -> false, 0.5, false, 60_000L, 3_600_000L);
        limits.recordCaps("qa-consumers", 1, 1, false);
        SlotArbiter arbiter = new SlotArbiter(limits);
        attach(limits, new NodeDirectory(Collections.<String>emptyList(), 5, 120), arbiter);
        arbiter.register("req_a", 1.0);
        arbiter.register("req_b", 1.0);
        SlotArbiter.Lease a = arbiter.acquire("req_a", "qa-consumers", false, null);
        a.release();
        check(arbiter.canPlace("qa-consumers", "req_b", null, false), "another request may use the consumer VMs at once");
        check(!arbiter.anyHeldBack(Collections.singletonList("qa-consumers"), "req_b"), "nothing held back");
    }

    /**
     * Two requests that both wait whenever a single-slot node frees (no affinity, as the consumer
     * VMs): the slot alternates. Ties used to go to the older request, which then got it every time.
     */
    private static void singleSlotTieAlternates() throws Exception {
        TesterLimits limits = new TesterLimits(new BuildGate(), n -> false, 0.5, false, 60_000L, 3_600_000L);
        limits.recordCaps("qa-consumers", 1, 1, false);
        SlotArbiter arbiter = new SlotArbiter(limits);
        attach(limits, new NodeDirectory(Collections.<String>emptyList(), 5, 120), arbiter);
        String order = rounds(arbiter, "qa-consumers", 8, 100L, "req_a", "req_b");
        check(order.length() == 8, "8 placements made: " + order);
        boolean alternates = true;
        for (int i = 1; i < order.length(); i++) {
            alternates &= order.charAt(i) != order.charAt(i - 1);
        }
        check(alternates, "both requests waiting at every release: the slot alternates (" + order + ")");
    }

    /**
     * A VM (one slot, affinity) kept for request A goes to B, which keeps waiting, once A had it for
     * vm_tester_affinity_max_minutes (here 400 ms), and A does not take it straight back.
     */
    private static void vmHandsOverAfterMaxTime() throws Exception {
        TesterLimits limits = new TesterLimits(new BuildGate(), n -> false, 0.5, false, 60_000L, 400L);
        limits.recordCaps("vm:18090", 1, 1);
        SlotArbiter arbiter = new SlotArbiter(limits);
        attach(limits, new NodeDirectory(Collections.<String>emptyList(), 5, 120), arbiter);
        String order = rounds(arbiter, "vm:18090", 14, 100L, "req_a", "req_b");
        int firstB = order.indexOf('b');
        int bCount = order.replace("a", "").length();
        check(order.startsWith("aa"), "A keeps the VM it serves at first (" + order + ")");
        check(firstB > 0 && firstB <= 8, "B gets the VM once A had it for the max time (" + order + ")");
        check(bCount >= 2, "and keeps it for its own turn, not one case (" + order + ")");
    }

    /**
     * Places on node round after round: each request's thread waits for the slot, the test thread
     * releases the slot only once both wait again, so ties decide who goes next.
     * Returns the order of placements, one letter per request (its last character).
     */
    private static String rounds(SlotArbiter arbiter, String node, int rounds, long gapMs, String... reqs)
            throws Exception {
        java.util.concurrent.BlockingQueue<Object[]> placed = new java.util.concurrent.LinkedBlockingQueue<>();
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> threads = new java.util.ArrayList<>();
        for (String req : reqs) {
            arbiter.register(req, 1.0);
        }
        for (String req : reqs) {
            Thread t = new Thread(() -> {
                try {
                    while (!stop.get()) {
                        SlotArbiter.Lease l = arbiter.acquire(req, node, false, stop::get);
                        if (l == null) {
                            break;
                        }
                        placed.put(new Object[]{req, l});
                    }
                } catch (InterruptedException ignore) {
                }
            });
            threads.add(t);
            t.start();
            Thread.sleep(gapMs);  // the first request asks first
        }
        StringBuilder order = new StringBuilder();
        try {
            for (int i = 0; i < rounds; i++) {
                Object[] got = placed.poll(5, TimeUnit.SECONDS);
                if (got == null) {
                    break;
                }
                String req = (String) got[0];
                order.append(req.charAt(req.length() - 1));
                Thread.sleep(gapMs);  // both wait again before the slot frees
                ((SlotArbiter.Lease) got[1]).release();
            }
        } finally {
            stop.set(true);
            for (Thread t : threads) {
                t.join(3000);
            }
            Object[] left;
            while ((left = placed.poll()) != null) {
                ((SlotArbiter.Lease) left[1]).release();
            }
            for (String req : reqs) {
                arbiter.unregister(req);
            }
        }
        return order.toString();
    }

    /**
     * The tracked conf/builder.conf (production runs from it) sets the max_concurrent_requests
     * that docs/CONCURRENT_REQUESTS.md says it ships with (its Configuration block).
     * Found through -Dbuilder.tester.home or upwards from the working directory.
     */
    private static void shippedConfMatchesTheDoc() throws Exception {
        java.io.File conf = null;
        String home = System.getProperty("builder.tester.home");
        if (home != null) {
            conf = new java.io.File(home, "conf/builder.conf");
        } else {
            for (java.io.File d = new java.io.File(System.getProperty("user.dir")).getAbsoluteFile(); d != null; d = d.getParentFile()) {
                java.io.File c = new java.io.File(d, "CTP/builder_tester/conf/builder.conf");
                java.io.File c2 = new java.io.File(d, "conf/builder.conf");
                if (c.isFile()) {
                    conf = c;
                    break;
                }
                if (c2.isFile() && new java.io.File(d, "src/com/navercorp/cubridqa/builder").isDirectory()) {
                    conf = c2;
                    break;
                }
            }
        }
        if (conf == null || !conf.isFile()) {
            System.out.println("  - SKIPPED shipped conf check: conf/builder.conf not found (run with -Dbuilder.tester.home=<CTP/builder_tester>)");
            return;
        }
        java.util.Properties p = new java.util.Properties();
        try (java.io.InputStream in = new java.io.FileInputStream(conf)) {
            p.load(in);
        }
        String shipped = p.getProperty("max_concurrent_requests", "1").trim();
        java.io.File doc = new java.io.File(conf.getParentFile().getParentFile(), "docs/CONCURRENT_REQUESTS.md");
        String documented = null;
        for (String line : java.nio.file.Files.readAllLines(doc.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
            if (line.startsWith("max_concurrent_requests=")) {
                documented = line.substring("max_concurrent_requests=".length()).split("\\s")[0].trim();
                break;
            }
        }
        check(shipped.equals(documented), "shipped builder.conf has max_concurrent_requests=" + shipped
            + ", as docs/CONCURRENT_REQUESTS.md says (" + documented + ")");
    }

    /** While a compile runs, the tester on the Builder's host takes fewer and no heavy tests. */
    private static void compileThrottlesColocatedTester() throws Exception {
        BuildGate gate = new BuildGate();
        TesterLimits limits = limits(gate, "local:8090", 0.5);
        limits.recordCaps("local:8090", 28, 28);
        limits.recordCaps("remote:8090", 28, 28);
        SlotArbiter arbiter = new SlotArbiter(limits);
        AtomicInteger kicks = new AtomicInteger();
        gate.addListener(kicks::incrementAndGet);
        TestInstance heavy = test("shell/heavy.sh", TestProfile.HeavyClass.HEAVY);
        TestInstance light = test("shell/light.sh", TestProfile.HeavyClass.NORMAL);

        check(arbiter.limit("local:8090") == 28 && limits.admits("local:8090", "r", heavy, false),
            "no compile: full limit, heavy tests welcome");
        BuildGate.Permit p = gate.acquire("req compile", null, null);
        check(gate.isBuilding() && kicks.get() == 1, "compile started (listeners told)");
        check(arbiter.limit("local:8090") == 14, "co-located tester down to half its heavy limit: " + arbiter.limit("local:8090"));
        check(arbiter.limit("remote:8090") == 28, "a tester on another host is not affected");
        check(!arbiter.canPlace("local:8090", "r", heavy, false), "no heavy test on the co-located tester during the compile");
        check(arbiter.canPlace("local:8090", "r", light, false), "a normal one is fine");
        check(!arbiter.canPlace("local:8090", "r", null, true), "nor a batch shard (heavy)");
        check(arbiter.canPlace("remote:8090", "r", heavy, false), "heavy tests still go to the remote tester");
        p.close();
        check(!gate.isBuilding() && kicks.get() == 2 && arbiter.limit("local:8090") == 28, "compile over: back to full");
    }

    private static void compileShareZeroStopsColocatedTester() throws Exception {
        BuildGate gate = new BuildGate();
        TesterLimits limits = limits(gate, "local:8090", 0.0);
        limits.recordCaps("local:8090", 4, 4);
        SlotArbiter arbiter = new SlotArbiter(limits);
        SlotArbiter.Lease running = arbiter.acquire("r", "local:8090", false, null);
        try (BuildGate.Permit p = gate.acquire("compile", null, null)) {
            check(arbiter.limit("local:8090") == 0, "share 0: nothing new on the co-located tester");
            SlotArbiter.Turn t = arbiter.awaitTurn("r2", Collections.singletonList("local:8090"), null, 300);
            check(t == null, "no turn for it while the compile runs");
            check(arbiter.inflight("local:8090") == 1, "the test already running is left alone");
        }
        SlotArbiter.Turn t = arbiter.awaitTurn("r2", Collections.singletonList("local:8090"), null, 1000);
        check(t != null, "after the compile it takes tests again");
        t.pass();
        running.release();
    }

    /** A VM tester (one slot) stays with the request it serves while that request keeps it busy. */
    private static void singleSlotTesterStaysWithItsRequest() throws Exception {
        TesterLimits limits = new TesterLimits(new BuildGate(), n -> false, 0.5, false, 400L, 3_600_000L);
        limits.recordCaps("vm:18090", 1, 1);
        SlotArbiter arbiter = new SlotArbiter(limits);
        attach(limits, new NodeDirectory(Collections.<String>emptyList(), 5, 120), arbiter);
        arbiter.register("req_a", 1.0);
        arbiter.register("req_b", 1.0);
        SlotArbiter.Lease a = arbiter.acquire("req_a", "vm:18090", false, null);
        a.release();
        check(!arbiter.canPlace("vm:18090", "req_b", null, false), "right after A's case, the VM is kept for A");
        check(arbiter.canPlace("vm:18090", "req_a", null, false), "A's next case may go there");
        Thread.sleep(500);
        check(arbiter.canPlace("vm:18090", "req_b", null, false), "idle past the affinity window: B may take it");
        SlotArbiter.Lease a2 = arbiter.acquire("req_a", "vm:18090", false, null);
        a2.release();
        arbiter.unregister("req_a");
        check(arbiter.canPlace("vm:18090", "req_b", null, false), "A ended: B may take it at once");
        // A multi-slot tester has no affinity
        limits.recordCaps("docker:8090", 4, 4);
        SlotArbiter.Lease d = arbiter.acquire("req_b", "docker:8090", false, null);
        d.release();
        check(arbiter.canPlace("docker:8090", "req_c", null, false), "no affinity on a multi-slot tester");
    }

    /** A request with heavy tests still to place keeps the tester at its heavy limit. */
    private static void heavyBacklogKeepsHeavyLimit() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 4, 6);
        SlotArbiter arbiter = new SlotArbiter(limits);
        NodeDirectory dir = new NodeDirectory(Collections.<String>emptyList(), 5, 120);
        attach(limits, dir, arbiter);
        dir.updateSnapshot("t1:8090", snapshot("t1:8090", 4, 4, 6, 1));  // a heavy runs
        check(arbiter.limit("t1:8090") == 4, "heavy running: heavy limit");
        dir.updateSnapshot("t1:8090", snapshot("t1:8090", 4, 6, 6, 0));  // heavies done, full at 4
        check(arbiter.limit("t1:8090") == 6, "heavies seen and done, tester full: ramps to its peak");
        arbiter.setHeavyBacklog("req_h", true);
        SlotArbiter.Lease l = arbiter.acquire("req_h", "t1:8090", false, null);
        check(arbiter.limit("t1:8090") == 4, "a request with heavy tests to place brings it back to the heavy limit");
        arbiter.setHeavyBacklog("req_h", false);
        check(arbiter.limit("t1:8090") == 6, "its heavies placed: peak again");
        dir.updateSnapshot("t1:8090", snapshot("t1:8090", 4, 6, 3, 0));  // fewer running than the heavy limit
        check(arbiter.limit("t1:8090") == 6, "once ramped it stays up while the tester is in use (as each request had it)");
        l.release();
        arbiter.unregister("req_h");
        dir.updateSnapshot("t1:8090", snapshot("t1:8090", 4, 6, 4, 0));
        check(arbiter.limit("t1:8090") == 4, "no request uses the tester any more: the next one starts from the heavy limit");
    }

    /** A request that wants quiet testers: no new test of anybody until few run, then it has its turn. */
    private static void quietTesterDrains() throws Exception {
        TesterLimits limits = limits(new BuildGate(), "none", 0.5);
        limits.recordCaps("t1:8090", 6, 6);
        limits.recordCaps("t2:8090", 6, 6);
        SlotArbiter arbiter = new SlotArbiter(limits);
        List<SlotArbiter.Lease> others = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) others.add(arbiter.acquire("req_dev", "t1:8090", false, null));
        limits.keepQuiet("req_alone", Collections.singletonList("t1:8090"), 2);
        check(arbiter.limit("t1:8090") == 2 && arbiter.limit("t2:8090") == 6, "quiet: the request's testers only");
        check(!arbiter.hasFreeSlot("t1:8090"), "quiet: five running tests stay, no new one starts");
        for (int i = 0; i < 3; i++) others.remove(0).release();
        check(!arbiter.hasFreeSlot("t1:8090"), "quiet: two still run");
        others.remove(0).release();
        SlotArbiter.Lease alone = arbiter.acquire("req_alone", "t1:8090", false, null);
        check(arbiter.inflight("t1:8090") == 2 && !arbiter.hasFreeSlot("t1:8090"), "quiet: one of the others and the one that runs alone");
        limits.keepQuiet("req_other", Collections.singletonList("t1:8090"), 1);
        check(arbiter.limit("t1:8090") == 1, "quiet: the lowest number counts");
        limits.quietEnds("req_other");
        alone.release();
        limits.quietEnds("req_alone");
        check(arbiter.limit("t1:8090") == 6 && limits.quietLimit("t1:8090") == -1, "quiet: over with the request");
        others.get(0).release();
    }

    private static void buildGateOneAtATime() throws Exception {
        BuildGate gate = new BuildGate();
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        Thread[] threads = new Thread[4];
        for (int i = 0; i < threads.length; i++) {
            final int n = i;
            threads[i] = new Thread(() -> {
                try (BuildGate.Permit p = gate.acquire("req_" + n, null, null)) {
                    int c = concurrent.incrementAndGet();
                    maxConcurrent.accumulateAndGet(c, Math::max);
                    Thread.sleep(100);
                    concurrent.decrementAndGet();
                } catch (InterruptedException ignore) {
                }
            });
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join(5000);
        }
        check(maxConcurrent.get() == 1, "four requests' compiles ran one at a time");
        check(!gate.isBuilding() && gate.getWaiting() == 0, "gate free afterwards");
    }

    private static void buildGateCancelWhileWaiting() throws Exception {
        BuildGate gate = new BuildGate();
        BuildGate.Permit held = gate.acquire("req_a", null, null);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<Object> got = new AtomicReference<>("unset");
        Thread waiter = new Thread(() -> {
            try {
                got.set(gate.acquire("req_b", cancelled::get, null));
            } catch (InterruptedException ignore) {
            }
        });
        waiter.start();
        Thread.sleep(300);
        check(gate.getWaiting() == 1 && "req_a".equals(gate.getHolder()), "b waits while a compiles");
        cancelled.set(true);
        waiter.join(5000);
        check(got.get() == null, "a request cancelled while waiting gets no build slot");
        held.close();
        check(!gate.isBuilding(), "free after a's compile");
    }

    // ------------------------------------------------------------------ helpers

    private static TestInstance test(String key, TestProfile.HeavyClass heavy) {
        return TestInstance.builder().testKey(key).commit("c1").baseline("b").buildPackage("/p.tar.gz")
            .submittedAt(Instant.now()).predictedDurationMs(10_000).predictedCpuPct(50).predictedMemMb(256)
            .heavyClass(heavy).build();
    }

    private static NodeSnapshot snapshot(String node, int maxWhileHeavy, int activeLimit, int running, int heavyRunning) {
        return NodeSnapshot.builder().nodeId(node).timestamp(Instant.now()).status("healthy")
            .maxConcurrentTests(activeLimit).maxWhileHeavy(maxWhileHeavy).activeLimit(activeLimit)
            .runningTests(running).heavyRunning(heavyRunning)
            .cpuPct(1600).memMb(32_000).build();
    }

    private static void attach(TesterLimits limits, NodeDirectory dir, SlotArbiter arbiter) throws Exception {
        Method m = TesterLimits.class.getDeclaredMethod("attach", NodeDirectory.class, SlotArbiter.class);
        m.setAccessible(true);
        m.invoke(limits, dir, arbiter);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        passed++;
        System.out.println("  ✓ " + what);
    }
}
