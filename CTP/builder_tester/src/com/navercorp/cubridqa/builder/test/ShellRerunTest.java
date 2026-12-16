package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.ShellRerun;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** GHA safety item 1: which failed shell cases are re-run alone, and how both runs are reported. */
public class ShellRerunTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== ShellRerunTest Suite ===\n");

        // Selection
        JSONObject fail = shell("shell/_06_issues/a/bug_1/cases/bug_1.sh", "fail");
        check(ShellRerun.isCandidate(fail), "plain shell fail is a candidate");
        check(!ShellRerun.isCandidate(shell("shell/x/cases/p.sh", "pass")), "pass is not");
        check(!ShellRerun.isCandidate(shell("shell/x/cases/e.sh", "execution_error")), "execution_error is not");
        check(!ShellRerun.isCandidate(shell("shell/x/cases/f.sh", "fail").put("attempts", 2)), "a case already run twice is not");
        check(!ShellRerun.isCandidate(shell("shell/x/cases/f.sh", "fail").put("message", "NOK found core file")), "core in message is not");
        check(!ShellRerun.isCandidate(new JSONObject().put("testType", "sql").put("status", "fail").put("test", "a.sql")), "sql is not");
        check(!ShellRerun.isCandidate(shell("shell/x/cases/f.sh", "fail").put("suiteRun", new JSONObject())), "a case re-run already is not");
        List<JSONObject> results = Collections.synchronizedList(new ArrayList<>());
        results.add(fail);
        results.add(shell("shell/x/cases/p.sh", "pass"));
        results.add(shell("shell/x/cases/g.sh", "fail"));
        check(ShellRerun.select(results, 0).isEmpty(), "max 0: off");
        check(ShellRerun.select(results, 2).size() == 2, "two failures within max 2");
        check(ShellRerun.select(results, 1).isEmpty(), "over max: none re-run");

        // Switch defaults: off
        Path confDir = Files.createTempDirectory("shellrerun_conf");
        Files.createDirectories(confDir.resolve("src"));
        Files.createDirectories(confDir.resolve("tc"));
        Path confFile = confDir.resolve("builder.conf");
        write(confFile, "cubrid_src_dir=" + confDir.resolve("src") + "\nshell_tc_dir=" + confDir.resolve("tc") + "\n");
        BuilderConfig conf = new BuilderConfig(confFile.toString());
        deleteTree(confDir);
        check(conf.getShellRerunFailedAloneMax() == 0, "shell_rerun_failed_alone_max defaults to 0 (off)");
        check(conf.getShellRerunFailedAloneParallel() == 2, "parallel defaults to 2");

        // File names
        check(ShellRerun.isCaseFile("docker_opt_d0cfb4d_bug_1.log", "d0cfb4d", "bug_1"), "run log");
        check(ShellRerun.isCaseFile("docker_opt_d0cfb4d_bug_1.2.log", "d0cfb4d", "bug_1"), "attempt log");
        check(ShellRerun.isCaseFile("result_d0cfb4d_bug_1.result", "d0cfb4d", "bug_1"), "result file");
        check(ShellRerun.isCaseFile("test_d0cfb4d_bug_1.json", "d0cfb4d", "bug_1"), "request json");
        check(ShellRerun.isCaseFile("docker_script_opt_d0cfb4d_bug_1.sh", "d0cfb4d", "bug_1"), "script");
        check(!ShellRerun.isCaseFile("docker_opt_d0cfb4d_bug_12.log", "d0cfb4d", "bug_1"), "not another case with a longer name");
        check(!ShellRerun.isCaseFile("docker_opt_d0cfb4d_bug_1.x.log", "d0cfb4d", "bug_1"), "not a dotted name that starts the same");
        check(!ShellRerun.isCaseFile("docker_opt_aaaaaaa_bug_1.log", "d0cfb4d", "bug_1"), "not another commit");
        check(ShellRerun.isCaseFile("docker_opt_d0cfb4d__01_u._18_x.itrack_10010.itrack_10010.log", "d0cfb4d",
            "_01_u._18_x.itrack_10010.itrack_10010"), "path-derived name of a duplicate basename");

        // Moving the suite run's files, core mark
        Path dir = Files.createTempDirectory("shellrerun");
        try {
            write(dir.resolve("docker_opt_d0cfb4d_bug_1.log"), "run\n");
            write(dir.resolve("result_d0cfb4d_bug_1.result"), "bug_1 NOK\n");
            write(dir.resolve("docker_opt_d0cfb4d_bug_12.log"), "other\n");
            List<Path> moved = ShellRerun.moveSuiteRunFiles(dir, "d0cfb4d", "bug_1");
            check(moved.size() == 2, "two files moved");
            check(Files.exists(dir.resolve("suite-run/docker_opt_d0cfb4d_bug_1.log")), "log under suite-run/");
            check(!Files.exists(dir.resolve("docker_opt_d0cfb4d_bug_1.log")), "log gone from tests/");
            check(Files.exists(dir.resolve("docker_opt_d0cfb4d_bug_12.log")), "other case untouched");
            check(!ShellRerun.mentionsCore(moved), "no core mark");
            write(dir.resolve("result_d0cfb4d_bug_2.result"), "bug_2 : NOK found core file\n");
            check(ShellRerun.mentionsCore(ShellRerun.moveSuiteRunFiles(dir, "d0cfb4d", "bug_2")), "core mark found");
            check(ShellRerun.moveSuiteRunFiles(dir.resolve("missing"), "d0cfb4d", "bug_1").isEmpty(), "missing dir: nothing");

            // Merge: passed alone
            JSONObject r = shell("shell/_06_issues/a/bug_1/cases/bug_1.sh", "fail")
                .put("logPath", dir.resolve("docker_opt_d0cfb4d_bug_1.log").toString())
                .put("attemptLogMetadata", new JSONArray().put(new JSONObject().put("logFileName", "docker_opt_d0cfb4d_bug_1.log")));
            JSONObject suite = ShellRerun.suiteRecord(r, dir);
            check(suite.getString("logPath").equals(dir.resolve("suite-run/docker_opt_d0cfb4d_bug_1.log").toString()), "suite log path");
            JSONObject alone = new JSONObject().put("status", "pass").put("message", "")
                .put("logPath", dir.resolve("docker_opt_d0cfb4d_bug_1.log").toString());
            ShellRerun.merge(r, suite, alone);
            check("pass".equals(r.getString("status")) && r.getBoolean("flaky"), "passed alone: pass, flaky");
            check(r.getString("message").startsWith("failed in the suite, passed alone"), "message says so");
            check("fail".equals(r.getJSONObject("suiteRun").getString("status")), "first failure kept");
            check(!r.has("attemptLogMetadata"), "suite attempt list not mixed with the alone run's");
            check(r.getString("logPath").equals(alone.getString("logPath")), "logPath is the alone run's");

            // Merge: failed again
            JSONObject r2 = shell("shell/x/cases/g.sh", "fail").put("message", "m1");
            ShellRerun.merge(r2, ShellRerun.suiteRecord(r2, dir), new JSONObject().put("status", "fail").put("message", ""));
            check("fail".equals(r2.getString("status")) && !r2.has("flaky"), "failed again: fail");
            check(r2.getString("message").startsWith("failed in the suite and alone"), "message: both");
            check(r2.getString("message").contains("suite: m1"), "suite message kept");
            check(!ShellRerun.isCandidate(r2), "not re-run twice");
        } finally {
            deleteTree(dir);
        }

        System.out.println("\n=== All ShellRerunTest tests passed! ===");
    }

    private static JSONObject shell(String test, String status) {
        return new JSONObject().put("commit", "d0cfb4d").put("test", test).put("testType", "shell")
            .put("status", status).put("message", "").put("attempts", 1);
    }

    private static void write(Path p, String s) throws Exception {
        Files.write(p, s.getBytes(StandardCharsets.UTF_8));
    }

    private static void deleteTree(Path p) throws Exception {
        if (Files.isDirectory(p)) {
            try (java.util.stream.Stream<Path> s = Files.list(p)) {
                for (Path c : (Iterable<Path>) s::iterator) {
                    deleteTree(c);
                }
            }
        }
        Files.deleteIfExists(p);
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        System.out.println("  ok  " + label);
    }
}
