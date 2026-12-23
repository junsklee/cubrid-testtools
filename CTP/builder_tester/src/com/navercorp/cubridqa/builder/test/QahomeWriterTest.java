package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.CaseRow;
import com.navercorp.cubridqa.builder.qahome.QahomeWriter;
import com.navercorp.cubridqa.builder.qahome.ResultText;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * QahomeWriter against tables in memory: which rows it writes, and that nothing is lost or written twice
 * wherever the connection breaks. That the rows are CTP's to the character is checked against CTP itself on
 * a real database, see qahome/tests/check_writer.sh.
 */
public class QahomeWriterTest {

    private static final String BUILD = "11.5.0.3390-d0cfb4d";
    private static final long START = 1_766_000_000_000L;
    private static int passed;

    public static void main(String[] args) throws Exception {
        System.out.println("=== QahomeWriterTest ===\n");
        rowsOfARun();
        lastPassedRun();
        noLastPassForAnUnknownBuild();
        repeatedCallsWriteOnce();
        everyBreakKeepsTheRunWhole();
        resumedRunGoesOn();
        longNamesInTheRetryLog();
        System.out.println("\n=== QahomeWriterTest: " + passed + " checks passed ===");
    }

    private static FakeQahomeDb database() {
        FakeQahomeDb db = new FakeQahomeDb();
        db.insert("cubrid_build", "build_id", BUILD, "build_type", "general", "version_id", "11.5.0",
                "build_wid", "0011.0005.0000.3390");
        return db;
    }

    private static QahomeWriter writer(FakeQahomeDb db) {
        return new QahomeWriter(db, new QahomeWriter.Run(BUILD, "shell", "Linux", "64bits", "msg-1", START));
    }

    private static String path(String name) {
        return "cubrid-testcases-private-ex/shell/_01/" + name + "/cases/" + name + ".sh";
    }

    private static CaseRow row(String name, String result, int retry) {
        return CaseRow.ran(path(name), "EnvId=t1", 1_500, new ResultText(path(name), result, "console", false,
                new Date(START)), false, retry, START + 60_000);
    }

    private static void rowsOfARun() throws Exception {
        FakeQahomeDb db = database();
        QahomeWriter w = writer(db);
        w.create(3, Arrays.asList(path("m1"), path("m2")), Collections.singletonList(path("x1")));
        Map<String, Object> main = db.table("shell_main").get(0);
        check(eq(main, "total_scenario", 6, "executed_scenario", 3, "skipped_macro", 2, "skipped_temp", 1),
                "totals: all, to run, skipped by macro, skipped by list");
        List<Map<String, Object>> items = db.table("shell_items");
        check(items.size() == 3 && eq(items.get(0), "is_skipped", "1", "test_result", "")
                && eq(items.get(2), "is_skipped", "2", "case_file", path("x1")), "skipped cases have rows from the start");

        w.record(row("a", "a : OK", 0), true);
        main = db.table("shell_main").get(0);
        check(eq(main, "success_num", 1, "fail_num", 0, "test_error", "N", "elapse_time", 60_000L)
                && (Float) main.get("success_rate") == 100f, "counters move with each case");
        w.recordFirstFailure(row("b", "b : NOK", 0));
        check(db.table("shell_items").size() == 4 && db.table("shell_retry_log").size() == 1,
                "a first failure goes to the retry log only");
        w.record(row("b", "b : OK", 1), true);
        w.record(row("c", "c : NOK found core file", 0), true);
        main = db.table("shell_main").get(0);
        check(eq(main, "success_num", 2, "fail_num", 1, "test_error", "Y") && (Float) main.get("test_rate") == 100f,
                "a crash marks the run");
        check(eq(db.table("shell_items").get(4), "retry_count", 1, "test_result", "OK"), "the second run's row says so");
        QahomeWriter.Counts counts = w.count();
        check(counts.passed == 2 && counts.failed == 1 && counts.skipped == 3 && counts.consistent(),
                "counted in the database: " + counts);
        w.comment("one case not tested");
        check(eq(db.table("shell_main").get(0), "comment", "one case not tested"), "comment");
    }

