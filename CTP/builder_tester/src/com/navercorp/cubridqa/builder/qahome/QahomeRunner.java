package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The runner of a QAHome shell regression run (docs/QAHOME_REGRESSION.md, section 3): plans the cases,
 * submits them to the Builder, follows the journal, judges every result, writes QAHome's rows and calls
 * the import once.
 *
 * <p>Everything it learns goes to its ledger before it acts on it, so a runner killed at any moment (QAHome's
 * cancel, a controller restart) and started again for the same message reaches the same state and goes on.
 * It needs no Docker and no QAHome code: the Builder, the database and the import URL are all it talks to.
 */
public final class QahomeRunner {

    /** How a run ended; the code is the exit status of run_shell_docker.sh. */
    public enum Outcome {
        /** The import was called (the report says whether cases were not tested). */
        IMPORTED(0),
        /** Nothing was written to QAHome: the checks or the plan failed. QAHome shows START FAILED. */
        NOT_STARTED(1),
        /** QAHome has the run, but no case could be tested: no import (NO RESULT). */
        NOTHING_TESTED(2),
        /** Stopped with work left (database away, ledger not writable, another runner): run again to go on. */
        STOPPED(3),
        /** The import did not go through: the rows are complete, the import must be called by hand. */
        IMPORT_FAILED(4);

        public final int code;

        Outcome(int code) {
            this.code = code;
        }
    }

    /** The import call (an HTTP GET of feedback_notice_qahome_url). */
    public interface Importer {
        String get(String url) throws IOException;
    }

    /** Waits of the runner; the defaults are for production, the tests make them short. */
    public static final class Timing {
        /** waitMs of /results when one request is followed. */
        public long pollWaitMs = 20_000;
        /** A pause when there is nothing to follow, or the Builder is away. */
        public long pauseMs = 5_000;
        /** How often the testers' health is asked again. */
        public long testerCheckMs = 5 * 60_000L;
        /** Without progress for this long the open cases are given up (infra_wait_minutes). */
        public long infraWaitMs;
        /** The time for alone runs (alone_budget_minutes). */
        public long aloneBudgetMs;
        /** A progress line at most this often. */
        public long progressMs = 5 * 60_000L;
        /** Tests only: the runner dies (an Error) before it appends its n-th event; 0: never. */
        public int crashBeforeEvent;

        public static Timing of(RunnerConfig c) {
            Timing t = new Timing();
            t.infraWaitMs = c.infraWaitMinutes * 60_000L;
            t.aloneBudgetMs = c.aloneBudgetMinutes * 60_000L;
            return t;
        }
    }

    private static final String NOT_RUN_ALONE = "not run alone";

    private final RunnerConfig cfg;
    private final BuilderClient builder;
    private final QahomeWriter.Connections db;
    private final WriteQueue.Probe probe;
    private final Importer importer;
    private final Timing timing;
    private final PrintStream out;

    private RunLedger ledger;
    private RunState state;
    private QahomeWriter writer;
    private WriteQueue queue;

    // the runner's own facts, from its ledger
    private long startTime;
    private int mainId;
    private long aloneStart;
    private boolean imported;
    private int budgetCut;
    /** Rows decided before this start, written once the writer is ready. */
    private final Map<String, CaseRow> replayedRows = new LinkedHashMap<>();
    private final Map<String, CaseRow> replayedFirst = new LinkedHashMap<>();

    // what this start saw
    private List<String> usable = new ArrayList<>();
    private final Map<String, String> excluded = new LinkedHashMap<>();
    private final Map<String, String> warnings = new LinkedHashMap<>();
    private String trouble;
    private long lastProgressLine;
    private int appended;
    private final List<String> accountingProblems = new ArrayList<>();

    public QahomeRunner(RunnerConfig cfg, BuilderClient builder, QahomeWriter.Connections db, WriteQueue.Probe probe,
                        Importer importer, Timing timing, PrintStream out) {
        this.cfg = cfg;
        this.builder = builder;
        this.db = db;
        this.probe = probe;
        this.importer = importer;
        this.timing = timing;
        this.out = out;
    }

