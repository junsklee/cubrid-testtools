import com.navercorp.cubridqa.builder.qahome.CaseRow;
import com.navercorp.cubridqa.builder.qahome.QahomeDatabase;
import com.navercorp.cubridqa.builder.qahome.QahomeWriter;
import com.navercorp.cubridqa.builder.qahome.ResultText;
import com.navercorp.cubridqa.shell.main.Context;
import com.navercorp.cubridqa.shell.result.FeedbackDB;

import java.io.File;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Gives the same results to CTP's own FeedbackDB and to QahomeWriter, on the same starting state, and
 * compares every column of every table they write. Only ids and times may differ.
 */
public final class WriterVsCtp {

    private static final String CUR = "11.5.0.3001-bbbbbbb";
    private static final String CATEGORY = "shell";
    private static final String ENV = "EnvId=t1[qa@192.0.2.10:22]";
    private static final String ROOT = "cubrid-testcases-private-ex/shell/_06_issues/";
    private static final List<String> TIMES = Arrays.asList("start_time", "end_time", "last_pass_end_time");

    /** One finished run of a case. */
    private static final class Result {
        final String name;
        final String result;
        final String console;
        final boolean timedOut;
        final int retry;
        /** Whether CTP runs the case once more. */
        final boolean again;
        final Date when = new Date();

        Result(String name, String result, String console, boolean timedOut, int retry, boolean again) {
            this.name = name;
            this.result = result;
            this.console = console;
            this.timedOut = timedOut;
            this.retry = retry;
            this.again = again;
        }

        String file() {
            return ROOT + name + "/cases/" + name + ".sh";
        }
    }

