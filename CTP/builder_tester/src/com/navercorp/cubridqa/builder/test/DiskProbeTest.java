package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.DiskProbe;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The disk probe with a clock of its own, then on a real directory. */
public class DiskProbeTest {
    private static int checks;
    private static long now = 5_000_000_000L;
    private static long takes;
    private static String fails;
    private static Runnable during;

    public static void main(String[] args) throws Exception {
        DiskProbe.Write write = n -> {
            now += takes * 1_000_000L;
            if (during != null) during.run();
            if ("no memory".equals(fails)) throw new OutOfMemoryError(fails);
            if (fails != null) throw new IOException(fails);
        };
        DiskProbe p = new DiskProbe(write, "/work", 10_000, 200, 10_000, 4, 500, 30 * 60_000L, () -> now);

        check(p.problem() == null && !p.slow() && p.medianMs() == -1 && !p.holds(99, "t", false), "before the first writes: nothing is known, nothing waits");
        probes(p, 5, 12, 7);
        check(p.medianMs() == 7 && !p.slow() && p.maxMsSince(0) == 12, "median 7 ms, longest 12 ms: " + p.health());
        long caseStart = now;
        probes(p, 9, 8);
        check(p.maxMsSince(caseStart) == 9, "a case sees the writes since its start");
        check(p.maxMsSince(now) == 0, "one that starts now has seen none");

        // a slow disk: the median decides, not one long write
        probes(p, 900);
        check(!p.slow(), "one write of 900 ms is no slow disk");
        probes(p, 300, 250, 310, 400, 220, 260, 350);
        check(p.slow() && !p.holds(3, "t", false) && p.holds(4, "t", false) && p.holds(28, "t", false), "slow: no new case from the fourth on: " + p.health());
        now += 60_000_000_000L;
        check(p.holds(4, "t", false) && p.health().getLong("pauses") == 1 && p.health().getLong("pausedMs") == 60_000, "one pause, a minute so far: " + p.health());
        check(!p.holds(3, "t", false) && p.holds(4, "t", false) && p.health().getLong("pauses") == 1, "three run: the next one starts, still the same pause");
        probes(p, 10, 10, 10, 10, 10, 10, 10, 10);
        long paused = p.health().getLong("pausedMs");
        now += 60_000_000_000L;
        check(!p.slow() && !p.holds(28, "t", false) && paused >= 60_000 && p.health().getLong("pausedMs") == paused, "fast again, the pause is over: " + p.health());

        // failed cases that run alone wait longer, however few tests run, but not for ever
        check(!p.holds(0, "a", true), "fast: a case starts alone");
        probes(p, 300, 300, 300, 300, 300, 300, 300);
        check(p.holds(0, "a", true) && !p.holds(0, "t", false) && p.holds(4, "t", false), "slow: a case that runs alone waits, one of the suite does not");
        now += 28L * 60_000_000_000L;
        probes(p, 300);
        check(p.holds(0, "a", true), "28 min later still");
        now += 2L * 60_000_000_000L;
        check(!p.holds(0, "a", true) && p.holds(4, "a", true), "after 30 min it starts all the same, when few tests run");
        probes(p, 10, 10, 10, 10, 10, 10, 10, 10);
        check(!p.holds(0, "a", true), "fast again");
        probes(p, 300, 300, 300, 300, 300, 300, 300);
        check(p.holds(0, "a", true) && p.health().getLong("pauses") == 3, "slow again: the 30 min start anew: " + p.health());
        probes(p, 10, 10, 10, 10, 10, 10, 10, 10);

        // a stall: seen while the write waits, also by a case that started during it
        takes = 15_000;
        during = () -> {
            check(p.hangs() && p.problem() != null && p.problem().contains("/work has been waiting for 15 s"), "a stall is a problem at once: " + p.problem());
            check(p.slow() && !p.health().getBoolean("ok") && p.health().getLong("syncMaxMs") == 15_000, "and slow: " + p.health());
            check(p.maxMsSince(now - 4_000_000_000L) == 4_000, "a case that started 4 s ago has waited 4 s of it");
        };
        long before = now;
        p.probe();
        during = null;
        check(!p.hangs() && p.problem() == null && p.maxMsSince(before) == 15_000 && !p.slow(), "over: usable again, the case that ran meanwhile knows it");
        check(p.maxMsSince(now - 2_000_000_000L) == 2_000, "a case that started 2 s before its end has 2 s of it");

        fails = "no memory";
        p.probe();
        now += 100_000_000_000L;
        check(!p.hangs() && String.valueOf(p.problem()).contains("failed: no memory"), "an Error ends the write, not the probe: " + p.problem());
        fails = null;
        takes = 5;
        p.probe();
        check(p.problem() == null, "the next one is good: " + p.problem());

        fails = "Input/output error";
        probes(p, 1);
        check("a 4 KB write to /work failed: Input/output error".equals(p.problem()), "a failed write is a problem: " + p.problem());
        fails = null;
        probes(p, 1);
        check(p.problem() == null, "until one goes through");

        // a limit of its own for the runs alone, far below that for a suite
        DiskProbe two = new DiskProbe(write, "/work", 10_000, 10_000, 60_000, 4, 500, 30 * 60_000L, () -> now);
        probes(two, 499, 499, 499, 499, 499, 499);
        check(!two.slowForAlone() && !two.holds(0, "a", true) && !two.health().getBoolean("slowForAlone"), "499 ms: a case starts alone");
        probes(two, 840, 1_930, 840, 1_930, 840, 1_930, 840);
        check(two.holds(0, "a", true) && !two.holds(28, "t", false), "a night of 840 to 1,930 ms: a case that runs alone waits, those of a suite do not: " + two.health());
        check(two.health().getBoolean("slowForAlone") && two.health().getBoolean("holdsAlone") && !two.health().getBoolean("slow"), "/health says so: " + two.health());
        probes(two, 600, 600, 600, 600, 600, 600, 600);
        check(two.holds(0, "a", true) && two.health().getLong("pauses") == 1 && two.health().getLong("pausedMs") > 70_000, "600 ms: the same pause still: " + two.health());
        now += 30L * 60_000_000_000L;
        check(!two.holds(0, "a", true) && !two.holds(28, "t", false), "after 30 min it starts all the same");
        check(two.health().getBoolean("slowForAlone") && !two.health().getBoolean("holdsAlone"), "/health says that, too: " + two.health());
        paused = two.health().getLong("pausedMs");
        now += 60_000_000_000L;
        check(paused > 30 * 60_000L && two.health().getLong("pausedMs") == paused, "nobody waits any more, slow as it is: " + two.health());
        probes(two, 20, 20, 20, 20, 20, 20, 20, 840, 840, 840, 840, 840, 840, 840);
        check(two.holds(0, "a", true) && two.health().getBoolean("holdsAlone"), "fast for a while: the 30 min start anew");
        probes(two, 20, 20, 20, 20, 20, 20, 20);
        paused = two.health().getLong("pausedMs");
        now += 60_000_000_000L;
        check(!two.holds(0, "a", true) && !two.health().getBoolean("holdsAlone") && two.health().getLong("pausedMs") == paused, "fast again: the pause is over: " + two.health());
        probes(two, 12_000, 12_000, 12_000, 12_000, 12_000, 12_000, 12_000);
        check(two.holds(4, "t", false) && !two.holds(3, "t", false) && two.holds(0, "a", true), "12 s: both wait: " + two.health());
        probes(two, 2_000, 2_000, 2_000, 2_000, 2_000, 2_000, 2_000);
        paused = two.health().getLong("pausedMs");
        now += 60_000_000_000L;
        check(!two.holds(28, "t", false) && two.health().getLong("pausedMs") == paused, "2 s: over for a suite: " + two.health());
        check(two.holds(0, "a", true) && two.health().getLong("pauses") == 4, "a case that runs alone waits on: " + two.health());

        // the 30 min begin when a case has to wait, not when somebody asks for /health
        probes(two, 20, 20, 20, 20, 20, 20, 20);
        during = () -> {
            check(two.health().getBoolean("holdsAlone"), "a write that hangs: a case that runs alone would wait: " + two.health());
            now += 31L * 60_000_000_000L;
            check(two.holds(0, "a", true), "and the first one does");
        };
        probes(two, 100_000);
        during = null;
        check(two.problem() == null, "during the write: " + two.problem());   // the probe takes a failed check for a failed write

        // for how long it was too slow for a run alone: while a write waits longer than the limit, and all the time while the median is above it
        DiskProbe hour = new DiskProbe(write, "/work", 10_000, 10_000, 60_000, 4, 500, 30 * 60_000L, () -> now);
        probes(hour, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100);
        check(hour.slowTotalMs() == 0, "100 ms: " + hour.slowTotalMs());
        probes(hour, 40_000);
        check(hour.slowTotalMs() == 39_500, "one write of 40 s: " + hour.slowTotalMs());
        probes(hour, 800, 800, 800, 800, 800);
        check(hour.slowTotalMs() == 39_500 + 5 * 300 + 10_000, "five of 800 ms, and the median is slow since the last: " + hour.slowTotalMs());
        probes(hour, 800, 100, 100, 100, 100, 100, 100, 100);
        long slow = 39_500 + 5 * 300 + 10_800 + 7 * 10_100;
        check(hour.slowTotalMs() == slow, "until seven of the last twelve are fast: " + hour.slowTotalMs());
        during = () -> check(hour.slowTotalMs() == slow + 29_500, "a write that waits still: " + hour.slowTotalMs());
        probes(hour, 30_000);
        during = null;
        check(hour.slowTotalMs() == slow + 29_500, "the same when it is through: " + hour.slowTotalMs());

        Path dir = Files.createTempDirectory("disk_probe_test");
        try {
            Path file = dir.resolve(".disk_probe_1");
            DiskProbe real = new DiskProbe(file, 1, 200, 10_000, 4, 200, 0);
            real.start();
            for (int i = 0; i < 1000 && real.medianMs() < 0; i++) Thread.sleep(10);
            JSONObject h = real.health();
            check(h.getBoolean("ok") && h.getLong("syncMs") >= 0 && Files.size(file) <= 16 * 4096, "on this disk: " + h + ", " + Files.size(file) + " bytes");
            DiskProbe gone = new DiskProbe(dir.resolve("not/there"), 1, 200, 10_000, 4, 200, 0);
            gone.probe();
            check(gone.problem() != null && !gone.health().getBoolean("ok"), "no such directory: " + gone.problem());
        } finally {
            com.navercorp.cubridqa.builder.tester.SafeIo.deleteDirectory(dir.toFile());
        }
        System.out.println("DiskProbeTest: " + checks + " checks passed");
        System.exit(0);
    }

    private static void probes(DiskProbe p, long... ms) {
        for (long m : ms) {
            takes = m;
            p.probe();
            now += 10_000_000_000L;
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("FAILED: " + what);
        checks++;
    }
}