    /** run_shell_docker.sh: {@code java ... QahomeRunner <conf/shell_docker.conf>}, the message in the environment. */
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: QahomeRunner <conf/shell_docker.conf>   (the message's keys in the environment)");
            System.exit(Outcome.NOT_STARTED.code);
        }
        RunnerConfig cfg;
        try {
            cfg = RunnerConfig.load(new File(args[0]), System.getenv());
        } catch (IllegalArgumentException e) {
            System.out.println("[runner] cannot start: " + e.getMessage());
            System.exit(Outcome.NOT_STARTED.code);
            return;
        }
        QahomeDatabase database = QahomeDatabase.of(new File(System.getenv().getOrDefault("CTP_HOME", ".")), cfg.ctpConf());
        Outcome o = new QahomeRunner(cfg, new BuilderClient(cfg.builderUrl), database, database, QahomeRunner::httpGet,
            Timing.of(cfg), System.out).run();
        System.out.println("[runner] " + o + " (exit " + o.code + ")");
        System.exit(o.code);
    }

    // ------------------------------------------------------------------ the run

    public Outcome run() throws IOException, InterruptedException {
        File dir = cfg.runDir();
        Files.createDirectories(dir.toPath());
        try (FileChannel lockFile = FileChannel.open(new File(dir, "lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = tryLock(lockFile);
            if (lock == null) {
                log("another runner works on " + dir + ": stopping");
                return Outcome.STOPPED;
            }
            ledger = RunLedger.open(new File(dir, "run.jsonl").toPath());
            try {
                Outcome o = work();
                report(o);
                return o;
            } catch (LedgerBroken e) {
                log("the ledger cannot be written (" + e.getMessage() + "): stopping; run again to go on");
                return Outcome.STOPPED;
            } finally {
                if (queue != null) queue.close();
                ledger.close();
                lock.release();
            }
        }
    }

    private Outcome work() throws IOException, InterruptedException {
        String version = QahomeRunner.class.getPackage() == null ? null : QahomeRunner.class.getPackage().getImplementationVersion();
        log("runner " + (version == null ? "(no jar version)" : version) + ", run of " + cfg);
        state = new RunState(new Judge(cfg.rules()));
        replay();
        cancelEarlierRuns();

        String problem = waitFor("a usable tester", this::refreshTesters);
        if (problem != null && mainId == 0) {
            return notStarted("no usable tester for " + minutes(timing.infraWaitMs) + ": " + problem);
        }
        if (mainId == 0) {
            problem = waitFor("the package", () -> builder.packageProblem(cfg.packageUrl));
            if (problem != null) {
                return notStarted("the package " + cfg.packageUrl + " is not there: " + problem);
            }
            if (!state.planned()) {
                String p = plan();
                if (p != null) return notStarted(p);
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
                return notStarted(problem);
            }
            mainId = writer.mainId();
            append(new JSONObject().put("e", "main").put("mainId", mainId));
            log("shell_main " + mainId + ": " + state.plannedCount() + " to run, " + state.skippedByMacro().size() + " skipped by macro, "
                + state.skippedByList().size() + " by the list");
        } else {
            writer = new QahomeWriter(db, cfg.qahomeRun(startTime));
            writer.resume(mainId);
            log("going on with shell_main " + mainId + ": " + state.phases());
        }
        queue = new WriteQueue(probe);
        writeReplayed();

        follow();
        return finish();
    }

    /** The case plan at the run's testcase commit; null, or why there is none. */
    private String plan() throws IOException, InterruptedException {
        JSONObject[] plan = new JSONObject[1];
        String[] refused = new String[1];
        String problem = waitFor("the case plan", () -> {
            try {
                plan[0] = builder.plan(cfg.tcCommit, cfg.excludeMacro, cfg.excludeFile, cfg.extraExcludes);
                return null;
            } catch (BuilderClient.Refused e) {
                if (e.permanent()) refused[0] = e.getMessage();
                return "the Builder: " + e.getMessage();
            }
        }, () -> refused[0] != null);
        if (plan[0] == null) {
            return "no case plan of " + cfg.tcCommit + ": " + (refused[0] != null ? refused[0] : problem);
        }
        JSONObject e = new JSONObject().put("e", "plan").put("tcCommit", cfg.tcCommit).put("run", plan[0].getJSONArray("run"))
            .put("macro", plan[0].optJSONArray("skippedByMacro")).put("list", plan[0].optJSONArray("skippedByList"));
        apply(e);
        log("plan: " + state.plannedCount() + " cases to run, " + state.skippedByMacro().size() + " skipped by macro, "
            + state.skippedByList().size() + " by the list");
        return null;
    }

    /** Submits, follows and decides until every case has its end. */
    private void follow() throws IOException, InterruptedException {
        long lastProgress = System.currentTimeMillis();
        long lastTesters = System.currentTimeMillis();
        while (!state.finished()) {
            long now = System.currentTimeMillis();
            boolean progress = false;
            if (usable.isEmpty() || now - lastTesters >= timing.testerCheckMs) {
                lastTesters = now;
                try {
                    refreshTesters();
                } catch (IOException e) {
                    trouble = "the Builder does not answer: " + e.getMessage();
                }
            }
            Map<String, Integer> following = state.following();
            for (Map.Entry<String, Integer> r : following.entrySet()) {
                progress |= read(r.getKey(), r.getValue(), following.size() == 1 ? timing.pollWaitMs : Math.min(1_000, timing.pollWaitMs));
            }
            budget();
            progress |= submit();
            now = System.currentTimeMillis();
            if (progress) {
                lastProgress = now;
                trouble = null;
            } else if (now - lastProgress >= timing.infraWaitMs) {
                giveUp(now - lastProgress);
            }
            progressLine(now);
            if (!progress && state.following().isEmpty() && !state.finished()) {
                Thread.sleep(timing.pauseMs);
            }
        }
    }

    /** Reads a page of a request's journal; true when the Builder is working on it or gave results. */
    private boolean read(String task, int after, long waitMs) throws IOException {
        BuilderClient.Page p;
        try {
            p = builder.results(task, after, waitMs);
        } catch (IOException e) {
            if (e instanceof LedgerBroken) throw e;
            trouble = "the Builder does not give the results of " + task + ": " + e.getMessage();
            return false;
        }
        for (int i = 0; i < p.entries.size(); i++) {
            apply(new JSONObject().put("e", "entry").put("taskId", task).put("n", p.numbers.get(i))
                .put("testers", Math.max(1, usable.size())).put("entry", p.entries.get(i)));
        }
        if (p.over()) {
            String how = p.end != null ? p.end.optString("end", p.state) : p.state;
            apply(new JSONObject().put("e", "ended").put("taskId", task).put("state", how).put("message", p.message));
            log("request " + task + " (" + state.phaseOfRequest(task) + ") ended " + how + (p.message.isEmpty() ? "" : ": " + p.message)
                + "; " + state.phases());
            return true;
        }
        return !p.entries.isEmpty() || "running".equals(p.state) || "queued".equals(p.state);
    }

    /** The time for alone runs: cases still waiting are recorded from their first run. */
    private void budget() throws IOException {
        if (state.budgetOver()) {
            if (!state.toSubmit(Judge.Phase.ALONE).isEmpty()) {
                apply(new JSONObject().put("e", "budget"));   // cases of an alone request that ended after the budget
            }
            return;
        }
        boolean suiteThrough = state.phases().get(Judge.Phase.SUITE) == 0;
        boolean noTime = timing.aloneBudgetMs == 0 && suiteThrough && !state.toSubmit(Judge.Phase.ALONE).isEmpty();
        if (noTime || (aloneStart > 0 && System.currentTimeMillis() - aloneStart >= timing.aloneBudgetMs)) {
            for (String task : requests(Judge.Phase.ALONE)) {
                try {
                    builder.remove(task);
                } catch (IOException e) {
                    log("cancelling " + task + " at the end of the alone time: " + e.getMessage());
                }
            }
            log("the time for alone runs (" + minutes(timing.aloneBudgetMs) + ") is up");
            apply(new JSONObject().put("e", "budget"));
        }
    }

    /** Submits what needs a run, one request per phase at a time; true when one was accepted. */
    private boolean submit() throws IOException {
        if (usable.isEmpty()) return false;
        if (requests(Judge.Phase.SUITE).isEmpty()) {
            List<String> suite = state.toSubmit(Judge.Phase.SUITE);
            if (!suite.isEmpty()) {
                return submit(suite, Judge.Phase.SUITE);
            }
        }
        if (state.phases().get(Judge.Phase.SUITE) == 0 && !state.budgetOver() && timing.aloneBudgetMs > 0
            && requests(Judge.Phase.ALONE).isEmpty()) {
            List<String> alone = state.toSubmit(Judge.Phase.ALONE);
            if (!alone.isEmpty()) {
                boolean ok = submit(alone, Judge.Phase.ALONE);
                if (ok && aloneStart == 0) {
                    aloneStart = System.currentTimeMillis();
                    append(new JSONObject().put("e", "aloneStart").put("at", aloneStart));
                }
                return ok;
            }
        }
        return false;
    }

    private boolean submit(List<String> cases, Judge.Phase phase) throws IOException {
        String id;
        try {
            id = builder.submit(cfg.request(cases, usable, phase == Judge.Phase.ALONE));
        } catch (IOException e) {
            if (e instanceof LedgerBroken) throw e;
            trouble = "the Builder did not take " + cases.size() + " cases: " + e.getMessage();
            log(trouble);
            return false;
        }
        apply(new JSONObject().put("e", "request").put("taskId", id).put("phase", phase.name()).put("cases", new JSONArray(cases)));
        log("request " + id + ": " + cases.size() + " cases " + (phase == Judge.Phase.ALONE ? "alone" : "in the suite") + " on " + usable);
        return true;
    }

    /** Nothing could run for infra_wait_minutes: every open case is "not tested" (section 5). */
    private void giveUp(long quietMs) throws IOException {
        String why = "nothing could run for " + minutes(quietMs) + (trouble == null ? "" : " (" + trouble + ")");
        log("giving up the open cases: " + why);
        for (String task : state.following().keySet()) {
            try {
                builder.remove(task);
            } catch (IOException e) {
                log("cancelling " + task + ": " + e.getMessage());
            }
        }
        apply(new JSONObject().put("e", "giveup").put("reason", why));
    }

    /** Waits for the rows, counts them, comments and imports. */
    private Outcome finish() throws IOException, InterruptedException {
        log("every case has its end: " + state.phases() + "; writing what is left (" + queue.pending() + ")");
        if (!queue.drain(timing.infraWaitMs)) {
            log("QAHome's database took no write for " + minutes(timing.infraWaitMs) + " (" + queue.trouble() + "): stopping; run again to go on");
            return Outcome.STOPPED;
        }
        QahomeWriter.Counts[] counts = new QahomeWriter.Counts[1];
        String problem = waitFor("the counts", () -> {
            try {
                counts[0] = writer.count();
                return null;
            } catch (SQLException e) {
                return "counting: " + e.getMessage();
            }
        });
        if (problem != null) {
            log(problem + ": stopping; run again to go on");
            return Outcome.STOPPED;
        }
        QahomeWriter.Counts c = counts[0];
        Map<String, String> notTested = state.notTested();
        List<String> problems = accounting(c, notTested);
        accountingProblems.addAll(problems);
        String comment = comment(notTested, problems);
        if (!comment.isEmpty()) {
            problem = waitFor("shell_main.comment", () -> {
                try {
                    writer.comment(comment);
                    return null;
                } catch (SQLException e) {
                    return "writing the comment: " + e.getMessage();
                }
            });
            if (problem != null) {
                log(problem + ": stopping; run again to go on");
                return Outcome.STOPPED;
            }
        }
        log("rows: " + c + (notTested.isEmpty() ? "" : "; not tested: " + notTested.size()) + (problems.isEmpty() ? "" : "; PROBLEMS: " + problems));
        if (c.passed + c.failed == 0) {
            log("no case could be tested: no import");
            return Outcome.NOTHING_TESTED;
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
    private String comment(Map<String, String> notTested, List<String> problems) {
        StringBuilder b = new StringBuilder();
        if (!notTested.isEmpty()) {
            b.append(notTested.size()).append(" case(s) could not be tested (system faults, no row):\n");
            for (Map.Entry<String, String> e : notTested.entrySet()) {
                b.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            }
        }
        if (budgetCut > 0) {
            b.append(budgetCut).append(" failed case(s) were not run alone: the time for alone runs (")
                .append(minutes(timing.aloneBudgetMs)).append(") was up\n");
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

    /** The import, exactly once: verify_main is asked before the call and after one without a clear answer. */
    private Outcome importOnce() throws IOException, InterruptedException {
        if (imported) {
            log("imported before");
            return Outcome.IMPORTED;
        }
        if (cfg.importUrl.isEmpty()) {
            log("feedback_notice_qahome_url is not set: no import");
            return Outcome.IMPORT_FAILED;
        }
        Boolean[] there = new Boolean[1];
        String problem = waitFor("verify_main", () -> {
            try {
                there[0] = inVerifyMain();
                return null;
            } catch (SQLException e) {
                return "reading verify_main: " + e.getMessage();
            }
        });
        if (problem != null) {
            log(problem + ": stopping; run again to go on");
            return Outcome.STOPPED;
        }
        if (!there[0]) {
            String url = cfg.importUrl.replace("<MAINID>", String.valueOf(mainId));
            append(new JSONObject().put("e", "import").put("at", System.currentTimeMillis()));
            String answer;
            try {
                answer = importer.get(url);
            } catch (IOException e) {
                answer = "no answer: " + e.getMessage();
            }
            log("import " + url + ": " + oneLine(answer));
            try {
                there[0] = answer.contains("[Success]") || inVerifyMain();
            } catch (SQLException e) {
                there[0] = false;
                log("reading verify_main after the import: " + e.getMessage());
            }
            if (!there[0]) {
                log("the import did not go through; call it by hand once: " + url);
                return Outcome.IMPORT_FAILED;
            }
        }
        imported = true;
        append(new JSONObject().put("e", "imported").put("at", System.currentTimeMillis()));
        return Outcome.IMPORTED;
    }

    private boolean inVerifyMain() throws SQLException {
        try (Connection c = db.open();
             PreparedStatement st = c.prepareStatement("select id from verify_main where src_id=? and src_tb='shell_main'")) {
            st.setInt(1, mainId);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ------------------------------------------------------------------ ledger and decisions

    /** Rebuilds the state from the ledger; rows are written later, once the writer is ready. */
    private void replay() throws IOException {
        if (ledger.dropped() > 0) {
            log("the ledger had " + ledger.dropped() + " unreadable line(s), dropped");
        }
        int n = 0;
        for (JSONObject e : ledger.entries()) {
            n++;
            if (RunState.isStateEvent(e)) {
                for (Judge.Decision d : state.apply(e)) decided(d, false);
            } else {
                own(e);
            }
        }
        if (n > 0) {
            log("ledger: " + n + " events read; " + state.phases() + (mainId > 0 ? ", shell_main " + mainId : ""));
        }
    }

    private void own(JSONObject e) {
        switch (e.optString("e")) {
            case "start": startTime = e.getLong("startTime"); break;
            case "main": mainId = e.getInt("mainId"); break;
            case "aloneStart": aloneStart = e.getLong("at"); break;
            case "imported": imported = true; break;
            default: break;   // "import": an attempt; verify_main tells whether it went through
        }
    }

    /** Appends to the ledger first, then applies and acts. */
    private void apply(JSONObject event) throws IOException {
        append(event);
        for (Judge.Decision d : state.apply(event)) decided(d, true);
    }

    private void append(JSONObject event) throws IOException {
        if (timing.crashBeforeEvent > 0 && ++appended >= timing.crashBeforeEvent) {
            throw new Crash();
        }
        try {
            ledger.append(event);
        } catch (IOException e) {
            throw new LedgerBroken(e);
        }
    }

    private void decided(Judge.Decision d, boolean live) {
        if (d.reason != null && d.reason.startsWith(NOT_RUN_ALONE)) budgetCut++;
        switch (d.action) {
            case RECORD:
                if (live) write(d.row); else replayedRows.put(d.row.caseFile(), d.row);
                break;
            case FIRST_FAILURE:
                if (live) writeFirst(d.row); else replayedFirst.put(d.row.caseFile(), d.row);
                break;
            case NOT_TESTED:
                if (live) log("not tested: " + d.reason);
                break;
            case AGAIN:
                if (live) log("system fault, again: " + d.reason);
                break;
            default:
                break;
        }
    }

    private void write(CaseRow row) {
        queue.add("row of " + row.caseFile(), (failures, last) ->
            // after a few failures of the last-passed-run statements only, the case's own row goes in without them
            writer.record(row, !(failures >= 3 && last instanceof QahomeWriter.LastPassException)));
    }

    private void writeFirst(CaseRow row) {
        queue.add("first run of " + row.caseFile(), (failures, last) -> writer.recordFirstFailure(row));
    }

    /** Rows decided before a restart that the database does not have. */
    private void writeReplayed() throws InterruptedException {
        if (replayedRows.isEmpty() && replayedFirst.isEmpty()) return;
        Set<String> have = null;
        String problem = null;
        try {
            have = writer.recorded();
        } catch (SQLException e) {
            problem = e.getMessage();
        }
        int n = 0;
        for (CaseRow r : replayedFirst.values()) {
            if (have == null || !have.contains(r.caseFile())) writeFirst(r);
        }
        for (CaseRow r : replayedRows.values()) {
            if (have == null || !have.contains(r.caseFile())) {
                write(r);
                n++;
            }
        }
        log("after the restart: " + n + " decided row(s) to write" + (problem == null ? "" : " (the database could not say which it has: " + problem + ")"));
        replayedRows.clear();
        replayedFirst.clear();
    }

    /** Unfinished Builder requests of earlier runs: QAHome's cancel kills a runner without telling the Builder. */
    private void cancelEarlierRuns() {
        File[] dirs = cfg.stateRoot.listFiles(File::isDirectory);
        if (dirs == null) return;
        for (File d : dirs) {
            if (d.getName().equals(cfg.runDir().getName())) continue;
            File done = new File(d, "requests_cancelled");
            File journal = new File(d, "run.jsonl");
            if (done.exists() || !journal.isFile()) continue;
            try (FileChannel ch = FileChannel.open(new File(d, "lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock l = tryLock(ch);
                if (l == null) {
                    log("run " + d.getName() + " has a runner: left alone");
                    continue;
                }
                try {
                    Set<String> open = openRequests(journal);
                    boolean all = true;
                    for (String task : open) {
                        try {
                            log("cancelling request " + task + " of the earlier run " + d.getName() + ": " + (builder.remove(task) ? "cancelled" : "already over"));
                        } catch (IOException e) {
                            all = false;
                            log("cancelling request " + task + " of the earlier run " + d.getName() + ": " + e.getMessage());
                        }
                    }
                    if (all) Files.write(done.toPath(), (stamp(System.currentTimeMillis()) + "\n").getBytes(StandardCharsets.UTF_8));
                } finally {
                    l.release();
                }
            } catch (IOException e) {
                log("earlier run " + d.getName() + ": " + e.getMessage());
            }
        }
    }

    static Set<String> openRequests(File journal) throws IOException {
        Set<String> open = new LinkedHashSet<>();
        for (String line : Files.readAllLines(journal.toPath(), StandardCharsets.UTF_8)) {
            JSONObject e;
            try {
                e = new JSONObject(line);
            } catch (JSONException x) {
                continue;
            }
            switch (e.optString("e")) {
                case "request": open.add(e.getString("taskId")); break;
                case "ended": open.remove(e.getString("taskId")); break;
                case "giveup": open.clear(); break;
                default: break;
            }
        }
        return open;
    }

    // ------------------------------------------------------------------ testers

    /** Asks the testers' health; null when at least one can take cases, else why none can. */
    private String refreshTesters() throws IOException {
        Map<String, JSONObject> health = builder.testers(cfg.testers);
        List<String> ok = new ArrayList<>();
        Map<String, String> bad = new LinkedHashMap<>();
        for (Map.Entry<String, JSONObject> h : health.entrySet()) {
            String p = BuilderClient.testerProblem(h.getValue());
            if (p != null) {
                bad.put(h.getKey(), p);
                continue;
            }
            ok.add(h.getKey());
            String w = BuilderClient.testerWarning(h.getValue());
            if (w != null && !w.equals(warnings.get(h.getKey()))) {
                warnings.put(h.getKey(), w);
                log("tester " + h.getKey() + ": " + w);
            }
        }
        if (!ok.equals(usable) || !bad.equals(excluded)) {
            log("testers: " + (ok.isEmpty() ? "none usable" : "using " + ok) + (bad.isEmpty() ? "" : "; left out: " + bad));
        }
        usable = ok;
        excluded.clear();
        excluded.putAll(bad);
        return ok.isEmpty() ? "no usable tester: " + bad : null;
    }

    private List<String> requests(Judge.Phase phase) {
        List<String> out = new ArrayList<>();
        for (String task : state.following().keySet()) {
            if (phase.name().equals(state.phaseOfRequest(task))) out.add(task);
        }
        return out;
    }

    // ------------------------------------------------------------------ plumbing

    /** A question asked until it has no problem; returns null, or the last problem after infra_wait_minutes. */
    private interface Check {
        String problem() throws IOException;
    }

    private interface Stop {
        boolean now();
    }

    private String waitFor(String what, Check check) throws InterruptedException, IOException {
        return waitFor(what, check, () -> false);
    }

    private String waitFor(String what, Check check, Stop stop) throws InterruptedException, IOException {
        long until = System.currentTimeMillis() + timing.infraWaitMs;
        String last = null;
        while (true) {
            String p;
            try {
                p = check.problem();
            } catch (IOException e) {
                if (e instanceof LedgerBroken) throw e;
                p = "the Builder does not answer: " + e.getMessage();
            }
            if (p == null) {
                if (last != null) log(what + ": fine again");
                return null;
            }
            if (!p.equals(last)) log("waiting for " + what + ": " + p);
            last = p;
            if (stop.now() || System.currentTimeMillis() >= until) return p;
            Thread.sleep(timing.pauseMs);
        }
    }

    private Outcome notStarted(String why) {
        log("NOT STARTED: " + why + (mainId == 0 ? " (nothing was written to QAHome)" : ""));
        return Outcome.NOT_STARTED;
    }

    private void progressLine(long now) {
        if (now - lastProgressLine < timing.progressMs) return;
        lastProgressLine = now;
        log("progress: " + state.phases() + ", in flight " + state.inFlight() + ", writes waiting " + (queue == null ? 0 : queue.pending())
            + (queue != null && queue.trouble() != null ? " (" + queue.trouble() + ")" : "") + (trouble == null ? "" : "; " + trouble));
    }

    /** report.txt in the run's directory: what the run did, for the owner. */
    private void report(Outcome o) {
        StringBuilder b = new StringBuilder();
        b.append("Run ").append(cfg).append('\n');
        b.append("Outcome: ").append(o).append(" (exit ").append(o.code).append(")\n");
        b.append("shell_main: ").append(mainId).append('\n');
        if (state != null && state.planned()) {
            b.append("Planned: ").append(state.plannedCount()).append(" to run, ").append(state.skippedByMacro().size()).append(" skipped by macro, ")
                .append(state.skippedByList().size()).append(" by the list\n");
            b.append("Phases: ").append(state.phases()).append('\n');
            Map<String, String> nt = state.notTested();
            b.append("Not tested: ").append(nt.size()).append('\n');
            for (Map.Entry<String, String> e : nt.entrySet()) b.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            b.append("Not run alone (time was up): ").append(budgetCut).append('\n');
        }
        for (Map.Entry<String, String> w : warnings.entrySet()) b.append("Tester ").append(w.getKey()).append(": ").append(w.getValue()).append('\n');
        for (Map.Entry<String, String> w : excluded.entrySet()) b.append("Left out ").append(w.getKey()).append(": ").append(w.getValue()).append('\n');
        if (queue != null) for (String f : queue.failed()) b.append("Write given up: ").append(f).append('\n');
        for (String p : accountingProblems) b.append("Accounting problem: ").append(p).append('\n');
        try {
            Files.write(new File(cfg.runDir(), "report.txt").toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log("cannot write the report: " + e.getMessage());
        }
    }

    private void log(String s) {
        out.println(stamp(System.currentTimeMillis()) + " [runner] " + s);
        out.flush();
    }

    private static FileLock tryLock(FileChannel ch) throws IOException {
        try {
            return ch.tryLock();
        } catch (OverlappingFileLockException e) {
            return null;
        }
    }

    private static List<String> prefixed(List<String> cases) {
        List<String> out = new ArrayList<>();
        for (String c : cases) out.add(Judge.CASE_FILE_PREFIX + c);
        return Collections.unmodifiableList(out);
    }

    private static String stamp(long t) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(t));
    }

    private static String minutes(long ms) {
        return ms % 60_000 == 0 ? (ms / 60_000) + " min" : (ms / 1000.0) + " s";
    }

    private static String oneLine(String s) {
        String t = s.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    /** The ledger could not take an event: the runner must stop, a restart goes on from what is on disk. */
    static final class LedgerBroken extends IOException {
        private static final long serialVersionUID = 1L;

        LedgerBroken(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** Timing.crashBeforeEvent: a death at that moment, past every catch. */
    public static final class Crash extends Error {
        private static final long serialVersionUID = 1L;
    }

    static String httpGet(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(30 * 60_000);
        try {
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream i = in) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = i.read(buf)) > 0) b.write(buf, 0, n);
                }
            }
            return "HTTP " + code + " " + new String(b.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /** For tests: the counts of each phase. */
    Map<Judge.Phase, Integer> phases() {
        return state == null ? new HashMap<>() : state.phases();
    }
}