    public static void main(String[] args) throws Exception {
        File ctpHome = new File(System.getProperty("ctp.home"));
        String conf = System.getProperty("ctp.conf");
        String msgId = System.getenv("MSG_ID");
        List<Result> results = results();
        List<String> macro = Arrays.asList(ROOT + "m1/cases/m1.sh", ROOT + "m2/cases/m2.sh");
        List<String> list = Arrays.asList(ROOT + "l1/cases/l1.sh");
        int toRun = 0;
        for (Result r : results) {
            toRun += r.again ? 0 : 1;
        }
        toRun += 1;     // one case without a result, so the rate is not 100

        int bad = 0;
        for (boolean known : new boolean[] {true, false}) {
            // once with the build in cubrid_build, once without (no last passed run then)
            reset(known);
            Context context = new Context(conf);
            context.setTestBuild(CUR);
            context.setVersion("64bits");
            context.setTestCategory(CATEGORY);
            FeedbackDB ctp = new FeedbackDB(context);
            ctp.onTaskStartEvent("http://example/CUBRID.sh");
            ctp.setTotalTestCase(toRun, macro.size(), list.size());
            for (String c : macro) {
                ctp.onTestCaseStopEvent(c, false, -1, "", "", false, false, "1", 0);
            }
            for (String c : list) {
                ctp.onTestCaseStopEvent(c, false, -1, "", "", false, false, "2", 0);
            }
            int n = 0;
            for (Result r : results) {
                Ctp t = new Ctp(r);
                if (r.again) {
                    ctp.onTestCaseStopEventForRetry(r.file(), t.passed, 1000 + n, t.resultCont, ENV, r.timedOut,
                            t.core, "0", r.retry);
                } else {
                    ctp.onTestCaseStopEvent(r.file(), t.passed, 1000 + n, t.resultCont, t.lastPass, ENV, r.timedOut,
                            t.core, "0", r.retry);
                }
                n++;
            }
            Map<String, List<Map<String, Object>>> theirs = dump(ctp.getTestId());

            reset(known);
            QahomeDatabase db = QahomeDatabase.of(ctpHome, context.getProperties());
            QahomeWriter w = new QahomeWriter(db, new QahomeWriter.Run(CUR, CATEGORY, "linux", "64bits", msgId,
                    System.currentTimeMillis()));
            w.create(toRun, macro, list);
            n = 0;
            for (Result r : results) {
                ResultText text = new ResultText(r.file(), r.result, r.console, r.timedOut, r.when);
                CaseRow row = CaseRow.ran(r.file(), ENV, 1000 + n, text, r.timedOut, r.retry, System.currentTimeMillis());
                if (r.again) {
                    w.recordFirstFailure(row);
                } else {
                    w.record(row, true);
                }
                n++;
            }
            Map<String, List<Map<String, Object>>> ours = dump(w.mainId());
            QahomeWriter.Counts counts = w.count();
            if (!counts.consistent() || counts.planned != toRun || counts.skipped != 3) {
                System.out.println("DIFFERENT count(): " + counts);
                bad++;
            }
            bad += compare(theirs, ours, known);
        }
        System.out.println(bad == 0 ? "EQUAL" : "DIFFERENT: " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    /** What CTP's Test.runAll makes of a result: a copy of its loop, not of ResultText. */
    private static final class Ctp {
        boolean passed = true;
        boolean core;
        final String resultCont;
        final String lastPass;

        Ctp(Result r) {
            List<String> items = new ArrayList<>();
            if (r.timedOut) {
                items.add(" : NOK timeout");
            }
            String result = r.result.trim();
            if (result.trim().equals("")) {
                items.add(" : NOK blank result - " + r.when + " - " + ROOT + r.name + "/cases\\" + r.name + ".result");
            }
            if (result.trim().equals("")) {
                items.add(" : NOK blank result");
            }
            for (String item : result.split("\n")) {
                if (!item.trim().equals("")) {
                    items.add(item);
                }
            }
            String console = r.console.trim();
            StringBuffer sb = new StringBuffer();
            for (String item : items) {
                if (passed && item.indexOf("NOK") != -1) {
                    passed = false;
                }
                if (!core && (item.indexOf("NOK found core file") != -1 || item.indexOf("NOK found fatal error") != -1)) {
                    core = true;
                }
                sb.append(item).append("\n");
            }
            String header = "============================= CONSOLE OUTPUT =============================\n";
            if (!passed) {
                sb.append(header).append(console);
            }
            resultCont = sb.toString();
            lastPass = !passed || console.length() == 0 ? resultCont : resultCont + header + console;
        }
    }

    private static List<Result> results() {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 9000; i++) {
            big.append("line ").append(i).append(" \uD55C\uAE00 of a long output\n");
        }
        String korean = "\uD55C\uAE00 \uBA54\uC2DC\uC9C0 '\uC778\uC6A9' \"q\" \\ back\\slash \uD83D\uDE00 end";
        StringBuilder odd = new StringBuilder("tab\there\rcarriage \u0001\u0007\u001b[31mred\u001b[0m \uFFFD ");
        List<Result> l = new ArrayList<>();
        l.add(new Result("pass_first", "pass_first-1 : OK\n", "+ echo ok\nok\n", false, 0, false));
        l.add(new Result("pass_older", "pass_older-1 : OK\npass_older-2 : OK\n\n", "console " + korean, false, 0, false));
        l.add(new Result("pass_newer", "pass_newer-1 : OK", "x", false, 0, false));
        l.add(new Result("pass_same", "pass_same-1 : OK", "", false, 0, false));
        l.add(new Result("pass_blankwid", "pass_blankwid-1 : OK", "x\n\n", false, 0, false));
        l.add(new Result("pass_big", "pass_big-1 : OK", big.toString(), false, 0, false));
        l.add(new Result("fail_none", "\n\nfail_none-1 : NOK\n  \nfail_none-2 : OK\n", "+ false\n", false, 0, false));
        l.add(new Result("fail_older", "fail_older-1 : NOK " + korean, odd + "\n", false, 0, false));
        l.add(new Result("fail_newer", "fail_newer-1 : NOK", "", false, 0, false));
        l.add(new Result("fail_same", "fail_same-1 : NOK\r\nsecond : OK\r\n", "y\r\nz\r\n", false, 0, false));
        l.add(new Result("fail_big", "fail_big-1 : NOK", big.toString(), false, 0, false));
        l.add(new Result("core", "core-1 : OK\n : NOK found core file on host 192.0.2.10(core.1234)\n", "c", false, 0, false));
        l.add(new Result("fatal", " : NOK found fatal error on host 192.0.2.10(/x/y)\n", "c", false, 0, false));
        l.add(new Result("timeout", "timeout-1 : OK\n", "partial", true, 0, false));
        l.add(new Result("timeout_blank", "\n", "", true, 0, false));
        l.add(new Result("blank", "\n", "nothing written", false, 0, false));
        l.add(new Result("again_pass", "again_pass-1 : NOK", "first", false, 0, true));
        l.add(new Result("again_pass", "again_pass-1 : OK", "second", false, 1, false));
        l.add(new Result("again_fail", "again_fail-1 : NOK", big + "first", false, 0, true));
        l.add(new Result("again_fail", "again_fail-1 : NOK", "second", false, 1, false));
        return l;
    }

    private static void reset(boolean known) throws Exception {
        Db.run("delete from shell_last_pass_snapshot", "delete from shell_last_pass", "delete from shell_items",
                "delete from shell_retry_log", "delete from shell_main", "delete from cubrid_build");
        for (String b : new String[] {"11.5.0.3000-aaaaaaa", CUR, "11.5.0.3002-ccccccc"}) {
            if (known || !b.equals(CUR)) {
                Db.run("insert into cubrid_build(build_id, version_id, build_type, got_time) values('" + b
                        + "', 'RB-11.5.0', 'general', sysdatetime)");
            }
        }
        for (String s : new String[] {"pass", "fail"}) {
            lastPass(s + "_older", "11.5.0.3000-aaaaaaa", "011005000003000_11.5.0.3000-aaaaaaa");
            lastPass(s + "_same", CUR, "011005000003001_" + CUR);
            lastPass(s + "_newer", "11.5.0.3002-ccccccc", "011005000003002_11.5.0.3002-ccccccc");
        }
        lastPass("pass_blankwid", "x", "");
    }

    private static void lastPass(String name, String build, String wid) throws Exception {
        Db.run("insert into shell_last_pass(category, version_id, case_file, build_id, build_wid, main_id, result_cont, end_time) values('"
                + CATEGORY + "', 'RB-11.5.0', '" + ROOT + name + "/cases/" + name + ".sh', '" + build + "', '" + wid
                + "', 7, 'text of the last passed run', datetime'2026-12-01 01:02:03.004')");
    }

    private static Map<String, List<Map<String, Object>>> dump(int mainId) throws Exception {
        Map<String, List<Map<String, Object>>> all = new LinkedHashMap<>();
        all.put("shell_main", Db.rows("select shell_main.*, elapse_time - (end_time - start_time) as elapse_error from shell_main"));
        all.put("shell_items", Db.rows("select * from shell_items order by item_id"));
        all.put("shell_retry_log", Db.rows("select * from shell_retry_log order by item_id"));
        all.put("shell_last_pass", Db.rows("select * from shell_last_pass order by category, version_id, case_file"));
        all.put("shell_last_pass_snapshot", Db.rows("select s.*, i.case_file as of_case from shell_last_pass_snapshot s, shell_items i where i.item_id = s.item_id order by 1"));
        for (List<Map<String, Object>> rows : all.values()) {
            for (Map<String, Object> row : rows) {
                row.computeIfPresent("main_id", (k, v) -> v.equals(mainId) ? "this run" : v);
                row.remove("item_id");
                for (String t : TIMES) {
                    row.computeIfPresent(t, (k, v) -> ((Timestamp) v).getTime() > System.currentTimeMillis() - 300_000 ? "now" : v);
                }
                if (row.containsKey("elapse_error")) {
                    row.remove("elapse_time");
                }
            }
        }
        return all;
    }

    private static int compare(Map<String, List<Map<String, Object>>> theirs, Map<String, List<Map<String, Object>>> ours,
                               boolean known) {
        int bad = 0;
        for (String table : theirs.keySet()) {
            List<Map<String, Object>> a = theirs.get(table);
            List<Map<String, Object>> b = ours.get(table);
            System.out.println((known ? "build known:   " : "build unknown: ") + table + ": " + a.size() + " rows of CTP, "
                    + b.size() + " of the writer, columns " + (a.isEmpty() ? "-" : a.get(0).size()));
            if (a.size() != b.size()) {
                bad++;
                continue;
            }
            for (int i = 0; i < a.size(); i++) {
                for (String col : a.get(i).keySet()) {
                    Object x = a.get(i).get(col);
                    Object y = b.get(i).get(col);
                    if (x == null ? y != null : !x.equals(y)) {
                        bad++;
                        System.out.println("DIFFERENT " + table + " row " + i + " " + col + ": CTP " + Db.brief(x)
                                + ", writer " + Db.brief(y));
                    }
                }
            }
        }
        return bad;
    }
}
