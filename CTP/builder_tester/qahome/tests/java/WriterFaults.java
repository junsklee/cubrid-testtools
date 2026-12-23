import com.navercorp.cubridqa.builder.qahome.CaseRow;
import com.navercorp.cubridqa.builder.qahome.QahomeDatabase;
import com.navercorp.cubridqa.builder.qahome.QahomeWriter;
import com.navercorp.cubridqa.builder.qahome.ResultText;
import com.navercorp.cubridqa.builder.qahome.WriteQueue;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Breaks the connection at every single step of writing a run, before and after the step took effect, and
 * looks whether the rows are still the ones an undisturbed run writes. Then locks: a transaction the server still has
 * after its connection was lost, and a row that somebody else holds.
 */
public final class WriterFaults {

    private static final String BUILD = "11.5.0.3001-bbbbbbb";
    private static final String ROOT = "cubrid-testcases-private-ex/shell/x/";

    /** Counts steps (statements and commits) and breaks one of them. */
    private static final class Breaker implements QahomeWriter.Connections {
        final QahomeWriter.Connections real;
        final AtomicInteger step = new AtomicInteger();
        final int breakAt;
        /** Whether the step takes effect before the connection breaks: a lost answer. */
        final boolean after;
        String broken = "";

        Breaker(QahomeWriter.Connections real, int breakAt, boolean after) {
            this.real = real;
            this.breakAt = breakAt;
            this.after = after;
        }

