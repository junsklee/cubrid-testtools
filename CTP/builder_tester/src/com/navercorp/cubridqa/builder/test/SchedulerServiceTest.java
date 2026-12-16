package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.scheduler.Assignment;
import com.navercorp.cubridqa.builder.scheduler.NodeDirectory;
import com.navercorp.cubridqa.builder.scheduler.NodeSnapshot;
import com.navercorp.cubridqa.builder.scheduler.ReadyQueue;
import com.navercorp.cubridqa.builder.scheduler.ScoreFunction;
import com.navercorp.cubridqa.builder.scheduler.SchedulerService;
import com.navercorp.cubridqa.builder.scheduler.TestInstance;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Tests the {@link SchedulerService} using the real ReadyQueue and ScoreFunction components.
 */
public class SchedulerServiceTest {

    public static void main(String[] args) {
        System.out.println("=== SchedulerServiceTest Suite ===\n");

        testMiceAreScheduledBeforeElephants();
        testMouseRequeuedWhenNoEligibleNodes();
        testElephantsChooseBestNode();
        testUnplaceableHeadDoesNotBlockQueue();
        testDispatchesCountAgainstSnapshot();
        testLongestFirstOrderBackfills();
        testLongestFirstSearchesPastBlockedPrefix();

        System.out.println("\n=== All SchedulerServiceTest tests passed! ===");
    }

    private static void testMiceAreScheduledBeforeElephants() {
        System.out.println("Test 1: Mice prioritized over elephants");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);
        directory.updateSnapshot("node-a", healthySnapshot("node-a"));

        ReadyQueue queue = new ReadyQueue(20_000);
        SchedulerService scheduler = new SchedulerService(directory, new ScoreFunction(), queue, 0.0);

        TestInstance mouse = baseTest("shell/sql/mouse.sh")
            .predictedDurationMs(8_000)
            .build();

        TestInstance elephant = baseTest("shell/sql/elephant.sh")
            .predictedDurationMs(50_000)
            .predictedCpuPct(200.0)
            .build();

        scheduler.offer(Arrays.asList(elephant, mouse)); // Offer out of desired order

        Optional<Assignment> first = scheduler.assignNext();
        assert first.isPresent() : "Assignment should exist";
        assert "shell/sql/mouse.sh".equals(first.get().getTestKey()) : "Mouse should run before elephant";
        assert scheduler.getPendingCount() == 1 : "One elephant should remain queued";

        Optional<Assignment> second = scheduler.assignNext();
        assert second.isPresent() : "Elephant should be scheduled next";
        assert "shell/sql/elephant.sh".equals(second.get().getTestKey()) : "Elephant should be assigned second";
        assert scheduler.getPendingCount() == 0 : "Queue should be empty after assigning both tests";

