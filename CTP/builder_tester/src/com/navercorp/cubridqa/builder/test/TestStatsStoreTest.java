package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.tester.stats.TestObservation;
import com.navercorp.cubridqa.builder.tester.stats.TestObservationWriter;
import com.navercorp.cubridqa.builder.tester.stats.TestStats;
import com.navercorp.cubridqa.builder.tester.stats.TestStatsStore;
import com.navercorp.cubridqa.builder.tester.stats.WALManifest;
import com.navercorp.cubridqa.builder.tester.stats.WALSegmentWriter;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;

/**
 * Manual test harness for {@link TestStatsStore}.
 *
 * <p>Focuses on verifying WAL replay and snapshot persistence so we have confidence
 * in the durability guarantees that the smart scheduling stack expects.</p>
 */
public class TestStatsStoreTest {

    private static final Logger LOGGER = Logger.getLogger(TestStatsStoreTest.class.getName());

    public static void main(String[] args) throws Exception {
        System.out.println("=== TestStatsStore Test Suite ===\n");

        testInMemoryAggregation();
        testSnapshotRoundTrip();
        testWalReplayWithoutSnapshot();
        testWalReplaySkipsOldEntries();
        testLatestJsonCarriesPeaks();
        testNobodyWaitsForTheDisk();
        testNoThreadForTheWriter();

        System.out.println("\n=== All TestStatsStore tests passed! ===");
    }

    private static void testInMemoryAggregation() throws Exception {
        System.out.println("Test 1: In-memory aggregation");
        String testKey = "shell/sql/basic/test_insert.sh";

        try (TempStoreDir tempDir = createTempStoreDir("aggregation")) {
            Path walDir = tempDir.profilesDir().resolve("wal");
            WALManifest manifest = new WALManifest(tempDir.profilesDir());
            WALSegmentWriter walWriter = new WALSegmentWriter(tempDir.profilesDir(), manifest);
            TestStatsStore store = new TestStatsStore(tempDir.profilesDir(), 60, walWriter, manifest, walDir);
            walWriter.start();
            store.start();
            try {
                for (int i = 0; i < 3; i++) {
                    double cpuPeak = 90.0 + (i * 5);
                    double memPeak = 700.0 + (i * 25);
                    double ioMean = 10.0 + i;
                    double iopsMean = 200.0 + (i * 10);
                    double netMean = 4.0 + (0.5 * i);
                    store.recordObservation(createObservation(
                        testKey,
                        10_000 + i * 1_000L,
                        Instant.now().plusMillis(i * 100),
                        cpuPeak,
                        memPeak,
                        ioMean,
                        iopsMean,
                        netMean
                    ), null);
                }

                TestStats stats = store.getStats(testKey);
                assert stats != null : "Stats should exist for recorded test";
                assert stats.getObservationCount() == 3 : "Observation count mismatch";
                assert store.getTestCount() == 1 : "Unexpected number of tracked tests";
                assert store.getTotalObservations() == 3 : "Total observations mismatch";
                assert stats.getDurationEwmaMs() > 0.0 : "EWMA should be populated";
                assert Math.abs(stats.getMaxCpuPctPeak() - 100.0) < 0.001 : "Max CPU peak not tracked";
                assert Math.abs(stats.getMaxMemMbPeak() - 750.0) < 0.001 : "Max mem peak not tracked";
                assert Math.abs(stats.getMaxIoMbPerSec() - 12.0) < 0.001 : "Max IO peak not tracked";
                assert Math.abs(stats.getMaxIops() - 220.0) < 0.001 : "Max IOPS peak not tracked";
                assert Math.abs(stats.getMaxNetMbPerSec() - 5.0) < 0.001 : "Max net peak not tracked";

                // a regression run has a series of its own; until it has one, the common one answers
                String series = com.navercorp.cubridqa.builder.regression.RegressionOptions.statsSeries("debug");
                assert "regression-debug:".equals(series) : series;
                assert "regression-release:".equals(com.navercorp.cubridqa.builder.regression.RegressionOptions.statsSeries("")) : "release";
                assert testKey.equals(store.keyIn(series, testKey)) && testKey.equals(store.keyIn("", testKey)) : "no series yet";
                store.recordObservation(createObservation(series + testKey, 90_000, Instant.now(), 50.0, 3_000.0, 1.0, 1.0, 1.0), null);
                assert (series + testKey).equals(store.keyIn(series, testKey)) : "its own series";
                assert store.getStats(testKey).getMaxMemMbPeak() == 750.0 && store.getStats(testKey).getObservationCount() == 3 : "the common one stays";
                assert store.getStats(store.keyIn(series, testKey)).getMaxMemMbPeak() == 3_000.0 : "the series' own memory";

                System.out.println("  ✓ Aggregated 3 observations (EWMA=" + stats.getDurationEwmaMs() + " ms)");
            } finally {
                store.stop();
            }
        }

        System.out.println();
    }

