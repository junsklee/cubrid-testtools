package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.BuilderClient;
import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.qahome.RunnerConfig;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The runner (QahomeRunner) against a fake Builder over HTTP and QAHome's tables in memory: the table of
 * section 4 end to end, a crash before every ledger event and a restart, the alone budget, testers that
 * only fault, no usable tester, a case the Builder never places, a failed import and earlier runs' requests.
 */
public class QahomeRunnerTest {
    private static int checks;
    private static final String BUILD = "11.5.0.3390-d0cfb4d";
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final String PREFIX = "cubrid-testcases-private-ex/";
    private static final List<String> CASES = Arrays.asList("pass", "flaky", "fail", "core", "fault1", "slow");
    private static File root;

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("qahome_runner_test").toFile();
        try {
            normal();
            crashes();
            budget();
            onlyFaults();
            noTester();
            neverPlaced();
            importFails();
            earlierRuns();
        } finally {
            SafeIo.deleteDirectory(root);
        }
        System.out.println("QahomeRunnerTest: " + checks + " checks passed");
    }

    static String path(String name) {
        return "shell/_t/" + name + "/cases/" + name + ".sh";
    }

    static String name(String path) {
        return path.replaceAll(".*/cases/(.*)\\.sh", "$1");
    }

    // ------------------------------------------------------------------ the fake Builder

    static final class FakeBuilder {
        final HttpServer server;
        final String url;
        final List<String> plan = new ArrayList<>(CASES);
        volatile String testers = "ok";      // ok | error
        volatile boolean onlyFaults;
        final Set<String> neverPlaced = ConcurrentHashMap.newKeySet();
        final Set<String> faultedOnce = ConcurrentHashMap.newKeySet();
        final Map<String, Req> requests = new ConcurrentHashMap<>();
        final List<String> removed = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger ids = new AtomicInteger();
        final AtomicInteger executions = new AtomicInteger();
        volatile long caseMs = 2;

        final class Req {
            final String id;
            final List<String> tests;
            final boolean alone;
            final List<JSONObject> journal = new ArrayList<>();
            volatile String state = "running";
            volatile boolean cancel;

            Req(String id, List<String> tests, boolean alone) {
                this.id = id;
                this.tests = tests;
                this.alone = alone;
            }

            void work() {
                try {
                    for (String t : tests) {
                        if (cancel) break;
                        if (neverPlaced.contains(name(t))) continue;
                        Thread.sleep(caseMs);
                        if (cancel) break;
                        executions.incrementAndGet();
                        JSONObject e = new JSONObject().put("test", t).put("node", "10.0.0.1:8090").put("at", System.currentTimeMillis())
                            .put("result", result(name(t), alone));
                        synchronized (this) {
                            journal.add(e);
                            notifyAll();
                        }
                    }
                } catch (InterruptedException ignore) {
                    // ends
                }
                synchronized (this) {
                    state = cancel ? "cancelled" : "done";
                    journal.add(new JSONObject().put("end", state).put("message", ""));
                    notifyAll();
                }
            }

            synchronized JSONObject page(int after, long waitMs) throws InterruptedException {
                long until = System.currentTimeMillis() + waitMs;
                while (journal.size() <= after && "running".equals(state) && System.currentTimeMillis() < until) {
                    wait(Math.max(1, until - System.currentTimeMillis()));
                }
                JSONArray e = new JSONArray();
                for (int i = after; i < journal.size(); i++) e.put(journal.get(i));
                return new JSONObject().put("taskId", id).put("state", state).put("message", "")
                    .put("entries", e).put("next", journal.size()).put("more", false);
            }
        }

        JSONObject result(String n, boolean alone) {
            JSONObject seen = new JSONObject().put("caseRan", true).put("console", "console of " + n).put("timedOut", false)
                .put("elapseMs", 1000).put("fault", "")
                .put("address", new JSONObject().put("host", "10.0.0.1").put("port", 22).put("user", "qa"));
            if (onlyFaults || ("fault1".equals(n) && faultedOnce.add(n))) {
                return new JSONObject().put("status", "execution_error").put("regression", new JSONObject().put("caseRan", false)
                    .put("fault", "free disk space fell to 10 MB"));
            }
            String r = n + "-1 : OK\n";
            switch (n) {
                case "flaky": r = alone ? r : n + "-1 : NOK\n"; break;
                case "fail": r = n + "-1 : NOK\n"; break;
                case "core": r = n + "-1 : OK\n : NOK found core file on host 10.0.0.1(AUTO_x.tar.gz)\n"; break;
                case "slow":
                    if (!alone) {
                        seen.put("timedOut", true);
                        r = "";
                    }
                    break;
                default: break;
            }
            return new JSONObject().put("status", "x").put("regression", seen.put("result", r));
        }

        FakeBuilder() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            url = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/shell-plan", ex -> {
                JSONObject b = new JSONObject(body(ex));
                JSONArray run = new JSONArray();
                for (String n : plan) run.put(path(n));
                send(ex, 200, new JSONObject().put("tcCommit", b.getString("tcCommit")).put("run", run)
                    .put("skippedByMacro", new JSONArray().put(path("m1"))).put("skippedByList", new JSONArray().put(path("l1"))));
            });
            server.createContext("/testers", ex -> {
                JSONObject h = "ok".equals(testers)
                    ? new JSONObject().put("status", "healthy").put("regression", new JSONObject().put("diskOk", true)
                        .put("cores", new JSONObject().put("ok", true)))
                    : new JSONObject().put("error", "java.net.ConnectException");
                send(ex, 200, new JSONObject().put("testers", new JSONObject().put("10.0.0.1:8090", h)));
            });
            server.createContext("/build", ex -> {
                JSONObject b = new JSONObject(body(ex));
                List<String> tests = new ArrayList<>();
                for (int i = 0; i < b.getJSONArray("tests").length(); i++) tests.add(b.getJSONArray("tests").getString(i));
                String id = "req_" + ids.incrementAndGet();
                Req r = new Req(id, tests, b.getJSONObject("regression").optInt("maxPerTester", 0) == 1);
                requests.put(id, r);
                Thread t = new Thread(r::work, "fake-" + id);
                t.setDaemon(true);
                t.start();
                send(ex, 200, new JSONObject().put("status", "accepted").put("taskId", id));
            });
            server.createContext("/results", ex -> {
                Map<String, String> q = new HashMap<>();
                for (String kv : ex.getRequestURI().getRawQuery().split("&")) q.put(kv.split("=")[0], kv.split("=", 2)[1]);
                Req r = requests.get(q.get("taskId"));
                if (r == null) {
                    send(ex, 200, new JSONObject().put("taskId", q.get("taskId")).put("state", "not_found").put("entries", new JSONArray())
                        .put("next", Integer.parseInt(q.get("after"))).put("more", false));
                    return;
                }
                try {
                    send(ex, 200, r.page(Integer.parseInt(q.get("after")), Long.parseLong(q.get("waitMs"))));
                } catch (InterruptedException e) {
                    send(ex, 500, new JSONObject().put("status", "error"));
                }
            });
            server.createContext("/queue/remove", ex -> {
                String id = new JSONObject(body(ex)).getString("taskId");
                removed.add(id);
                Req r = requests.get(id);
                if (r != null) r.cancel = true;
                send(ex, r != null ? 200 : 404, new JSONObject().put("status", r != null ? "cancelled" : "not_found"));
            });
            server.createContext("/pkg/", ex -> {
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-builder");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        void stop() {
            for (Req r : requests.values()) r.cancel = true;
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ set-up

    static final class Run {
        final FakeBuilder builder;
        final FakeQahomeDb db;
        final RunnerConfig cfg;
        final AtomicInteger imports = new AtomicInteger();
        volatile boolean importWorks = true;
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        final QahomeRunner.Timing timing = new QahomeRunner.Timing();

        Run(String msg, Properties extra) throws IOException {
            builder = new FakeBuilder();
            db = new FakeQahomeDb();
            db.insert("cubrid_build", "build_id", BUILD, "build_type", "general", "version_id", "11.5.0", "build_wid", "0011.0005.0000.3390");
            Properties p = new Properties();
            p.setProperty("builder_url", builder.url);
            p.setProperty("testers", "10.0.0.1:8090");
            // a directory per message: the fake Builders' request ids repeat, real ones do not
            p.setProperty("state_dir", new File(root, "state-" + msg).getPath());
            p.setProperty("feedback_db_host", "db");
            p.setProperty("feedback_db_port", "1");
            p.setProperty("feedback_db_name", "qaresu");
            p.setProperty("feedback_db_user", "dba");
            p.setProperty("feedback_notice_qahome_url", "http://qahome/shellImportAction.nhn?main_id=<MAINID>");
            p.putAll(extra);
            Map<String, String> env = new HashMap<>();
            env.put("BUILD_ID", BUILD);
            env.put("BUILD_SCENARIOS", "shell");
            env.put("url", builder.url + "/pkg/CUBRID-" + BUILD + "-Linux.x86_64.tar.gz");
            env.put("MSG_ID", msg);
            env.put("TC_PIN_BRANCH", "develop");
            env.put(RunnerConfig.TC_PIN_VAR, COMMIT);
            cfg = RunnerConfig.of(p, env);
            timing.pollWaitMs = 200;
            timing.pauseMs = 20;
            timing.testerCheckMs = 60_000;
            timing.infraWaitMs = 3_000;
            timing.aloneBudgetMs = cfg.aloneBudgetMinutes == 0 ? 0 : 60_000;
            timing.progressMs = 60_000;
        }

        QahomeRunner.Outcome go() throws Exception {
            QahomeRunner r = new QahomeRunner(cfg, new BuilderClient(builder.url, 2_000, 10_000), db, db, url -> {
                imports.incrementAndGet();
                if (!importWorks) throw new IOException("connection reset");
                int id = Integer.parseInt(url.replaceAll(".*main_id=", ""));
                db.insert("verify_main", "id", 900 + id, "src_id", id, "src_tb", "shell_main");
                return "HTTP 200 [Success] Data Import Complete! srcId=" + id;
            }, timing, new PrintStream(log, true, "UTF-8"));
            return r.run();
        }

        String log() {
            return new String(log.toByteArray(), StandardCharsets.UTF_8);
        }

        /** name -> test_result/retry_count/is_timeout/has_core of shell_items (skipped rows: SKIP<n>). */
        Map<String, String> items() {
            Map<String, String> out = new TreeMap<>();
            for (Map<String, Object> r : db.table("shell_items")) {
                String n = name(String.valueOf(r.get("case_file")));
                String v = String.valueOf(r.get("test_result")).isEmpty()
                    ? "SKIP" + r.get("is_skipped")
                    : r.get("test_result") + "/" + r.get("retry_count") + "/" + r.get("is_timeout") + "/" + r.get("has_core");
                if (out.containsKey(n)) v = "DUPLICATE " + out.get(n) + " " + v;
                out.put(n, v);
            }
            return out;
        }

        List<String> retryLog() {
            List<String> out = new ArrayList<>();
            for (Map<String, Object> r : db.table("shell_retry_log")) out.add(name(String.valueOf(r.get("case_file"))));
            Collections.sort(out);
            return out;
        }

        Map<String, Object> main() {
            List<Map<String, Object>> m = db.table("shell_main");
            return m.isEmpty() ? null : m.get(0);
        }

        void stop() {
            builder.stop();
        }
    }

    static final Map<String, String> EXPECTED = new TreeMap<>();
    static {
        EXPECTED.put("pass", "OK/0/N/N");
        EXPECTED.put("flaky", "OK/1/N/N");
        EXPECTED.put("fail", "NOK/1/N/N");
        EXPECTED.put("core", "NOK/0/N/Y");
        EXPECTED.put("fault1", "OK/0/N/N");
        EXPECTED.put("slow", "OK/1/N/N");
    }

    static Map<String, String> withSkipped(Map<String, String> m) {
        Map<String, String> out = new TreeMap<>(m);
        out.putAll(skippedRows);
        return out;
    }

    static Map<String, String> skippedRows = new TreeMap<>();

    // ------------------------------------------------------------------ scenarios

    static void normal() throws Exception {
        Run r = new Run("msg-normal", new Properties());
        try {
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "normal: imported: " + o + "\n" + r.log());
            Map<String, String> items = r.items();
            // the skipped rows' form is whatever the writer gives them: take it from this run, check their number
            for (Map.Entry<String, String> e : items.entrySet()) if (e.getKey().equals("m1") || e.getKey().equals("l1")) skippedRows.put(e.getKey(), e.getValue());
            check(skippedRows.size() == 2, "normal: the two skipped cases have rows: " + items);
            check(items.equals(withSkipped(EXPECTED)), "normal: the rows of section 4's table: " + items);
            check(r.retryLog().equals(Arrays.asList("fail", "flaky", "slow")), "normal: first failures in shell_retry_log: " + r.retryLog());
            check(r.imports.get() == 1 && r.db.table("verify_main").size() == 1, "normal: one import");
            Map<String, Object> m = r.main();
            check(m.get("comment") == null || String.valueOf(m.get("comment")).isEmpty(), "normal: no comment: " + m.get("comment"));
            check(String.valueOf(m.get("executed_scenario")).equals("6") && String.valueOf(m.get("total_scenario")).equals("8"),
                "normal: totals in shell_main: " + m);
            check(r.log().contains("system fault, again"), "normal: the fault was run again");
            String report = new String(Files.readAllBytes(new File(r.cfg.runDir(), "report.txt").toPath()), StandardCharsets.UTF_8);
            check(report.contains("Outcome: IMPORTED") && report.contains("Not tested: 0"), "normal: the report");
            // the same message again: nothing more is written, no second import
            int rows = r.db.table("shell_items").size();
            QahomeRunner.Outcome again = r.go();
            check(again == QahomeRunner.Outcome.IMPORTED && r.imports.get() == 1 && r.db.table("shell_items").size() == rows,
                "normal: run again after the end: no new rows, no second import: " + again + " imports " + r.imports.get());
        } finally {
            r.stop();
        }
    }

    /** A runner that dies before each of its ledger events in turn, then a new runner for the same message. */
    static void crashes() throws Exception {
        int events = Files.readAllLines(new File(root, "state-msg-normal/msg-normal/run.jsonl").toPath()).size();
        check(events > 10, "crashes: the normal run had " + events + " ledger events");
        int executionsMax = 0;
        for (int n = 1; n <= events + 1; n++) {
            Run r = new Run("msg-crash-" + n, new Properties());
            try {
                r.timing.crashBeforeEvent = n;
                boolean died = false;
                try {
                    r.go();
                } catch (QahomeRunner.Crash c) {
                    died = true;
                }
                Thread.sleep(30);   // a write the dead runner had started ends
                r.timing.crashBeforeEvent = 0;
                QahomeRunner.Outcome o = r.go();
                String what = "crash before event " + n + (died ? "" : " (ran through)");
                check(o == QahomeRunner.Outcome.IMPORTED, what + ": imported after the restart: " + o + "\n" + r.log());
                check(r.items().equals(withSkipped(EXPECTED)), what + ": the same rows, none twice: " + r.items());
                check(r.retryLog().equals(Arrays.asList("fail", "flaky", "slow")), what + ": the same first failures: " + r.retryLog());
                check(r.imports.get() == 1 && r.db.table("verify_main").size() == 1, what + ": one import");
                check(r.db.table("shell_main").size() == 1, what + ": one shell_main");
                executionsMax = Math.max(executionsMax, r.builder.executions.get());
            } finally {
                r.stop();
            }
        }
        check(executionsMax <= 2 * 10, "crashes: a restart runs cases again only when the dead runner's request was not in its ledger: max "
            + executionsMax + " executions");
    }

    static void budget() throws Exception {
        Properties p = new Properties();
        p.setProperty("alone_budget_minutes", "0");
        budget(new Run("msg-budget", p), false);
        // the time runs out while the alone request is going: it is cancelled, its cases recorded from their first run
        Run r = new Run("msg-budget-out", new Properties());
        r.timing.aloneBudgetMs = 1;
        r.builder.caseMs = 400;
        budget(r, true);
    }

    static void budget(Run r, boolean cancelled) throws Exception {
        try {
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "budget 0: imported: " + o);
            Map<String, String> expected = new TreeMap<>(EXPECTED);
            expected.put("flaky", "NOK/0/N/N");
            expected.put("fail", "NOK/0/N/N");
            expected.put("slow", "NOK/0/Y/N");
            check(r.items().equals(withSkipped(expected)), "budget 0: failures recorded from their first run: " + r.items());
            check(r.retryLog().equals(Arrays.asList("fail", "flaky", "slow")), "budget 0: the first runs stay in shell_retry_log (D16)");
            check(String.valueOf(r.main().get("comment")).contains("3 failed case(s) were not run alone"), "budget 0: the comment says so: "
                + r.main().get("comment"));
            check(!cancelled || r.builder.removed.size() == 1, "budget out: the alone request is cancelled: " + r.builder.removed);
        } finally {
            r.stop();
        }
    }

    static void onlyFaults() throws Exception {
        Run r = new Run("msg-faults", new Properties());
        try {
            r.builder.onlyFaults = true;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.NOTHING_TESTED, "only faults: nothing tested, no import: " + o);
            check(r.imports.get() == 0, "only faults: no import call");
            Map<String, String> items = r.items();
            check(items.equals(skippedRows), "only faults: no row of a case that ran: " + items);
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.startsWith("6 case(s) could not be tested") && comment.contains("4 system faults, last: free disk space"),
                "only faults: the comment names the cases and why: " + comment);
            check(r.builder.executions.get() == 6 * 4, "only faults: each case 4 times (infra_max_tries): " + r.builder.executions.get());
        } finally {
            r.stop();
        }
    }

    static void noTester() throws Exception {
        Run r = new Run("msg-notester", new Properties());
        try {
            r.builder.testers = "error";
            r.timing.infraWaitMs = 300;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.NOT_STARTED, "no tester: not started: " + o);
            check(r.main() == null && r.db.table("shell_items").isEmpty(), "no tester: nothing in QAHome");
            check(r.log().contains("no usable tester"), "no tester: the log says why");
        } finally {
            r.stop();
        }
    }

    static void neverPlaced() throws Exception {
        Run r = new Run("msg-unplaced", new Properties());
        try {
            r.builder.plan.add("lost");
            r.builder.neverPlaced.add("lost");
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "never placed: the others are imported: " + o);
            check(r.items().equals(withSkipped(EXPECTED)), "never placed: no row for it: " + r.items());
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.contains("_t/lost/cases/lost.sh: no result in 12 requests"), "never placed: not tested after 12 requests: " + comment);
            String report = new String(Files.readAllBytes(new File(r.cfg.runDir(), "report.txt").toPath()), StandardCharsets.UTF_8);
            check(report.contains("Not tested: 1"), "never placed: the report");
        } finally {
            r.stop();
        }
    }

    static void importFails() throws Exception {
        Run r = new Run("msg-import", new Properties());
        try {
            r.importWorks = false;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORT_FAILED && r.imports.get() == 1, "import fails: said so: " + o);
            r.importWorks = true;
            o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.imports.get() == 2 && r.db.table("verify_main").size() == 1,
                "import fails: the next start imports once: " + o + " " + r.imports.get());
            // imported, but the runner died before it wrote so: verify_main says it, no second call
            File ledger = new File(r.cfg.runDir(), "run.jsonl");
            List<String> lines = new ArrayList<>(Files.readAllLines(ledger.toPath()));
            check(lines.get(lines.size() - 1).contains("\"imported\""), "import: the ledger ends with imported");
            lines.remove(lines.size() - 1);
            Files.write(ledger.toPath(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
            o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.imports.get() == 2, "import: verify_main is asked before a call: " + r.imports.get());
        } finally {
            r.stop();
        }
    }

    static void earlierRuns() throws Exception {
        File state = new File(root, "state-early");
        File old = new File(state, "msg-old");
        old.mkdirs();
        Files.write(new File(old, "run.jsonl").toPath(), ("{\"e\":\"request\",\"taskId\":\"req_a\",\"phase\":\"SUITE\",\"cases\":[]}\n"
            + "{\"e\":\"request\",\"taskId\":\"req_b\",\"phase\":\"SUITE\",\"cases\":[]}\n{\"e\":\"ended\",\"taskId\":\"req_a\"}\n")
            .getBytes(StandardCharsets.UTF_8));
        Properties shared = new Properties();
        shared.setProperty("state_dir", state.getPath());
        Run r = new Run("msg-new", shared);
        try {
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "earlier runs: this run is imported");
            check(r.builder.removed.contains("req_b") && !r.builder.removed.contains("req_a"), "earlier runs: their open request is cancelled: "
                + r.builder.removed);
            check(new File(old, "requests_cancelled").isFile(), "earlier runs: marked, not asked again");
            int before = r.builder.removed.size();
            Run r2 = new Run("msg-new2", shared);
            try {
                r2.go();
                check(!r2.builder.removed.contains("req_b"), "earlier runs: a marked run is not asked again");
            } finally {
                r2.stop();
            }
            check(before >= 1, "earlier runs: removed " + before);
        } finally {
            r.stop();
        }
    }

    // ------------------------------------------------------------------ plumbing

    static String body(HttpExchange ex) throws IOException {
        InputStream in = ex.getRequestBody();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void send(HttpExchange ex, int code, JSONObject o) throws IOException {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
    }
}
