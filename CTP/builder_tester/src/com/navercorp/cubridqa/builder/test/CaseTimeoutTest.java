package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.exec.CaseTimeout;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import com.navercorp.cubridqa.builder.tester.stats.TestObservation;
import com.navercorp.cubridqa.builder.tester.stats.TestStats;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

/** GHA safety item 4: per-case shell timeout and the container process limit switch. */
public class CaseTimeoutTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== CaseTimeoutTest Suite ===\n");

        check(CaseTimeout.minutes(600_000, 0, 15, 90, 90) == -1, "factor 0: off");
        check(CaseTimeout.minutes(0, 3, 15, 90, 90) == -1, "no statistics: configured timeout");
        check(CaseTimeout.minutes(60_000, 3, 15, 90, 90) == 15, "1 min case: raised to the 15 min floor");
        check(CaseTimeout.minutes(1_497_000, 3, 15, 90, 90) == 75, "1,497 s case: 4,491 s -> 75 min");
        check(CaseTimeout.minutes(1_800_001, 3, 15, 90, 90) == 90, "30 min case: capped at 90");
        check(CaseTimeout.minutes(400_000, 3, 15, 90, 90) == 20, "400 s case: 1,200 s -> 20 min exactly");
        check(CaseTimeout.minutes(400_001, 3, 15, 90, 90) == 21, "rounded up to whole minutes");
        check(CaseTimeout.minutes(1_497_000, 3, 15, 90, 60) == 60, "never above test_read_timeout_minutes");
        check(CaseTimeout.minutes(60_000, 3, 15, 90, 10) == 10, "floor above the configured timeout: the configured one");

        check(CaseTimeout.effectiveMinutes(-1, 90) == 90, "request without a per-case timeout: configured");
        check(CaseTimeout.effectiveMinutes(20, 90) == 20, "request's per-case timeout used");
        check(CaseTimeout.effectiveMinutes(120, 90) == 90, "request's timeout above the configured: configured");
        check(CaseTimeout.effectiveMinutes(-1, 0) == 1, "configured 0: at least 1 minute");

        TestStats stats = new TestStats("shell/a");
        check(stats.getDurationMaxMs() == 0, "empty window: max 0");
        stats.addObservation(obs(300_000));
        stats.addObservation(obs(900_000));
        stats.addObservation(obs(450_000));
        check(stats.getDurationMaxMs() == 900_000, "max over the window");
        TestStats restored = TestStats.fromJSON(stats.toJSON());
        check(restored.getDurationMaxMs() == 900_000, "max survives a snapshot round trip");
        for (int i = 0; i < 100; i++) stats.addObservation(obs(100_000));
        check(stats.getDurationMaxMs() == 100_000, "an old maximum leaves the 100-observation window");

        JSONObject req = new JSONObject().put("testPath", "shell/a").put("buildPackage", "x").put("testName", "a");
        check(new TestRequest(req).getCaseTimeoutMinutes() == -1, "request without the field: -1");
        check(new TestRequest(req.put("caseTimeoutMinutes", 21)).getCaseTimeoutMinutes() == 21, "request field read");

        File off = conf("test_read_timeout_minutes=90\n");
        BuilderConfig c0 = new BuilderConfig(off.getPath());
        check(c0.getShellCaseTimeoutFactor() == 0 && c0.getShellContainerPidsLimit() == 0, "defaults: both switches off");
        check(c0.getShellCaseTimeoutMinMinutes() == 15 && c0.getShellCaseTimeoutMaxMinutes() == 90, "default bounds 15..90");
        check(CaseTimeout.minutes(900_000, c0) == -1, "config off: no per-case timeout");
        File on = conf("test_read_timeout_minutes=90\nshell_case_timeout_factor=3\nshell_container_pids_limit=4096\n"
            + "shell_case_timeout_min_minutes=10\nshell_case_timeout_max_minutes=60\n");
        BuilderConfig c1 = new BuilderConfig(on.getPath());
        check(CaseTimeout.minutes(120_000, c1) == 10, "config on: min bound read");
        check(CaseTimeout.minutes(1_497_000, c1) == 60, "config on: max bound read");
        check(c1.getShellContainerPidsLimit() == 4096, "pids limit read");
        off.delete();
        on.delete();

        System.out.println("\n=== All CaseTimeoutTest tests passed! ===");
    }

    private static TestObservation obs(long durationMs) {
        return TestObservation.builder().testKey("shell/a").status("pass").attempts(1).durationMs(durationMs)
            .cpuPctMean(50.0).cpuPctPeak(110.0).memMbMean(512.0).memMbPeak(700.0)
            .ioMbPerSecMean(1.0).iopsMean(10.0).netMbPerSecMean(1.0).metricsComplete(true).build();
    }

    private static File conf(String text) throws Exception {
        File f = File.createTempFile("casetimeout", ".conf");
        String tmp = System.getProperty("java.io.tmpdir").replace('\\', '/');
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write("cubrid_src_dir=" + tmp + "/casetimeout_src\nshell_tc_dir=" + tmp + "\n" + text);
        }
        return f;
    }

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }
}