    private static void testSnapshotRoundTrip() throws Exception {
        System.out.println("Test 2: Snapshot persistence and reload");
        String testKey = "shell/sql/ha/test_snapshot.sh";

        try (TempStoreDir tempDir = createTempStoreDir("snapshot")) {
            Path snapshotPath = tempDir.snapshotPath();
            Path walDir = tempDir.profilesDir().resolve("wal");
            WALManifest manifest = new WALManifest(tempDir.profilesDir());
            WALSegmentWriter walWriter = new WALSegmentWriter(tempDir.profilesDir(), manifest);
            TestStatsStore writerStore = new TestStatsStore(tempDir.profilesDir(), 1, walWriter, manifest, walDir);
            walWriter.start();
            writerStore.start();
            try {
                writerStore.recordObservation(createObservation(testKey, 17_500, Instant.now()), null);
            } finally {
                writerStore.stop(); // writes final snapshot
                walWriter.stop();
            }

            assert Files.exists(snapshotPath) : "Snapshot file should exist after stop()";
            JSONObject snapshotJson = readSnapshot(snapshotPath);
            assert snapshotJson.has("timestamp") : "Snapshot missing timestamp";
            assert snapshotJson.getJSONObject("tests").has(testKey) : "Snapshot missing test entry";

            WALManifest manifest2 = new WALManifest(tempDir.profilesDir());
            WALSegmentWriter walWriter2 = new WALSegmentWriter(tempDir.profilesDir(), manifest2);
            TestStatsStore readerStore = new TestStatsStore(tempDir.profilesDir(), 60, walWriter2, manifest2, walDir);
            walWriter2.start();
            readerStore.start();
            try {
                TestStats restored = readerStore.getStats(testKey);
                assert restored != null : "Snapshot data not restored";
                assert restored.getObservationCount() == 1 : "Restored observation count mismatch";
                assert restored.getMaxCpuPctPeak() == 110.0 : "Snapshot lost CPU peak";
                assert restored.getMaxMemMbPeak() == 768.0 : "Snapshot lost mem peak";
                assert restored.getMaxIoMbPerSec() == 12.0 : "Snapshot lost IO peak";
            } finally {
                readerStore.stop();
                walWriter2.stop();
            }

            System.out.println("  ✓ Snapshot round-trip succeeded (" + snapshotPath + ")");
        }

        System.out.println();
    }

    private static void testWalReplayWithoutSnapshot() throws Exception {
        System.out.println("Test 3: WAL replay without snapshot baseline");

        try (TempStoreDir tempDir = createTempStoreDir("wal_bootstrap")) {
            Files.deleteIfExists(tempDir.walPath());

            writeWal(
                tempDir.walPath(),
                createObservation("shell/sql/perf/test_01.sh", 22_000, Instant.now()),
                createObservation("shell/sql/perf/test_02.sh", 18_500, Instant.now().plusSeconds(1))
            );

            Path walDir = tempDir.profilesDir().resolve("wal");
            WALManifest manifest = new WALManifest(tempDir.profilesDir());
            WALSegmentWriter walWriter = new WALSegmentWriter(tempDir.profilesDir(), manifest);
            TestStatsStore store = new TestStatsStore(tempDir.profilesDir(), 60, walWriter, manifest, walDir);
            walWriter.start();
            store.start();
            try {
                assert store.getTestCount() == 2 : "Should load two distinct tests from WAL";
                assert store.getTotalObservations() == 2 : "Observation count mismatch from WAL replay";
                assert store.getStats("shell/sql/perf/test_01.sh") != null : "Missing WAL test stats";
                assert store.getStats("shell/sql/perf/test_02.sh") != null : "Missing WAL test stats";
            } finally {
                store.stop();
                walWriter.stop();
            }

            System.out.println("  ✓ Replayed WAL entries without snapshot");
        }

        System.out.println();
    }

