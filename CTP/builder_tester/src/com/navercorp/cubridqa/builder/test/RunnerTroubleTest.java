package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * What goes wrong around the runner (QahomeRunner), with the fakes of {@link QahomeRunnerTest}: an outage of seconds in
 * mid-suite, a tester that dies, answers nobody can read, a case no tester takes, rows QAHome's database refuses, its
 * import that fails, crawls or stops half-way, starts that are not possible, requests left behind, too few results.
 */
public class RunnerTroubleTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        QahomeRunnerTest.root = Files.createTempDirectory("runner_trouble_test").toFile();
        try {
            outage();
            deadTester();
            aloneSentAgain();
            oddAnswers();
            nobodyTakes();
            refusedRow();
            endTime();
            databaseAwayAtStart();
            imports();
            onlyTheImportLeft();
            requestsLeftBehind();
            reasons();
            tooFew();
        } finally {
            SafeIo.deleteDirectory(QahomeRunnerTest.root);
        }
        System.out.println("RunnerTroubleTest: " + checks + " checks passed");
    }

    private static QahomeRunnerTest.Run run(String msg, String... conf) throws IOException {
        Properties p = new Properties();
        for (String c : conf) p.setProperty(c.substring(0, c.indexOf('=')), c.substring(c.indexOf('=') + 1));
        return new QahomeRunnerTest.Run(msg, p);
    }

    private static Map<String, String> healthy(QahomeRunnerTest.Run r) {
        Map<String, String> m = new TreeMap<>(QahomeRunnerTest.EXPECTED);
        m.put("m1", "SKIP1");
        m.put("l1", "SKIP2");
        return m;
    }

    private static void whole(QahomeRunnerTest.Run r, QahomeRunner.Outcome o, String what) {
        check(o == QahomeRunner.Outcome.IMPORTED, what + ": imported: " + o + "\n" + r.log());
        check(r.items().equals(healthy(r)), what + ": the rows of a healthy run: " + r.items());
        check(r.imports.get() == 1 && r.db.table("shell_main").size() == 1, what + ": one shell_main, one import");
    }

    /** "SUITE"/"ALONE" of each request, in their order. */
    private static List<String> phases(QahomeRunnerTest.Run r) {
        List<String> out = new ArrayList<>();
        for (JSONObject b : r.builder.bodies) out.add(b.getJSONObject("regression").has("maxPerTester") ? "ALONE" : "SUITE");
        return out;
    }

    private static List<String> testers(JSONObject body) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < body.getJSONArray("workerIps").length(); i++) out.add(body.getJSONArray("workerIps").getString(i));
        return out;
    }

    // ------------------------------------------------------------------ Builder and testers

    /** The Builder restarts in mid-suite, and refuses the next two requests: the suite goes on first, and every failed case runs alone. */
    private static void outage() throws Exception {
        QahomeRunnerTest.Run r = run("msg-outage");
        try {
            r.builder.plan.clear();
            for (int i = 1; i <= 8; i++) r.builder.plan.add(String.format("flaky_%02d", i));
            for (int i = 1; i <= 12; i++) r.builder.plan.add(String.format("pass_%02d", i));
            for (int i = 11; i <= 20; i++) r.builder.plan.add(String.format("flaky_%02d", i));
            for (int i = 21; i <= 50; i++) r.builder.plan.add(String.format("pass_%02d", i));
            r.builder.caseMs = 40;
            r.timing.aloneBudgetMs = 2_300;       // 18 failed cases need 18 x 40 ms; the suite takes longer than the rest
            r.builder.interruptAfter.set(20);
            r.builder.onAccept = () -> {
                if (r.builder.requests.size() == 1) r.builder.refuse.set(2);
            };
            QahomeRunner.Outcome o = r.go();
            Map<String, Integer> n = new TreeMap<>();
            for (Map.Entry<String, String> e : r.items().entrySet()) n.merge(e.getKey().replaceAll("_.*", "") + " " + e.getValue(), 1, Integer::sum);
            check(o == QahomeRunner.Outcome.IMPORTED && n.toString().equals("{flaky OK/1/N/N=18, l1 SKIP2=1, m1 SKIP1=1, pass OK/0/N/N=42}"),
                "outage: every failed case ran alone and passed: " + n);
            List<String> p = phases(r);
            check(p.indexOf("ALONE") > p.lastIndexOf("SUITE") && p.lastIndexOf("SUITE") >= 3, "outage: the suite first: " + p);
            check(r.main().get("comment") == null || "".equals(r.main().get("comment")), "outage: nothing to say: " + r.main().get("comment"));
        } finally {
            r.stop();
        }
    }

    /** A tester dies; a request that names it is refused. It is left out at once, not at the next look in some minutes. */
    private static void deadTester() throws Exception {
        QahomeRunnerTest.Run r = run("msg-dead");
        try {
            r.builder.onAccept = () -> r.builder.deadTester = "10.0.0.2:8090";
            long t = System.currentTimeMillis();
            whole(r, r.go(), "a dead tester");
            int with = 0;
            for (JSONObject b : r.builder.bodies) if (testers(b).contains("10.0.0.2:8090")) with++;
            check(with == 2 && System.currentTimeMillis() - t < 30_000, "a dead tester: named by the first request and the one that was refused only: " + with);
            check(r.report().contains("\nLeft out 10.0.0.2:8090: does not answer"), "a dead tester: the report names it: " + r.report());
        } finally {
            r.stop();
        }
    }

    /** Failed cases whose request got no answer are sent again, but not to the tester whose disk is slow. */
    private static void aloneSentAgain() throws Exception {
        QahomeRunnerTest.Run r = run("msg-again");
        try {
            r.builder.plan.clear();
            r.builder.plan.add("fail_01");
            r.builder.plan.add("flaky_01");
            r.builder.disks = n -> new JSONObject[] {QahomeRunnerTest.disk(true, 900, ""), QahomeRunnerTest.disk(false, 9, "")};
            r.builder.onAccept = () -> {
                if (r.builder.bodies.size() == 1) r.builder.drop.set(2);
            };
            check(r.go() == QahomeRunner.Outcome.IMPORTED, "alone, sent again: imported");
            List<String> on = new ArrayList<>();
            for (int i = 1; i < r.builder.bodies.size(); i++) on.add(String.valueOf(testers(r.builder.bodies.get(i))));
            check(on.size() >= 3 && new java.util.HashSet<>(on).toString().equals("[[10.0.0.2:8090]]"), "alone, sent again: to the quiet tester each time: " + on);
        } finally {
            r.stop();
        }
    }

    /** Pages of results that are none, and entries that make no sense. */
    private static void oddAnswers() throws Exception {
        int i = 0;
        for (String body : new String[] {"{}", "[]", "<html>502 Bad Gateway</html>", "{\"entries\":null,\"state\":\"running\"}"}) {
            QahomeRunnerTest.Run r = run("msg-odd-" + ++i);
            try {
                r.builder.oddPages.set(3);
                r.builder.resultsBody = body;
                whole(r, r.go(), "HTTP 200 with " + body);
                check(r.builder.executions.get() == 10, "HTTP 200 with " + body + ": nothing ran twice: " + r.builder.executions.get());
            } finally {
                r.stop();
            }
        }
        String pass = "\"test\":\"" + QahomeRunnerTest.path("pass") + "\"";
        String ran = "{\"caseRan\":true,\"result\":\"pass-1 : OK\\n\",\"address\":{\"host\":\"10.0.0.1\",\"port\":22,\"user\":\"qa\"},\"crashes\":[\"x\"]}";
        for (String entry : new String[] {"{" + pass + "}", "{" + pass + ",\"at\":\"noon\"}",
                "{" + pass + ",\"at\":1,\"node\":\"10.0.0.1:8090\",\"result\":{\"status\":\"x\",\"regression\":" + ran + "}}"}) {
            QahomeRunnerTest.Run r = run("msg-odd-" + ++i);
            try {
                r.builder.oddPages.set(1);
                r.builder.resultsBody = "{\"taskId\":\"x\",\"state\":\"running\",\"entries\":[" + entry + "],\"next\":1,\"more\":false}";
                whole(r, r.go(), "the entry " + entry);
                check(r.report().contains("the result cannot be read") || r.report().contains("System fault"), "the entry " + entry + ": a system fault: " + r.report());
                // it is in the ledger: the next start reads it again
                check(r.go() == QahomeRunner.Outcome.IMPORTED, "the entry " + entry + ": the message once more");
            } finally {
                r.stop();
            }
        }
    }

    /** A case that no tester takes: its requests end in an error, and the others do not wait behind it. */
    private static void nobodyTakes() throws Exception {
        QahomeRunnerTest.Run r = run("msg-nobody");
        try {
            r.builder.unplacedIsError = true;
            r.builder.neverPlaced.add("fail");
            r.timing.infraWaitMs = 8_000;
            QahomeRunner.Outcome o = r.go();
            Map<String, String> expected = healthy(r);
            expected.remove("fail");
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(expected), "a case nobody takes: the others have their rows: " + r.items());
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.startsWith("1 case(s) could not be tested") && comment.contains("no tester could take this test"), "a case nobody takes: the comment: " + comment);
        } finally {
            r.stop();
        }
    }

    /** Requests the Builder still has when the run gives up without it: the next run of the controller cancels them. */
    private static void requestsLeftBehind() throws Exception {
        for (boolean known : new boolean[] {true, false}) {
            String what = known ? "left behind: a request" : "left behind: a request whose answer got lost";
            QahomeRunnerTest.Run r = run("msg-behind-" + known);
            try {
                r.timing.infraWaitMs = 3_000;
                r.builder.hang.set(1);
                r.builder.removeAway = true;
                if (known) r.builder.onAccept = () -> r.builder.away = true;
                else r.builder.loseAnswers.set(1_000);
                QahomeRunner.Outcome o = r.go();
                File dir = r.cfg.runDir();
                check(o == QahomeRunner.Outcome.NOTHING_TESTED && !new File(dir, "no_open_requests").exists(), what + " is remembered: " + o);
                check("running".equals(r.builder.requests.get("req_1").state), what + " runs still");
                r.builder.away = false;
                r.builder.removeAway = false;
                r.builder.onAccept = null;
                r.builder.loseAnswers.set(0);
                QahomeRunnerTest.Run next = run("msg-behind-next-" + known, "builder_url=" + r.builder.url, "state_dir=" + dir.getParent());
                try {
                    whole(next, next.go(), what + ", the next run");
                    check(r.builder.removed.contains("req_1") && new File(dir, "no_open_requests").exists(), what + " is cancelled by the next run: " + r.builder.removed);
                } finally {
                    next.stop();
                }
            } finally {
                r.stop();
            }
        }
    }

    // ------------------------------------------------------------------ QAHome's database

    /** One row is refused again and again (a lock somebody holds): no import without it. */
    private static void refusedRow() throws Exception {
        QahomeRunnerTest.Run r = run("msg-row");
        try {
            AtomicInteger refused = new AtomicInteger();
            r.db.refuse = (sql, params) -> sql.startsWith("insert into shell_items") && params.containsValue(QahomeRunnerTest.path("fail").replaceFirst("^", "cubrid-testcases-private-ex/"))
                && refused.incrementAndGet() > 0 ? "Your transaction timed out waiting on X_LOCK" : null;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.STOPPED && r.imports.get() == 0 && !r.items().containsKey("fail"), "a refused row: stopped, not imported: " + o + " " + r.items());
            check(refused.get() >= 6 && r.report().contains("\nWhy: QAHome does not have every row of the run"), "a refused row: tried " + refused + " times: " + r.report());
            r.db.refuse = null;
            whole(r, r.go(), "a refused row, the next start");

            QahomeRunnerTest.Run lasting = run("msg-row-lasting");
            try {
                lasting.db.refuse = (sql, params) -> sql.startsWith("insert into shell_items") && String.valueOf(params.values()).contains("/fail.sh") ? "no" : null;
                List<QahomeRunner.Outcome> all = new ArrayList<>();
                for (int i = 0; i < 3; i++) all.add(lasting.go());
                check(all.toString().equals("[STOPPED, STOPPED, IMPORTED]") && lasting.imports.get() == 1, "a row that cannot be written: imported in the end: " + all);
                check(String.valueOf(lasting.main().get("comment")).contains("ACCOUNTING: 6 planned, 0 not tested, but 5 with a row instead of 6")
                    && lasting.report().contains("\nAccounting problem: "), "a row that cannot be written: loudly: " + lasting.main().get("comment"));
            } finally {
                lasting.stop();
            }
        } finally {
            r.stop();
        }
    }

    /** Rows of first runs come last, hours old: shell_main.end_time does not go back. */
    private static void endTime() throws Exception {
        QahomeRunnerTest.Run r = run("msg-end");
        try {
            r.builder.plan.clear();
            for (int i = 1; i <= 10; i++) r.builder.plan.add(String.format("flaky_%02d", i));
            for (int i = 1; i <= 20; i++) r.builder.plan.add(String.format("pass_%02d", i));
            r.builder.caseMs = 30;
            r.timing.aloneBudgetMs = 90;
            QahomeRunner.Outcome o = r.go();
            Timestamp newest = new Timestamp(0);
            for (Map<String, Object> row : r.db.table("shell_items")) {
                Timestamp e = (Timestamp) row.get("end_time");
                if (e != null && String.valueOf(row.get("is_skipped")).equals("0") && e.after(newest)) newest = e;
            }
            Timestamp end = (Timestamp) r.main().get("end_time");
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().containsValue("NOK/0/N/N"), "end_time: some cases are recorded from their first run: " + r.items());
            check(!end.before(newest), "end_time: that of the newest row: " + end + ", " + newest);
        } finally {
            r.stop();
        }
    }

    private static void databaseAwayAtStart() throws Exception {
        QahomeRunnerTest.Run r = run("msg-db");
        try {
            r.timing.infraWaitMs = 200;
            r.db.away = true;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.STOPPED && r.report().contains("\nWhy: QAHome's database is away: creating shell_main: "), "database away at the start: stopped, not dropped: " + o);
            r.db.away = false;
            r.timing.infraWaitMs = 60_000;
            whole(r, r.go(), "database away at the start, the next start");
        } finally {
            r.stop();
        }
        // the commit of shell_main goes through, its answer is lost, and the database stays away
        QahomeRunnerTest.Run lost = run("msg-db-lost");
        try {
            lost.timing.infraWaitMs = 3_000;
            lost.db.breakAt(7, true);   // find, insert shell_main, its id, its numbers, two skipped rows, commit
            lost.db.refuse = (sql, params) -> {
                if (sql.startsWith("insert into shell_items")) lost.db.away = true;   // no new connection from here on
                return null;
            };
            QahomeRunner.Outcome o = lost.go();
            check(o == QahomeRunner.Outcome.STOPPED && lost.db.table("shell_main").size() == 1, "a lost answer: stopped, and the row is there: " + o + " " + lost.db.table("shell_main"));
            lost.db.refuse = null;
            lost.db.away = false;
            lost.timing.infraWaitMs = 60_000;
            o = lost.go();
            check(o == QahomeRunner.Outcome.IMPORTED && lost.db.table("shell_main").size() == 1, "a lost answer: the next start takes that row: " + o);
            check(lost.items().equals(healthy(lost)), "a lost answer: the rows: " + lost.items());
        } finally {
            lost.stop();
        }
    }

    // ------------------------------------------------------------------ QAHome's import

    private static void imports() throws Exception {
        QahomeRunnerTest.Run r = run("msg-import-half");
        try {
            r.import_ = url -> {
                r.imported(id(url), null);
                throw new IOException("Unexpected end of file from server");
            };
            long t = System.currentTimeMillis();
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORT_FAILED && r.imports.get() == 1 && System.currentTimeMillis() - t >= 600, "half an import: waited for, called once: " + o + " " + r.imports);
            check(r.report().contains("\nWhy: QAHome's import stopped half-way (no answer: Unexpected end of file from server), its failure list is not complete: delete the row of verify_main"),
                "half an import: the report says what to do: " + r.report());
        } finally {
            r.stop();
        }
        QahomeRunnerTest.Run fails = run("msg-import-500");
        try {
            fails.import_ = url -> {
                fails.imported(id(url), null);
                return "HTTP 500 <html>OutOfMemoryError</html>";
            };
            fails.timing.importMs = 60_000;
            check(fails.go() == QahomeRunner.Outcome.IMPORT_FAILED && fails.imports.get() == 1, "an import that says it failed: no waiting");
        } finally {
            fails.stop();
        }
        QahomeRunnerTest.Run slow = run("msg-import-slow");
        try {
            slow.import_ = url -> {
                slow.imported(id(url), null);
                Thread t = new Thread(() -> through(slow, id(url)));
                t.setDaemon(true);
                t.start();
                throw new IOException("Read timed out");
            };
            slow.timing.importMs = 5_000;
            QahomeRunner.Outcome o = slow.go();
            check(o == QahomeRunner.Outcome.IMPORTED && slow.imports.get() == 1, "a slow import: seen to its end, called once: " + o + " " + slow.imports + "\n" + slow.log());
        } finally {
            slow.stop();
        }
        QahomeRunnerTest.Run late = run("msg-import-late");
        try {
            late.import_ = url -> {
                if (late.imports.get() < 4) throw new IOException("Connection refused");
                late.imported(id(url), 1);
                return "HTTP 200 [Success] Data Import Complete!";
            };
            QahomeRunner.Outcome o = late.go();
            check(o == QahomeRunner.Outcome.IMPORTED && late.imports.get() == 4 && !late.report().contains("Why:"), "QAHome restarts: called until it answers: " + o + " " + late.imports);
        } finally {
            late.stop();
        }
    }

    private static int id(String url) {
        return Integer.parseInt(url.replaceAll(".*main_id=", ""));
    }

    /** 200 ms later the import is through. */
    private static void through(QahomeRunnerTest.Run r, int mainId) {
        try {
            Thread.sleep(200);
            try (Connection c = r.db.open(); PreparedStatement st = c.prepareStatement("update verify_main set num_new_fail=? where src_id=?")) {
                st.setInt(1, 1);
                st.setInt(2, mainId);
                st.executeUpdate();
                c.commit();
            }
        } catch (InterruptedException | SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** With only the import left a start needs no tester. */
    private static void onlyTheImportLeft() throws Exception {
        QahomeRunnerTest.Run r = run("msg-left");
        try {
            r.importWorks = false;
            r.timing.infraWaitMs = 300;
            check(r.go() == QahomeRunner.Outcome.IMPORT_FAILED, "only the import left: it failed");
            r.importWorks = true;
            r.imports.set(0);
            r.builder.testers = "error";
            r.timing.infraWaitMs = 60_000;
            long t = System.currentTimeMillis();
            whole(r, r.go(), "only the import left");
            check(System.currentTimeMillis() - t < 30_000, "only the import left: no waiting for testers");
        } finally {
            r.stop();
        }
    }

    // ------------------------------------------------------------------ what the owner reads

    private static void reasons() throws Exception {
        String[][] all = {
            {"404", "NOT_STARTED", "the package http"},
            {"503", "STOPPED", "the package http"},
            {"plan", "NOT_STARTED", "no case plan of 0123456789abcdef0123456789abcdef01234567: "},
        };
        for (String[] a : all) {
            QahomeRunnerTest.Run r = run("msg-why-" + a[0]);
            try {
                boolean missing = a[0].equals("404");
                r.timing.infraWaitMs = missing ? 60_000 : 500;
                r.timing.packageWaitMs = 100;
                if (a[0].equals("plan")) r.builder.planRefused = "testcase commit 0123456789 is not in the repository";
                else r.builder.packageCode = Integer.parseInt(a[0]);
                long t = System.currentTimeMillis();
                QahomeRunner.Outcome o = r.go();
                t = System.currentTimeMillis() - t;
                check(o.name().equals(a[1]) && r.report().contains("\nOutcome: " + o + " (exit " + o.code + ")\nWhy: " + a[2]), a[0] + ": " + o + ": " + r.report());
                check(missing ? t < 30_000 : !a[0].equals("503") || t >= 500, a[0] + ": a package that is not there is not waited for as long as a store that is away: " + t + " ms");
            } finally {
                r.stop();
            }
        }
        QahomeRunnerTest.Run late = run("msg-late");
        try {
            late.timing.packageWaitMs = 10_000;
            late.builder.packageCode = 404;
            new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
                late.builder.packageCode = 200;
            }).start();
            whole(late, late.go(), "a package that comes a moment later");
        } finally {
            late.stop();
        }
        QahomeRunnerTest.Run r = run("msg-why-died");
        try {
            r.import_ = url -> {
                throw new IllegalStateException("a mistake in the runner");
            };
            String thrown = "nothing";
            try {
                r.go();
            } catch (IllegalStateException e) {
                thrown = e.getMessage();
            }
            check(thrown.equals("a mistake in the runner") && r.report().contains("\nOutcome: FAILED (exit 5)\nWhy: java.lang.IllegalStateException: a mistake in the runner\n"),
                "an exception: the report has it: " + r.report());
        } finally {
            r.stop();
        }
    }

    /** Two of six cases could be tested: an import would hide the last good run of the build behind it. */
    private static void tooFew() throws Exception {
        for (int percent : new int[] {50, 30}) {
            QahomeRunnerTest.Run r = run("msg-few-" + percent, "import_min_percent=" + percent);
            try {
                for (String n : new String[] {"pass", "flaky", "fault1", "slow"}) r.builder.neverPlaced.add(n);
                QahomeRunner.Outcome o = r.go();
                String comment = String.valueOf(r.main().get("comment"));
                boolean imported = percent == 30;
                check(o == (imported ? QahomeRunner.Outcome.IMPORTED : QahomeRunner.Outcome.NOTHING_TESTED) && r.imports.get() == (imported ? 1 : 0), "too few, " + percent + ": " + o);
                check(r.items().size() == 4 && comment.startsWith(imported ? "4 case(s) could not be tested"
                    : "NOT IMPORTED: only 2 of 6 cases could be tested, less than import_min_percent (50)\n4 case(s) could not be tested"), "too few, " + percent + ": the comment: " + comment);
                check(imported || r.report().contains("to import the run all the same, call once: http://qahome/"), "too few: the report says how to import it: " + r.report());
            } finally {
                r.stop();
            }
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
    }
}
