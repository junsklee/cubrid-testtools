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

        restartFirst();
        stopsOffTheCheck();

        check(MemoryEviction.systemMemAvailMb() > 0, "MemAvailable is readable on this host");

        System.out.println("\nAll MemoryEvictionTest checks passed.");
    }

    /**
     * shell_evict_restart_first_after_seconds: a stopped case that has waited goes before new
     * cases, and a case already stopped is not chosen again while another can be (func45 M5:
     * bug_bts_10218 restarted after the 30 minute wait and was stopped again 46 s later).
     */
    private static void restartFirst() throws Exception {
        AtomicLong avail = new AtomicLong(1500);
        AtomicLong clock = new AtomicLong(50_000_000);
        List<String> killed = new ArrayList<>();
        MemoryEviction ev = new MemoryEviction(2048, 3072, 2, 0, 30 * 60_000L, 1, false,
            avail::get, killed::add, clock::get);
        check(!ev.holdsAdmission(3, "new"), "restart first off (the default): never holds admission");
        ev.setRestartFirstAfterMs(300_000);

        MemoryEviction.Run p = ev.begin("p", 0);
        MemoryEviction.attach("cP", () -> 1000.0);
        MemoryEviction.Run q = ev.begin("q", 0);
        MemoryEviction.attach("cQ", () -> 600.0);
        MemoryEviction.Run r = ev.begin("r", 0);
        MemoryEviction.attach("cR", () -> 400.0);
        clock.addAndGet(10 * 60_000L);
        check(ev.check() == p && ev.end(p), "under the floor: p (1,000 MiB) is stopped");

        java.util.concurrent.atomic.AtomicBoolean cancel = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicReference<String> reason = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                reason.set(ev.awaitRestart(p, 1000, cancel::get));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        waiter.start();
        for (int i = 0; i < 200 && ev.waiting() == 0; i++) Thread.sleep(5);
        check(ev.waiting() == 1, "p waits to run again");
        check(!ev.holdsAdmission(3, "new"), "p has just been stopped: new cases are still admitted");
        clock.addAndGet(299_000);
        check(!ev.holdsAdmission(3, "new"), "299 s later: still admitted");
        clock.addAndGet(1_000);
        check(ev.holdsAdmission(3, "new") && ev.admissionHolds() == 1, "300 s later: new cases wait for p (one hold)");
        check(ev.holdsAdmission(3, "new") && ev.admissionHolds() == 1, "the hold goes on, still counted once");

        avail.set(20_000);
        clock.addAndGet(61_000);
        waiter.join(5_000);
        check(!waiter.isAlive() && reason.get() != null && reason.get().contains("lowest 20000"),
            "room for 61 s: p runs again (" + reason.get() + ")");
        check(!ev.holdsAdmission(3, "new") && ev.admissionHeldMs() == 61_000, "p runs: the hold ends after 61 s");

        // p runs again, new and large: without the switch it would be the first choice
        MemoryEviction.Run p2 = ev.begin("p", 1);
        MemoryEviction.attach("cP2", () -> 3000.0);
        clock.addAndGet(5_000);
        avail.set(1500);
        check(ev.check() == q && q.evicted() && !p2.evicted(),
            "under the floor again: q (never stopped) goes before p, already stopped once, although p scores higher");
        ev.end(q);
        ev.end(r);
        ev.end(p2);

        AtomicLong clock2 = new AtomicLong(60_000_000);
        MemoryEviction off = new MemoryEviction(2048, 3072, 2, 0, 30 * 60_000L, 1, false,
            () -> 1500, s -> { }, clock2::get);
        MemoryEviction.Run oq = off.begin("q", 0);
        MemoryEviction.attach("oQ", () -> 600.0);
        clock2.addAndGet(10 * 60_000L);
        MemoryEviction.Run op = off.begin("p", 1);
        MemoryEviction.attach("oP", () -> 3000.0);
        clock2.addAndGet(5_000);
        check(off.check() == op, "switch off: the highest score is stopped, as before (p again)");
        off.end(oq);
        off.end(op);
    }

    /**
     * The stop runs off the monitor thread, and a stop under way does not set off the next one.
     * func45, 17/18 December: a docker rm -f of 19 to 92 s held the 1 s check while MemAvailable
     * fell from 7,332 to 2,958 MiB; with the removal on a thread of its own and the decision's
     * time as the start of "still falling", a probe stopped 7 of 8 cases in 19 s (review of 22 December).
     */
    private static void stopsOffTheCheck() throws Exception {
        AtomicLong avail = new AtomicLong(9000);
        AtomicLong clock = new AtomicLong(70_000_000);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        List<String> started = java.util.Collections.synchronizedList(new ArrayList<>());
        List<String> threads = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.function.Consumer<String> slowKiller = c -> {
            started.add(c);
            threads.add(Thread.currentThread().getName());
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);   // busy storage: docker does not answer
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        // floor 7168 (func45), 10 s gap
        MemoryEviction ev = new MemoryEviction(7168, 11264, 2, 10_000, 30 * 60_000L, 1, false,
            avail::get, slowKiller, clock::get, MemoryEviction.ownThread("memory-eviction-stop"));
        MemoryEviction.Run[] r = new MemoryEviction.Run[8];
        for (int i = 0; i < r.length; i++) {
            r[i] = ev.begin("case" + i, 0);
            final double mb = 1000 + 100 * i;
            MemoryEviction.attach("c" + i, () -> mb);
        }
        clock.addAndGet(60_000);

        avail.set(7000);
        long t0 = System.nanoTime();
        MemoryEviction.Run v1 = ev.check();
        long checkMs = (System.nanoTime() - t0) / 1_000_000;
        for (int i = 0; i < 400 && started.isEmpty(); i++) Thread.sleep(5);
        check(v1 == r[7] && checkMs < 1000 && started.size() == 1 && ev.stopsUnderWay() == 1,
            "the check returns at once (" + checkMs + " ms) while the stop of case7 (1,700 MiB) hangs");
        check("memory-eviction-stop".equals(threads.get(0)), "the stop runs on its own thread, not on the check's");

        // memory goes on falling, but less than the 1,700 MiB that the stop under way frees
        for (int s = 1; s <= 19; s++) {
            clock.addAndGet(1_000);
            avail.set(7000 - 80 * s);   // 5,480 MiB after 19 s, + 1,700 = 7,180 >= the floor
            check(ev.check() == null, "second " + s + ": " + avail.get() + " MiB + 1,700 of the stop under way: nothing more is stopped");
        }
        check(ev.evictions() == 1 && started.size() == 1, "one stop in 19 s of falling memory (before: 7 of 8 cases)");

        // it falls by more than the case frees: the next stop, despite the one under way
        clock.addAndGet(1_000);
        avail.set(5000);   // 5,000 + 1,700 = 6,700 < the floor and < 7,000 at the first stop, 20 s later
        MemoryEviction.Run v2 = ev.check();
        check(v2 == r[6] && ev.evictions() == 2, "memory fell by more than the stop frees (6,700 < 7,000): case6 is stopped too");
        for (int i = 0; i < 400 && started.size() < 2; i++) Thread.sleep(5);
        check(ev.stopsUnderWay() == 2, "two stops under way");

        // under half the floor counts the stops under way too: 1,500 + 1,700 + 1,600 = 4,800 >= 3,584
        clock.addAndGet(1_000);
        avail.set(1500);
        check(ev.check() == null, "1,500 MiB, but with the 3,300 MiB of the stops under way above half the floor, and within the gap: no third stop yet");

        // a stop that hangs longer than STOP_PENDING_MAX_MS no longer counts
        clock.addAndGet(MemoryEviction.STOP_PENDING_MAX_MS);
        MemoryEviction.Run v3 = ev.check();
        check(v3 == r[5], "the two stops hang for " + MemoryEviction.STOP_PENDING_MAX_MS / 1000 + " s: their memory no longer counts, case5 is stopped");

        release.countDown();
        for (int i = 0; i < 400 && ev.stopsUnderWay() > 0; i++) Thread.sleep(5);
        check(ev.stopsUnderWay() == 0 && ev.stopsEnded() == 3 && ev.slowStops() >= 2
                && ev.longestStopMs() >= MemoryEviction.STOP_PENDING_MAX_MS,
            "Docker answers: all three stops ended, the slow ones counted (" + ev.slowStops() + ", longest " + ev.longestStopMs() + " ms)");

        // "still falling" starts when the last stop has ended, not when it was made
        MemoryEviction ev2 = new MemoryEviction(7168, 11264, 2, 60_000, 30 * 60_000L, 1, false,
            avail::get, c -> clock.addAndGet(5_000), clock::get);   // a stop that takes 5 s
        MemoryEviction.Run a = ev2.begin("a", 0);
        MemoryEviction.attach("ca", () -> 800.0);
        MemoryEviction.Run b = ev2.begin("b", 0);
        MemoryEviction.attach("cb", () -> 900.0);
        MemoryEviction.Run c = ev2.begin("c", 0);
        MemoryEviction.attach("cc", () -> 300.0);
        avail.set(7000);
        check(ev2.check() == b, "b is stopped; its stop takes 5 s");
        clock.addAndGet(1_000);
        avail.set(6900);
        check(ev2.check() == null, "1 s after the stop ended (6 s after it was made), lower than at the stop: within the gap, not yet 'still falling'");
        clock.addAndGet(2_000);
        check(ev2.check() == a, "3 s after the stop ended, still lower: 'still falling' lifts the gap");
        for (MemoryEviction.Run x : r) ev.end(x);
        ev2.end(a);
        ev2.end(b);
        ev2.end(c);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        System.out.println("  ok  " + what);
    }
}
