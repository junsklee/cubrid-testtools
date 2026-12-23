package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.scheduler.NodeDirectory;
import com.navercorp.cubridqa.builder.scheduler.NodeSnapshot;
import com.navercorp.cubridqa.builder.scheduler.TestInstance;

import java.time.Instant;
import java.util.Collections;
import java.util.List;

/**
 * Tests for {@link NodeDirectory} covering health/staleness filtering and
 * concurrency eligibility heuristics.
 */
public class NodeDirectoryTest {

    public static void main(String[] args) {
        System.out.println("=== NodeDirectoryTest Suite ===\n");

        testHealthyNodeFiltering();
        testEligibleNodesRequireHeadroom();
        testStaleSnapshotDiscardedOnLookup();
        testExactSlotAccounting();
        testLargerThanTheNode();

        System.out.println("\n=== All NodeDirectoryTest tests passed! ===");
    }

    private static void testHealthyNodeFiltering() {
        System.out.println("Test 1: Healthy node filtering");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 2);

        NodeSnapshot healthy = baseSnapshot("node-healthy")
            .status("healthy")
            .timestamp(Instant.now())
            .runningTests(1)
            .maxConcurrentTests(4)
            .build();

        NodeSnapshot stale = baseSnapshot("node-stale")
            .status("healthy")
            .timestamp(Instant.now().minusSeconds(10))
            .runningTests(0)
            .maxConcurrentTests(2)
            .build();

        NodeSnapshot degraded = baseSnapshot("node-degraded")
            .status("healthy")
            .degraded(true)
            .runningTests(0)
            .maxConcurrentTests(2)
            .build();

        NodeSnapshot diskPressure = baseSnapshot("node-disk")
            .status("healthy")
            .diskPressure(true)
            .runningTests(0)
            .maxConcurrentTests(2)
            .build();

        directory.updateSnapshot(healthy.getNodeId(), healthy);
        directory.updateSnapshot(stale.getNodeId(), stale);
        directory.updateSnapshot(degraded.getNodeId(), degraded);
        directory.updateSnapshot(diskPressure.getNodeId(), diskPressure);

        List<NodeSnapshot> healthyNodes = directory.getHealthyNodes();
        assert healthyNodes.size() == 1 : "Only one node should be considered healthy";
        assert "node-healthy".equals(healthyNodes.get(0).getNodeId()) : "Healthy node should remain available";

