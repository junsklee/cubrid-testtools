package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.exec.MemoryEviction;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Memory eviction (shell_evict_mem_avail_floor_mb): which case is stopped, when, and when it runs again. */
public class MemoryEvictionTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== MemoryEvictionTest Suite ===\n");

        AtomicLong avail = new AtomicLong(8000);
        AtomicLong clock = new AtomicLong(10_000_000);
        List<String> killed = new ArrayList<>();
        // floor 2048, resume base 3072 (admission floor), at most 2 stops per case, 10 s gap, 30 min wait
        MemoryEviction ev = new MemoryEviction(2048, 3072, 2, 10_000, 30 * 60_000L, 1, false,
            avail::get, killed::add, clock::get);

        check(MemoryEviction.active() == null, "not installed: no active eviction");
        check(ev.resumeBaseMb() == 3072, "resume level is the admission floor when higher");
        check(new MemoryEviction(2048, 1024, 1, 0, 0, 1, false, avail::get, killed::add, clock::get).resumeBaseMb() == 2048,
            "resume level is never under the floor");

        // A: a big case that has run 30 minutes; B: a new case growing fast; C: a small case
        AtomicReference<Double> memA = new AtomicReference<>(2000.0), memB = new AtomicReference<>(800.0),
            memC = new AtomicReference<>(100.0);
        MemoryEviction.Run a = ev.begin("big_old", 0);
        MemoryEviction.attach("cA", memA::get);
        clock.addAndGet(30 * 60_000L);
        MemoryEviction.Run b = ev.begin("new_fast", 0);
        MemoryEviction.attach("cB", memB::get);
        MemoryEviction.Run c = ev.begin("small", 0);
        MemoryEviction.attach("cC", memC::get);
        MemoryEviction.Run d = ev.begin("not_started", 0);   // never attached: no container yet
        clock.addAndGet(30_000);

        check(ev.check() == null && killed.isEmpty(), "MemAvailable above the floor: nothing stopped");
        avail.set(1900);
        MemoryEviction.Run v = ev.check();
        check(v == b && b.evicted() && killed.size() == 1 && "cB".equals(killed.get(0)),
            "under the floor: the new fast-growing case goes first (800 MiB / 1 min beats 2000 MiB / 30 min)");
        check(b.memAtEvictMb() == 800.0 && b.availAtEvictMb() == 1900 && b.runningAtEvictMs() == 30_000,
            "the stop records memory, MemAvailable and run time");
        check(ev.evictions() == 1, "one eviction counted");

        clock.addAndGet(5_000);
        check(ev.check() == null && killed.size() == 1, "within the 10 s gap: nothing more");
        clock.addAndGet(6_000);
        MemoryEviction.Run v2 = ev.check();
        check(v2 == a && a.evicted() && killed.contains("cA") && !c.evicted(),
            "after the gap, still under the floor: A goes next; C (under 256 MiB) is never chosen");

        // C is now the only running case; E has been stopped twice already
        clock.addAndGet(11_000);
        check(ev.check() == null, "the only running case is never stopped");
        MemoryEviction.Run e = ev.begin("second_big", 2);
        MemoryEviction.attach("cE", () -> 3000.0);
        check(ev.check() == null && !e.evicted(), "a case stopped shell_evict_max_per_case times is not stopped again");
        check(d.container() == null && !d.evicted(), "a run without a container is never chosen");

        // emergency: under half the floor the gap does not apply
        MemoryEviction.Run g0 = ev.begin("burst", 0);
        MemoryEviction.attach("cG0", () -> 600.0);
        check(ev.check() == g0 && g0.evicted(), "still under the floor, gap passed: a new 600 MiB case is stopped (C small, E at its limit)");
        MemoryEviction.Run g1 = ev.begin("burst2", 0);
        MemoryEviction.attach("cG1", () -> 700.0);
        clock.addAndGet(1_000);
        check(ev.check() == null, "1 s later at 1,900 MiB: the gap holds");
        avail.set(900);
        check(ev.check() == g1 && g1.evicted(), "1 s later at 900 MiB (under half the floor): stopped despite the gap");
        ev.end(g0);
        ev.end(g1);

        // end(): true for stopped runs; the registry forgets them
        check(ev.end(b) && ev.end(a), "end() says the stopped runs were stopped");
        check(!ev.end(c) && !ev.end(d), "end() is false for runs that ran to the end");

        // running again: spacing, room, nobody else, the most a case waits
        avail.set(3000);
        check(ev.mayRestart(800, b.evictedAtMs()) == null,
            "not enough room (needs 3072 + 800 + 307 MiB) while E still runs: waits");
        avail.set(4300);
        check(ev.mayRestart(800, b.evictedAtMs()) == null,
            "room now, but the lowest reading of the last 60 s (3,000 MiB) counts: waits");
        clock.addAndGet(MemoryEviction.ROOM_WINDOW_MS + 1_000);
        String r1 = ev.mayRestart(800, b.evictedAtMs());
        check(r1 != null && r1.startsWith("MemAvailable") && r1.contains("lowest 4300"),
            "room held for 60 s: runs again (" + r1 + ")");
        avail.set(9000);
        check(ev.mayRestart(800, a.evictedAtMs()) == null, "a second restart waits 15 s after the first");
        clock.addAndGet(MemoryEviction.RESTART_SPACING_MS);
        avail.set(1000);
        check(ev.mayRestart(2000, a.evictedAtMs()) == null, "no room, E still running, not waited long: waits");
        clock.addAndGet(30 * 60_000L);
        String r2 = ev.mayRestart(2000, a.evictedAtMs());
        check(r2 != null && r2.startsWith("waited"), "after 30 minutes it runs again whatever the memory (" + r2 + ")");
        ev.end(e);
        clock.addAndGet(MemoryEviction.RESTART_SPACING_MS);
        String r3 = ev.mayRestart(5000, clock.get());
        check(r3 != null && r3.startsWith("no other case"), "nothing else runs in a container: runs again (" + r3 + ")");
        check(ev.restarts() == 3, "three restarts counted");

        // attach() after end() and on a thread without begin() does nothing
        MemoryEviction.attach("stray", () -> 5000.0);
        MemoryEviction.Run f = ev.begin("f", 0);
        Thread other = new Thread(() -> MemoryEviction.attach("from_other_thread", () -> 5000.0));
        other.start();
        other.join();
        check(f.container() == null, "attach() on another thread does not touch this thread's run");
        ev.end(f);

        // waiting is cancellable
        String cancelled = ev.awaitRestart(f, 999_999, () -> true);
        check(cancelled == null && ev.waiting() == 0, "a cancelled request stops waiting");

        // log only: chooses and logs, stops nothing
        List<String> killedLog = new ArrayList<>();
        AtomicLong avail2 = new AtomicLong(500);
        MemoryEviction lo = new MemoryEviction(2048, 0, 2, 10_000, 60_000, 1, true, avail2::get, killedLog::add, clock::get);
        MemoryEviction.Run g = lo.begin("g", 0);
        MemoryEviction.attach("cG", () -> 1000.0);
        MemoryEviction.Run h = lo.begin("h", 0);
        MemoryEviction.attach("cH", () -> 400.0);
        MemoryEviction.Run pick = lo.check();
        check(pick == g && !g.evicted() && killedLog.isEmpty() && lo.logOnlyChoices() == 1 && lo.evictions() == 0,
            "log only: the choice is logged and counted, nothing is stopped");
        lo.end(g);
        lo.end(h);

        // the gap is lifted when MemAvailable keeps falling after a stop (func45, 16 December 21:20)
        AtomicLong avail3 = new AtomicLong(5000);
        List<String> killed3 = new ArrayList<>();
        MemoryEviction fe = new MemoryEviction(6144, 10240, 2, 10_000, 30 * 60_000L, 1, false,
            avail3::get, killed3::add, clock::get);
        MemoryEviction.Run x = fe.begin("x", 0);
        MemoryEviction.attach("cX", () -> 1500.0);
        MemoryEviction.Run y = fe.begin("y", 0);
        MemoryEviction.attach("cY", () -> 1200.0);
        MemoryEviction.Run z = fe.begin("z", 0);
        MemoryEviction.attach("cZ", () -> 900.0);
        MemoryEviction.Run w = fe.begin("w", 0);
        MemoryEviction.attach("cW", () -> 800.0);
        check(fe.check() == x && killed3.size() == 1, "under the floor at 5,000 MiB: the largest new case is stopped");
        clock.addAndGet(1_000);
        avail3.set(4800);
        check(fe.check() == null, "1 s later, lower (4,800): the container may not have gone yet, the gap holds");
        clock.addAndGet(2_000);
        check(fe.check() == y && killed3.size() == 2, "3 s later, still under the last stop's 5,000 MiB: stopped despite the gap");
        clock.addAndGet(3_000);
        avail3.set(5500);
        check(fe.check() == null && killed3.size() == 2, "3 s later at 5,500 (above the last stop's 4,800): the gap holds again");
        fe.end(x);
        fe.end(y);

        // the monitor's readings count for the window, also those above the floor
        avail3.set(9000);
        clock.addAndGet(20_000);
        fe.check();
        avail3.set(16000);
        clock.addAndGet(30_000);
        fe.check();
        check(fe.mayRestart(1500, clock.get()) == null,
            "16,000 MiB now, but lower readings (9,000 30 s ago) are in the window (needs 10,240 + 1,500 + 1,024): waits");
        clock.addAndGet(31_000);
        String r4 = fe.mayRestart(1500, clock.get());
        check(r4 != null && r4.contains("lowest 16000"), "the low reading has left the window: runs again (" + r4 + ")");
        fe.end(z);
        fe.end(w);

        check(MemoryEviction.systemMemAvailMb() > 0, "MemAvailable is readable on this host");

        System.out.println("\nAll MemoryEvictionTest checks passed.");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        System.out.println("  ok  " + what);
    }
}
