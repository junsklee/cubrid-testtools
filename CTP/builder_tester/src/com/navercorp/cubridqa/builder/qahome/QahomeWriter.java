package com.navercorp.cubridqa.builder.qahome;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Writes one run into QAHome's database: the rows CTP's {@code FeedbackDB} writes, with these differences.
 *
 * <ul>
 *   <li>What belongs together is one transaction: a case's row, its last-passed-run rows and the counters.
 *   <li>Every call can be repeated. After any error the writer first reads which cases have a row, so a
 *       commit whose answer got lost is neither lost nor written twice.
 *   <li>Errors are thrown, not printed. {@link WriteQueue} repeats the call until it works.
 * </ul>
 *
 * <p>One writer per run: the counters are written as absolute values from what this writer knows.
 */
public final class QahomeWriter {

    private static final Logger LOG = Logger.getLogger(QahomeWriter.class.getName());

    /** Opens a new connection to QAHome's database. */
    public interface Connections {
        Connection open() throws SQLException;
    }

    /** What {@code shell_main} says about a run from its start. */
    public static final class Run {
        final String build;
        final String category;
        final String os;
        final String version;
        final String msgId;
        final long startTime;

        public Run(String build, String category, String os, String version, String msgId, long startTime) {
            this.build = build;
            this.category = category;
            this.os = os;
            this.version = version;
            this.msgId = msgId;
            this.startTime = startTime;
        }
    }

    /** What the database holds for the run. */
    public static final class Counts {
        public final int passed;
        public final int failed;
        public final int skipped;
        /** Rows of cases that have more than one. */
        public final int duplicates;
        /** {@code executed_scenario}, {@code success_num} and {@code fail_num} of {@code shell_main}. */
        public final int planned;
        public final int successNum;
        public final int failNum;

        Counts(int passed, int failed, int skipped, int duplicates, int planned, int successNum, int failNum) {
            this.passed = passed;
            this.failed = failed;
            this.skipped = skipped;
            this.duplicates = duplicates;
            this.planned = planned;
            this.successNum = successNum;
            this.failNum = failNum;
        }

        /** Whether the counters of {@code shell_main} say what the rows say. */
        public boolean consistent() {
            return passed == successNum && failed == failNum && duplicates == 0;
        }

        @Override
        public String toString() {
            return passed + " passed, " + failed + " failed, " + skipped + " skipped, " + duplicates
                    + " duplicate rows; shell_main: " + planned + " planned, " + successNum + " passed, " + failNum
                    + " failed";
        }
    }

    /** The statements for the last passed run failed. They must not hold up the case's own row. */
    static final class LastPassException extends SQLException {
        private static final long serialVersionUID = 1L;

        LastPassException(SQLException cause) {
            super("last passed run: " + cause.getMessage(), cause.getSQLState(), cause.getErrorCode(), cause);
        }
    }

    private final Connections connections;
    private final Run run;

    private int mainId;
    private int planned;
    /** shell_main.end_time: the end of the latest case written so far. */
    private long lastEnd;
    /** Cases with a row in shell_items, and whether they passed. */
    private final Map<String, Boolean> recorded = new HashMap<>();
    /** The rows of shell_retry_log, by case and retry_count. */
    private final Set<String> failedRuns = new HashSet<>();
    private boolean core;
    /** The database may hold more than this object knows: read before writing. */
    private boolean unsure = true;
    /** Of the build in cubrid_build; null when QAHome keeps no last passed run for it. */
    private String versionId;
    private String buildWid;

    public QahomeWriter(Connections connections, Run run) {
        this.connections = connections;
        this.run = run;
    }

    /** Goes on with a run that has its rows already. */
    public synchronized void resume(int existingMainId) {
        mainId = existingMainId;
        unsure = true;
    }

    public synchronized int mainId() {
        return mainId;
    }