        System.out.println("  ✓ Healthy node retained, stale/degraded/disk nodes filtered out");
        System.out.println();
    }

    private static void testEligibleNodesRequireHeadroom() {
        System.out.println("Test 2: Eligible nodes must have available concurrency");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);

        NodeSnapshot saturated = baseSnapshot("node-busy")
            .status("healthy")
            .maxConcurrentTests(4)
            .runningTests(4)
            .timestamp(Instant.now())
            .build();

        NodeSnapshot available = baseSnapshot("node-idle")
            .status("healthy")
            .maxConcurrentTests(4)
            .runningTests(1)
            .timestamp(Instant.now())
            .build();

        directory.updateSnapshot(saturated.getNodeId(), saturated);
        directory.updateSnapshot(available.getNodeId(), available);

        TestInstance test = TestInstance.builder()
            .testKey("shell/sql/basic/test_concurrency.sh")
            .commit("commit-1")
            .baseline("baseline-1")
            .predictedDurationMs(12_000)
            .build();

        List<NodeSnapshot> eligible = directory.getEligibleNodes(test);
        assert eligible.size() == 1 : "Only nodes with headroom should be eligible";
        assert "node-idle".equals(eligible.get(0).getNodeId()) : "Idle node should be selected";

        System.out.println("  ✓ Saturated nodes excluded from eligibility");
        System.out.println();
    }

    /** A regression case that needs more than a tester has goes to one that runs nothing; other tests do not. */
    private static void testLargerThanTheNode() {
        System.out.println("Test 5: A regression case larger than the node takes an idle one");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);
        TestInstance.Builder large = TestInstance.builder()
            .testKey("shell/a/cases/large.sh").commit("c").baseline("b").predictedDurationMs(1_000).predictedCpuPct(1_200.0).predictedMemMb(40_000.0);
        TestInstance ordinary = large.build();
        TestInstance regression = large.takesIdleNode(true).build();
        directory.updateSnapshot("node-a", baseSnapshot("node-a").build());
        assert directory.getEligibleNodes(ordinary).isEmpty() : "An ordinary test waits for a larger node, as before";
        assert directory.getEligibleNodes(regression).size() == 1 : "A regression case may have the idle node";
        assert directory.view(Collections.singletonList("node-a"), (n, t) -> true).getEligibleNodes(regression).size() == 1 : "Also through a request's view";
        directory.updateSnapshot("node-a", baseSnapshot("node-a").runningTests(1).build());
        assert directory.getEligibleNodes(regression).isEmpty() : "Not one that runs a test";
        directory.updateSnapshot("node-a", baseSnapshot("node-a").build(), System.currentTimeMillis());
        assert directory.getEligibleNodes(regression).size() == 1 : "Idle again";
        directory.recordDispatch("node-a", regression);
        assert directory.getEligibleNodes(regression).isEmpty() : "Nor one that was just given a test";

        System.out.println("  ✓ Only an idle node takes it, and only a regression case");
        System.out.println();
    }

    private static void testExactSlotAccounting() {
        System.out.println("Test 4: scheduling_slot_accounting=exact frees a returned test's slot and reservation");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);
        directory.setExactAccounting(true);
        TestInstance test = TestInstance.builder()
            .testKey("shell/a/cases/a.sh").commit("c").baseline("b").predictedDurationMs(1_000)
            .predictedCpuPct(150.0).predictedMemMb(1_000.0).build();
        long t0 = System.currentTimeMillis();

        directory.recordDispatch("node-a", test);
        directory.recordDispatch("node-a", test);
        // Snapshot requested after the dispatches' grace: both tests admitted, no slot or CPU left.
        directory.updateSnapshot("node-a", baseSnapshot("node-a").runningTests(2).usedCpuPct(300.0).build(), t0 + 1_100);
        assert directory.getEligibleNodes(test).isEmpty() : "Both slots taken";

        sleepUntil(t0 + 1_200);  // the test returns after that snapshot was requested
        directory.recordCompletion("node-a", test);
        assert directory.getEligibleNodes(test).size() == 1
            : "A returned test frees its slot and CPU before the next poll";

        // A snapshot requested after the completion reflects it; the credit is not applied twice.
        sleepUntil(System.currentTimeMillis() + 5);
        directory.updateSnapshot("node-a", baseSnapshot("node-a").runningTests(1).usedCpuPct(150.0).build(),
            System.currentTimeMillis());
        assert directory.getEligibleNodes(test).size() == 1 : "One slot free";
        directory.recordDispatch("node-a", test);
        assert directory.getEligibleNodes(test).isEmpty() : "The new dispatch takes the free slot";

        // Own tests waiting in the tester's queue are not in its running count: never undercounted.
        directory.updateSnapshot("node-a", baseSnapshot("node-a").runningTests(0).usedCpuPct(0.0).build(),
            System.currentTimeMillis() + 10_000);
        assert directory.getEligibleNodes(test).isEmpty() : "Own in-flight tests bound the free slots";

        // Default accounting is unchanged: a returned test counts until the next poll.
        NodeDirectory grace = new NodeDirectory(Collections.emptyList(), 5, 60);
        grace.recordDispatch("node-b", test);
        grace.recordDispatch("node-b", test);
        grace.updateSnapshot("node-b", baseSnapshot("node-b").runningTests(2).usedCpuPct(300.0).build());
        grace.recordCompletion("node-b", test);
        assert grace.getEligibleNodes(test).isEmpty() : "Grace accounting waits for the next snapshot";

        System.out.println("  \u2713 Returned tests credited until a later snapshot; own in-flight bounds free slots");
        System.out.println();
    }

    private static void testStaleSnapshotDiscardedOnLookup() {
        System.out.println("Test 3: Stale snapshot discarded upon lookup");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 1);

        NodeSnapshot oldSnapshot = baseSnapshot("node-old")
            .timestamp(Instant.now().minusSeconds(30))
            .status("healthy")
            .build();

        directory.updateSnapshot(oldSnapshot.getNodeId(), oldSnapshot);
        NodeSnapshot lookup = directory.getSnapshot("node-old");

        assert lookup == null : "Stale snapshot should not be returned";
        assert directory.getNodeCount() == 0 : "Stale snapshot should be removed from directory";

        System.out.println("  ✓ Stale snapshot purged via getSnapshot()");
        System.out.println();
    }

    private static void sleepUntil(long millis) {
        long wait;
        while ((wait = millis - System.currentTimeMillis()) > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static NodeSnapshot.Builder baseSnapshot(String nodeId) {
        return NodeSnapshot.builder()
            .nodeId(nodeId)
            .timestamp(Instant.now())
            .status("healthy")
            .maxConcurrentTests(2)
            .runningTests(0)
            .queuedTests(0)
            .cpuPct(400.0)
            .memMb(32_768.0)
            .ioMbPerSec(500.0)
            .ioReadMbPerSec(250.0)  // Split 50/50
            .ioWriteMbPerSec(250.0)
            .iops(20_000.0)
            .netMbPerSec(125.0)
            .usedCpuPct(100.0)
            .usedMemMb(8_000.0)
            .usedIoMbPerSec(100.0)
            .usedIoReadMbPerSec(50.0)  // Split 50/50
            .usedIoWriteMbPerSec(50.0)
            .usedIops(2_000.0)
            .usedNetMbPerSec(20.0);
    }
}
