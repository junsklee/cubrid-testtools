package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.BuilderClient;
import com.navercorp.cubridqa.builder.qahome.QahomeRerun;
import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.qahome.RunnerConfig;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * Failed cases once more for QAHome's rerun button (QahomeRerun), against the fake Builder of QahomeRunnerTest: one
 * run and one verdict a case, system faults run again, cases that are not there, a crash before every ledger event,
 * a fix and the log capture in the requests, and what ends a re-run at once.
 */
public class QahomeRerunTest {
    private static final String BUILD = "11.5.0.3390-d0cfb4d";
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final List<String> CASES = Arrays.asList("pass", "fail", "flaky", "core", "fault1", "slow", "m1", "nope");
    private static int checks;
    static File root;

    public static void main(String[] args) throws Exception {
        root = QahomeRunnerTest.scratch("qahome_rerun_test");
        try {
            verdicts();
            crashes();
            fixAndCapture();
            noVerdicts();
            cancelled();
        } finally {
            SafeIo.deleteDirectory(root);
        }
        System.out.println("QahomeRerunTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ set-up

    static final class Rerun {
        final QahomeRunnerTest.FakeBuilder builder = new QahomeRunnerTest.FakeBuilder();
        final Properties conf = new Properties();
        final File dir;
        final Map<String, String> env = new HashMap<>();
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        final QahomeRunner.Timing timing = new QahomeRunner.Timing();

        Rerun(String msg, List<String> cases) throws IOException {
            conf.setProperty("builder_url", builder.url);
            conf.setProperty("testers", "10.0.0.1:8090,10.0.0.2:8090");
            conf.setProperty("state_dir", new File(root, "state-" + msg).getPath());
            conf.setProperty("feedback_db_host", "db");
            conf.setProperty("feedback_db_port", "1");
            conf.setProperty("feedback_db_name", "qaresu");
            conf.setProperty("feedback_db_user", "dba");
            env.put("BUILD_ID", BUILD);
            env.put("BUILD_SCENARIOS", "shell");
            env.put("url", builder.url + "/pkg/CUBRID-" + BUILD + "-Linux.x86_64.tar.gz");
            env.put("MSG_ID", msg);
            env.put("TC_PIN_BRANCH", "develop");
            env.put(RunnerConfig.TC_PIN_VAR, COMMIT);
            env.put("RERUN_TC_WHERE", "develop at the build's TC pin");
            env.put("RERUN_CAPTURE_DIR", "ctp_rerun_work/batch_7");
            dir = new File(root, "run-" + msg);
            Files.createDirectories(dir.toPath());
            StringBuilder list = new StringBuilder();
            for (String c : cases) list.append(QahomeRunnerTest.path(c)).append('\n');
            input("cases.txt", list.toString());
            timing.pollWaitMs = 200;
            timing.pauseMs = 20;
            timing.maxPauseMs = 100;
            timing.testerCheckMs = 60_000;
            timing.infraWaitMs = 60_000;
            timing.progressMs = 60_000;
        }

        void input(String name, String text) throws IOException {
            Files.write(new File(dir, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
        }

        QahomeRunner.Outcome go() throws Exception {
            RunnerConfig cfg = RunnerConfig.of(conf, env);
            return new QahomeRerun(cfg, new BuilderClient(builder.url, 2_000, 10_000), dir, env, timing, new PrintStream(log, true, "UTF-8")).run();
        }

        String log() {
            return new String(log.toByteArray(), StandardCharsets.UTF_8);
        }

        /** name -> "STATUS note" */
        Map<String, String> verdicts() throws IOException {
            Map<String, String> v = new TreeMap<>();
            File f = new File(dir, "verdicts.tsv");
            if (!f.isFile()) return v;
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", -1);
                check(p.length == 3, "three fields: " + line);
                String n = QahomeRunnerTest.name(p[0]);
                v.put(n, (v.containsKey(n) ? "TWICE " : "") + p[1] + (p[2].isEmpty() ? "" : " " + p[2]));
            }
            return v;
        }

        String result(String name, String file) throws IOException {
            return new String(Files.readAllBytes(new File(dir, "results/" + QahomeRunnerTest.path(name) + "/" + file).toPath()), StandardCharsets.UTF_8);
        }

        void stop() {
            builder.stop();
        }
    }

    static final Map<String, String> EXPECTED = new TreeMap<>();
    static {
        EXPECTED.put("pass", "PASS");
        EXPECTED.put("fail", "FAIL");
        EXPECTED.put("flaky", "FAIL");
        EXPECTED.put("core", "FAIL core file or fatal error found");
        EXPECTED.put("fault1", "PASS");
        EXPECTED.put("slow", "FAIL timeout");
        EXPECTED.put("m1", "ERROR skipped by its LINUX_NOT_SUPPORTED line (exclude_macro)");
        EXPECTED.put("nope", "ERROR case not found at develop at the build's TC pin (" + COMMIT.substring(0, 10) + ")");
    }

    // ------------------------------------------------------------------ scenarios

    private static void verdicts() throws Exception {
        Rerun r = new Rerun("rerun_7_normal", CASES);
        try {
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.DONE && o.code == 0, "done: " + o + "\n" + r.log());
            check(r.verdicts().equals(EXPECTED), "one verdict each: " + r.verdicts());
            check(r.builder.executions.get() == 7, "one run each, and one more after the system fault: " + r.builder.executions.get());
            JSONObject g = r.builder.bodies.get(0).getJSONObject("regression");
            check(g.getInt("maxPerTester") == 4 && g.getInt("testerMaxTests") == 4 && !g.has("files") && !g.has("capture"),
                "at low load: " + g);
            check(r.builder.planBodies.get(0).getString("excludeFile").isEmpty() && r.builder.planBodies.get(0).getJSONArray("extraExcludes").length() == 0
                && !r.builder.planBodies.get(0).has("files"), "the exclusion list does not count: the case is in the run's fail list");
            String file = "/home/shell/cubrid-testcases-private-ex/" + QahomeRunnerTest.path("fail");
            check(r.result("fail", "worker.txt").equals("[TESTCASE] " + file + "\nconsole of fail\n" + r.result("fail", "result.txt") + "\n"),
                "the worker log as CTP has it: " + r.result("fail", "worker.txt"));
            check(r.result("fail", "result.txt").contains("fail-1 : NOK") && r.result("fail", "feedback.txt").startsWith("[NOK] " + file + " 1000 ")
                && r.result("pass", "feedback.txt").startsWith("[OK] "), "feedback.log: " + r.result("fail", "feedback.txt"));
            check(r.result("fault1", "facts.txt").contains("system fault, run again: free disk space fell to 10 MB"), "the fault is told: "
                + r.result("fault1", "facts.txt"));
            check(r.result("core", "facts.txt").contains("AUTO_x_20261223_120000"), "the crash's archive is named");
            check(!new File(r.dir, "results/" + QahomeRunnerTest.path("nope")).exists(), "nothing for a case that did not run");
            // the same batch again (its script was started again): nothing runs, the same verdicts
            check(r.go() == QahomeRunner.Outcome.DONE && r.verdicts().equals(EXPECTED) && r.builder.executions.get() == 7,
                "again from the ledger: " + r.verdicts());
        } finally {
            r.stop();
        }
    }

    /** The runner dies before each of its ledger events in turn, and is started again. */
    private static void crashes() throws Exception {
        int events = Files.readAllLines(new File(root, "state-rerun_7_normal/rerun_7_normal/run.jsonl").toPath()).size();
        check(events > 8, "the normal re-run had " + events + " events");
        for (int n = 1; n <= events; n++) {
            Rerun r = new Rerun("rerun_7_crash" + n, CASES);
            try {
                r.timing.crashBeforeEvent = n;
                boolean died = false;
                try {
                    r.go();
                } catch (QahomeRunner.Crash c) {
                    died = true;
                }
                check(died, "died before event " + n);
                r.timing.crashBeforeEvent = 0;
                check(r.go() == QahomeRunner.Outcome.DONE && r.verdicts().equals(EXPECTED), "event " + n + ": the same verdicts: " + r.verdicts());
                check(r.builder.executions.get() == 7, "event " + n + ": nothing runs again: " + r.builder.executions.get());
                check(r.result("fail", "worker.txt").contains("console of fail"), "event " + n + ": the files are there");
            } finally {
                r.stop();
            }
        }
    }

    private static void fixAndCapture() throws Exception {
        Rerun r = new Rerun("rerun_8_fix", Arrays.asList("pass", "fail"));
        try {
            JSONObject f = RerunCaseTest.file(QahomeRunnerTest.path("fail"), "echo fixed\n");
            r.input("fix_files.tsv", f.getString("path") + "\t" + f.getString("sha256") + "\t" + f.getString("data") + "\n");
            r.input("capture.sh", "# line 1\necho 'line 2'\n");
            check(r.go() == QahomeRunner.Outcome.DONE, "done");
            JSONArray files = new JSONArray().put(f);
            check(r.builder.planBodies.get(0).getJSONArray("files").similar(files), "the plan is asked with the fix");
            JSONObject g = r.builder.bodies.get(0).getJSONObject("regression");
            check(g.getJSONArray("files").similar(files), "and the request has it");
            check(g.getJSONObject("capture").getString("dir").equals("ctp_rerun_work/batch_7")
                && g.getJSONObject("capture").getString("script").equals("# line 1\necho 'line 2'\n"), "so does the capture: " + g.get("capture"));
            check(r.result("fail", "capture.tgz").equals("tgz of fail"), "what came back is there");
            Rerun odd = new Rerun("rerun_8_odd", Arrays.asList("pass", "fail"));
            try {
                odd.input("capture.sh", "true\n");
                odd.builder.captureTgz = "no base64!";
                check(odd.go() == QahomeRunner.Outcome.DONE && odd.verdicts().get("pass").equals("PASS") && odd.verdicts().get("fail").startsWith("FAIL")
                    && odd.result("fail", "facts.txt").contains("log capture: cannot be read: "), "a capture nobody can read costs no verdict: " + odd.verdicts());
            } finally {
                odd.stop();
            }
            r.input("fix_files.tsv", "only\ttwo\n");
            boolean refused = false;
            try {
                r.go();
            } catch (IllegalArgumentException e) {
                refused = e.getMessage().contains("fix_files.tsv");
            }
            check(refused, "a line that is no file is refused");
        } finally {
            r.stop();
        }
    }

    /** What gives no verdict about the product. */
    private static void noVerdicts() throws Exception {
        Rerun r = new Rerun("rerun_9_nopackage", Arrays.asList("pass", "fail"));
        try {
            r.builder.packageCode = 404;
            r.timing.packageWaitMs = 1_000;
            long t = System.nanoTime();
            check(r.go() == QahomeRunner.Outcome.DONE, "done");
            check(r.verdicts().get("pass").startsWith("ERROR the package http") && r.verdicts().get("fail").endsWith("is not there: HTTP 404"),
                "a package that is gone: " + r.verdicts());
            check((System.nanoTime() - t) / 1_000_000 < 30_000 && r.builder.bodies.isEmpty(), "is known soon");
        } finally {
            r.stop();
        }
        r = new Rerun("rerun_9_away", Arrays.asList("pass"));
        try {
            r.builder.packageCode = 503;
            r.timing.infraWaitMs = 1_000;
            check(r.go() == QahomeRunner.Outcome.DONE && r.verdicts().get("pass").endsWith("is not there: HTTP 503") && r.log().contains("waiting for the package"),
                "a store that is away is waited for first: " + r.verdicts());
        } finally {
            r.stop();
        }
        r = new Rerun("rerun_9_refused", Arrays.asList("pass", "fail"));
        try {
            r.builder.planRefused = "the fix changes nothing on " + COMMIT;
            check(r.go() == QahomeRunner.Outcome.DONE && r.verdicts().get("pass").contains("the fix changes nothing on")
                && r.verdicts().size() == 2 && r.verdicts().get("fail").startsWith("ERROR "), "a plan that is refused: " + r.verdicts());
            check(r.builder.planBodies.size() == 1, "once");
        } finally {
            r.stop();
        }
        r = new Rerun("rerun_9_faults", Arrays.asList("pass", "fail"));
        try {
            r.builder.onlyFaults = true;
            check(r.go() == QahomeRunner.Outcome.DONE, "done");
            check(r.verdicts().get("pass").startsWith("ERROR not tested: ") && r.verdicts().get("pass").contains("free disk space fell"),
                "only system faults: no FAIL: " + r.verdicts());
            check(r.builder.executions.get() == 8, "after four tries each: " + r.builder.executions.get());
            check(r.result("pass", "facts.txt").contains("no verdict: "), "and its log says why");
        } finally {
            r.stop();
        }
        r = new Rerun("rerun_9_slowdisk", Arrays.asList("pass"));
        try {
            r.builder.entries = QahomeRunnerTest::slowTimeout;
            check(r.go() == QahomeRunner.Outcome.DONE && r.verdicts().get("pass").equals("FAIL timeout") && r.builder.executions.get() == 2,
                "a slow disk excuses one timeout: " + r.verdicts() + " after " + r.builder.executions.get());
            check(r.result("pass", "facts.txt").startsWith("system fault, run again: the disk was slow in 83% of the time"), "and its log says so: " + r.result("pass", "facts.txt"));
        } finally {
            r.stop();
        }
        r = new Rerun("rerun_9_notester", Arrays.asList("pass"));
        try {
            r.builder.testers = "error";
            r.timing.infraWaitMs = 2_000;
            check(r.go() == QahomeRunner.Outcome.DONE && r.verdicts().get("pass").startsWith("ERROR no usable tester for 2.0 s"),
                "no tester: " + r.verdicts());
        } finally {
            r.stop();
        }
        r = new Rerun("rerun_9_unplaced", Arrays.asList("pass", "fail"));
        try {
            r.builder.neverPlaced.add("fail");
            check(r.go() == QahomeRunner.Outcome.DONE && r.verdicts().get("pass").equals("PASS")
                && r.verdicts().get("fail").startsWith("ERROR not tested: "), "a case the Builder never places: " + r.verdicts());
        } finally {
            r.stop();
        }
    }

    /** QAHome's cancel: the runner is killed, and the jar's cancel command ends its Builder request. */
    private static void cancelled() throws Exception {
        Rerun r = new Rerun("rerun_10_cancel", Arrays.asList("pass", "fail"));
        try {
            File conf = new File(root, "cancel.conf");
            try (java.io.OutputStream out = Files.newOutputStream(conf.toPath())) {
                r.conf.store(out, null);
            }
            check(command(conf, "rerun_10_cancel").contains("cannot start: no run ") && r.builder.removed.isEmpty(), "a run that never was: said so");
            r.builder.hang.set(1);
            r.timing.crashBeforeEvent = 4;   // plan, submit, request
            r.timing.pollWaitMs = 50;
            r.timing.stuckMs = 300;
            try {
                r.go();
                check(false, "the runner was to die");
            } catch (QahomeRunner.Crash c) {
                check(r.builder.requests.size() == 1, "one request is open");
            }
            r.builder.removed.clear();
            String out = command(conf, "rerun_10_cancel");
            check(out.contains("DONE (exit 0)") && r.builder.removed.equals(new ArrayList<>(r.builder.requests.keySet())), "it is cancelled: " + out);
            r.builder.removed.clear();
            check(command(conf, "rerun_10_cancel").contains("DONE (exit 0)") && r.builder.removed.isEmpty(), "once");
        } finally {
            r.stop();
        }
    }

    private static String command(File conf, String run) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"),
            QahomeRunner.class.getName(), "cancel", conf.getPath(), run).redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = p.getInputStream().read(b)) > 0) out.write(b, 0, n);
        p.waitFor();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
    }
}
