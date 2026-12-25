package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.CaseProfile;
import com.navercorp.cubridqa.builder.scheduler.fleet.CaseTimes;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetCase;
import com.navercorp.cubridqa.builder.tester.MachineKind;
import com.navercorp.cubridqa.builder.tester.SafeIo;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** What the Builder keeps of the regression's cases: averages, one kind of tester from another's figures, the file, and cases nobody knows. */
public class CaseProfileTest {
    private static int checks;
    private static final String FAST = "CPU A, 8 CPUs, 16 GB", SLOW = "CPU B, 8 CPUs, 16 GB", OTHER = "CPU C, 4 CPUs, 8 GB";

    public static void main(String[] args) throws Exception {
        Path dir = QahomeRunnerTest.scratch("case_profile").toPath();
        try {
            averages();
            otherKinds();
            unknownCases();
            file(dir);
            machineKind();
        } finally {
            SafeIo.deleteDirectory(dir.toFile());
        }
        System.out.println("CaseProfileTest: " + checks + " checks passed");
    }

    private static void averages() {
        CaseProfile p = new CaseProfile(null);
        p.ran("release", "a", FAST, true, 100_000, 50, 400, 900, 1);
        FleetCase c = p.view("release", t -> 0).on(FAST, "a");
        check(c.known && c.seconds == 100 && c.cpuSeconds == 50 && c.meanMb == 400 && c.peakMb == 900, "the first run as it was: " + c.seconds + " " + c.cpuSeconds);
        p.ran("release", "a", FAST, true, 200_000, 50, 400, 500, 2);
        c = p.view("release", t -> 0).on(FAST, "a");
        check(c.seconds == 150 && c.cpuSeconds == 75, "two runs: their average");
        check(c.peakMb == 860, "the most it ever needed is forgotten slowly: " + c.peakMb);
        for (int i = 0; i < 20; i++) p.ran("release", "a", FAST, true, 200_000, 50, 400, 500, 3 + i);
        p.ran("release", "a", FAST, true, 500_000, 50, 400, 500, 30);
        near(p.view("release", t -> 0).on(FAST, "a").seconds, 300, 1, "after many runs a new one still counts a third");
        check(p.view("debug", t -> 0).on(FAST, "a").known == false, "debug is a series of its own");
        p.ran("release", "b", FAST, true, 1000, -1, -1, -1, 1);
        c = p.view("release", t -> 0).on(FAST, "b");
        check(c.known && c.meanMb > 0 && c.peakMb >= c.meanMb && c.cpuSeconds > 0, "a case too short to be measured counts like the others: " + c.meanMb + " MB");
        p.ran("release", "b", FAST, true, 1000, 0, 100, 100, 2);
        check(p.view("release", t -> 0).on(FAST, "b").cpuSeconds == 0, "no CPU at all is a figure too");
        p.ran("release", "c", "", true, 1000, 1, 1, 1, 1);
        p.ran("release", "c", FAST, true, 0, 1, 1, 1, 1);
        check(!p.has("release", "c", FAST) && p.has("release", "a", FAST) && !p.has("release", "a", SLOW) && !p.has("debug", "a", FAST), "what has no kind or no time is not kept");
        check(p.cases("release") == 2 && p.cases("debug") == 0, "two cases: " + p.cases("release"));
        CaseTimes view = p.view("release", t -> 0);
        p.ran("release", "a", FAST, true, 900_000, 50, 400, 500, 31);
        near(view.on(FAST, "a").seconds, 300, 1, "a run keeps what it began with");
        p = new CaseProfile(null);
        p.ran("release", "a", FAST, false, 7_200_000, 50, 4000, 9000, 1);
        check(p.has("release", "a", FAST) && p.view("release", t -> 0).on(FAST, "a").seconds == 7200, "a failed run is better than nothing");
        p.ran("release", "a", FAST, false, 3_600_000, -1, -1, -1, 2);
        c = p.view("release", t -> 0).on(FAST, "a");
        check(c.seconds == 3600 && c.meanMb < 4000 && c.peakMb < 9000, "the next failed one takes its place: " + c.seconds + " " + c.peakMb);
        p.ran("release", "a", FAST, true, 60_000, 50, 400, 500, 3);
        c = p.view("release", t -> 0).on(FAST, "a");
        check(c.seconds == 60 && c.cpuSeconds == 30 && c.meanMb == 400 && c.peakMb == 500, "of failed ones nothing is left after the first that passes: " + c.seconds + " " + c.peakMb);
        p.ran("release", "a", FAST, false, 7_200_000, 50, 4000, 9000, 4);
        check(p.view("release", t -> 0).on(FAST, "a").seconds == 60, "and later failures say nothing");
        check("debug".equals(CaseProfile.type("Debug")) && "release".equals(CaseProfile.type("release")) && "release".equals(CaseProfile.type(null)), "the names of the series");
    }