        @Override
        public Connection open() throws SQLException {
            Connection c = real.open();
            boolean[] dead = {false};
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (p, m, a) -> {
                if (m.getName().equals("prepareStatement")) {
                    PreparedStatement st = (PreparedStatement) call(c, m, a);
                    String sql = (String) a[0];
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PreparedStatement.class},
                            (p2, m2, a2) -> m2.getName().startsWith("execute") ? step(c, dead, sql, st, m2, a2) : call(st, m2, a2));
                }
                return m.getName().equals("commit") ? step(c, dead, "commit", c, m, a) : call(c, m, a);
            });
        }

        private Object step(Connection c, boolean[] dead, String what, Object target, java.lang.reflect.Method m, Object[] a)
                throws Throwable {
            if (dead[0]) {
                throw new SQLException("broken before");
            }
            if (step.incrementAndGet() != breakAt) {
                return call(target, m, a);
            }
            broken = what.replaceFirst("(?s)^(\\S+ \\S+ \\S+).*", "$1");
            if (after) {
                call(target, m, a);
            }
            dead[0] = true;
            c.close();          // the server rolls back what was not committed
            throw new SQLException("connection lost (test)");
        }

        private static Object call(Object target, java.lang.reflect.Method m, Object[] a) throws Throwable {
            try {
                return m.invoke(target, a);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        QahomeDatabase db = new QahomeDatabase(new File(System.getProperty("ctp.home"), "common/lib/cubrid_jdbc.jar"),
                Db.URL + "?charset=utf-8", "dba", "");
        Breaker none = new Breaker(db, 0, false);
        String expected = writeRun(none);
        int steps = none.step.get();
        System.out.println("an undisturbed run has " + steps + " steps");
        int bad = 0;
        for (boolean after : new boolean[] {false, true}) {
            for (int i = 1; i <= steps; i++) {
                Breaker b = new Breaker(db, i, after);
                String got = writeRun(b);
                if (!got.equals(expected)) {
                    bad++;
                    System.out.println("DIFFERENT when step " + i + " (" + b.broken + ") breaks " + (after ? "after" : "before")
                            + " it took effect:\n" + got + "\nexpected\n" + expected);
                }
            }
        }
        bad += refusedValue(db);
        bad += locks();
        System.out.println(bad == 0 ? "EQUAL for all " + 2 * steps + " breaks" : "DIFFERENT: " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    private static CaseRow row(String name, String result, int retry) {
        ResultText t = new ResultText(ROOT + name + "/cases/" + name + ".sh", result, "console", false, new Date(0));
        return CaseRow.ran(ROOT + name + "/cases/" + name + ".sh", "EnvId=t[u@h:22]", 5, t, false, retry, 1_790_000_000_000L);
    }

    private static void reset() throws Exception {
        Db.run("delete from shell_last_pass_snapshot", "delete from shell_last_pass", "delete from shell_items",
                "delete from shell_retry_log", "delete from shell_main", "delete from cubrid_build",
                "insert into cubrid_build(build_id, version_id, build_type, got_time) values('" + BUILD
                        + "', 'RB-11.5.0', 'general', sysdatetime)");
        for (String c : new String[] {"b", "d"}) {
            Db.run("insert into shell_last_pass(category, version_id, case_file, build_id, build_wid, main_id, result_cont, end_time) values('shell', 'RB-11.5.0', '"
                    + ROOT + c + "/cases/" + c + ".sh', '11.5.0.3000-a', '011005000003000_11.5.0.3000-a', 7, 'old', datetime'2026-12-01 01:02:03.004')");
        }
    }

    /** Writes a small run through a WriteQueue and returns what the tables then hold. */
    private static String writeRun(Breaker b) throws Exception {
        reset();
        QahomeWriter w = new QahomeWriter(b, new QahomeWriter.Run(BUILD, "shell", "linux", "64bits", "fault-test", 1_789_999_000_000L));
        try (WriteQueue q = new WriteQueue(b.real::open, 1)) {
            q.add("create", (n, e) -> w.create(5, Arrays.asList(ROOT + "m/cases/m.sh"), Arrays.asList(ROOT + "l/cases/l.sh")));
            add(q, w, row("a", "a-1 : OK", 0));
            add(q, w, row("b", "b-1 : OK", 0));
            CaseRow first = row("c", "c-1 : NOK", 0);
            q.add("first c", (n, e) -> w.recordFirstFailure(first));
            add(q, w, row("d", "d-1 : NOK\n : NOK found core file x", 0));
            add(q, w, row("c", "c-1 : OK", 1));
            q.add("comment", (n, e) -> w.comment("one case is missing"));
            if (!q.drain(20_000) || !q.failed().isEmpty()) {
                return "not written: " + q.trouble() + " " + q.failed();
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String sql : new String[] {
                "select test_build, category, start_time, end_time, elapse_time, total_scenario, executed_scenario, success_num, fail_num, test_rate, success_rate, comment, test_error, skipped_macro, skipped_temp, msg_id from shell_main",
                "select case_file, env_node, elapse_time, test_result, has_core, result_cont, is_skipped, retry_count from shell_items order by item_id",
                "select case_file, test_result, retry_count from shell_retry_log order by item_id",
                "select case_file, build_id, result_cont, end_time from shell_last_pass order by case_file",
                "select i.case_file, s.last_pass_build_id, s.last_pass_result_cont from shell_last_pass_snapshot s, shell_items i where i.item_id=s.item_id"}) {
            for (Map<String, Object> r : Db.rows(sql)) {
                sb.append(r.values()).append('\n');
            }
        }
        return sb.toString();
    }

    private static void add(WriteQueue q, QahomeWriter w, CaseRow row) {
        q.add(row.caseFile(), (n, e) -> w.record(row, true));
    }

    /** A write the database refuses must not hold up the others, and must be named in the end. */
    private static int refusedValue(QahomeDatabase db) throws Exception {
        reset();
        QahomeWriter w = new QahomeWriter(db, new QahomeWriter.Run(BUILD, "shell", "linux", "64bits", "fault-test", 1_789_999_000_000L));
        List<String> failed;
        boolean drained;
        try (WriteQueue q = new WriteQueue(db, 1)) {
            q.add("create", (n, e) -> w.create(2, new ArrayList<>(), new ArrayList<>()));
            add(q, w, row("a", "a-1 : OK", 0));
            q.add("a write the database refuses", (n, e) -> {
                try (Connection conn = db.open();
                     PreparedStatement st = conn.prepareStatement("insert into shell_items(main_id, case_file) values(null, 'x')")) {
                    st.executeUpdate();
                }
            });
            add(q, w, row("b", "b-1 : OK", 0));
            drained = q.drain(30_000);
            failed = q.failed();
        }
        QahomeWriter.Counts c = w.count();
        boolean ok = drained && failed.size() == 1 && c.passed == 2 && c.consistent();
        System.out.println((ok ? "ok" : "DIFFERENT") + " refused value: " + failed.size() + " named, " + c);
        return ok ? 0 : 1;
    }

    /**
     * The connection is lost at a commit, and the server rolls that transaction back only 1.5 s later: until then
     * others could read its row, and take it for written. Then somebody holds the run's row of shell_main for 3 s.
     * Statements end after 2 s here (QahomeDatabase: 120).
     */
    private static int locks() throws Exception {
        reset();
        QahomeDatabase quick = new QahomeDatabase(new File(System.getProperty("ctp.home"), "common/lib/cubrid_jdbc.jar"),
                Db.URL + "?charset=utf-8&queryTimeout=2", "dba", "");
        AtomicInteger commits = new AtomicInteger();
        QahomeWriter.Connections losing = () -> {
            Connection real = quick.open();
            boolean[] lost = {false};
            return (Connection) Proxy.newProxyInstance(WriterFaults.class.getClassLoader(), new Class<?>[] {Connection.class}, (p, m, a) -> {
                if (lost[0]) {
                    return null;   // rollback and close do not reach the server any more
                }
                if (m.getName().equals("commit") && commits.incrementAndGet() == 3) {
                    lost[0] = true;
                    Thread t = new Thread(() -> {
                        try {
                            Thread.sleep(1_500);
                            real.close();
                        } catch (InterruptedException | SQLException e) {
                            System.out.println("closing the lost connection: " + e);
                        }
                    });
                    t.start();
                    throw new SQLException("connection lost (test)");
                }
                return Breaker.call(real, m, a);
            });
        };
        QahomeWriter w = new QahomeWriter(losing, new QahomeWriter.Run(BUILD, "shell", "linux", "64bits", "fault-test", 1_789_999_000_000L));
        String problem = "";
        try (WriteQueue q = new WriteQueue(quick, 1)) {
            q.add("create", (n, e) -> w.create(3, new ArrayList<>(), new ArrayList<>()));   // the first commit
            add(q, w, row("a", "a-1 : OK", 0));
            add(q, w, row("b", "b-1 : OK", 0));                                             // the third one, lost
            if (!q.drain(20_000)) problem += "the rows after a lost commit are not written: " + q.trouble() + "; ";
            Thread.sleep(1_600);   // the lost transaction is rolled back by now, whatever the writer thought
            QahomeWriter.Counts c = w.count();
            if (c.passed != 2 || !c.consistent()) problem += "after a lost commit: " + c + "; ";
            try (Connection held = Db.open()) {
                held.setAutoCommit(false);
                try (PreparedStatement st = held.prepareStatement("update shell_main set comment='held' where main_id=" + w.mainId())) {
                    st.executeUpdate();
                }
                add(q, w, row("d", "d-1 : NOK", 0));
                Thread.sleep(3_000);
                if (q.pending() != 1 || q.trouble() == null) problem += "a held row does not show: " + q.pending() + " " + q.trouble() + "; ";
                held.rollback();
            }
            if (!q.drain(20_000) || !q.failed().isEmpty()) problem += "not written after the lock: " + q.trouble() + " " + q.failed() + "; ";
        }
        QahomeWriter.Counts c = w.count();
        if (c.passed != 2 || c.failed != 1 || !c.consistent()) problem += "in the end: " + c;
        System.out.println(problem.isEmpty() ? "ok locks: a lost transaction the server still has, and a held row: " + c : "DIFFERENT locks: " + problem);
        return problem.isEmpty() ? 0 : 1;
    }
}
