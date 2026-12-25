package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.SSLSocketFactory;

/**
 * The runner of a QAHome shell regression run (docs/QAHOME_REGRESSION.md, section 3): plans the cases,
 * submits them to the Builder, follows the journal, judges every result, writes QAHome's rows and calls
 * the import once.
 *
 * <p>It needs no Docker and no QAHome code: the Builder, the database and the import URL are all it talks to.
 */
public final class QahomeRunner extends BuilderRun {

    /** The import call (an HTTP GET of feedback_notice_qahome_url). */
    public interface Importer {
        String get(String url) throws IOException;
    }

    private final QahomeWriter.Connections db;
    private final WriteQueue.Probe probe;
    private final Importer importer;

    private QahomeWriter writer;
    private WriteQueue queue;

    // the runner's own facts, from its ledger
    private long startTime;
    private int mainId;
    private boolean imported;
    /** Until then QAHome may be at work on a call of the import that nobody knows the end of. */
    private long quietUntil = now();
    /** How often QAHome has imported the run, when it was asked last. */
    private int importRows;
    /** How often this run stopped because QAHome did not have all its rows. */
    private int gaps;
    /** Restarts that may write what is missing; then the run is imported as it is. */
    private static final int GAP_STARTS = 2;
    /** Failed cases that did not get all their runs alone, by the reason. */
    private final Map<String, Integer> notAlone = new LinkedHashMap<>();
    /** Rows decided before this start, written once the writer is ready. */
    private final Map<String, Judge.Decision> replayedRows = new LinkedHashMap<>();
    private final List<Judge.Decision> replayedFailedRuns = new ArrayList<>();
    private final List<String> accountingProblems = new ArrayList<>();
    /** How long the cases took in QAHome's last runs; without it the Builder knows what its testers know. */
    private Map<String, Long> took = Collections.emptyMap();

    public QahomeRunner(RunnerConfig cfg, BuilderClient builder, QahomeWriter.Connections db, WriteQueue.Probe probe,
                        Importer importer, Timing timing, PrintStream out) {
        super(cfg, builder, timing, out);
        this.db = db;
        this.probe = probe;
        this.importer = importer;
    }

    private static final String USAGE = "usage, with the message's keys in the environment:\n"
        + "  QahomeRunner CONF              the daily run (run_shell_docker.sh)\n"
        + "  QahomeRunner rerun CONF DIR    failed cases once more (rerun_shell_docker.sh)\n"
        + "  QahomeRunner cancel CONF RUN   cancels the open Builder requests of a run that was killed\n"
        + "CONF: conf/shell_docker.conf";

    /** The commands of the runner's jar. */
    public static void main(String[] args) throws Exception {
        boolean rerun = args.length == 3 && "rerun".equals(args[0]);
        boolean cancel = args.length == 3 && "cancel".equals(args[0]);
        if (args.length != 1 && !rerun && !cancel) {
            System.err.println(USAGE);
            System.exit(Outcome.NOT_STARTED.code);
        }
        File conf = new File(args[args.length == 1 ? 0 : 1]);
        Outcome o;
        BuilderRun run = null;
        try {
            RunnerConfig cfg = null;
            QahomeDatabase database = null;
            File dir = null;
            String cannot = null;
            try {
                if (cancel) {
                    dir = new File(RunnerConfig.stateRoot(conf, System.getenv()), args[2]);
                    if (!dir.isDirectory()) throw new IllegalArgumentException("no run " + dir);
                } else {
                    cfg = RunnerConfig.load(conf, System.getenv());
                }
                if (args.length == 1) {
                    cfg.checkColumns();
                    database = QahomeDatabase.of(new File(System.getenv().getOrDefault("CTP_HOME", ".")), cfg.ctpConf());
                }
            } catch (IllegalArgumentException e) {
                cannot = e.getMessage();
            }
            if (cannot != null) {
                System.out.println("[runner] cannot start: " + cannot);
                o = Outcome.NOT_STARTED;
                if (args.length == 1) shortReport(conf, o, cannot);
            } else if (cancel) {
                o = cancel(new BuilderClient(RunnerConfig.builderUrl(conf)), dir, System.out) ? Outcome.DONE : Outcome.STOPPED;
            } else if (rerun) {
                o = new QahomeRerun(cfg, new BuilderClient(cfg.builderUrl), new File(args[2]), System.getenv(), Timing.of(cfg), System.out).run();
            } else {
                run = new QahomeRunner(cfg, new BuilderClient(cfg.builderUrl), database, database, QahomeRunner::httpGet, Timing.of(cfg),
                    System.out);
                o = run.run();
            }
        } catch (Throwable e) {
            // java's own exit code for this would be that of NOT_STARTED
            e.printStackTrace(System.out);
            o = Outcome.FAILED;
            if (args.length == 1 && (run == null || !run.reported)) shortReport(conf, o, String.valueOf(e));
        }
        System.out.println("[runner] " + o + " (exit " + o.code + ")");
        System.exit(o.code);
    }

