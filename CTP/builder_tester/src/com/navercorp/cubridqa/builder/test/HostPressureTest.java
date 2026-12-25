package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.tester.HostPressure;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** GHA safety item 2: the host-pressure admission pause. */
public class HostPressureTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== HostPressureTest Suite ===\n");

        check(!HostPressure.anyLimit(0, 0, 0, 0), "all limits 0: no gate");
        check(HostPressure.anyLimit(6144, 0, 0, 0), "memory floor alone: a gate");

        check(HostPressure.floorTooHigh("k", 11264, 31884) == null, "a floor of a third of the host's memory: no warning");
        String small = HostPressure.floorTooHigh("admission_mem_avail_floor_mb", 11264, 15800);
        check(small != null && small.contains("admission_mem_avail_floor_mb=11264 MiB is 71%"), "the same floor on a 16 GiB host warns: " + small);
        check(HostPressure.floorTooHigh("k", 0, 15800) == null, "no floor: no warning");
        check(HostPressure.floorTooHigh("k", 11264, -1) == null, "memory size unknown: no warning");
        check(HostPressure.memTotalMb() > 0, "this host's memory is read");

        AtomicReference<HostPressure.Reading> now = new AtomicReference<>(new HostPressure.Reading(8000, 10000, 10, 500_000));
        AtomicLong clock = new AtomicLong(1_000_000);
        HostPressure g = new HostPressure(6144, 80, 20, 0, 1, false, now::get, clock::get);

        check(!g.holds(5, "a"), "plenty of memory: admits");
        now.set(new HostPressure.Reading(5000, 10000, 10, 500_000));
        check(!g.holds(0, "a"), "short of memory but nothing running: admits (never below the floor)");
        check(g.holds(3, "a"), "short of memory with cases running: holds");
        check(g.paused() && g.pauses() == 1, "one pause started");
        now.set(new HostPressure.Reading(6300, 10000, 10, 500_000));
        clock.addAndGet(30_000);
        check(g.holds(3, "a"), "just above the floor: still holds (hysteresis 614 MiB)");
        now.set(new HostPressure.Reading(6800, 10000, 10, 500_000));
        clock.addAndGet(30_000);
        check(!g.holds(3, "a"), "recovered past the hysteresis: resumes");
        check(!g.paused() && g.pausedMs() == 60_000, "pause lasted 60 s");

        now.set(new HostPressure.Reading(8000, 10000, 80, 500_000));
        check(g.holds(2, "b"), "RAM device at its limit: holds");
        now.set(new HostPressure.Reading(8000, 10000, 76, 500_000));
        check(g.holds(2, "b"), "device 76% (limit 80, resume under 75): still holds");
        now.set(new HostPressure.Reading(8000, 10000, 74, 500_000));
        check(!g.holds(2, "b"), "device 74%: resumes");

        now.set(new HostPressure.Reading(8000, 10000, 10, 19 * 1024));
        check(g.holds(2, "c"), "disk under 20 GiB free: holds");
        now.set(new HostPressure.Reading(-1, -1, -1, -1));
        check(!g.holds(2, "c"), "unreadable values do not hold");
        check(g.pauses() == 3, "three pauses in all");

        HostPressure swapOnly = new HostPressure(0, 0, 0, 2048, 1, false, now::get, clock::get);
        now.set(new HostPressure.Reading(100, 1000, 99, 1));
        check(swapOnly.holds(1, "d"), "swap floor alone: holds on swap");
        now.set(new HostPressure.Reading(100, 4000, 99, 1));
        check(!swapOnly.holds(1, "d"), "other readings ignored when their limits are 0");

        HostPressure logOnly = new HostPressure(6144, 0, 0, 0, 1, true, now::get, clock::get);
        now.set(new HostPressure.Reading(1000, 0, 0, 0));
        check(!logOnly.holds(4, "e"), "log only: admits");
        check(logOnly.paused() && logOnly.pauses() == 1, "log only: the pause is still recorded");

        HostPressure floor4 = new HostPressure(6144, 0, 0, 0, 4, false, now::get, clock::get);
        check(!floor4.holds(3, "f") && floor4.holds(4, "f"), "floor 4: holds only from 4 running");

        CountDownLatch asked = new CountDownLatch(1), said = new CountDownLatch(1);
        HostPressure hangs = new HostPressure(6144, 0, 0, 0, 1, false, () -> {
            asked.countDown();
            try {
                said.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return new HostPressure.Reading(1000, 0, 0, 0);
        }, clock::get);
        Thread admission = new Thread(() -> hangs.holds(1, "g"));
        admission.setDaemon(true);
        admission.start();
        asked.await();
        Thread health = new Thread(() -> hangs.paused());
        health.setDaemon(true);
        health.start();
        health.join(10_000);
        check(!health.isAlive(), "a reading waits for the file system: /health does not");
        said.countDown();
        admission.join();
        check(hangs.paused(), "and it counts when it is there");

        expectReject(() -> new HostPressure(1, 0, 0, 0, 0, false, now::get, clock::get), "floor 0 rejected");
        expectReject(() -> new HostPressure(1, 101, 0, 0, 1, false, now::get, clock::get), "device 101% rejected");

        HostPressure.Reading sys = HostPressure.system(() -> null, System.getProperty("java.io.tmpdir")).get();
        check(sys.memAvailMb > 0 && sys.diskFreeMb > 0 && sys.ramDevicePct == -1, "system readings: " + sys);

        System.out.println("\n=== All HostPressureTest tests passed! ===");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        System.out.println("  ok  " + label);
    }

    private static void expectReject(Runnable r, String label) {
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            System.out.println("  ok  " + label);
            return;
        }
        throw new AssertionError("FAILED: " + label);
    }
}