        System.out.println("  ✓ Mouse assigned first, elephant second");
        System.out.println();
    }

    private static void testMouseRequeuedWhenNoEligibleNodes() {
        System.out.println("Test 2: Mouse re-queued when no eligible nodes are available");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);

        NodeSnapshot saturated = healthySnapshotBuilder("node-busy")
            .runningTests(4)
            .maxConcurrentTests(4)
            .build();

        directory.updateSnapshot("node-busy", saturated);

        ReadyQueue queue = new ReadyQueue();
        SchedulerService scheduler = new SchedulerService(directory, new ScoreFunction(), queue);

        TestInstance mouse = baseTest("shell/sql/mouse_retry.sh")
            .predictedDurationMs(5_000)
            .build();

        scheduler.offer(Collections.singletonList(mouse));

        Optional<Assignment> assignment = scheduler.assignNext();
        assert !assignment.isPresent() : "No nodes should result in empty assignment";
        assert scheduler.getPendingCount() == 1 : "Mouse should have been re-queued";

        System.out.println("  ✓ Mouse re-queued when no headroom detected");
        System.out.println();
    }

    private static void testElephantsChooseBestNode() {
        System.out.println("Test 3: Elephant scheduling chooses best node");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);

        NodeSnapshot constrained = healthySnapshotBuilder("node-tight")
            .cpuPct(400.0)
            .usedCpuPct(300.0)  // free 100 (fails CPU margin)
            .build();

        NodeSnapshot roomy = healthySnapshotBuilder("node-roomy")
            .cpuPct(400.0)
            .usedCpuPct(120.0)  // free 280
            .build();

        directory.updateSnapshot("node-tight", constrained);
        directory.updateSnapshot("node-roomy", roomy);

        ReadyQueue queue = new ReadyQueue();
        SchedulerService scheduler = new SchedulerService(directory, new ScoreFunction(), queue);

        TestInstance elephant = baseTest("shell/sql/heavy.sh")
            .predictedDurationMs(60_000)
            .predictedCpuPct(150.0)
            .predictedMemMb(2048.0)
            .build();

        scheduler.offer(Collections.singletonList(elephant));

        Optional<Assignment> assignment = scheduler.assignNext();
        assert assignment.isPresent() : "Elephant should be scheduled";
        assert "node-roomy".equals(assignment.get().getTargetNodeId()) :
            "Node with more free CPU should be selected (node-roomy preferred)";

        System.out.println("  ✓ Elephant assigned to node-roomy");
        System.out.println();
    }


    private static void testUnplaceableHeadDoesNotBlockQueue() {
        System.out.println("Test 4: An elephant that fits no node does not block the elephants behind it");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);
        directory.updateSnapshot("node-a", healthySnapshot("node-a"));

        ReadyQueue queue = new ReadyQueue(20_000);
        SchedulerService scheduler = new SchedulerService(directory, new ScoreFunction(), queue, 1.0);

        TestInstance huge = baseTest("shell/sql/huge.sh")
            .predictedDurationMs(600_000)
            .predictedMemMb(10_000_000.0)  // more than any node will ever have
            .build();
        TestInstance small = baseTest("shell/sql/small_elephant.sh")
            .predictedDurationMs(60_000)
            .build();

        scheduler.offer(Arrays.asList(huge, small));

        Optional<Assignment> assignment = scheduler.assignNext();
        assert assignment.isPresent() : "The smaller elephant should be placed past the unplaceable head";
        assert "shell/sql/small_elephant.sh".equals(assignment.get().getTestKey());
        assert scheduler.getPendingCount() == 1 : "The unplaceable elephant stays queued";
        assert scheduler.drainPending().size() == 1 && !scheduler.hasPending() : "drainPending empties the queue";

        System.out.println("  ✓ Smaller elephant assigned; unplaceable one left queued");
        System.out.println();
    }

    private static void testDispatchesCountAgainstSnapshot() {
        System.out.println("Test 5: Tests assigned since the last snapshot count against the node");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);
        directory.updateSnapshot("node-16g", healthySnapshotBuilder("node-16g")
            .maxConcurrentTests(28)
            .runningTests(0)
            .memMb(16_384.0)
            .usedMemMb(0.0)
            .build());

        SchedulerService scheduler = new SchedulerService(directory, new ScoreFunction(), new ReadyQueue(20_000), 1.0);
        List<TestInstance> tests = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            tests.add(baseTest("shell/sql/mem_" + i + ".sh")
                .predictedDurationMs(60_000)
                .predictedCpuPct(10.0)
                .predictedMemMb(6_000.0)
                .confidence(0.95)
                .build());
        }
        scheduler.offer(tests);

        int assigned = 0;
        while (scheduler.assignNext().isPresent()) {
            assigned++;
        }
        assert assigned == 2 : "Only two 6GB tests fit a 16GB node per snapshot, got " + assigned;

        System.out.println("  \u2713 " + assigned + " of 6 assigned before the next snapshot");
        System.out.println();
    }

    private static void testLongestFirstOrderBackfills() {
        System.out.println("Test 6: scheduling_order=longest takes the longest feasible case, backfills the rest");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);
        directory.updateSnapshot("node-a", healthySnapshot("node-a"));
        ReadyQueue queue = new ReadyQueue(20_000);
        SchedulerService scheduler = new SchedulerService(directory, new ScoreFunction(), queue, 0.0);
        scheduler.setLongestFirst(true);

        TestInstance m1 = baseTest("shell/m1.sh").predictedDurationMs(8_000).build();
        TestInstance m2 = baseTest("shell/m2.sh").predictedDurationMs(15_000).build();
        TestInstance e1 = baseTest("shell/e1.sh").predictedDurationMs(50_000).build();
        // Longest, but needs more CPU than the node has free: must not block the others.
        TestInstance e2 = baseTest("shell/e2.sh").predictedDurationMs(90_000).predictedCpuPct(400.0).build();
        scheduler.offer(Arrays.asList(m1, e2, m2, e1));

        String[] expected = {"shell/e1.sh", "shell/m2.sh", "shell/m1.sh"};
        for (String key : expected) {
            Optional<Assignment> a = scheduler.assignNext();
            assert a.isPresent() && key.equals(a.get().getTestKey())
                : "Expected " + key + " but got " + (a.isPresent() ? a.get().getTestKey() : "nothing");
        }
        assert scheduler.getPendingCount() == 1 : "The infeasible longest case stays queued";
        assert !scheduler.assignNext().isPresent() : "It still does not fit";

        System.out.println("  \u2713 e1 (longest feasible), m2, m1; infeasible e2 waits without blocking");
        System.out.println();
    }

    private static void testLongestFirstSearchesPastBlockedPrefix() {
        System.out.println("Test 7: scheduling_order=longest finds a feasible case behind 40 infeasible longer ones");

        NodeDirectory directory = new NodeDirectory(Collections.emptyList(), 5, 60);
        directory.updateSnapshot("node-a", healthySnapshot("node-a"));
        ReadyQueue queue = new ReadyQueue(20_000);
        SchedulerService scheduler = new SchedulerService(directory, new ScoreFunction(), queue, 0.0);
        scheduler.setLongestFirst(true);

        java.util.List<TestInstance> tests = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) {
            // 20 elephants and 20 mice, all longer than the feasible case, none fits the node
            long ms = i < 20 ? 100_000 + i : 19_000 - i;
            tests.add(baseTest(String.format("shell/blocked%02d.sh", i)).predictedDurationMs(ms).predictedCpuPct(400.0).build());
        }
        tests.add(baseTest("shell/fits.sh").predictedDurationMs(1_000).build());
        scheduler.offer(tests);

        Optional<Assignment> a = scheduler.assignNext();
        assert a.isPresent() && "shell/fits.sh".equals(a.get().getTestKey())
            : "Expected shell/fits.sh but got " + (a.isPresent() ? a.get().getTestKey() : "nothing");
        assert scheduler.getPendingCount() == 40 : "All blocked cases stay queued, got " + scheduler.getPendingCount();
        assert !scheduler.assignNext().isPresent() : "Nothing else fits";
        assert scheduler.getPendingCount() == 40 : "A failed pick loses no test";

        System.out.println("  \u2713 41st case placed; 40 infeasible cases kept");
        System.out.println();
    }

    private static TestInstance.Builder baseTest(String testKey) {
        return TestInstance.builder()
            .testKey(testKey)
            .commit("commit-abcdef")
            .baseline("baseline-main")
            .submittedAt(Instant.now().minusSeconds(5))
            .predictedDurationMs(10_000)
            .predictedCpuPct(100.0)
            .predictedMemMb(1024.0)
            .predictedIoMbPerSec(10.0)
            .predictedIops(150.0)
            .predictedNetMbPerSec(5.0);
    }

    private static NodeSnapshot healthySnapshot(String nodeId) {
        return healthySnapshotBuilder(nodeId).build();
    }

    private static NodeSnapshot.Builder healthySnapshotBuilder(String nodeId) {
        return NodeSnapshot.builder()
            .nodeId(nodeId)
            .timestamp(Instant.now())
            .status("healthy")
            .maxConcurrentTests(4)
            .runningTests(1)
            .queuedTests(0)
            .cpuPct(600.0)
            .usedCpuPct(100.0)
            .memMb(32_768.0)
            .usedMemMb(8_000.0)
            .ioMbPerSec(600.0)
            .ioReadMbPerSec(300.0)
            .ioWriteMbPerSec(300.0)
            .usedIoMbPerSec(100.0)
            .usedIoReadMbPerSec(50.0)
            .usedIoWriteMbPerSec(50.0)
            .iops(20_000.0)
            .usedIops(2_000.0)
            .netMbPerSec(125.0)
            .usedNetMbPerSec(20.0);
    }
}
