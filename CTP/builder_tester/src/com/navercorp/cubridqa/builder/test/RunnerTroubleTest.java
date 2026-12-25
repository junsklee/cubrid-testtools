package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * What goes wrong around the runner (QahomeRunner), with the fakes of {@link QahomeRunnerTest}: an outage of seconds in
 * mid-suite, a tester that dies, answers nobody can read, a case no tester takes, rows QAHome's database refuses, its
 * import that fails, crawls or stops half-way, starts that are not possible, requests left behind, too few results.
 */
public class RunnerTroubleTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        QahomeRunnerTest.root = QahomeRunnerTest.scratch("runner_trouble_test");
        try {
            outage();
            deadTester();
            aloneSentAgain();
            oddAnswers();
            nobodyTakes();
            longFaults();
            testerGoneAtEveryTry();
            slowDisksToTheEnd();
            testersSeenBefore();
            startWithoutTesters();
            lateCancel();
            refusedRow();
            refusedFirstFailure();
            endTime();
            databaseAwayAtStart();
            imports();
            importWithoutAnswer();
            sentOnce();
            onlyTheImportLeft();
            warningKept();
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

    /** Failed cases whose request got no answer are sent again, each time with the word that a slow disk is no place for them. */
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
            for (int i = 1; i < r.builder.bodies.size(); i++) {
                on.add(testers(r.builder.bodies.get(i)) + " " + r.builder.bodies.get(i).getJSONObject("regression").optBoolean("quickDiskFirst"));
            }
            check(on.size() >= 3 && new java.util.HashSet<>(on).toString().equals("[[10.0.0.1:8090, 10.0.0.2:8090] true]"), "alone, sent again: " + on);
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

    /** A case that no tester takes: its requests end in an error, and the others do not wait behind it. One tester has a slow disk. */
    private static void nobodyTakes() throws Exception {
        QahomeRunnerTest.Run r = run("msg-nobody");
        try {
            r.builder.unplacedIsError = true;
            r.builder.neverPlaced.add("fail");
            r.builder.disks = n -> new JSONObject[] {QahomeRunnerTest.disk(true, 900, ""), QahomeRunnerTest.disk(false, 9, "")};
            r.timing.infraWaitMs = 8_000;
            Map<String, String> expected = healthy(r);
            expected.remove("fail");
            for (int i = 1; i <= 5; i++) {
                r.builder.plan.add("flaky_0" + i);
                expected.put("flaky_0" + i, "OK/1/N/N");
            }
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(expected), "a case nobody takes: the others have their rows: " + r.items());
            int alone = r.builder.bodies.get(phases(r).indexOf("ALONE")).getJSONArray("tests").length();
            check(alone == 2, "a case nobody takes: two failed ones at a time go in between for the tester with the quick disk: " + alone);
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.startsWith("1 case(s) could not be tested") && comment.contains("no tester could take this test"), "a case nobody takes: the comment: " + comment);
        } finally {
            r.stop();
        }
    }

    /**
     * The suite's last cases end in system faults, each after a long time and all of them together after more than
     * infra_wait_minutes. The failed cases, which waited for the suite, run alone all the same.
     */
    private static void longFaults() throws Exception {
        for (int killers : new int[] {1, 3}) {
            QahomeRunnerTest.Run r = run("msg-killer-" + killers);
            try {
                r.builder.plan.clear();
                for (int i = 1; i <= 4; i++) r.builder.plan.add("flaky_0" + i);
                r.builder.plan.add("pass_01");
                for (int i = 1; i <= killers; i++) r.builder.plan.add("killer_0" + i);
                r.timing.infraWaitMs = 4_000;
                r.builder.killerMs = 1_050;     // a fault counts for a quarter at most: the fourth uses it up
                QahomeRunner.Outcome o = r.go();
                int alone = 0;
                for (Map.Entry<String, String> e : r.items().entrySet()) if (e.getKey().startsWith("flaky") && e.getValue().equals("OK/1/N/N")) alone++;
                String comment = String.valueOf(r.main().get("comment"));
                check(o == QahomeRunner.Outcome.IMPORTED && alone == 4, killers + " case(s) with long faults: the failed ones ran alone: " + o + " " + r.items() + "\n" + r.log());
                check(comment.startsWith(killers + " case(s) could not be tested") && !comment.contains("were not run alone"), killers + " case(s) with long faults: the comment: " + comment);
            } finally {
                r.stop();
            }
        }
    }

    /**
     * One tester, and the suite's last case takes it away at every try, for a third of infra_wait_minutes. Nobody can run
     * anything then, so that time counts for the failed cases too. They still get their run alone, while it is there.
     */
    private static void testerGoneAtEveryTry() throws Exception {
        QahomeRunnerTest.Run r = run("msg-gone", "testers=10.0.0.1:8090");
        try {
            r.builder.plan.clear();
            for (int i = 1; i <= 8; i++) r.builder.plan.add("flaky_0" + i);
            r.builder.plan.add("killer_01");
            r.timing.infraWaitMs = 6_000;     // the others in production's proportion to it
            r.timing.pauseMs = 4;
            r.timing.maxPauseMs = 250;
            r.timing.testerCheckMs = 250;
            AtomicInteger tries = new AtomicInteger();
            r.builder.entries = e -> {
                if (e.getString("test").contains("/killer_") && tries.incrementAndGet() <= 3) {
                    r.builder.deadTester = "10.0.0.1:8090";
                    later(() -> {
                        until(2_100, () -> false);
                        r.builder.deadTester = null;
                    });
                }
                return e;
            };
            QahomeRunner.Outcome o = r.go();
            long alone = r.items().values().stream().filter("OK/1/N/N"::equals).count();
            check(o == QahomeRunner.Outcome.IMPORTED && alone == 8 && !String.valueOf(r.main().get("comment")).contains("were not run alone"),
                "a tester that is gone at every try: the failed cases ran alone: " + o + " " + r.items() + "\n" + r.log());
        } finally {
            r.stop();
        }
    }

    /**
     * The disks stay slow to the end, and the wait for a quiet one is longer than all the patience: it costs none, and the
     * failed cases run after it. A run alone at a slow disk is better than none.
     */
    private static void slowDisksToTheEnd() throws Exception {
        QahomeRunnerTest.Run r = run("msg-slow-end");
        try {
            r.timing.infraWaitMs = 6_000;
            r.timing.slowDiskWaitMs = 7_000;
            r.builder.disks = n -> new JSONObject[] {QahomeRunnerTest.disk(true, 900, ""), QahomeRunnerTest.disk(true, 700, "")};
            whole(r, r.go(), "slow disks to the end");
        } finally {
            r.stop();
        }
    }

    /** One of two testers is gone since the runner was started again: four faults on the other are not enough to give a case up. */
    private static void testersSeenBefore() throws Exception {
        QahomeRunnerTest.Run r = run("msg-seen");
        try {
            r.builder.plan.clear();
            r.builder.plan.add("pass_01");
            r.builder.plan.add("killer_01");
            dies(r, 8);     // plan, start, main, submit, request, two entries
            r.builder.deadTester = "10.0.0.2:8090";
            check(r.go() == QahomeRunner.Outcome.IMPORTED && String.valueOf(r.main().get("comment")).contains("8 system fault(s) on 1 tester(s)"),
                "a tester seen before the restart counts: " + r.main().get("comment"));
        } finally {
            r.stop();
        }
    }

    /** The runner starts again while no tester answers: it reads the results of its open request meanwhile. */
    private static void startWithoutTesters() throws Exception {
        QahomeRunnerTest.Run r = run("msg-no-testers");
        try {
            r.builder.caseMs = 30;
            dies(r, 6);     // plan, start, main, submit, request
            r.builder.testers = "error";
            boolean[] read = new boolean[1];
            later(() -> {
                read[0] = until(() -> r.log().contains("request req_1 (SUITE) ended done"));
                r.builder.testers = "ok";
            });
            whole(r, r.go(), "a start without testers");
            check(read[0], "a start without testers: the open request was followed: " + r.log());
        } finally {
            r.stop();
        }
    }

    /** The time for alone runs is up while the Builder does not answer: their request is cancelled as soon as it does. */
    private static void lateCancel() throws Exception {
        QahomeRunnerTest.Run r = run("msg-late-cancel");
        try {
            r.builder.aloneHangs = true;
            r.builder.removeAway = true;
            r.timing.aloneBudgetMs = 300;
            boolean[] ended = new boolean[1];
            later(() -> {
                until(() -> r.log().contains("[runner] cancelling req_"));
                r.builder.removeAway = false;
                ended[0] = until(() -> r.log().contains("(ALONE) ended cancelled"));
                r.builder.aloneHangs = false;
            });
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && until(() -> ended[0]) && r.items().get("flaky").equals("NOK/0/N/N"), "a cancel that got lost is repeated: " + o + " " + r.items() + "\n" + r.log());
        } finally {
            r.stop();
        }
    }

    /** Runs until the runner dies before its n-th event. */
    private static void dies(QahomeRunnerTest.Run r, int event) throws Exception {
        r.timing.crashBeforeEvent = event;
        try {
            r.go();
            check(false, "the runner was to die before event " + event);
        } catch (QahomeRunner.Crash c) {
            r.timing.crashBeforeEvent = 0;
        }
    }

    static Thread later(Runnable what) {
        Thread t = new Thread(what);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Whether it came true within half a minute. */
    private static boolean until(BooleanSupplier what) {
        return until(30_000, what);
    }

    /** Whether it came true within so many ms. */
    static boolean until(long ms, BooleanSupplier what) {
        for (long end = System.nanoTime() + ms * 1_000_000L; !what.getAsBoolean(); ) {
            if (System.nanoTime() >= end) return false;
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return true;
    }

    /** Requests the Builder still has when the run gives up without it: the next run of the controller cancels them. */
    private static void requestsLeftBehind() throws Exception {
        String[] all = {"a request", "a request whose answer got lost", "a request, when failed cases are given up too"};
        for (int i = 0; i < all.length; i++) {
            String what = "left behind: " + all[i];
            QahomeRunnerTest.Run r = run("msg-behind-" + i);
            File dir = r.cfg.runDir();
            try {
                r.timing.infraWaitMs = 3_000;
                r.builder.removeAway = true;
                if (i < 2) r.builder.hang.set(1);
                if (i == 0) r.builder.onAccept = () -> r.builder.away = true;
                if (i == 1) r.builder.loseAnswers.set(1_000);
                if (i == 2) r.builder.entries = e -> {
                    if (e.getString("test").contains("/flaky/")) {
                        int asked = r.builder.calls.get();
                        later(() -> r.builder.away = until(() -> r.builder.calls.get() > asked + 1));   // the runner has the failure
                        r.builder.caseMs = 60_000;   // and the next case runs still when it gives up
                    }
                    return e;
                };
                QahomeRunner.Outcome o = r.go();
                check(o == QahomeRunner.Outcome.NOTHING_TESTED && !new File(dir, "no_open_requests").exists(), what + " is remembered: " + o + "\n" + r.log());
                check("running".equals(r.builder.requests.get("req_1").state), what + " runs still");
                r.builder.away = false;
                r.builder.removeAway = false;
                r.builder.onAccept = null;
                r.builder.loseAnswers.set(0);
                r.builder.entries = null;
                r.builder.caseMs = 2;
                QahomeRunnerTest.Run next = run("msg-behind-next-" + i, "builder_url=" + r.builder.url, "state_dir=" + dir.getParent());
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
                lasting.db.refuse = null;
                whole(lasting, lasting.go(), "a row that could not be written, by hand later");
                check("".equals(lasting.main().get("comment")), "a row that could not be written, by hand later: the comment is not true any more: " + lasting.main().get("comment"));
            } finally {
                lasting.stop();
            }
        } finally {
            r.stop();
        }
    }

    /** The first failure of a case is refused, its final row is not: the next start writes it, and one that is refused for ever is said. */
    private static void refusedFirstFailure() throws Exception {
        for (int starts : new int[] {1, 3}) {
            String what = "a first failure refused " + (starts == 1 ? "once" : "for ever");
            QahomeRunnerTest.Run r = run("msg-first-" + starts);
            try {
                r.db.refuse = (sql, params) -> sql.startsWith("insert into shell_retry_log") && String.valueOf(params.values()).contains("/flaky.sh") ? "locked" : null;
                List<QahomeRunner.Outcome> all = new ArrayList<>();
                for (int i = 0; i < starts; i++) all.add(r.go());
                check(all.toString().equals(starts == 1 ? "[STOPPED]" : "[STOPPED, STOPPED, IMPORTED]") && r.items().equals(healthy(r)), what + ": " + all + " " + r.items());
                check(r.report().contains("write given up: failed run 1 of " + QahomeRunnerTest.path("flaky")), what + ": the report: " + r.report());
                check(starts == 1 || String.valueOf(r.main().get("comment")).startsWith("ACCOUNTING: write given up: failed run 1 of "), what + ": the comment: " + r.main().get("comment"));
                r.db.refuse = null;
                whole(r, r.go(), what + ", the next start");
                check(r.retryLog().toString().equals("[fail, fail, flaky]"), what + ", the next start: it is there: " + r.retryLog());
            } finally {
                r.stop();
            }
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
                later(() -> {
                    until(200, () -> false);
                    slow.db.set("verify_main", "num_new_fail", 1);
                });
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
                if (late.imports.get() < 4) throw new ConnectException("Connection refused");
                late.imported(id(url), 1);
                return "HTTP 200 [Success] Data Import Complete!";
            };
            QahomeRunner.Outcome o = late.go();
            check(o == QahomeRunner.Outcome.IMPORTED && late.imports.get() == 4 && !late.report().contains("Why:"), "QAHome restarts: called until it answers: " + o + " " + late.imports);
        } finally {
            late.stop();
        }
    }

    /** QAHome hangs before it writes its first row: it cannot refuse a second call then, and would import the run twice. */
    private static void importWithoutAnswer() throws Exception {
        for (String how : new String[] {"killed", "timeout", "gateway"}) {
            QahomeRunnerTest.Run r = run("msg-import-hangs-" + how);
            try {
                r.import_ = url -> {
                    later(() -> {
                        until(400, () -> false);
                        r.imported(id(url), 1);
                    });
                    if (how.equals("killed")) throw new QahomeRunner.Crash();
                    if (how.equals("timeout")) throw new SocketTimeoutException("Read timed out");
                    return "HTTP 504 <html>Gateway Time-out</html>";
                };
                boolean died = false;
                QahomeRunner.Outcome o = null;
                try {
                    o = r.go();
                } catch (QahomeRunner.Crash e) {
                    died = true;
                    o = r.go();
                }
                check(died == how.equals("killed") && o == QahomeRunner.Outcome.IMPORTED && r.imports.get() == 1 && r.db.table("verify_main").size() == 1,
                    "QAHome hangs, " + how + ": one call, one import: " + o + " " + r.imports + " " + r.db.table("verify_main") + "\n" + r.log());
                check(!r.report().contains("Accounting problem"), "QAHome hangs, " + how + ": nothing to say");
            } finally {
                r.stop();
            }
        }
        // the call was lost with QAHome: the next one comes when the time is over
        QahomeRunnerTest.Run lost = run("msg-import-lost");
        try {
            lost.timing.importUnknownMs = 1_500;
            long[] calls = new long[3];
            lost.import_ = url -> {
                int n = lost.imports.get();
                calls[n] = System.currentTimeMillis();
                if (n == 1) throw new IOException("Unexpected end of file from server");
                lost.imported(id(url), 1);
                return "HTTP 200 [Success] Data Import Complete!";
            };
            QahomeRunner.Outcome o = lost.go();
            check(o == QahomeRunner.Outcome.IMPORTED && lost.imports.get() == 2 && calls[2] - calls[1] >= 1_400, "a lost call: the next one waits: " + o + " " + (calls[2] - calls[1]));
        } finally {
            lost.stop();
        }
        // two imports all the same, as by somebody's hand at the same moment
        QahomeRunnerTest.Run twice = run("msg-import-twice");
        try {
            twice.import_ = url -> {
                twice.imported(id(url), 1);
                twice.imported(id(url), 1);
                return "HTTP 200 [Success] Data Import Complete!";
            };
            QahomeRunner.Outcome o = twice.go();
            check(o == QahomeRunner.Outcome.IMPORTED && twice.report().contains("\nAccounting problem: QAHome has imported this run 2 times"), "two imports: the report says so: " + o + "\n" + twice.report());
        } finally {
            twice.stop();
        }
    }

    /** The call as it goes over the wire: one, whatever becomes of the connection. */
    private static void sentOnce() throws Exception {
        String ok = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n\n[Success] Data Import Complete! \uc644\ub8cc";
        String[][] kinds = {
            // what QAHome sends before it closes the connection, what the runner makes of it
            {"", "the connection ended without an answer"},
            {"HTTP/1.1 200 OK\r\nContent-Type", "the connection ended without an answer: HTTP/1.1 200 OK Content-Type"},
            {ok, "HTTP 200 \n[Success] Data Import Complete! \uc644\ub8cc"},
            {"HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n", "HTTP 500 "},
            {"HTTP/1.0 404 \r\n\r\nnot here", "HTTP 404 not here"},
        };
        for (String[] kind : kinds) {
            try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                List<String> calls = Collections.synchronizedList(new ArrayList<>());
                later(() -> {
                    try {
                        while (true) {
                            try (Socket s = server.accept()) {
                                byte[] b = new byte[2_000];
                                calls.add(new String(b, 0, s.getInputStream().read(b), StandardCharsets.US_ASCII));
                                s.getOutputStream().write(kind[0].getBytes(StandardCharsets.UTF_8));
                            }
                        }
                    } catch (IOException e) {
                        // the test is over
                    }
                });
                String got;
                try {
                    got = QahomeRunner.httpGet("http://127.0.0.1:" + server.getLocalPort() + "/qaresult/shellImportAction.nhn?main_id=7");
                } catch (IOException e) {
                    got = e.getMessage();
                }
                until(200, () -> calls.size() > 1);
                check(got.equals(kind[1]) && calls.size() == 1 && calls.get(0).startsWith("GET /qaresult/shellImportAction.nhn?main_id=7 HTTP/1.0\r\nHost: 127.0.0.1:"),
                    "one call for the answer " + kind[0] + ": " + got + " " + calls);
            }
        }
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        boolean refused = false;
        try {
            QahomeRunner.httpGet("http://127.0.0.1:" + port + "/");
        } catch (ConnectException e) {
            refused = true;
        }
        check(refused, "nobody at QAHome's address: that call is over");
    }

    private static int id(String url) {
        return Integer.parseInt(url.replaceAll(".*main_id=", ""));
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

    /**
     * One tester hides core files, the other is left out. The runner dies when every case has its end, and the next start finds no
     * tester: its comment and its report say both all the same.
     */
    private static void warningKept() throws Exception {
        String warning = "tester 10.0.0.1:8090: core files are not found there (kernel.core_pattern)";
        QahomeRunnerTest.Run r = run("msg-warning");
        int last = 0;
        try {
            r.builder.coresHidden = true;
            r.builder.deadTester = "10.0.0.2:8090";
            r.timing.testerWaitMs = 1;
            check(r.go() == QahomeRunner.Outcome.IMPORTED && String.valueOf(r.main().get("comment")).contains(warning), "a tester that hides cores: the comment: " + r.main().get("comment"));
            List<String> events = Files.readAllLines(new File(r.cfg.runDir(), "run.jsonl").toPath());
            for (int i = 0; i < events.size(); i++) if (events.get(i).contains("\"e\":\"ended\"")) last = i + 1;
        } finally {
            r.stop();
        }
        QahomeRunnerTest.Run again = run("msg-warning-2");
        try {
            again.builder.coresHidden = true;
            again.builder.deadTester = "10.0.0.2:8090";
            again.timing.testerWaitMs = 1;
            dies(again, last);
            again.builder.testers = "error";
            check(again.go() == QahomeRunner.Outcome.IMPORTED && String.valueOf(again.main().get("comment")).contains(warning)
                && again.report().contains("\nTester 10.0.0.1:8090: core files are not found there") && again.report().contains("\nLeft out 10.0.0.2:8090: does not answer"),
                "testers that hide cores or are left out, after a restart: " + again.main().get("comment") + "\n" + again.report());
        } finally {
            again.stop();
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
        QahomeRunnerTest.Run back = run("msg-back");
        try {
            back.timing.packageWaitMs = 300;
            long since = System.currentTimeMillis();
            AtomicInteger here = new AtomicInteger();
            back.builder.packageCodes = () -> System.currentTimeMillis() - since < 500 ? 503 : here.incrementAndGet() == 1 ? 404 : 200;
            whole(back, back.go(), "a store that says once, while it comes back, that it has nothing");
            check(here.get() == 2, "a store that comes back: asked once more: " + here);
        } finally {
            back.stop();
        }
        QahomeRunnerTest.Run unreadable = run("msg-why-ledger");
        try {
            Files.createDirectories(new File(unreadable.cfg.runDir(), "run.jsonl").toPath());
            boolean thrown = false;
            try {
                unreadable.go();
            } catch (IOException e) {
                thrown = true;
            }
            check(thrown && unreadable.report().contains("\nOutcome: FAILED (exit 5)\nWhy: java"), "a ledger that cannot be opened: the report says so: " + unreadable.report());
        } finally {
            unreadable.stop();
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
                    : "Not imported by the runner: only 2 of 6 cases could be tested, less than import_min_percent (50)\n4 case(s) could not be tested"), "too few, " + percent + ": the comment: " + comment);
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