    private static void otherKinds() {
        CaseProfile p = new CaseProfile(null);
        for (int i = 0; i < 120; i++) {
            boolean computes = i % 2 == 0;
            p.ran("debug", "t" + i, FAST, true, 100_000, computes ? 90 : 5, 400, 500, 1);
            if (i < 60) p.ran("debug", "t" + i, SLOW, true, computes ? 250_000 : 105_000, computes ? 90 : 5, 400, 500, 1);
        }
        CaseTimes v = p.view("debug", t -> 0);
        check(v.knows(FAST) && !v.knows(SLOW) && !v.knows(OTHER), "a kind is known with a hundred cases");
        check(v.on(SLOW, "t0").seconds == 250, "its own figures come first");
        double computing = v.on(SLOW, "t100").seconds, waiting = v.on(SLOW, "t101").seconds;
        near(computing, 235.5, 1, "a case it never had: as much longer as the others that compute take there (90 % computing)");
        near(waiting, 112, 1, "... and one that waits (5 % computing): " + waiting);
        check(v.on(SLOW, "t100").cpuSeconds == 225, "its CPU time too: " + v.on(SLOW, "t100").cpuSeconds);
        check(v.on(OTHER, "t100").seconds == 100, "a kind with no figures: the time of the kind there is");
        p.ran("debug", "t0", OTHER, true, 1, 0, 1, 1, 1);
        p.ran("debug", "t1", OTHER, true, 1, 0, 1, 1, 1);
        v = p.view("debug", t -> 0);
        check(v.on(OTHER, "t100").seconds == 100 && v.on(OTHER, "t101").seconds == 100, "one common case says nothing about a kind");

        // the figures with the most runs are the ones to convert
        p = new CaseProfile(null);
        p.ran("debug", "x", SLOW, true, 300_000, 0, 400, 500, 1);
        p.ran("debug", "x", FAST, true, 100_000, 0, 400, 500, 1);
        p.ran("debug", "x", FAST, true, 100_000, 0, 400, 500, 1);
        check(p.view("debug", t -> 0).on(OTHER, "x").seconds == 100, "the best known one");
    }

    private static void unknownCases() {
        CaseProfile p = new CaseProfile(null);
        CaseTimes empty = p.view("release", t -> t.equals("told") ? 70_000 : 0);
        check(empty.on(FAST, "told").seconds == 70 && !empty.on(FAST, "told").known, "an empty profile: the runner's time");
        check(empty.on(FAST, "new").seconds == 300 && empty.on(FAST, "new").meanMb > 0, "a case nobody knows counts as a long one");
        for (int i = 1; i <= 200; i++) p.ran("release", "t" + i, FAST, true, i * 1000, 10, i, 2 * i, 1);
        CaseTimes v = p.view("release", null);
        FleetCase c = v.on(FAST, "new");
        near(c.seconds, 191, 1, "as long as the longest twentieth of the known ones");
        near(c.meanMb, 101, 1, "with the usual memory");
    }