    private static void testWalReplaySkipsOldEntries() throws Exception {
        System.out.println("Test 4: WAL replay skips entries older than snapshot");
        String testKey = "shell/sql/basic/test_wal.sh";

        try (TempStoreDir tempDir = createTempStoreDir("wal_snapshot")) {
            // Seed snapshot with one observation
            Path walDir = tempDir.profilesDir().resolve("wal");
            WALManifest manifest1 = new WALManifest(tempDir.profilesDir());
            WALSegmentWriter walWriter1 = new WALSegmentWriter(tempDir.profilesDir(), manifest1);
            TestStatsStore initialStore = new TestStatsStore(tempDir.profilesDir(), 60, walWriter1, manifest1, walDir);
            walWriter1.start();
            initialStore.start();
            try {
                initialStore.recordObservation(createObservation(testKey, 12_000, Instant.now()), null);
            } finally {
                initialStore.stop(); // writes snapshot
                walWriter1.stop();
            }

            Files.deleteIfExists(tempDir.walPath());
            Instant oldTimestamp = Instant.now().minusSeconds(3_600);
            Instant newTimestamp = Instant.now().plusSeconds(5);

            writeWal(
                tempDir.walPath(),
                createObservation(testKey, 9_500, oldTimestamp),   // should be skipped
                createObservation(testKey, 15_000, newTimestamp)   // should be replayed
            );

            WALManifest manifest2 = new WALManifest(tempDir.profilesDir());
            WALSegmentWriter walWriter2 = new WALSegmentWriter(tempDir.profilesDir(), manifest2);
            TestStatsStore replayStore = new TestStatsStore(tempDir.profilesDir(), 60, walWriter2, manifest2, walDir);
            walWriter2.start();
            replayStore.start();
            try {
                TestStats stats = replayStore.getStats(testKey);
                assert stats != null : "Stats should exist after replay";
                assert stats.getObservationCount() == 2 :
                    "Only snapshot + new WAL entry should be counted (expected 2, got " + stats.getObservationCount() + ")";
            } finally {
                replayStore.stop();
                walWriter2.stop();
            }

            System.out.println("  ✓ Replayed WAL and skipped stale entries (total observations=2)");
        }

        System.out.println();
    }