    /** The report of a run that did not get as far as its own, for the mail. */
    private static void shortReport(File conf, Outcome o, String why) {
        String msg = System.getenv().getOrDefault("MSG_ID", "");
        if (!msg.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}")) return;
        try {
            File dir = new File(RunnerConfig.stateRoot(conf, System.getenv()), msg);
            Files.createDirectories(dir.toPath());
            Files.write(new File(dir, "report.txt").toPath(), ("Run of message " + msg + "\nOutcome: " + o + " (exit " + o.code + ")\nWhy: " + why + "\n")
                .getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            System.out.println("[runner] cannot write the report: " + e);
        }
    }

    // ------------------------------------------------------------------ the run

    @Override
    Outcome work() throws IOException, InterruptedException {
        opened(mainId > 0 ? ", shell_main " + mainId : "");

        if (mainId == 0) {
            String problem = waitFor("a usable tester", this::refreshTesters);
            if (problem != null) {
                return end(Outcome.STOPPED, "no usable tester for " + minutes(timing.infraWaitMs) + ": " + problem);
            }
            if (!excluded.isEmpty()) {
                // The suite's request names its testers once: one that comes a minute later would not take part
                waitFor("the other testers", timing.testerWaitMs, () -> {
                    refreshTesters();
                    return excluded.isEmpty() ? null : excluded.toString();
                }, () -> false);
            }
            // The message comes after the upload: a store that says there is none is not asked for hours
            problem = waitForPackage(timing.packageWaitMs);
            if (problem != null) {
                return end(packageGone ? Outcome.NOT_STARTED : Outcome.STOPPED, "the package " + cfg.packageUrl + " is not there: " + problem);
            }
            if (!state.planned()) {
                String p = plan();
                if (p != null) return end(planRefused ? Outcome.NOT_STARTED : Outcome.STOPPED, p);
            }
            if (startTime == 0) {
                startTime = System.currentTimeMillis();
                append(new JSONObject().put("e", "start").put("startTime", startTime));
            }
            writer = new QahomeWriter(db, cfg.qahomeRun(startTime));
            problem = waitFor("QAHome's database", () -> {
                try {
                    writer.create(state.plannedCount(), prefixed(state.skippedByMacro()), prefixed(state.skippedByList()));
                    return null;
                } catch (SQLException e) {
                    return "creating shell_main: " + e.getMessage();
                }
            });
            if (problem != null) {
                // The next start finds the row by its start time, should it be there after all
                return end(Outcome.STOPPED, "QAHome's database is away: " + problem);
            }
            mainId = writer.mainId();
            append(new JSONObject().put("e", "main").put("mainId", mainId));
            log("shell_main " + mainId + ": " + state.plannedCount() + " to run, " + state.skippedByMacro().size() + " skipped by macro, "
                + state.skippedByList().size() + " by the list");
        } else {
            // follow() waits for testers where cases are open, and reads the results of an open request meanwhile
            writer = new QahomeWriter(db, cfg.qahomeRun(startTime));
            writer.resume(mainId);
            log("going on with shell_main " + mainId + ": " + state.phases());
        }
        queue = new WriteQueue(probe, timing.writePauseMs);
        writeReplayed();
        if (!state.finished()) readTimes();

        follow();
        return finish();
    }

    /** The case plan at the run's testcase commit; null, or why there is none. */
    private String plan() throws IOException, InterruptedException {
        String[] problem = new String[1];
        JSONObject plan = casePlan(cfg.excludeFile, cfg.extraExcludes, null, problem);
        if (plan == null) {
            return "no case plan of " + cfg.tcCommit + ": " + problem[0];
        }
        apply(new JSONObject().put("e", "plan").put("tcCommit", cfg.tcCommit).put("ctpCommit", plan.optString("ctpCommit"))
            .put("rules", rules().toJson()).put("run", plan.getJSONArray("run")).put("macro", plan.optJSONArray("skippedByMacro")).put("list", plan.optJSONArray("skippedByList")));
        log("plan: " + state.plannedCount() + " cases to run, " + state.skippedByMacro().size() + " skipped by macro, "
            + state.skippedByList().size() + " by the list" + (state.ctpCommit().isEmpty() ? "" : "; CTP " + state.ctpCommit()));
        return null;
    }

    /** For the order of the cases only: whatever goes wrong here, the run goes on without it. */
    private void readTimes() {
        try {
            took = CaseTimes.read(db, cfg.category, cfg.build, mainId, state.plannedCount());
            log("QAHome's last runs say how long " + took.size() + " cases take: the longest start first");
        } catch (SQLException | RuntimeException e) {
            log("QAHome does not say how long the cases take (" + e.getMessage() + "): their order is the Builder's");
        }
    }

    /** Waits for the rows, counts them, comments and imports. */
    private Outcome finish() throws IOException, InterruptedException {
        log("every case has its end: " + state.phases() + "; writing what is left (" + queue.pending() + ")");
        if (!queue.drain(timing.infraWaitMs)) {
            return end(Outcome.STOPPED, "QAHome's database took no write for " + minutes(timing.infraWaitMs) + " (" + queue.trouble() + ")");
        }
        QahomeWriter.Counts[] counts = new QahomeWriter.Counts[1];
        String problem = waitFor("the counts", () -> {
            try {
                counts[0] = writer.count();
                if (!counts[0].consistent()) {
                    log("the counters of shell_main do not match the rows (" + counts[0] + "): writing them again");
                    writer.recount();
                    counts[0] = writer.count();
                }
                return null;
            } catch (SQLException e) {
                return "counting: " + e.getMessage();
            }
        });
        if (problem != null) {
            return end(Outcome.STOPPED, "QAHome's database is away: " + problem);
        }
        QahomeWriter.Counts c = counts[0];
        Map<String, String> notTested = state.notTested();
        List<String> problems = accounting(c, notTested);
        accountingProblems.addAll(problems);
        if (!problems.isEmpty() && gaps < GAP_STARTS) {
            // The next start compares the rows with its ledger and writes what is missing. An import now would be for good.
            append(new JSONObject().put("e", "gap").put("problems", new JSONArray(problems)));
            return end(Outcome.STOPPED, "QAHome does not have every row of the run: " + problems);
        }
        int tested = c.passed + c.failed;
        String tooFew = tested == 0 ? "no case could be tested"
            : tested * 100L < (long) state.plannedCount() * cfg.importMinPercent
                ? "only " + tested + " of " + state.plannedCount() + " cases could be tested, less than import_min_percent (" + cfg.importMinPercent + ")"
                : null;
        String comment = comment(notTested, problems, tooFew);
        if (!comment.isEmpty() || gaps > 0) {   // after a gap an earlier start may have written one that is not true any more
            problem = waitFor("shell_main.comment", () -> {
                try {
                    writer.comment(comment);
                    return null;
                } catch (SQLException e) {
                    return "writing the comment: " + e.getMessage();
                }
            });
            if (problem != null) {
                return end(Outcome.STOPPED, "QAHome's database is away: " + problem);
            }
        }
        log("rows: " + c + (notTested.isEmpty() ? "" : "; not tested: " + notTested.size()) + (problems.isEmpty() ? "" : "; PROBLEMS: " + problems));
        if (tooFew != null) {
            return end(Outcome.NOTHING_TESTED, tooFew + ": no import" + (tested == 0 ? "" : "; to import the run all the same, call once: " + importCall()));
        }
        return importOnce();
    }

    /** Planned = with a row + not tested, counted in the database (section 3, step 10). */
    private List<String> accounting(QahomeWriter.Counts c, Map<String, String> notTested) {
        List<String> p = new ArrayList<>();
        int expected = state.plannedCount() - notTested.size();
        if (c.passed + c.failed != expected) {
            p.add(state.plannedCount() + " planned, " + notTested.size() + " not tested, but " + (c.passed + c.failed) + " with a row instead of " + expected);
        }
        int skipped = state.skippedByMacro().size() + state.skippedByList().size();
        if (c.skipped != skipped) {
            p.add(c.skipped + " skipped rows instead of " + skipped);
        }
        if (!c.consistent()) {
            p.add("the counters of shell_main do not match the rows: " + c);
        }
        for (String f : queue.failed()) {
            p.add("write given up: " + f);
        }
        return p;
    }

    /** shell_main.comment: what a reader of the run must know; empty when nothing. ASCII (the column is ISO-8859-1). */
    private String comment(Map<String, String> notTested, List<String> problems, String tooFew) {
        StringBuilder b = new StringBuilder();
        if (tooFew != null) {
            b.append("Not imported by the runner: ").append(tooFew).append('\n');
        }
        if (!notTested.isEmpty()) {
            b.append(notTested.size()).append(" case(s) could not be tested (system faults, no row):\n");
            for (Map.Entry<String, String> e : notTested.entrySet()) {
                b.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            }
        }
        for (Map.Entry<String, Integer> e : notAlone.entrySet()) {
            b.append(e.getValue()).append(" failed case(s) were not run alone: ").append(e.getKey()).append('\n');
        }
        for (Map.Entry<String, String> w : warnings.entrySet()) {
            b.append("tester ").append(w.getKey()).append(": ").append(w.getValue()).append('\n');
        }
        for (String p : problems) {
            b.append("ACCOUNTING: ").append(p).append('\n');
        }
        String s = b.toString().replaceAll("[^\\x09\\x0a\\x20-\\x7e]", "?");
        return s.length() <= 60_000 ? s : s.substring(0, 60_000) + "\n... (cut; the runner's report has all)";
    }

    private String importCall() {
        return cfg.importUrl.replace("<MAINID>", String.valueOf(mainId));
    }

    /** How far QAHome's import of the run is. */
    private enum Import { NONE, BEGUN, THROUGH }

    /**
     * The import, once: verify_main tells before each call, and after one without a clear answer, whether it is there.
     * As long as it is not, the call is repeated (QAHome may be restarting). QAHome refuses a second import only once the
     * first has written its row: after a call that nobody knows the end of (no answer, or the runner died before it came),
     * the next one waits.
     */
    private Outcome importOnce() throws IOException, InterruptedException {
        if (imported) {
            log("imported before");
            return Outcome.IMPORTED;
        }
        if (cfg.importUrl.isEmpty()) {
            return end(Outcome.IMPORT_FAILED, "feedback_notice_qahome_url is not set");
        }
        long until = now() + timing.infraWaitMs;
        long pause = timing.pauseMs;     // doubles: a QAHome that restarts is back within a minute
        long begun = 0;
        boolean waits = false;
        String last = "";
        while (true) {
            Import there = null;     // null: the database does not say
            boolean over = false;    // our own call was answered: that import is not at work any more
            long nap = pause;
            try {
                there = importState();
                if (there == Import.NONE && now() < quietUntil) {
                    if (!waits) {
                        waits = true;
                        if (last.isEmpty()) last = "an earlier call without an answer";
                        log("nobody knows how the last call of the import ended, QAHome may be at work on it: looking for its row in"
                            + " verify_main, the next call in " + minutes(quietUntil - now()));
                    }
                    nap = Math.min(nap, quietUntil - now());
                } else if (there == Import.NONE) {
                    append(new JSONObject().put("e", "import").put("at", System.currentTimeMillis()));
                    String answer;
                    boolean known = true;    // that call does nothing more
                    try {
                        answer = importer.get(importCall());
                        // not over: a gateway's 502 or 504, or QAHome's refusal while an earlier call is at work
                        over = answer.matches("(?s)HTTP (200|500) .*") && !answer.contains("imported data exist");
                        known = !answer.startsWith("HTTP 504 ");
                    } catch (IOException e) {
                        answer = "no answer: " + e.getMessage();
                        known = neverSent(e);
                    }
                    last = oneLine(answer);
                    log("import " + importCall() + ": " + last);
                    boolean success = answer.contains("[Success]");
                    if (known && !success) append(new JSONObject().put("e", "import-over"));
                    quietUntil = now() + (known ? 0 : timing.importUnknownMs);
                    waits = false;
                    there = success ? Import.THROUGH : importState();
                }
            } catch (SQLException e) {
                there = null;
                last = "reading verify_main: " + e.getMessage();
                log(last);
            }
            if (there == Import.THROUGH) {
                break;
            }
            if (there == Import.BEGUN) {
                if (begun == 0) {
                    begun = now();
                    log("QAHome has begun with the import and is not through with it");
                }
                if (over || now() - begun >= timing.importMs) {
                    return end(Outcome.IMPORT_FAILED, "QAHome's import stopped half-way" + (last.isEmpty() ? "" : " (" + last + ")")
                        + ", its failure list is not complete: delete the row of verify_main with src_id " + mainId
                        + " and src_tb 'shell_main' and its rows in verify_item, then call once: " + importCall());
                }
                nap = Math.min(nap, timing.importMs / 10);
            } else if (now() >= until) {
                return there == null ? end(Outcome.STOPPED, "QAHome's database is away: " + last)
                    : end(Outcome.IMPORT_FAILED, "the import did not go through for " + minutes(timing.infraWaitMs) + " (" + last
                        + "); call it by hand once: " + importCall());
            } else {
                nap = Math.min(nap, until - now());
            }
            Thread.sleep(Math.max(1, nap));
            pause = Math.min(2 * pause, timing.importPauseMs);
        }
        imported = true;
        append(new JSONObject().put("e", "imported").put("at", System.currentTimeMillis()));
        try {
            importState();
            if (importRows > 1) {
                accountingProblems.add("QAHome has imported this run " + importRows + " times and shows each failure as often: delete all but one"
                    + " of its rows of verify_main (src_id " + mainId + ", src_tb 'shell_main'), and their rows of verify_item");
            }
        } catch (SQLException e) {
            log("reading verify_main: " + e.getMessage());
        }
        return Outcome.IMPORTED;
    }

    /** Whether nothing took the call at QAHome's address. */
    private static boolean neverSent(IOException e) {
        return e instanceof ConnectException || e instanceof NoRouteToHostException || e instanceof UnknownHostException
            || e instanceof SocketTimeoutException && String.valueOf(e.getMessage()).contains("onnect");   // not "Read timed out"
    }

    /** QAHome's import writes its row of verify_main first, and num_new_fail there when all the failures are in. */
    private Import importState() throws SQLException {
        try (Connection c = db.open();
             PreparedStatement st = c.prepareStatement("select num_new_fail, id from verify_main where src_id=? and src_tb='shell_main'")) {
            st.setInt(1, mainId);
            try (ResultSet rs = st.executeQuery()) {
                Import there = Import.NONE;
                importRows = 0;
                while (rs.next()) {
                    importRows++;
                    if (there != Import.BEGUN) there = rs.getString(1) == null ? Import.BEGUN : Import.THROUGH;
                }
                return there;
            }
        }
    }

    // ------------------------------------------------------------------ ledger and decisions

    @Override
    void own(JSONObject e) {
        switch (e.optString("e")) {
            case "start": startTime = e.getLong("startTime"); break;
            case "main": mainId = e.getInt("mainId"); break;
            case "imported": imported = true; break;
            case "gap": gaps++; break;
            case "import":
                quietUntil = now() + timing.importUnknownMs - Math.max(0, System.currentTimeMillis() - e.getLong("at"));
                break;
            case "import-over": quietUntil = now(); break;
            default: break;
        }
    }

    /** Rows of decisions made before this start are written later, once the writer is ready. */
    @Override
    void decided(Judge.Decision d, boolean live) {
        if (d.reason != null && d.reason.startsWith(Judge.NOT_RUN_ALONE)) {
            notAlone.merge(d.reason.substring(Judge.NOT_RUN_ALONE.length()), 1, Integer::sum);
        }
        switch (d.action) {
            case RECORD:
                if (live) write(d); else replayedRows.put(d.test, d);
                break;
            case FAILED_RUN:
                if (live) writeFailedRun(d); else replayedFailedRuns.add(d);
                break;
            case NOT_TESTED:
                if (live) log("not tested: " + d.test + ": " + d.reason);
                break;
            case AGAIN:
                if (live) log("system fault, again: " + d.test + ": " + d.reason);
                break;
            default:
                if (live) log("ignored: " + (d.test == null ? "" : d.test + ": ") + d.reason);
                break;
        }
    }

    private void write(Judge.Decision d) {
        queue.add("row of " + d.test, (failures, last) ->
            // after a few failures of the last-passed-run statements only, the case's own row goes in without them
            writer.record(row(d), !(failures >= 3 && last instanceof QahomeWriter.LastPassException)));
    }

    private void writeFailedRun(Judge.Decision d) {
        queue.add("failed run " + (d.retryCount + 1) + " of " + d.test, (failures, last) -> writer.recordFailedRun(row(d)));
    }

    /** The row of a decision, from the ledger: a queue of rows with their texts could take all memory. */
    private CaseRow row(Judge.Decision d) throws SQLException {
        try {
            return Judge.row(ledger.read(d.at).getJSONObject("entry"), d.retryCount);
        } catch (IOException e) {
            throw new SQLException("the run's ledger cannot be read: " + e.getMessage(), e);
        }
    }

    /**
     * Rows decided before a restart that the database does not have. All failed runs are offered: a case that has its
     * row may lack one of them still, and the writer passes over those that are there.
     */
    private void writeReplayed() throws InterruptedException {
        if (replayedRows.isEmpty() && replayedFailedRuns.isEmpty()) return;
        Set<String> have = null;
        String problem = null;
        try {
            have = writer.recorded();
        } catch (SQLException e) {
            problem = e.getMessage();
        }
        int n = 0;
        for (Judge.Decision d : replayedFailedRuns) writeFailedRun(d);
        for (Judge.Decision d : replayedRows.values()) {
            if (have == null || !have.contains(Judge.CASE_FILE_PREFIX + d.test)) {
                write(d);
                n++;
            }
        }
        log("after the restart: " + n + " decided row(s) to write" + (problem == null ? "" : " (the database could not say which it has: " + problem + ")"));
        replayedRows.clear();
        replayedFailedRuns.clear();
    }

    // ------------------------------------------------------------------ plumbing

    @Override
    Judge.Rules rules() {
        return cfg.rules();
    }

    @Override
    JSONObject request(String key, List<String> tests, List<String> testers, boolean alone) {
        JSONObject request = cfg.request(key, tests, testers, alone);
        JSONObject ms = new JSONObject();
        for (String t : tests) ms.putOpt(t, took.get(t));
        if (ms.length() > 0) request.getJSONObject("regression").put("caseMs", ms);
        return request;
    }

    @Override
    String progress() {
        return queue == null ? "" : ", writes waiting " + queue.pending() + (queue.trouble() == null ? "" : " (" + queue.trouble() + ")");
    }

    @Override
    void close() {
        if (queue != null) queue.close();
    }

    /** report.txt in the run's directory: what the run did, for the owner. */
    @Override
    void report(Outcome o) {
        StringBuilder b = new StringBuilder();
        b.append("Run ").append(cfg).append('\n');
        b.append("Outcome: ").append(o).append(" (exit ").append(o.code).append(")\n");
        if (why != null) b.append("Why: ").append(why).append('\n');
        b.append("shell_main: ").append(mainId == 0 ? "none yet" : String.valueOf(mainId)).append('\n');
        if (state != null && state.planned()) {
            b.append("Planned: ").append(state.plannedCount()).append(" to run, ").append(state.skippedByMacro().size()).append(" skipped by macro, ")
                .append(state.skippedByList().size()).append(" by the list\n");
            if (!state.ctpCommit().isEmpty()) b.append("CTP: ").append(state.ctpCommit()).append('\n');
            b.append("Phases: ").append(state.phases()).append('\n');
            Map<String, String> nt = state.notTested();
            b.append("Not tested: ").append(nt.size()).append('\n');
            for (Map.Entry<String, String> e : nt.entrySet()) b.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            for (Map.Entry<String, Integer> e : notAlone.entrySet()) {
                b.append("Not run alone: ").append(e.getValue()).append(" failed case(s): ").append(e.getKey()).append('\n');
            }
            b.append(crashes.text()).append(numbers.text()).append(FirstFailures.text(cfg.stateRoot, cfg.msgId, cfg.buildType(), state.passedAlone()));
        }
        for (String note : cfg.notes) b.append("Configuration: ").append(note).append('\n');
        for (Map.Entry<String, String> w : warnings.entrySet()) b.append("Tester ").append(w.getKey()).append(": ").append(w.getValue()).append('\n');
        for (Map.Entry<String, String> w : excluded.entrySet()) b.append("Left out ").append(w.getKey()).append(": ").append(w.getValue()).append('\n');
        b.append(disks());
        if (queue != null) for (String f : queue.failed()) b.append("Write given up: ").append(f).append('\n');
        for (String p : accountingProblems) b.append("Accounting problem: ").append(p).append('\n');
        try {
            Files.write(new File(cfg.runDir(), "report.txt").toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
            reported = true;
            if (o == Outcome.IMPORTED) FirstFailures.keep(cfg.stateRoot, cfg.msgId, cfg.buildType(), cfg.build, state.passedAlone());
        } catch (IOException e) {
            log("cannot write the report: " + e.getMessage());
        }
    }

    private static List<String> prefixed(List<String> cases) {
        List<String> out = new ArrayList<>();
        for (String c : cases) out.add(Judge.CASE_FILE_PREFIX + c);
        return Collections.unmodifiableList(out);
    }

    private static String oneLine(String s) {
        String t = s.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    /**
     * One GET that is sent once. HttpURLConnection sends a request again by itself when the connection ends before the answer:
     * a second call of the import. Public for tests.
     */
    public static String httpGet(String url) throws IOException {
        URL u = new URL(url);
        int port = u.getPort() < 0 ? u.getDefaultPort() : u.getPort();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (Socket s = u.getProtocol().equals("https") ? SSLSocketFactory.getDefault().createSocket() : new Socket()) {
            s.connect(new InetSocketAddress(u.getHost(), port), 15_000);
            s.setSoTimeout(30 * 60_000);
            s.getOutputStream().write(("GET " + u.getFile() + " HTTP/1.0\r\nHost: " + u.getHost() + ":" + port + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            InputStream in = s.getInputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        }
        String answer = new String(b.toByteArray(), StandardCharsets.UTF_8);
        int head = answer.indexOf("\r\n\r\n");
        if (head < 0 || !answer.matches("(?s)HTTP/1\\.[01] \\d{3}\\b.*")) {
            throw new IOException("the connection ended without an answer" + (answer.isEmpty() ? "" : ": " + oneLine(answer)));
        }
        return "HTTP " + answer.substring(9, 12) + " " + answer.substring(head + 4);
    }

    /** For tests: the counts of each phase. */
    Map<Judge.Phase, Integer> phases() {
        return state == null ? new HashMap<>() : state.phases();
    }
}