    private static void file(Path dir) throws Exception {
        Path file = dir.resolve("below").resolve("profile.json.gz");
        CaseProfile p = new CaseProfile(file);
        p.save();
        check(!Files.exists(file), "nothing to write yet");
        p.ran("debug", "shell/_1/a/cases/a.sh", FAST, true, 1234, 50, 400, 500, 77);
        p.ran("release", "shell/_1/a/cases/a.sh", SLOW, true, 4321, 50, 400, 500, 78);
        p.save();
        check(Files.exists(file) && dir.resolve("below").toFile().list().length == 1, "one file, and nothing beside it");
        CaseProfile again = new CaseProfile(file);
        check(again.view("debug", t -> 0).on(FAST, "shell/_1/a/cases/a.sh").seconds == 1.234 && again.view("release", t -> 0).on(SLOW, "shell/_1/a/cases/a.sh").seconds == 4.321, "it comes back");
        again.ran("debug", "shell/_1/a/cases/a.sh", FAST, true, 2234, 50, 400, 500, 79);
        near(again.view("debug", t -> 0).on(FAST, "shell/_1/a/cases/a.sh").seconds, 1.734, .001, "with the number of its runs");
        long written = Files.getLastModifiedTime(file).toMillis();
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(written - 60_000));
        p.save();
        check(Files.getLastModifiedTime(file).toMillis() == written - 60_000, "nothing new: it is not written again");

        // what storage work a case does comes from a measurement, not from its runs: it stays
        String json = "{\"v\":1,\"series\":{\"debug\":{\"s\":{\"kinds\":{\"" + FAST + "\":[3,100000,1000,400,500,1]},\"storage\":0.8}}}}";
        try (java.io.OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        p = new CaseProfile(file);
        p.ran("debug", "s", FAST, true, 100_000, 1, 400, 500, 80);
        p.ran("debug", "new", FAST, true, 100_000, 1, 400, 500, 80);
        p.save();
        CaseTimes v = new CaseProfile(file).view("debug", t -> 0);
        near(v.on(FAST, "s").storageSeconds, 80, .1, "the part that waits for the storage");
        near(v.on(FAST, "new").storageSeconds, 80, .1, "a case without one has the usual part");

        Files.write(file, "no profile".getBytes(StandardCharsets.UTF_8));
        p = new CaseProfile(file);
        File aside = file.resolveSibling("profile.json.gz.unreadable").toFile();
        check(p.cases("debug") == 0 && aside.isFile() && !Files.exists(file), "a file that cannot be read is put aside, and the profile starts empty");
        p.ran("debug", "s", FAST, true, 100_000, 1, 400, 500, 80);
        p.save();
        check(new CaseProfile(file).cases("debug") == 1 && aside.isFile(), "and goes on");
        Files.write(dir.resolve("a_file"), new byte[0]);
        p = new CaseProfile(dir.resolve("a_file").resolve("profile.json.gz"));
        p.ran("debug", "s", FAST, true, 100_000, 1, 400, 500, 80);
        p.save();
        check(p.cases("debug") == 1, "a directory that cannot be: no error for the run");
    }

    private static void machineKind() throws Exception {
        Method of = MachineKind.class.getDeclaredMethod("of", String.class, String.class, int.class);
        of.setAccessible(true);
        String cpu = "processor\t: 0\nmodel name\t: Some(R) CPU  X @ 2.10GHz\nprocessor\t: 1\nmodel name\t: Some(R) CPU  X @ 2.10GHz\n";
        check(of.invoke(null, cpu, "MemTotal:       16136364 kB\nMemFree: 1 kB\n", 8).equals("Some(R) CPU X @ 2.10GHz, 8 CPUs, 16 GB"), "a machine's kind: " + of.invoke(null, cpu, "MemTotal: 16136364 kB\n", 8));
        check(of.invoke(null, cpu, "MemTotal:       16138384 kB\n", 8).equals(of.invoke(null, cpu, "MemTotal:       16136364 kB\n", 8)), "a little less memory is the same kind");
        check(of.invoke(null, "", "", 2).equals("unknown CPU, 2 CPUs, 0 GB"), "what cannot be read");
        check(!MachineKind.here().isEmpty(), "this machine has one: " + MachineKind.here());
    }

    private static void near(double is, double should, double by, String what) {
        check(Math.abs(is - should) <= by, what + ": " + is + ", not " + should);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
