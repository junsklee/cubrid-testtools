package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.exec.ShellScratch;
import com.navercorp.cubridqa.builder.tester.stats.TestExecutionMetrics;
import com.navercorp.cubridqa.builder.tester.stats.TestObservation;
import com.navercorp.cubridqa.builder.tester.stats.TestStats;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/** shell_scratch_dir: one directory per run under the configured root, off when unusable. */
public class ShellScratchTest {
    public static void main(String[] args) throws Exception {
        System.out.println("=== ShellScratchTest Suite ===");
        Logger log = Logger.getLogger("ShellScratchTest");
        Path root = Files.createTempDirectory("shell_scratch_test");
        Path sys = Files.createTempDirectory("shell_scratch_sys");
        System.setProperty("shell.scratch.sys.block", sys.toString());   // before the class is loaded
        try {
            check(ShellScratch.create("", "docker_1", log) == null, "no shell_scratch_dir: the run stays on the work directory");
            check(ShellScratch.create(root.resolve("missing").toString(), "docker_1", log) == null, "a missing directory is not used");
            check(ShellScratch.create(root.toString(), "../x", log) == null && ShellScratch.create(root.toString(), "a/b", log) == null,
                "a run name that leaves the root is refused");
            Path run = ShellScratch.create(root.toString(), "docker_123", log);
            check(run != null && Files.isDirectory(run) && run.getParent().equals(root), "one directory per run under the root");
            Files.createDirectories(run.resolve("case_1/upper/db"));
            Files.write(run.resolve("case_1/upper/db/vol"), new byte[4096]);
            ShellScratch.remove(run, null, log);
            check(!Files.exists(run) && Files.isDirectory(root), "the run's directory is removed with its contents, the root stays");
            ShellScratch.remove(run, null, log);
            ShellScratch.remove(null, null, log);
            check(true, "removing a directory that is gone, or none, does nothing");

            check(ShellScratch.percentUsed("18341888  6531935 12062720 2458910720 521809920 36 0 0\n") == 0, "a nearly empty device reads 0%");
            check(ShellScratch.percentUsed("9000000000 2000000000 1721237504 2458910720 1800000000 36 0 0") == 70, "memory used over limit, rounded down");
            check(ShellScratch.percentUsed("100 50 4096 0 4096 0 0 0") == -1, "a device without a limit is not judged");
            check(ShellScratch.percentUsed(null) == -1 && ShellScratch.percentUsed("") == -1 && ShellScratch.percentUsed("a b c d") == -1,
                "a missing or malformed line is not judged");
            Path guarded = ShellScratch.create(root.toString(), "docker_456", 70, log);
            check(guarded != null && Files.isDirectory(guarded), "a directory that is not on a RAM device is used whatever the threshold");
            ShellScratch.remove(guarded, null, log);

            check(ShellScratch.refusedWrites("       0       12        0 34980614591\n") == 12, "the second field of io_stat");
            check(ShellScratch.refusedWrites((String) null) == -1 && ShellScratch.refusedWrites("7") == -1 && ShellScratch.refusedWrites("a b") == -1,
                "a missing or malformed line says nothing");
            check(ShellScratch.refusedWrites(root) == -1, "not on a RAM device");
            check(ShellScratch.fitsRegression(root, false, 4096, 4096, log), "a small case");
            check(!ShellScratch.fitsRegression(root, false, 4097, 4096, log), "a large case stays on the disk");
            check(!ShellScratch.fitsRegression(root, false, -1, 4096, log), "so does one nobody knows");
            check(ShellScratch.fitsRegression(root, false, -1, 0, log), "without a limit volumes do not matter");
            check(!ShellScratch.fitsRegression(root, true, 1, 4096, log), "a failed case runs again on the disk");
            Path io = Files.createDirectories(sys.resolve(Files.getFileStore(root).name().substring("/dev/".length()))).resolve("io_stat");
            Files.write(io, "0 0 0 5\n".getBytes("US-ASCII"));
            check(ShellScratch.refusedWrites(root) == 0 && ShellScratch.fitsRegression(root, false, 1, 4096, log), "a device that took every write");
            Files.write(io, "0 3 0 5\n".getBytes("US-ASCII"));
            check(ShellScratch.refusedWrites(root) == 3 && !ShellScratch.fitsRegression(root, false, 1, 4096, log), "one that refused some is not used again");

            // F238: a filesystem that shut itself down, full, cannot be asked for its device any more; its count is read by the name taken before
            Path shut = Files.createDirectories(root.resolve("shut"));
            String name = ShellScratch.deviceName(shut);
            check(name != null && ("/dev/" + name).equals(Files.getFileStore(root).name()), "the device's name: " + name);
            check(ShellScratch.refusedWritesOfDevice(name) == 3, "its count by the name");
            Files.delete(shut);
            check(ShellScratch.refusedWrites(shut) == -1, "a directory that cannot be read any more says nothing");
            check(ShellScratch.refusedWritesOfDevice(name) == 3, "its device still says how many writes it refused");
            check(ShellScratch.deviceName(shut) == null, "and has no device");
            check(ShellScratch.refusedWritesOfDevice(null) == -1 && ShellScratch.refusedWritesOfDevice("no_such_device") == -1
                && ShellScratch.refusedWritesOfDevice("") == -1 && ShellScratch.refusedWritesOfDevice("../../etc") == -1, "no name, or one of no device: unknown");

            check(ShellScratch.predictedWriteMb(30L * 1024 * 1024, 100_000) == 3000, "30 MiB/s for 100 s is 3,000 MiB");
            check(ShellScratch.predictedWriteMb(0, 100_000) == -1 && ShellScratch.predictedWriteMb(1024, 0) == -1
                && ShellScratch.predictedWriteMb(-5, -5) == -1, "no write rate or no duration: volume unknown");
            check(!ShellScratch.writesTooMuch(3000, 0, log), "threshold 0: the check is off");
            check(!ShellScratch.writesTooMuch(-1, 2048, log), "an unknown volume is not judged");
            check(!ShellScratch.writesTooMuch(2048, 2048, log) && ShellScratch.writesTooMuch(2049, 2048, log),
                "a run stays on the work directory only above the threshold");

            check(!ShellScratch.hidesWrites(null, false), "work directory, sync kept: the container's I/O counters are used");
            check(ShellScratch.hidesWrites(root, false) && ShellScratch.hidesWrites(null, true) && ShellScratch.hidesWrites(root, true),
                "a scratch directory or the skip-sync overlay hides the run's writes");
            TestExecutionMetrics counted = TestExecutionMetrics.builder().ioMbPerSecMean(40.0).iopsMean(900.0).memMbPeak(700.0).build();
            check(counted.getIoMbPerSecMean() == 40.0 && counted.getIopsMean() == 900.0, "by default the measured I/O rate is kept");
            TestExecutionMetrics hidden = TestExecutionMetrics.builder().ioNotCounted(true)
                .ioMbPerSecMean(0.01).iopsMean(3.0).memMbPeak(700.0).bytesWriteMb(2).build();
            check(hidden.getIoMbPerSecMean() == TestExecutionMetrics.UNKNOWN_DOUBLE && hidden.getIopsMean() == TestExecutionMetrics.UNKNOWN_DOUBLE
                && hidden.getMemMbPeak() == 700.0 && hidden.getBytesWriteMb() == 2,
                "a run whose writes are hidden reports its I/O rate as unknown, also when the rate is set afterwards; the rest is kept");

            TestStats kept = new TestStats("shell/heavy_writer");
            TestStats decayed = new TestStats("shell/heavy_writer");
            for (int i = 0; i < 3; i++) {
                kept.addObservation(observation(40.0, 900.0, 600_000));
                decayed.addObservation(observation(40.0, 900.0, 600_000));
            }
            for (int i = 0; i < 20; i++) {
                kept.addObservation(observation(hidden.getIoMbPerSecMean(), hidden.getIopsMean(), 500_000));
                decayed.addObservation(observation(0.01, 3.0, 500_000));
            }
            check(Math.abs(kept.getAvgIoMbPerSecMean() - 40.0) < 1e-9 && Math.abs(kept.getAvgIopsMean() - 900.0) < 1e-9
                && kept.getMaxIoMbPerSec() == 40.0, "20 runs with hidden writes leave the learned I/O rate at 40 MiB/s");
            check(kept.getDurationEwmaMs() < 600_000 && kept.getDurationEwmaMs() == decayed.getDurationEwmaMs()
                && kept.getAvgMemMbPeak() == 700.0, "their duration and memory are still learned");
            check(decayed.getAvgIoMbPerSecMean() < 6.0, "the same runs recorded as measured would pull it under 6 MiB/s");
        } finally {
            Files.deleteIfExists(root);
            com.navercorp.cubridqa.builder.tester.SafeIo.deleteDirectory(sys.toFile());
        }
        System.out.println("All ShellScratch tests passed");
    }

    private static TestObservation observation(double ioMbPerSec, double iops, long durationMs) {
        return TestObservation.builder().testKey("shell/heavy_writer").status("pass").attempts(1).durationMs(durationMs)
            .cpuPctMean(50.0).cpuPctPeak(110.0).memMbMean(512.0).memMbPeak(700.0)
            .ioMbPerSecMean(ioMbPerSec).iopsMean(iops).netMbPerSecMean(1.0).metricsComplete(true).build();
    }

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }
}