    /**
     * Creates the run: its row, its totals and the rows of its skipped cases, all or nothing. If the run
     * exists already (this call was repeated) its id is returned.
     */
    public synchronized int create(int toRun, List<String> skippedByMacro, List<String> skippedByList)
            throws SQLException {
        try (Transaction t = new Transaction()) {
            int existing = find(t.conn);
            if (existing > 0) {
                mainId = existing;
                unsure = true;
                return mainId;
            }
            try (PreparedStatement st = t.conn.prepareStatement(
                    "insert into shell_main(test_build, category, start_time, os, version, msg_id) values(?, ?, ?, ?, ?, ?)")) {
                st.setString(1, run.build);
                st.setString(2, run.category);
                st.setTimestamp(3, new Timestamp(run.startTime));
                st.setString(4, run.os);
                st.setString(5, run.version);
                st.setString(6, run.msgId);
                st.executeUpdate();
            }
            int id = lastInsertId(t.conn);
            try (PreparedStatement st = t.conn.prepareStatement(
                    "update shell_main set total_scenario=?, executed_scenario=?,skipped_macro=?, skipped_temp=?  where main_id=?")) {
                st.setInt(1, toRun + skippedByMacro.size() + skippedByList.size());
                st.setInt(2, toRun);
                st.setInt(3, skippedByMacro.size());
                st.setInt(4, skippedByList.size());
                st.setInt(5, id);
                st.executeUpdate();
            }
            long now = System.currentTimeMillis();
            for (String c : skippedByMacro) {
                insertCase(t.conn, "shell_items", id, CaseRow.skipped(c, CaseRow.Skip.BY_MACRO, now));
            }
            for (String c : skippedByList) {
                insertCase(t.conn, "shell_items", id, CaseRow.skipped(c, CaseRow.Skip.BY_LIST, now));
            }
            t.commit();
            mainId = id;
            unsure = true;
            return mainId;
        }
    }

    /** A failed run of a case that runs again. */
    public synchronized void recordFailedRun(CaseRow row) throws SQLException {
        try (Transaction t = new Transaction()) {
            readIfUnsure(t.conn);
            if (failedRuns.contains(inRetryLog(row.caseFile, row.retryCount))) {
                return;
            }
            insertCase(t.conn, "shell_retry_log", mainId, row);
            t.commit();
            failedRuns.add(inRetryLog(row.caseFile, row.retryCount));
        }
    }

    /** shell_retry_log.case_file is shorter than the longest case path, and CUBRID cuts silently. */
    private static String inRetryLog(String caseFile, int retryCount) {
        return retryCount + " " + (caseFile.length() <= 200 ? caseFile : caseFile.substring(0, 200));
    }

    /** The final result of a case. Does nothing when the case has one. */
    public synchronized void record(CaseRow row, boolean withLastPass) throws SQLException {
        try (Transaction t = new Transaction()) {
            readIfUnsure(t.conn);
            if (recorded.containsKey(row.caseFile)) {
                return;
            }
            insertCase(t.conn, "shell_items", mainId, row);
            int itemId = row.passed ? 0 : lastInsertId(t.conn);
            if (withLastPass && buildWid != null) {
                try {
                    if (row.passed) {
                        keepAsLastPass(t.conn, row);
                    } else {
                        snapshotLastPass(t.conn, itemId, row);
                    }
                } catch (SQLException e) {
                    throw new LastPassException(e);
                }
            }
            // A case can be written long after it ran (its run alone was given up): the run does not end earlier for that
            long end = Math.max(lastEnd, row.endTime);
            updateCounters(t.conn, passed() + (row.passed ? 1 : 0), recorded.size() + 1, end, core || row.core);
            t.commit();
            recorded.put(row.caseFile, row.passed);
            core |= row.core;
            lastEnd = end;
        }
    }

    /** Writes shell_main's counters once more, from the rows. */
    public synchronized void recount() throws SQLException {
        unsure = true;
        try (Transaction t = new Transaction()) {
            readIfUnsure(t.conn);
            updateCounters(t.conn, passed(), recorded.size(), lastEnd == 0 ? run.startTime : lastEnd, core);
            t.commit();
        }
    }

    private int passed() {
        return (int) recorded.values().stream().filter(p -> p).count();
    }

    /** {@code shell_main.comment}: what a reader of the run must know. */
    public synchronized void comment(String text) throws SQLException {
        try (Transaction t = new Transaction();
             PreparedStatement st = t.conn.prepareStatement("update shell_main set comment=? where main_id=?")) {
            st.setString(1, text);
            st.setInt(2, mainId);
            st.executeUpdate();
            t.commit();
        }
    }

    /** Cases that have their final row. */
    public synchronized Set<String> recorded() throws SQLException {
        try (Transaction t = new Transaction()) {
            readIfUnsure(t.conn);
            return new HashSet<>(recorded.keySet());
        }
    }