    private static void testLatestJsonCarriesPeaks() {
        System.out.println("Test 5: latest.json peak preservation");

        String testKey = "shell/sql/export/test_peaks.sh";
        TestStats stats = new TestStats(testKey);
        stats.addObservation(createObservation(testKey, 5_000, Instant.now().minusSeconds(5), 75.0, 640.0, 8.0, 180.0, 3.5));
        stats.addObservation(createObservation(testKey, 7_500, Instant.now(), 120.0, 1024.0, 14.0, 260.0, 6.5));

        JSONObject latest = stats.toLatestJSON();
        JSONObject cpu = latest.getJSONObject("cpu_pct");
        JSONObject mem = latest.getJSONObject("mem_mb");
        JSONObject io = latest.getJSONObject("io_mb_s");
        JSONObject iops = latest.getJSONObject("iops");
        JSONObject net = latest.getJSONObject("net_mb_s");

        assert cpu.getDouble("peak") == 120.0 : "CPU peak missing from latest.json";
        assert mem.getDouble("peak") == 1024.0 : "Mem peak missing from latest.json";
        assert io.getDouble("peak") == 14.0 : "IO peak missing from latest.json";
        assert iops.getDouble("peak") == 260.0 : "IOPS peak missing from latest.json";
        assert net.getDouble("peak") == 6.5 : "Net peak missing from latest.json";

        TestStats imported = TestStats.fromLatestJSON(testKey, latest);
        assert imported.getMaxCpuPctPeak() == 120.0 : "CPU peak not restored from latest.json";
        assert imported.getMaxMemMbPeak() == 1024.0 : "Mem peak not restored from latest.json";
        assert imported.getMaxIoMbPerSec() == 14.0 : "IO peak not restored from latest.json";
        assert imported.getMaxIops() == 260.0 : "IOPS peak not restored from latest.json";
        assert imported.getMaxNetMbPerSec() == 6.5 : "Net peak not restored from latest.json";

        System.out.println("  ✓ latest.json carries peak metrics round-trip");

        // The averages come with the number of samples behind them: the next run changes them a little, it does not replace them
        TestObservation next = createObservation(testKey, 5_000, Instant.now(), 0.0, 100.0, 0.0, 0.0, 0.0);
        double mean = imported.getAvgMemMbMean();
        assert imported.getResourceSampleCount() == 2 : "samples not restored: " + imported.getResourceSampleCount();
        imported.addObservation(next);
        assert Math.abs(imported.getAvgMemMbMean() - (2 * mean + next.getMemMbMean()) / 3) < 1e-6 : "the third sample counts a third: " + imported.getAvgMemMbMean();
        latest.remove("samples");
        TestStats older = TestStats.fromLatestJSON(testKey, latest);
        assert older.getResourceSampleCount() == 2 : "a file without counts: as many as runs, not " + older.getResourceSampleCount();
        latest.getJSONObject("mem_mb").put("avg", 0.0);
        assert TestStats.fromLatestJSON(testKey, latest).getResourceSampleCount() == 0 : "nothing was ever measured";
        System.out.println("  ✓ latest.json carries the number of samples");
        System.out.println();
    }