    private static void lastPassedRun() throws Exception {
        FakeQahomeDb db = database();
        for (String[] r : new String[][] {{"old", "0011.0005.0000.3389"}, {"same", "0011.0005.0000.3390"},
                {"newer", "0011.0005.0000.3391"}, {"failing", "0011.0005.0000.3380"}}) {
            db.insert("shell_last_pass", "category", "shell", "version_id", "11.5.0", "case_file", path(r[0]),
                    "build_id", r[0].equals("same") ? BUILD : "11.5.0.x", "build_wid", r[1], "main_id", 7,
                    "result_cont", "before", "end_time", new java.sql.Timestamp(1));
        }
        QahomeWriter w = writer(db);
        w.create(5, Collections.<String>emptyList(), Collections.<String>emptyList());
        for (String n : new String[] {"old", "same", "newer", "first"}) {
            w.record(row(n, n + " : OK", 0), true);
        }
        w.record(row("failing", "f : NOK", 0), true);
        List<Map<String, Object>> last = db.table("shell_last_pass");
        check(eq(last.get(0), "build_id", BUILD, "main_id", w.mainId()), "a passed case replaces an older build's text");
        check(eq(last.get(1), "main_id", w.mainId()), "and the same build's");
        check(eq(last.get(2), "main_id", 7, "result_cont", "before"), "never a newer build's");
        check(last.size() == 5 && eq(last.get(4), "case_file", path("first")), "a case without one gets one");
        List<Map<String, Object>> snap = db.table("shell_last_pass_snapshot");
        check(snap.size() == 1 && eq(snap.get(0), "last_pass_build_id", "11.5.0.x", "last_pass_result_cont", "before"),
                "a failed case keeps the last passed run as it was");
        check(eq(last.get(3), "result_cont", "before"), "and does not change it");
    }

    private static void noLastPassForAnUnknownBuild() throws Exception {
        FakeQahomeDb db = new FakeQahomeDb();
        QahomeWriter w = writer(db);
        w.create(1, Collections.<String>emptyList(), Collections.<String>emptyList());
        w.record(row("a", "a : OK", 0), true);
        check(db.table("shell_items").size() == 1 && db.table("shell_last_pass").isEmpty(),
                "a build QAHome does not know has rows but no last passed run");
    }

    private static void repeatedCallsWriteOnce() throws Exception {
        FakeQahomeDb db = database();
        QahomeWriter w = writer(db);
        int id = w.create(1, Collections.<String>emptyList(), Collections.<String>emptyList());
        check(w.create(1, Collections.<String>emptyList(), Collections.<String>emptyList()) == id
                && writer(db).create(1, Collections.<String>emptyList(), Collections.<String>emptyList()) == id
                && db.table("shell_main").size() == 1, "creating a run again finds it");
        for (int i = 0; i < 2; i++) {
            w.recordFirstFailure(row("a", "a : NOK", 0));
            w.record(row("a", "a : NOK", 1), true);
        }
        check(db.table("shell_items").size() == 1 && db.table("shell_retry_log").size() == 1
                && db.table("shell_last_pass_snapshot").isEmpty(), "recording again changes nothing");
        w.record(row("a", "a : OK", 1), true);
        check(eq(db.table("shell_items").get(0), "test_result", "NOK"), "the first final result stays");
    }

    /** Breaks the connection at every single step, before and after it takes effect, and repeats the call. */
    private static void everyBreakKeepsTheRunWhole() throws Exception {
        String expected = null;
        int step = 0;
        int breaks = 0;
        while (true) {
            for (boolean after : new boolean[] {false, true}) {
                FakeQahomeDb db = database();
                db.insert("shell_last_pass", "category", "shell", "version_id", "11.5.0", "case_file", path("c"),
                        "build_id", "11.5.0.x", "build_wid", "0011.0005.0000.3380", "main_id", 7, "result_cont",
                        "before", "end_time", new java.sql.Timestamp(1));
                QahomeWriter w = writer(db);
                db.breakAt(step, after);
                again(() -> w.create(3, Collections.singletonList(path("m")), Collections.<String>emptyList()));
                again(() -> w.record(row("a", "a : OK", 0), true));
                again(() -> w.recordFirstFailure(row("b", "b : NOK", 0)));
                again(() -> w.record(row("b", "b : OK", 1), true));
                again(() -> w.record(row("c", "c : NOK found core file", 0), true));
                if (step == 0) {
                    expected = picture(db);
                } else if (step > db.steps()) {
                    check(breaks > 40, breaks + " breaks, each with all rows once and right counters");
                    return;
                }
                String got = picture(db);
                if (!got.equals(expected) || !w.count().consistent()) {
                    throw new AssertionError("FAIL: break at step " + step + (after ? " after" : " before")
                            + " its effect\nexpected: " + expected + "\ngot:      " + got);
                }
                breaks++;
            }
            step++;
        }
    }

