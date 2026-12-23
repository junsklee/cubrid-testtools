package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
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
import java.util.HashSet;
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
        IMPORT_FAILED(4),
        /** The runner itself failed (an exception, no memory): run again to go on. */
        FAILED(5);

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
        /** The longest pause after requests that brought nothing (it starts at pauseMs and doubles). */
        public long maxPauseMs = 5 * 60_000L;
        /** How long the start waits for the testers that are not usable (tester_wait_minutes). */
        public long testerWaitMs;
        /** A request that runs without a result for this long is cancelled: the Builder waits no longer for a case. */
        public long stuckMs = Long.MAX_VALUE;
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
            t.testerWaitMs = c.testerWaitMinutes * 60_000L;
            t.stuckMs = (c.caseTimeoutMinutes + 240) * 60_000L;   // RegressionOptions.readTimeoutMs and an hour
            t.aloneBudgetMs = c.aloneBudgetMinutes * 60_000L;
            return t;
        }
    }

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
    /** Failed cases that did not run alone, by the reason. */
    private final Map<String, Integer> notAlone = new LinkedHashMap<>();
    private final CrashReport crashes = new CrashReport();
    /** Rows decided before this start, written once the writer is ready. */
    private final Map<String, Judge.Decision> replayedRows = new LinkedHashMap<>();
    private final Map<String, Judge.Decision> replayedFirst = new LinkedHashMap<>();

    // what this start saw
    private List<String> usable = new ArrayList<>();
    private final Map<String, String> excluded = new LinkedHashMap<>();
    private final Map<String, String> warnings = new LinkedHashMap<>();
    private String trouble;
    private Patience patience;
    /** Requests that gave a case its result, and those cancelled because they gave none for too long. */
    private final Set<String> gave = new HashSet<>();
    private final Set<String> stuck = new HashSet<>();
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
        Outcome o;
        try {
            QahomeDatabase database = QahomeDatabase.of(new File(System.getenv().getOrDefault("CTP_HOME", ".")), cfg.ctpConf());
            o = new QahomeRunner(cfg, new BuilderClient(cfg.builderUrl), database, database, QahomeRunner::httpGet,
                Timing.of(cfg), System.out).run();
        } catch (Throwable e) {
            // java's own exit code for this would be that of NOT_STARTED
            e.printStackTrace(System.out);
            o = Outcome.FAILED;
        }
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
            state = new RunState(new Judge(cfg.rules()));
            ledger = RunLedger.open(new File(dir, "run.jsonl").toPath(), this::replay);
            Files.deleteIfExists(new File(dir, NO_OPEN_REQUESTS).toPath());
            try {
                Outcome o = work();
                report(o);
                if (state.following().isEmpty() && state.pending() == null) {
                    noOpenRequests(dir);
                }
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
        for (String note : cfg.notes) log("NOTE: " + note);
        if (ledger.dropped() > 0) {
            log("the ledger had " + ledger.dropped() + " unreadable line(s), dropped");
        }
        if (ledger.events() > 0) {
            log("ledger: " + ledger.events() + " events read; " + state.phases() + (mainId > 0 ? ", shell_main " + mainId : ""));
        }
        earlierRuns();

        String problem = waitFor("a usable tester", this::refreshTesters);
        if (problem != null && mainId == 0) {
            return notStarted("no usable tester for " + minutes(timing.infraWaitMs) + ": " + problem);
        }
        if (mainId == 0 && !excluded.isEmpty()) {
            // The suite's request names its testers once: one that comes a minute later would not take part
            waitFor("the other testers", timing.testerWaitMs, () -> {
                refreshTesters();
                return excluded.isEmpty() ? null : excluded.toString();
            }, () -> false);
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

    /** Submits, follows and decides until every case has its end. One request at a time. */
    private void follow() throws IOException, InterruptedException {
        long lastTesters = now();
        patience = new Patience(now(), timing.infraWaitMs, timing.pauseMs, timing.maxPauseMs);
        while (!state.finished()) {
            if (usable.isEmpty() || now() - lastTesters >= timing.testerCheckMs) {
                lastTesters = now();
                try {
                    refreshTesters();
                } catch (IOException e) {
                    trouble = "the Builder does not answer: " + e.getMessage();
                }
            }
            boolean answered = false;
            for (Map.Entry<String, Integer> r : state.following().entrySet()) {
                answered = read(r.getKey(), r.getValue());
            }
            if (!answered) {
                patience.passed(now(), Patience.Builder.IDLE);
            }
            budget();
            submit();
            if (patience.over() && !state.finished()) {
                giveUp();
            }
            progressLine();
            if (!state.finished() && (state.following().isEmpty() || !answered)) {
                Thread.sleep(timing.pauseMs);
            }
        }
    }

    /** Reads a page of a request's journal; false when the Builder did not give it. */
    private boolean read(String task, int after) throws IOException {
        BuilderClient.Page p;
        try {
            p = builder.results(task, after, timing.pollWaitMs);
        } catch (IOException e) {
            trouble = "the Builder does not give the results of " + task + ": " + e.getMessage();
            return false;
        }
        Judge.Phase phase = state.phaseOfRequest(task);
        patience.passed(now(), "queued".equals(p.state) ? Patience.Builder.QUEUED
            : stuck.contains(task) ? Patience.Builder.IDLE : Patience.Builder.RUNNING);
        for (int i = 0; i < p.entries.size(); i++) {
            JSONObject entry = p.entries.get(i);
            if (!entry.has("at")) entry.put("at", System.currentTimeMillis());
            for (Judge.Decision d : apply(new JSONObject().put("e", "entry").put("taskId", task).put("n", p.numbers.get(i))
                    .put("testers", Math.max(1, usable.size())).put("entry", entry))) {
                if (d.action == Judge.Action.RECORD || d.action == Judge.Action.FIRST_FAILURE) {
                    patience.result(phase);
                    gave.add(task);
                    trouble = null;
                } else if (d.action != Judge.Action.IGNORE) {
                    patience.fault();
                    trouble = "system fault: " + d.reason;
                }
            }
        }
        if (p.over()) {
            String how = p.end != null ? p.end.optString("end", p.state) : p.state;
            String message = p.end != null ? p.end.optString("message", p.message) : p.message;
            apply(new JSONObject().put("e", "ended").put("taskId", task).put("state", how).put("message", message));
            log("request " + task + " (" + phase + ") ended " + how + (message.isEmpty() ? "" : ": " + message)
                + "; " + state.phases());
            boolean useful = gave.remove(task);
            if (!useful && !"done".equals(how)) {
                trouble = "a request ended " + how + " without any result" + (message.isEmpty() ? "" : ": " + message);
            }
            patience.ended(now(), phase, useful);
        } else if (patience.silentMs() > timing.stuckMs && !stuck.contains(task)) {
            log("request " + task + " gave no result for " + minutes(patience.silentMs()) + ": cancelling it");
            if (cancel(task)) stuck.add(task);
        }
        return true;
    }

    private boolean cancel(String task) throws IOException {
        try {
            builder.remove(task);
            return true;
        } catch (IOException e) {
            log("cancelling " + task + ": " + e.getMessage());
            return false;
        }
    }

    /** The time for alone runs: cases still waiting are recorded from their first run. */
    private void budget() throws IOException {
        JSONObject over = new JSONObject().put("e", "budget")
            .put("reason", "the time for alone runs (" + minutes(timing.aloneBudgetMs) + ") was up");
        if (state.budgetOver()) {
            if (!state.toSubmit(Judge.Phase.ALONE).isEmpty()) {
                apply(over);   // cases of an alone request that ended after the budget
            }
            return;
        }
        boolean suiteThrough = state.phases().get(Judge.Phase.SUITE) == 0;
        boolean noTime = timing.aloneBudgetMs == 0 && suiteThrough && !state.toSubmit(Judge.Phase.ALONE).isEmpty();
        if (noTime || (aloneStart > 0 && System.currentTimeMillis() - aloneStart >= timing.aloneBudgetMs)) {
            for (String task : state.following().keySet()) {
                if (state.phaseOfRequest(task) == Judge.Phase.ALONE) cancel(task);
            }
            log("the time for alone runs (" + minutes(timing.aloneBudgetMs) + ") is up");
            apply(over);
        }
    }

    /**
     * What to send next, or null. Failed cases run when no case of the suite is left, or while its rest waits
     * after a request that brought nothing.
     */
    private Judge.Phase next() {
        if (!state.following().isEmpty()) return null;
        if (!state.toSubmit(Judge.Phase.SUITE).isEmpty() && !patience.pausing(now(), Judge.Phase.SUITE)) {
            return Judge.Phase.SUITE;
        }
        boolean time = timing.aloneBudgetMs > 0 && !state.budgetOver();
        if (time && !state.toSubmit(Judge.Phase.ALONE).isEmpty() && !patience.pausing(now(), Judge.Phase.ALONE)) {
            return Judge.Phase.ALONE;
        }
        return null;
    }

    /**
     * Submits what needs a run. The ledger has the submission before the Builder gets it, and until the Builder's
     * answer is known it is sent again and again under its key: the Builder starts it once, whatever got lost.
     */
    private void submit() throws IOException {
        if (usable.isEmpty()) return;
        if (state.pending() == null) {
            Judge.Phase phase = next();
            if (phase == null) return;
            apply(new JSONObject().put("e", "submit").put("key", state.nextKey()).put("phase", phase.name())
                .put("cases", new JSONArray(state.toSubmit(phase))));
        }
        RunState.Submission s = state.pending();
        boolean alone = s.phase == Judge.Phase.ALONE;
        String id;
        try {
            id = builder.submit(cfg.request(s.key, s.cases, usable, alone));
        } catch (IOException e) {
            trouble = "the Builder did not take " + s.cases.size() + " cases: " + e.getMessage();
            log(trouble);
            if (e instanceof BuilderClient.Refused && ((BuilderClient.Refused) e).permanent()) {
                apply(new JSONObject().put("e", "refused").put("key", s.key).put("message", String.valueOf(e.getMessage())));
                patience.ended(now(), s.phase, false);
            }
            return;
        }
        apply(new JSONObject().put("e", "request").put("key", s.key).put("taskId", id));
        log("request " + id + ": " + s.cases.size() + " cases " + (alone ? "alone" : "in the suite") + " on " + usable);
        if (alone && aloneStart == 0) {
            aloneStart = System.currentTimeMillis();
            append(new JSONObject().put("e", "aloneStart").put("at", aloneStart));
        }
    }

    /**
     * Nothing could run for infra_wait_minutes: a case that never ran on a healthy tester is "not tested"
     * (section 5), one that failed there is recorded from that run.
     */
    private void giveUp() throws IOException {
        String why = "nothing could run for " + minutes(patience.lostMs()) + (trouble == null ? "" : " (" + trouble + ")");
        log("giving up the open cases: " + why);
        for (String task : state.following().keySet()) cancel(task);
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

    /** An event of the ledger that is opened: rebuilds the state. Rows are written later, once the writer is ready. */
    private void replay(JSONObject e, long at) {
        if (!RunState.isStateEvent(e)) {
            own(e);
            return;
        }
        for (Judge.Decision d : state.apply(e, at)) decided(d, false);
        noteCrashes(e);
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
    private List<Judge.Decision> apply(JSONObject event) throws IOException {
        long at = append(event);
        List<Judge.Decision> decisions = state.apply(event, at);
        for (Judge.Decision d : decisions) decided(d, true);
        noteCrashes(event);
        return decisions;
    }

    private void noteCrashes(JSONObject event) {
        if ("entry".equals(event.optString("e"))) {
            JSONObject entry = event.getJSONObject("entry");
            JSONObject result = entry.optJSONObject("result");
            crashes.add(entry, Judge.fault(result, result == null ? null : result.optJSONObject("regression")) == null);
        }
    }

    private long append(JSONObject event) throws IOException {
        if (timing.crashBeforeEvent > 0 && ++appended >= timing.crashBeforeEvent) {
            throw new Crash();
        }
        try {
            return ledger.append(event);
        } catch (IOException e) {
            throw new LedgerBroken(e);
        }
    }

    private void decided(Judge.Decision d, boolean live) {
        if (d.reason != null && d.reason.startsWith(Judge.NOT_RUN_ALONE)) {
            notAlone.merge(d.reason.substring(Judge.NOT_RUN_ALONE.length()), 1, Integer::sum);
        }
        switch (d.action) {
            case RECORD:
                if (live) write(d); else replayedRows.put(d.test, d);
                break;
            case FIRST_FAILURE:
                if (live) writeFirst(d); else replayedFirst.put(d.test, d);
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

    private void writeFirst(Judge.Decision d) {
        queue.add("first run of " + d.test, (failures, last) -> writer.recordFirstFailure(row(d)));
    }

    /** The row of a decision, from the ledger: a queue of rows with their texts could take all memory. */
    private CaseRow row(Judge.Decision d) throws SQLException {
        try {
            return Judge.row(ledger.read(d.at).getJSONObject("entry"), d.retryCount);
        } catch (IOException e) {
            throw new SQLException("the run's ledger cannot be read: " + e.getMessage(), e);
        }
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
        for (Judge.Decision d : replayedFirst.values()) {
            if (have == null || !have.contains(Judge.CASE_FILE_PREFIX + d.test)) writeFirst(d);
        }
        for (Judge.Decision d : replayedRows.values()) {
            if (have == null || !have.contains(Judge.CASE_FILE_PREFIX + d.test)) {
                write(d);
                n++;
            }
        }
        log("after the restart: " + n + " decided row(s) to write" + (problem == null ? "" : " (the database could not say which it has: " + problem + ")"));
        replayedRows.clear();
        replayedFirst.clear();
    }

    /** In a run's directory: none of its Builder requests is open. */
    private static final String NO_OPEN_REQUESTS = "no_open_requests";

    private void noOpenRequests(File dir) {
        try {
            Files.write(new File(dir, NO_OPEN_REQUESTS).toPath(), (stamp(System.currentTimeMillis()) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log("cannot mark " + dir + ": " + e.getMessage());   // the next run looks once more
        }
    }

    /**
     * Cancels the open Builder requests of earlier runs (QAHome's cancel kills a runner without telling the
     * Builder), and deletes the directories of runs older than state_keep_days.
     */
    private void earlierRuns() {
        File[] dirs = cfg.stateRoot.listFiles(File::isDirectory);
        if (dirs == null) return;
        for (File d : dirs) {
            File journal = new File(d, "run.jsonl");
            if (d.getName().equals(cfg.runDir().getName()) || !journal.isFile()) continue;
            boolean old = System.currentTimeMillis() - journal.lastModified() > cfg.stateKeepDays * 24L * 3_600_000L;
            boolean closed = new File(d, NO_OPEN_REQUESTS).exists();
            if (closed && !old) continue;
            try (FileChannel ch = FileChannel.open(new File(d, "lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock l = tryLock(ch);
                if (l == null) {
                    log("run " + d.getName() + " has a runner: left alone");
                    continue;
                }
                try {
                    if (!closed) closed = cancelOpenRequests(d, journal);
                    if (closed && old) {
                        for (String f : new String[] {"run.jsonl", "report.txt", "message.env", NO_OPEN_REQUESTS, "lock"}) {
                            Files.deleteIfExists(new File(d, f).toPath());
                        }
                        Files.delete(d.toPath());
                        log("the state of run " + d.getName() + " is older than " + cfg.stateKeepDays + " days: deleted");
                    }
                } finally {
                    l.release();
                }
            } catch (IOException e) {
                log("earlier run " + d.getName() + ": " + e.getMessage());
            }
        }
    }

    private boolean cancelOpenRequests(File dir, File journal) throws IOException {
        boolean all = true;
        for (String task : openRequests(journal)) {
            try {
                log("cancelling request " + task + " of the earlier run " + dir.getName() + ": "
                    + (builder.remove(task) ? "cancelled" : "already over"));
            } catch (IOException e) {
                all = false;
                log("cancelling request " + task + " of the earlier run " + dir.getName() + ": " + e.getMessage());
            }
        }
        if (all) noOpenRequests(dir);
        return all;
    }

    static Set<String> openRequests(File journal) throws IOException {
        Set<String> open = new LinkedHashSet<>();
        try (BufferedReader in = Files.newBufferedReader(journal.toPath(), StandardCharsets.UTF_8)) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.contains("\"e\":\"entry\"")) continue;   // the results, some hundred MB in all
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
        return waitFor(what, timing.infraWaitMs, check, stop);
    }

    private String waitFor(String what, long limitMs, Check check, Stop stop) throws InterruptedException, IOException {
        long until = now() + limitMs;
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
            if (stop.now() || now() >= until) return p;
            Thread.sleep(timing.pauseMs);
        }
    }

    private Outcome notStarted(String why) {
        log("NOT STARTED: " + why + (mainId == 0 ? " (nothing was written to QAHome)" : ""));
        return Outcome.NOT_STARTED;
    }

    /** Milliseconds of a clock that nobody sets. */
    private static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    private void progressLine() {
        if (lastProgressLine != 0 && now() - lastProgressLine < timing.progressMs) return;
        lastProgressLine = now();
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
            for (Map.Entry<String, Integer> e : notAlone.entrySet()) {
                b.append("Not run alone: ").append(e.getValue()).append(" failed case(s): ").append(e.getKey()).append('\n');
            }
            b.append(crashes.text());
        }
        for (String note : cfg.notes) b.append("Configuration: ").append(note).append('\n');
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
        return ms % 60_000 == 0 || ms >= 600_000 ? Math.round(ms / 60_000.0) + " min" : (ms / 1000.0) + " s";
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