    /** Counts the rows in the database. */
    public synchronized Counts count() throws SQLException {
        try (Transaction t = new Transaction()) {
            int passed = 0;
            int failed = 0;
            int skipped = 0;
            int duplicates = 0;
            Set<String> seen = new HashSet<>();
            try (PreparedStatement st = t.conn.prepareStatement(
                    "select case_file, test_result, is_skipped from shell_items where main_id=?")) {
                st.setInt(1, mainId);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        if (!seen.add(rs.getString(1))) {
                            duplicates++;
                        }
                        if (!CaseRow.Skip.NO.code.equals(rs.getString(3))) {
                            skipped++;
                        } else if ("OK".equals(rs.getString(2))) {
                            passed++;
                        } else {
                            failed++;
                        }
                    }
                }
            }
            try (PreparedStatement st = t.conn.prepareStatement(
                    "select executed_scenario, success_num, fail_num from shell_main where main_id=?")) {
                st.setInt(1, mainId);
                try (ResultSet rs = st.executeQuery()) {
                    if (!rs.next()) {
                        throw new SQLException("shell_main has no row " + mainId);
                    }
                    return new Counts(passed, failed, skipped, duplicates, rs.getInt(1), rs.getInt(2), rs.getInt(3));
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------

    private int find(Connection conn) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement(
                "select main_id from shell_main where test_build=? and category=? and msg_id=? and start_time=?")) {
            st.setString(1, run.build);
            st.setString(2, run.category);
            st.setString(3, run.msgId);
            st.setTimestamp(4, new Timestamp(run.startTime));
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private void readIfUnsure(Connection conn) throws SQLException {
        if (!unsure) {
            return;
        }
        recorded.clear();
        failedRuns.clear();
        core = false;
        try (PreparedStatement st = conn.prepareStatement("select executed_scenario, end_time from shell_main where main_id=?")) {
            st.setInt(1, mainId);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("shell_main has no row " + mainId);
                }
                planned = rs.getInt(1);
                Timestamp end = rs.getTimestamp(2);
                lastEnd = end == null ? 0 : end.getTime();
            }
        }
        try (PreparedStatement st = conn.prepareStatement(
                "select case_file, test_result, has_core from shell_items where main_id=? and is_skipped='0'")) {
            st.setInt(1, mainId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    recorded.put(rs.getString(1), "OK".equals(rs.getString(2)));
                    core |= "Y".equals(rs.getString(3));
                }
            }
        }
        try (PreparedStatement st = conn.prepareStatement("select case_file, retry_count from shell_retry_log where main_id=?")) {
            st.setInt(1, mainId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    failedRuns.add(inRetryLog(rs.getString(1), rs.getInt(2)));
                }
            }
        }
        versionId = null;
        buildWid = null;
        try (PreparedStatement st = conn.prepareStatement(
                "select version_id, cversion(build_id) as build_wid from cubrid_build where build_id=? and build_type='general' limit 1")) {
            st.setString(1, run.build);
            try (ResultSet rs = st.executeQuery()) {
                if (rs.next() && !isBlank(rs.getString(1)) && !isBlank(rs.getString(2))) {
                    versionId = rs.getString(1);
                    buildWid = rs.getString(2);
                }
            }
        }
        if (buildWid == null) {
            LOG.warning("cubrid_build does not list " + run.build + ": no last passed run is kept for this run");
        }
        unsure = false;
    }

    private static void insertCase(Connection conn, String table, int mainId, CaseRow row) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("insert into " + table
                + "(main_id, case_file, env_node, elapse_time, test_result, is_timeout, has_core, result_cont, end_time, is_skipped, retry_count) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            st.setInt(1, mainId);
            st.setString(2, row.caseFile);
            st.setString(3, row.envNode);
            st.setDouble(4, row.elapseMs);
            st.setString(5, row.skip != CaseRow.Skip.NO ? "" : row.passed ? "OK" : "NOK");
            st.setString(6, row.timedOut ? "Y" : "N");
            st.setString(7, row.core ? "Y" : "N");
            st.setString(8, row.resultCont);
            st.setTimestamp(9, new Timestamp(row.endTime));
            st.setString(10, row.skip.code);
            st.setInt(11, row.retryCount);
            st.executeUpdate();
        }
    }

    private void updateCounters(Connection conn, int passed, int all, long endTime, boolean hasCore) throws SQLException {
        Timestamp end = new Timestamp(endTime);
        try (PreparedStatement st = conn.prepareStatement(
                "update shell_main set success_num=?, fail_num=?, end_time=?, test_rate=?, success_rate=?, elapse_time=(?-start_time), test_error=? where main_id=?")) {
            st.setInt(1, passed);
            st.setInt(2, all - passed);
            st.setTimestamp(3, end);
            st.setFloat(4, planned <= 0 ? 0 : (float) all / (float) planned * 100);
            st.setFloat(5, planned <= 0 || all == 0 ? 0 : (float) passed / (float) all * 100);
            st.setTimestamp(6, end);
            st.setString(7, hasCore ? "Y" : "N");
            st.setInt(8, mainId);
            st.executeUpdate();
        }
    }

    /** For a failed case QAHome keeps the last passed run as it was at that moment. */
    private void snapshotLastPass(Connection conn, int itemId, CaseRow row) throws SQLException {
        Integer passMainId;
        String passBuild;
        String passText;
        Timestamp passEnd;
        try (PreparedStatement st = conn.prepareStatement(
                "select main_id, build_id, result_cont, end_time from shell_last_pass where category=? and version_id=? and case_file=? and build_wid<=? limit 1")) {
            st.setString(1, run.category);
            st.setString(2, versionId);
            st.setString(3, row.caseFile);
            st.setString(4, buildWid);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                int id = rs.getInt(1);
                passMainId = rs.wasNull() ? null : id;
                passBuild = rs.getString(2);
                passText = rs.getString(3);
                passEnd = rs.getTimestamp(4);
            }
        }
        try (PreparedStatement st = conn.prepareStatement(
                "insert into shell_last_pass_snapshot(item_id, last_pass_main_id, last_pass_build_id, last_pass_result_cont, last_pass_end_time) values(?, ?, ?, ?, ?)")) {
            st.setInt(1, itemId);
            if (passMainId == null) {
                st.setNull(2, Types.INTEGER);
            } else {
                st.setInt(2, passMainId);
            }
            st.setString(3, passBuild);
            st.setString(4, passText);
            st.setTimestamp(5, passEnd);
            st.executeUpdate();
        }
    }

    /** A passed case replaces the last passed run of an older build, or of the same one. */
    private void keepAsLastPass(Connection conn, CaseRow row) throws SQLException {
        boolean stored;
        String storedBuild = null;
        String storedWid = null;
        try (PreparedStatement st = conn.prepareStatement(
                "select build_id, build_wid from shell_last_pass where category=? and version_id=? and case_file=?")) {
            st.setString(1, run.category);
            st.setString(2, versionId);
            st.setString(3, row.caseFile);
            try (ResultSet rs = st.executeQuery()) {
                stored = rs.next();
                if (stored) {
                    storedBuild = rs.getString(1);
                    storedWid = rs.getString(2);
                }
            }
        }
        if (!stored) {
            try (PreparedStatement st = conn.prepareStatement(
                    "insert into shell_last_pass(category, version_id, case_file, build_id, build_wid, main_id, result_cont, end_time) values(?, ?, ?, ?, ?, ?, ?, ?)")) {
                st.setString(1, run.category);
                st.setString(2, versionId);
                st.setString(3, row.caseFile);
                st.setString(4, run.build);
                st.setString(5, buildWid);
                st.setInt(6, mainId);
                st.setString(7, row.lastPassCont);
                st.setTimestamp(8, new Timestamp(row.endTime));
                st.executeUpdate();
            }
            return;
        }
        int order = isBlank(storedWid) ? -1 : storedWid.compareTo(buildWid);
        if (order > 0 || order == 0 && !run.build.equals(storedBuild)) {
            return;
        }
        try (PreparedStatement st = conn.prepareStatement(
                "update shell_last_pass set build_id=?, build_wid=?, main_id=?, result_cont=?, end_time=? where category=? and version_id=? and case_file=?")) {
            st.setString(1, run.build);
            st.setString(2, buildWid);
            st.setInt(3, mainId);
            st.setString(4, row.lastPassCont);
            st.setTimestamp(5, new Timestamp(row.endTime));
            st.setString(6, run.category);
            st.setString(7, versionId);
            st.setString(8, row.caseFile);
            st.executeUpdate();
        }
    }

    private static int lastInsertId(Connection conn) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("select last_insert_id()");
             ResultSet rs = st.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("no last_insert_id()");
            }
            return rs.getInt(1);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** A connection of its own. Without {@link #commit} everything is rolled back and the writer reads again. */
    private final class Transaction implements AutoCloseable {
        final Connection conn;
        private boolean wrote;
        private boolean committed;

        Transaction() throws SQLException {
            conn = connections.open();
            try {
                conn.setAutoCommit(false);
                // Not 9.3's default, which lets it read rows that are not committed: after a commit whose answer was
                // lost, the row of the old transaction would count as written, and could still be rolled back.
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            } catch (SQLException e) {
                conn.close();
                throw e;
            }
        }

        void commit() throws SQLException {
            wrote = true;
            conn.commit();
            committed = true;
        }

        @Override
        public void close() {
            if (wrote && !committed) {
                unsure = true;
            }
            try {
                if (!committed) {
                    conn.rollback();
                }
            } catch (SQLException e) {
                LOG.fine("rollback: " + e.getMessage());
            } finally {
                try {
                    conn.close();
                } catch (SQLException e) {
                    LOG.fine("close: " + e.getMessage());
                }
            }
        }
    }
}