    private interface Call {
        void run() throws SQLException;
    }

    private static void again(Call call) throws SQLException {
        for (int i = 0; ; i++) {
            try {
                call.run();
                return;
            } catch (SQLException e) {
                if (i == 3) {
                    throw e;
                }
            }
        }
    }

    /** All rows without the ids, which differ when an insert was rolled back. */
    private static String picture(FakeQahomeDb db) {
        StringBuilder sb = new StringBuilder();
        for (String t : new String[] {"shell_main", "shell_items", "shell_retry_log", "shell_last_pass",
                "shell_last_pass_snapshot"}) {
            for (Map<String, Object> row : db.table(t)) {
                row.remove("main_id");
                row.remove("item_id");
                row.remove("last_pass_main_id");
                if (!"0".equals(row.get("is_skipped"))) {
                    row.remove(t.equals("shell_items") ? "end_time" : "");
                }
                sb.append(t).append(row).append('\n');
            }
        }
        return sb.toString();
    }

    private static void resumedRunGoesOn() throws Exception {
        FakeQahomeDb db = database();
        QahomeWriter first = writer(db);
        first.create(3, Collections.<String>emptyList(), Collections.<String>emptyList());
        first.record(row("a", "a : NOK found fatal error", 0), true);
        QahomeWriter second = writer(db);
        second.resume(first.mainId());
        check(second.recorded().equals(Collections.singleton(path("a"))), "a new writer knows the finished cases");
        second.record(row("a", "a : OK", 0), true);
        second.record(row("b", "b : OK", 0), true);
        check(eq(db.table("shell_main").get(0), "success_num", 1, "fail_num", 1, "test_error", "Y"),
                "and counts on from them, the crash included");
        QahomeWriter none = writer(db);
        none.resume(999);
        try {
            none.record(row("b", "b : OK", 0), true);
            throw new AssertionError("FAIL: a run that does not exist must be refused");
        } catch (SQLException e) {
            check(e.getMessage().contains("999"), "a run that is not there is an error: " + e.getMessage());
        }
    }

    /** shell_retry_log.case_file holds 200 characters and CUBRID cuts without a word. */
    private static void longNamesInTheRetryLog() throws Exception {
        StringBuilder sb = new StringBuilder("long");
        while (path(sb.toString()).length() < 206) {
            sb.append('x');
        }
        String name = sb.toString();
        FakeQahomeDb db = database();
        QahomeWriter w = writer(db);
        w.create(1, Collections.<String>emptyList(), Collections.<String>emptyList());
        db.insert("shell_retry_log", "main_id", w.mainId(), "case_file", path(name).substring(0, 200));
        w.recordFirstFailure(row(name, "a : NOK", 0));
        check(db.table("shell_retry_log").size() == 1, "a cut name is recognised as the same case");
    }

    private static boolean eq(Map<String, Object> row, Object... columnsAndValues) {
        for (int i = 0; i < columnsAndValues.length; i += 2) {
            Object value = row.get(columnsAndValues[i]);
            if (!columnsAndValues[i + 1].equals(value)) {
                System.out.println("  " + columnsAndValues[i] + " is " + value + ", expected " + columnsAndValues[i + 1]);
                return false;
            }
        }
        return true;
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAIL: " + what);
        }
        passed++;
        System.out.println("  ok: " + what);
    }
}
