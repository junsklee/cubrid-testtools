package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.exec.CgroupMemory;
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
        cgroups();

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

    /** An eviction with func45's limits (floor 7,168 MiB, 10 s gap) and a killer and a log that hang until released. */
    private static final class Stuck {
        final AtomicLong avail = new AtomicLong(9000);
        final AtomicLong unwritten = new AtomicLong();
        final AtomicLong clock = new AtomicLong(70_000_000);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        final List<String> ended = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> started = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> threads = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
        final MemoryEviction ev = new MemoryEviction(7168, 11264, 2, 10_000, 30 * 60_000L, 1, false, avail::get, c -> {
            threads.add(Thread.currentThread().getName());
            started.add(c);
            hang();
        }, clock::get, MemoryEviction.ownThread("memory-eviction-stop"));
        final MemoryEviction.Run[] run;
        /** What each container holds; a negative number: not known. */
        final AtomicLong[] held;
        final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(MemoryEviction.class.getName());
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                lines.add(r.getMessage());
                hang();   // the log file is on the same disk
            }
            @Override public void flush() { }
            @Override public void close() { }
        };

        Stuck(boolean known, long... mb) {
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
            ev.setUnwrittenMb(unwritten::get);
            run = new MemoryEviction.Run[mb.length];
            held = new AtomicLong[mb.length];
            for (int i = 0; i < mb.length; i++) {
                AtomicLong h = held[i] = new AtomicLong(mb[i]);
                run[i] = ev.begin("case" + i, 0);
                String c = "c" + i;
                if (known) MemoryEviction.attach(c, h::get, h::get, () -> ended.add(c + " before " + started));
                else MemoryEviction.attach("c" + i, h::get);
            }
            clock.addAndGet(60_000);
        }

        private void hang() {
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** The check after this many seconds, with this much available. */
        MemoryEviction.Run after(int seconds, long mb) {
            clock.addAndGet(seconds * 1000L);
            avail.set(mb);
            long t = System.nanoTime();
            MemoryEviction.Run r = ev.check();
            long ms = (System.nanoTime() - t) / 1_000_000;
            if (ms >= 1000) check(false, "the check waited " + ms + " ms");
            return r;
        }

        void await(int stops) throws Exception {
            for (int i = 0; i < 1000 && started.size() < stops; i++) Thread.sleep(5);
        }

        void end() throws Exception {
            release.countDown();
            for (int i = 0; i < 1000 && ev.stopsUnderWay() > 0; i++) Thread.sleep(5);
            for (MemoryEviction.Run r : run) ev.end(r);
            logger.removeHandler(handler);
            logger.setUseParentHandlers(true);
        }
    }

    /**
     * On a busy disk Docker and the log file can hang for minutes: the check goes on all the same. func45, 17/18 December: a
     * docker rm -f of 19 to 92 s inside the check, and MemAvailable fell from 7,332 to 2,958 MiB meanwhile.
     */
    private static void stopsOffTheCheck() throws Exception {
        Stuck s = new Stuck(true, 1000, 1100, 1200, 1300, 1400, 1500, 1600, 1700);
        check(s.after(0, 7000) == s.run[7], "under the floor: case7 (1,700 MiB) is stopped");
        s.await(1);
        check(s.started.size() == 1 && s.ev.stopsUnderWay() == 1 && "memory-eviction-stop".equals(s.threads.get(0)),
            "Docker hangs with it, on a thread of its own; the check has returned");
        check(s.ended.toString().equals("[c7 before []]"), "its processes were ended first, without Docker: " + s.ended);
        for (int i = 0; i < 1000 && s.lines.isEmpty(); i++) Thread.sleep(5);
        check(s.lines.size() == 1 && s.lines.get(0).contains("stopping case7"), "the log file hangs too: " + s.lines);

        // memory goes on falling, but by less than what case7 still holds
        for (int i = 1; i <= 19; i++) {
            if (s.after(1, 7000 - 80 * i) != null) check(false, "second " + i + ": a stop too many");
        }
        check(s.ev.evictions() == 1, "19 s of falling memory (5,480 MiB, and 1,700 come back in a moment): nothing more is stopped (before: 7 of 8 cases)");
        MemoryEviction.Run second = s.after(1, 5000);
        check(second == s.run[6], "memory fell by more than case7 holds: case6 is stopped too");
        s.await(2);
        check(s.after(1, 3500) == null, "3,500 MiB and 3,300 on the way back: within the gap, above half the floor");

        // Docker's answer is not what counts, the memory is
        s.held[7].set(0);
        s.held[6].set(0);
        check(s.ev.stopsUnderWay() == 2, "both processes are gone, docker kill has not returned: it waits until the file system is written out");
        check(s.after(9, 6900) == s.run[5], "6,900 MiB, and nothing comes back any more: case5 is stopped, though Docker still hangs");
        check(s.ev.longestFreeMs() == 30_000, "case7 had given its memory back after 30 s: " + s.ev.longestFreeMs());
        s.end();
        check(s.ev.stopsEnded() == 3 && s.ev.stopsUnderWay() == 0 && s.ev.slowStops() == 2 && s.ev.longestStopMs() == 30_000,
            "Docker answers: three stops, two of them slow, the longest " + s.ev.longestStopMs() + " ms");
        check(s.ev.longestCheckGapMs() == 9_000, "the longest time between two checks: " + s.ev.longestCheckGapMs() + " ms");
        s.clock.addAndGet(20_000);
        check(s.ev.longestCheckGapMs() == 20_000, "a check that does not come at all shows, too: " + s.ev.longestCheckGapMs() + " ms");

        // a process that does not die (it waits for the disk)
        s = new Stuck(true, 1000, 2000, 6000);
        check(s.after(0, 1500) == s.run[2], "1,500 MiB: case2 (6,000 MiB) is stopped");
        check(s.after(1, 1400) == null && s.after(1, 1400) == null, "for 3 s it may give its memory back");
        check(s.after(1, 1400) == s.run[1], "under a quarter of the floor nobody waits for it any longer: case1 is stopped");
        s.end();
        s = new Stuck(true, 1000, 2000, 6000);
        check(s.after(0, 7000) == s.run[2] && s.after(29, 6000) == null, "case2 holds 6,000 MiB for 29 s: they still count");
        check(s.after(2, 6000) == s.run[1], "after " + MemoryEviction.STOP_PENDING_MAX_MS / 1000 + " s they do not");
        s.end();

        // what a case holds is not known: its last figure counts for the few seconds a stop needs
        s = new Stuck(false, 1000, 1100, 1700);
        check(s.after(0, 7000) == s.run[2] && s.after(4, 5500) == null, "not known: 1,700 MiB count for 5 s");
        check(s.after(2, 5500) == s.run[1], "and no longer, whether Docker has answered or not");
        s.end();

        // pages that wait for a slow disk
        s = new Stuck(true, 1000, 2000);
        s.unwritten.set(4000);
        check(s.after(0, 8000) == null, "8,000 MiB available, 4,000 of them not yet written: enough");
        s.unwritten.set(4500);
        check(s.after(1, 8000) == s.run[1], "4,500 of them not yet written: 3,500 are less than half the floor, case1 is stopped");
        for (int i = 0; i < 1000 && s.lines.isEmpty(); i++) Thread.sleep(5);
        check(s.lines.get(0).startsWith("[MemoryEviction] MemAvailable 8000 MiB, of it 4500 MiB not yet written to the disk, floor 7168 MiB, 2 cases running: stopping case1 "),
            "the log says why: " + s.lines);
        s.end();
        check(MemoryEviction.systemUnwrittenMb() >= 0, "the host says how much is not yet written: " + MemoryEviction.systemUnwrittenMb() + " MiB");

        // the monitor's thread itself, against a clock and a killer that are real
        AtomicLong avail = new AtomicLong(9000);
        java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        MemoryEviction real = new MemoryEviction(7168, 11264, 2, 0, 1, 1, false, avail::get, c -> {
            try { never.await(); } catch (InterruptedException e) { }
        }, System::currentTimeMillis, MemoryEviction.ownThread("memory-eviction-stop"));
        List<MemoryEviction.Run> runs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            runs.add(real.begin("r" + i, 0));
            MemoryEviction.attach("r" + i, () -> 500.0, () -> 0.0, null);
        }
        Thread monitor = real.startMonitor(20);
        avail.set(7000);
        for (int i = 0; i < 500 && real.evictions() < 5; i++) Thread.sleep(10);
        monitor.interrupt();
        monitor.join(5000);
        check(real.evictions() == 5 && real.stopsUnderWay() == 5, "five stops that all hang, one after the other, never the last case: " + real.evictions());
        check(real.longestCheckGapMs() < 2000, "and no check waited for one of them: " + real.longestCheckGapMs() + " ms");
        never.countDown();
        for (MemoryEviction.Run r : runs) real.end(r);
        goesOn();
    }

    /** The checking thread outlives whatever goes wrong in a check, and in the line about it. */
    private static void goesOn() throws Exception {
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger(), said = new java.util.concurrent.atomic.AtomicInteger();
        List<String> killed = java.util.Collections.synchronizedList(new ArrayList<>());
        MemoryEviction ev = new MemoryEviction(7168, 11264, 2, 0, 1, 1, false, () -> {
            int n = asked.incrementAndGet();
            if (n == 1) throw new IllegalStateException("a wrong figure");
            if (n <= 3) throw new OutOfMemoryError("for the test");
            return 100;
        }, killed::add, System::currentTimeMillis);
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(MemoryEviction.class.getName());
        java.util.logging.Handler noMemory = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                if (said.incrementAndGet() <= 3) throw new OutOfMemoryError("for the test");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.setUseParentHandlers(false);
        logger.addHandler(noMemory);
        ev.begin("x", 0);
        MemoryEviction.attach("x", () -> 500.0);
        ev.begin("y", 0);
        MemoryEviction.attach("y", () -> 300.0);
        said.set(0);
        Thread monitor = ev.startMonitor(20);
        for (int i = 0; i < 500 && killed.isEmpty(); i++) Thread.sleep(10);
        monitor.interrupt();
        monitor.join(5000);
        logger.removeHandler(noMemory);
        logger.setUseParentHandlers(true);
        check(killed.toString().equals("[x]"), "three checks that failed, and no memory for the lines about them: the fourth one stops a case: " + killed);

        // its processes cannot be ended from inside: the container is killed all the same, and the stop has an end
        killed.clear();
        AtomicLong clock = new AtomicLong(1_000_000);
        ev = new MemoryEviction(7168, 11264, 2, 0, 1, 1, false, () -> 100, killed::add, clock::get);
        ev.begin("x", 0);
        MemoryEviction.attach("x", () -> 500.0, () -> 500.0, () -> {
            throw new OutOfMemoryError("for the test");
        });
        ev.begin("y", 0);
        MemoryEviction.attach("y", () -> 300.0);
        clock.addAndGet(60_000);
        ev.check();
        check(killed.toString().equals("[x]") && ev.stopsUnderWay() == 0, "it cannot be ended from inside: " + killed + ", " + ev.stopsUnderWay() + " stops under way");
    }

    /** What the kernel says a container holds. */
    private static void cgroups() throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("cgroup_test");
        System.setProperty("bt.cgroup.root", root.toString());
        try {
            StringBuilder id = new StringBuilder();
            while (id.length() < 64) id.append("0a1b2c3d");
            CgroupMemory none = new CgroupMemory();
            check(none.heldMb() < 0 && !none.hasId(), "no id yet: not known");
            none.id("Unable to find image\n");
            none.id(null);
            check(!none.hasId(), "only a container's id is one");
            String[] groups = {"memory/docker/" + id, "memory/system.slice/docker-" + id + ".scope", "docker/" + id, "system.slice/docker-" + id + ".scope"};
            for (int i = 0; i < groups.length; i++) {
                CgroupMemory m = new CgroupMemory();
                m.id(id + "\n");
                check(m.heldMb() < 0, "no such group: not known");
                java.nio.file.Path dir = java.nio.file.Files.createDirectories(root.resolve(groups[i]));
                String v1 = "cache 1\nrss 2\ntotal_cache 1168257024\ntotal_rss 1088421888\ntotal_shmem 1048576\ntotal_inactive_file 29462528\nhierarchical_memory_limit 9223372036854771712\n";
                String v2 = "anon 1088421888\nfile 1168257024\nshmem 1048576\ninactive_file 29462528\n";
                java.nio.file.Files.write(dir.resolve("memory.stat"), (i < 2 ? v1 : v2).getBytes("US-ASCII"));
                check(Math.abs(m.heldMb() - 1039) < 0.01, groups[i].replace(id, "ID") + ": anonymous and shared memory, no file cache: " + m.heldMb());
                java.nio.file.Files.delete(dir.resolve("memory.stat"));
                java.nio.file.Files.delete(dir);
                check(m.heldMb() == 0, "the group is gone: 0");
                check(!m.dumping(), "and nothing in it writes a core");
            }
            // a server that writes its core: the case must not be stopped, or nobody hears of the crash
            java.nio.file.Path proc = root.resolve("proc"), group = java.nio.file.Files.createDirectories(root.resolve(groups[0]));
            System.setProperty("bt.proc.root", proc.toString());
            java.nio.file.Files.write(group.resolve("memory.stat"), "total_rss 1\ntotal_shmem 0\n".getBytes("US-ASCII"));
            java.nio.file.Files.write(group.resolve("cgroup.procs"), "11\n12\n13\n".getBytes("US-ASCII"));   // 11 has ended meanwhile
            CgroupMemory m = new CgroupMemory();
            check(!m.dumping(), "no id yet: not known");
            m.id(id.toString());
            for (String pid : new String[] {"12", "13"}) {
                java.nio.file.Files.write(java.nio.file.Files.createDirectories(proc.resolve(pid)).resolve("status"),
                    "Name:\tcub_server\nCoreDumping:\t0\nThreads:\t1\n".getBytes("US-ASCII"));
            }
            check(!m.dumping(), "nobody writes a core");
            java.nio.file.Files.write(proc.resolve("13/status"), "Name:\tcub_server\nCoreDumping:\t1\nThreads:\t1\n".getBytes("US-ASCII"));
            check(m.dumping(), "one does");
            m = new CgroupMemory();
            m.id(id.toString());
            check(m.dumping(), "the first look sees it, too");
            java.nio.file.Files.write(proc.resolve("meminfo"), "MemTotal: 1 kB\nMemAvailable: 7340032 kB\nDirty: 3072 kB\nWriteback: 2048 kB\nWritebackTmp: 9999 kB\n".getBytes("US-ASCII"));
            check(MemoryEviction.systemUnwrittenMb() == 5 && MemoryEviction.systemMemAvailMb() == 7168, "what waits for the disk and what is on its way there: "
                + MemoryEviction.systemUnwrittenMb() + " MiB");
        } finally {
            System.clearProperty("bt.proc.root");
            System.clearProperty("bt.cgroup.root");
            com.navercorp.cubridqa.builder.tester.SafeIo.deleteDirectory(root.toFile());
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        System.out.println("  ok  " + what);
    }
}