    /** A test records its observation before it gives its slot back and is answered. */
    private static void testNobodyWaitsForTheDisk() throws Exception {
        System.out.println("Test 6: A disk that hangs");

        try (TempStoreDir tempDir = createTempStoreDir("slow")) {
            // a named pipe that nobody reads is a file that cannot be opened for now
            assert new ProcessBuilder("mkfifo", tempDir.walPath().toString()).start().waitFor() == 0 : "mkfifo";
            TestObservationWriter writer = new TestObservationWriter(tempDir.walPath(), LOGGER);
            Thread tests = new Thread(() -> {
                for (int i = 1; i <= 3; i++) writer.recordObservation(createObservation("test " + i, i * 1_000L, Instant.now()));
            });
            tests.setDaemon(true);
            tests.start();
            tests.join(10_000);
            assert !tests.isAlive() : "a test waits until its observation is in the file";

            try (RandomAccessFile file = new RandomAccessFile(tempDir.walPath().toFile(), "rw")) {
                writer.flush(300);
                byte[] members = new byte[64 * 1024];
                int n = file.read(members);
                try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                    new GZIPInputStream(new ByteArrayInputStream(members, 0, n)), StandardCharsets.UTF_8))) {
                    for (int i = 1; i <= 3; i++) {
                        assert ("test " + i).equals(TestObservation.fromJSON(new JSONObject(lines.readLine())).getTestKey()) : "observation " + i;
                    }
                    assert lines.readLine() == null : "each one once";
                }
            }

            WALManifest manifest = new WALManifest(tempDir.profilesDir());
            TestStatsStore store = new TestStatsStore(tempDir.profilesDir(), 60, new WALSegmentWriter(tempDir.profilesDir(), manifest),
                manifest, tempDir.profilesDir().resolve("wal"));
            Path requests = tempDir.profilesDir().resolve("requests");
            store.recordObservation(createObservation("test 1", 1_000L, Instant.now()), "req_1");
            assert !Files.exists(requests) : "a request's journal is on the disk before the request ends";
            store.flushRequestJournal("req_1");
            assert Files.readAllLines(requests.resolve("req_1.jl")).size() == 1 : "the journal of an ended request";

            System.out.println("  ✓ Observations wait for the disk, the tests do not");
        }

        System.out.println();
    }

    /** Short of memory no thread can be started. An Error would end the test's request without an answer, and the Builder would wait for hours. */
    private static void testNoThreadForTheWriter() throws Exception {
        System.out.println("Test 7: No thread for the writer");

        try (TempStoreDir tempDir = createTempStoreDir("nothread")) {
            TestObservationWriter writer = new TestObservationWriter(tempDir.walPath(), LOGGER);
            Throwable[] thrown = new Throwable[1];
            Thread test = new Thread(() -> writer.recordObservation(createObservation("test 1", 1_000L, Instant.now()))) {
                @Override
                public ClassLoader getContextClassLoader() {   // a new thread asks the one that makes it
                    throw new OutOfMemoryError("unable to create new native thread");
                }
            };
            test.setUncaughtExceptionHandler((t, e) -> thrown[0] = e);
            test.start();
            test.join();
            assert thrown[0] == null : "a test ends with its observation: " + thrown[0];

            writer.recordObservation(createObservation("test 2", 2_000L, Instant.now()));
            writer.flush(300);
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(tempDir.walPath())), StandardCharsets.UTF_8))) {
                assert "test 2".equals(TestObservation.fromJSON(new JSONObject(lines.readLine())).getTestKey()) && lines.readLine() == null
                    : "the next one is written";
            }

            System.out.println("  ✓ An observation gets lost, the test does not");
        }

        System.out.println();
    }

    private static TestObservation createObservation(String testKey, long durationMs, Instant timestamp) {
        return createObservation(testKey, durationMs, timestamp, 110.0, 768.0, 12.0, 220.0, 5.0);
    }

    private static TestObservation createObservation(String testKey, long durationMs, Instant timestamp,
                                                     double cpuPeak, double memPeak,
                                                     double ioMean, double iopsMean, double netMean) {
        return TestObservation.builder()
            .testKey(testKey)
            .commit("commit-" + durationMs)
            .baseline("baseline-main")
            .executor("optimized-docker")
            .status("pass")
            .attempts(1)
            .durationMs(durationMs)
            .cpuPctMean(50.0)
            .cpuPctPeak(cpuPeak)
            .memMbMean(512.0)
            .memMbPeak(memPeak)
            .ioMbPerSecMean(ioMean)
            .iopsMean(iopsMean)
            .netMbPerSecMean(netMean)
            .bytesReadMb(64)
            .bytesWriteMb(32)
            .dockerImageCached(true)
            .packageCached(true)
            .logSizeKb(128)
            .metricsComplete(true)
            .timestamp(timestamp)
            .build();
    }

    private static JSONObject readSnapshot(Path snapshotPath) throws Exception {
        try (InputStream fis = Files.newInputStream(snapshotPath);
             GZIPInputStream gis = new GZIPInputStream(fis);
             Reader reader = new InputStreamReader(gis, StandardCharsets.UTF_8)) {
            StringBuilder sb = new StringBuilder();
            char[] buffer = new char[2048];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                sb.append(buffer, 0, read);
            }
            return new JSONObject(sb.toString());
        }
    }

    private static void writeWal(Path walPath, TestObservation... observations) {
        TestObservationWriter writer = new TestObservationWriter(walPath, LOGGER);
        for (TestObservation observation : observations) {
            writer.recordObservation(observation);
        }
        writer.flush(300);
    }

    private static TempStoreDir createTempStoreDir(String suffix) throws Exception {
        Path root = Files.createTempDirectory("test_stats_store_" + suffix + "_");
        return new TempStoreDir(root);
    }

    private static final class TempStoreDir implements AutoCloseable {
        private final Path rootDir;
        private final Path profilesDir;

        private TempStoreDir(Path rootDir) throws Exception {
            this.rootDir = rootDir;
            this.profilesDir = rootDir.resolve("profiles");
            Files.createDirectories(this.profilesDir);
        }

        Path profilesDir() {
            return profilesDir;
        }

        Path walPath() {
            return profilesDir.resolve("test_stats.jl.gz");
        }

        Path snapshotPath() {
            return profilesDir.resolve("test_stats.snapshot.json.gz");
        }

        @Override
        public void close() {
            deleteRecursively(rootDir);
        }
    }

    private static void deleteRecursively(Path path) {
        if (path != null) {
            deleteRecursively(path.toFile());
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] files = file.listFiles();
            if (files != null) {
                for (File f : files) {
                    deleteRecursively(f);
                }
            }
        }
        file.delete();
    }
}
