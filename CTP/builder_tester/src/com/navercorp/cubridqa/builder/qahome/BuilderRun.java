package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cases run through the Builder until each has its end: the part the daily run ({@link QahomeRunner}) and a re-run
 * of failed cases ({@link QahomeRerun}) share. It submits the cases, follows the journal, has every result judged
 * and gives up when nothing can run for too long; what a decision means for QAHome is the subclass's.
 *
 * <p>Everything it learns goes to its ledger before it acts on it, so a runner killed at any moment (QAHome's
 * cancel, a controller restart) and started again for the same message reaches the same state and goes on.
 */
abstract class BuilderRun {

    /** How a run ended; the code is the runner's exit status. */
    public enum Outcome {
        /** The import was called (the report says whether cases were not tested). */
        IMPORTED(0),
        /** Nothing was written to QAHome: the message, the package or the plan is wrong. QAHome shows START FAILED. */
        NOT_STARTED(1),
        /** QAHome has the run, but no case could be tested, or too few (import_min_percent): no import (NO RESULT). */
        NOTHING_TESTED(2),
        /** Stopped with work left (database away, ledger not writable, another runner): run again to go on. */
        STOPPED(3),
        /** A re-run: every case has its verdict. */
        DONE(0),
        /** The import did not go through: the rows are complete, the import must be called by hand. */
        IMPORT_FAILED(4),
        /** The runner itself failed (an exception, no memory): run again to go on. */
        FAILED(5);

        public final int code;

        Outcome(int code) {
            this.code = code;
        }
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
        /** How long a package that the store does not have (HTTP 4xx) is waited for. */
        public long packageWaitMs = 10 * 60_000L;
        /** A request that runs without a result for this long is cancelled: the Builder waits no longer for a case. */
        public long stuckMs = Long.MAX_VALUE;
        /** How often the testers' health is asked again; 20 times as often while cases wait for a disk. */
        public long testerCheckMs = 5 * 60_000L;
        /** Without progress for this long the open cases are given up (infra_wait_minutes). */
        public long infraWaitMs;
        /** The time for alone runs (alone_budget_minutes), while they run at the Builder. */
        public long aloneBudgetMs;
        /** A failed case that took this long runs again while the suite does (alone_early_minutes); 0: none. */
        public long aloneEarlyMs;
        /** How long, in all, cases that run again wait for a tester whose disk is not slow; then they run anyway. */
        public long slowDiskWaitMs = 30 * 60_000L;
        /** The first pause after a write that failed (it doubles up to a minute). */
        public long writePauseMs = 2_000L;
        /** The longest pause between two calls of QAHome's import that do not go through (it starts at pauseMs and doubles). */
        public long importPauseMs = 5 * 60_000L;
        /** An import that is not through after this long stopped half-way. */
        public long importMs = 30 * 60_000L;
        /** After a call of the import that nobody knows the end of, no other one for this long. */
        public long importUnknownMs = 30 * 60_000L;
        /** A progress line at most this often. */
        public long progressMs = 5 * 60_000L;
        /** Tests only: the runner dies (an Error) before it appends its n-th event; 0: never. */
        public int crashBeforeEvent;

        public static Timing of(RunnerConfig c) {
            Timing t = new Timing();
            t.infraWaitMs = c.infraWaitMinutes * 60_000L;
            t.testerWaitMs = c.testerWaitMinutes * 60_000L;
            t.stuckMs = ((c.caseTimeoutFactor > 1 ? 2L : 1L) * c.caseTimeoutMinutes + 360) * 60_000L;   // RegressionOptions.readTimeoutMs and an hour
            t.aloneBudgetMs = c.aloneBudgetMinutes * 60_000L;
            t.aloneEarlyMs = c.aloneEarlyMinutes * 60_000L;
            return t;
        }
    }

    final RunnerConfig cfg;
    final BuilderClient builder;
    final Timing timing;
    private final PrintStream out;

    RunLedger ledger;
    RunState state;
    /** How long requests of failed cases have been running, their testers' disks willing. The ledger has it with every result of theirs. */
    private long aloneUsedMs;
    /** Why the run ended as it did, for the report; null when there is nothing to say. */
    String why;
    final CrashReport crashes = new CrashReport();
    final RunNumbers numbers = new RunNumbers();

    // what this start saw
    List<String> usable = new ArrayList<>();
    final Map<String, String> excluded = new LinkedHashMap<>();
    final Map<String, String> warnings = new LinkedHashMap<>();
    /** What each tester said about its disk: {looks, slow ones, the worst median in ms, its pause at the first look, and now}. */
    private final Map<String, long[]> disks = new LinkedHashMap<>();
    /** Testers that were usable at some time since this start, and how many an earlier start had seen. */
    private final Set<String> seenUsable = new HashSet<>();
    private int mostTesters = 1;
    private long lastTesters;
    /** Testers whose disk is too slow for a run alone. */
    private final Set<String> slowDisks = new HashSet<>();
    /** By open request: its testers; none after a restart, when nobody knows them. */
    private final Map<String, List<String>> asked = new HashMap<>();
    /** How many tests each usable tester takes at once. */
    private final Map<String, Integer> places = new HashMap<>();
    /** How long they have held the requests of failed cases back for that, as far as it does not count for aloneUsedMs. */
    private long heldMs;
    private long waitingForDisk;
    private long waitedForDisk;
    private String trouble;
    private Patience patience;
    /** Requests that gave a case its result, and those cancelled because they gave none for too long. */
    private final Set<String> gave = new HashSet<>();
    private final Set<String> stuck = new HashSet<>();
    /** By open request: the testers that have a case of it or may still get one. None, or null: that can be any tester. */
    private final Map<String, Set<String>> taken = new HashMap<>();
    /** How many cases of the suite's request each tester had at the last look. */
    private final Map<String, Map<String, Integer>> suiteOn = new HashMap<>();
    /** Testers on which clearly more cases fail than on the others, and the numbers, as the Builder said last. New requests leave them out. */
    private final Map<String, String> spoiled = new LinkedHashMap<>();
    /** The request that said so: another one of the suite, with few cases, may not have noticed. */
    private final Map<String, String> spoiledBy = new HashMap<>();
    /** Alone requests cancelled because the time for alone runs was up. */
    private final Set<String> overBudget = new HashSet<>();
    private long lastProgressLine;
    private int appended;

    BuilderRun(RunnerConfig cfg, BuilderClient builder, Timing timing, PrintStream out) {
        this.cfg = cfg;
        this.builder = builder;
        this.timing = timing;
        this.out = out;
    }

    // ------------------------------------------------------------------ the subclass's

    /** The run, with the ledger open. */
    abstract Outcome work() throws IOException, InterruptedException;

    /** How results are judged. */
    abstract Judge.Rules rules();

    /** The Builder request for these cases on these testers. */
    abstract JSONObject request(String key, List<String> tests, List<String> testers, boolean alone);

    /** What a decision means; live: not while the ledger is read at the start. */
    abstract void decided(Judge.Decision d, boolean live);

    /** An event of the ledger that is not this class's. */
    abstract void own(JSONObject e);

    abstract void report(Outcome o);

    /** Whether this start has written its report. */
    boolean reported;

    /** For the progress line, after the cases. */
    String progress() {
        return "";
    }

    void close() {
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
            state = new RunState(new Judge(rules()));
            try {
                ledger = RunLedger.open(new File(dir, "run.jsonl").toPath(), this::replay);
                Files.deleteIfExists(new File(dir, NO_OPEN_REQUESTS).toPath());
                Outcome o = work();
                report(o);
                if (state.following().isEmpty() && state.pending() == null) {
                    // left may be one that a give-up could not cancel, or whose answer never came
                    cancelOpenRequests(builder, dir, new File(dir, "run.jsonl"), out);
                }
                return o;
            } catch (LedgerBroken e) {
                Outcome o = end(Outcome.STOPPED, "the ledger cannot be written (" + e.getMessage() + ")");
                report(o);
                return o;
            } catch (IOException | RuntimeException e) {
                why = String.valueOf(e);
                report(Outcome.FAILED);
                throw e;
            } finally {
                close();
                if (ledger != null) ledger.close();
                lock.release();
            }
        }
    }

    /** Notes and logs why the run ends like this. */
    Outcome end(Outcome o, String reason) {
        why = reason;
        log(o + ": " + reason + (o == Outcome.STOPPED ? ": stopping; run again to go on" : ""));
        return o;
    }

    /** The first lines of the log, and the requests of earlier runs. */
    void opened(String known) {
        String version = BuilderRun.class.getPackage() == null ? null : BuilderRun.class.getPackage().getImplementationVersion();
        log("runner " + (version == null ? "(no jar version)" : version) + ", run of " + cfg);
        for (String note : cfg.notes) log("NOTE: " + note);
        if (ledger.dropped() > 0) {
            log("the ledger had " + ledger.dropped() + " unreadable line(s), dropped");
        }
        if (ledger.events() > 0) {
            log("ledger: " + ledger.events() + " events read; " + state.phases() + known);
        }
        earlierRuns();
    }

    /** The package store said long enough that it does not have the package. */
    boolean packageGone;

    /**
     * Waits for the package; null when it is there, else why not. A store that says it has none (HTTP 4xx) is believed
     * after believeMs without another answer: one that is just starting says so for a moment too.
     */
    String waitForPackage(long believeMs) throws IOException, InterruptedException {
        Long[] since = new Long[1];
        return waitFor("the package", () -> {
            String p = builder.packageProblem(cfg.packageUrl);
            if (p == null || !p.startsWith("HTTP 4")) since[0] = null;
            else if (since[0] == null) since[0] = now();
            packageGone = since[0] != null && now() - since[0] >= believeMs;
            return p;
        }, () -> packageGone);
    }

    /** Whether the Builder refused the case plan: it will not give one later either. */
    boolean planRefused;

    /** The Builder's case plan of the run's testcase commit; null when it gives none, with the reason in problem[0]. */
    JSONObject casePlan(String excludeFile, List<String> extraExcludes, JSONArray files, String[] problem)
            throws IOException, InterruptedException {
        JSONObject[] plan = new JSONObject[1];
        String[] refused = new String[1];
        problem[0] = waitFor("the case plan", () -> {
            try {
                plan[0] = builder.plan(cfg.tcCommit, cfg.excludeMacro, excludeFile, extraExcludes, files);
                return null;
            } catch (BuilderClient.Refused e) {
                if (e.permanent()) refused[0] = e.getMessage();
                return "the Builder: " + e.getMessage();
            }
        }, () -> refused[0] != null);
        if (refused[0] != null) problem[0] = refused[0];
        planRefused = refused[0] != null;
        return plan[0];
    }

    /**
     * Submits, follows and decides until every case has its end. One request at a time; only testers that it leaves free for
     * good get another one beside it ({@link #beside}), so a failed case is alone there.
     */
    void follow() throws IOException, InterruptedException {
        lastTesters = now();
        patience = new Patience(now(), timing.infraWaitMs, timing.pauseMs, timing.maxPauseMs);
        while (!state.finished()) {
            if (usable.isEmpty() || now() - lastTesters >= (waitingForDisk != 0 ? timing.testerCheckMs / 20 : timing.testerCheckMs)) {
                lookAtTesters();
            }
            boolean answered = false;
            Map<String, Integer> open = state.following();
            for (Map.Entry<String, Integer> r : open.entrySet()) {
                answered |= read(r.getKey(), r.getValue(), timing.pollWaitMs / open.size());
            }
            if (!answered) {
                patience.passed(now(), waitingForDisk != 0 ? Patience.Builder.HELD : Patience.Builder.IDLE);
            }
            budget();
            if (lastTesters == 0) lookAtTesters();   // what was read changes who is usable
            submit();
            for (Judge.Phase phase : new Judge.Phase[] {Judge.Phase.SUITE, Judge.Phase.ALONE}) {
                if (patience.over(phase) && state.phases().get(phase) > 0) giveUp(phase);
            }
            progressLine();
            if (!state.finished() && (state.following().isEmpty() || !answered)) {
                Thread.sleep(timing.pauseMs);
            }
        }
    }

    /** Asks the testers' health again; whether others are usable now than before. */
    private boolean lookAtTesters() throws LedgerBroken {
        lastTesters = now();
        List<String> before = usable;
        try {
            refreshTesters();
        } catch (LedgerBroken e) {
            throw e;
        } catch (IOException e) {
            trouble = "the Builder does not answer: " + e.getMessage();
            return false;
        }
        return !usable.isEmpty() && !usable.equals(before);
    }

    private static final String IN_QUEUE = "the request waits for others in the Builder's queue";

    /** Reads a page of a request's journal; false when the Builder did not give it. */
    private boolean read(String task, int after, long waitMs) throws IOException {
        BuilderClient.Page p;
        try {
            p = builder.results(task, after, waitMs);
        } catch (IOException e) {
            trouble = "the Builder does not give the results of " + task + ": " + e.getMessage();
            return false;
        }
        Judge.Phase phase = state.phaseOfRequest(task);
        Patience.Builder doing = "queued".equals(p.state) ? Patience.Builder.QUEUED
            : stuck.contains(task) ? Patience.Builder.IDLE : Patience.Builder.RUNNING;
        // Failed cases beside the suite's request cost the run no time: the clock is the suite's, and so is what is lost
        boolean beside = phase == Judge.Phase.ALONE && suiteRuns();
        if (!beside) {
            long ms = patience.passed(now(), doing);
            if (phase == Judge.Phase.ALONE && doing == Patience.Builder.RUNNING) {
                if (heldBack(task)) heldMs += ms;
                else aloneUsedMs += ms;
            }
            if (doing == Patience.Builder.QUEUED) trouble = IN_QUEUE;
            else if (IN_QUEUE.equals(trouble)) trouble = null;
        }
        for (int i = 0; i < p.entries.size(); i++) {
            for (Judge.Decision d : apply(used(phase, new JSONObject().put("e", "entry").put("taskId", task).put("n", p.numbers.get(i))
                    .put("testers", Math.max(mostTesters, seenUsable.size())).put("entry", readable(p.entries.get(i)))))) {
                if (d.action == Judge.Action.RECORD || d.action == Judge.Action.FAILED_RUN) {
                    patience.result(phase);
                    gave.add(task);
                    trouble = null;
                } else if (d.action != Judge.Action.IGNORE) {
                    if (!beside) patience.fault(phase);
                    trouble = "system fault: " + d.reason;
                }
            }
        }
        taken.put(task, testersOf(phase, p));
        if (p.testers != null && p.testers.length() > 0) {   // known also after a restart, or when the answer to the submission got lost
            List<String> names = new ArrayList<>();
            for (int i = 0; i < p.testers.length(); i++) names.add(p.testers.getJSONObject(i).optString("node"));
            asked.put(task, names);
        }
        for (int i = 0; phase == Judge.Phase.SUITE && p.testers != null && i < p.testers.length(); i++) {
            JSONObject t = p.testers.optJSONObject(i);
            if (t == null) continue;
            suiteOn.computeIfAbsent(task, k -> new HashMap<>()).put(t.optString("node"), t.optInt("running"));
            spoils(task, t.optString("node"), t.optString("spoils"));
        }
        if (p.over()) {
            taken.remove(task);
            asked.remove(task);
            suiteOn.remove(task);
            String how = p.end != null ? p.end.optString("end", p.state) : p.state;
            if (!"done".equals(how)) {   // the Builder began anew: nobody else would take back what this request said of a tester
                for (String t : new ArrayList<>(spoiled.keySet())) if (task.equals(spoiledBy.get(t))) spoils(task, t, "");
            }
            String message = p.end != null ? p.end.optString("message", p.message) : p.message;
            apply(used(phase, new JSONObject().put("e", "ended").put("taskId", task).put("state", how).put("message", message)));
            log("request " + task + " (" + phase + ") ended " + how + (message.isEmpty() ? "" : ": " + message)
                + "; " + state.phases());
            boolean useful = gave.remove(task);
            if (!useful && !"done".equals(how)) {
                trouble = "a request ended " + how + " without any result" + (message.isEmpty() ? "" : ": " + message);
            }
            if (!beside) patience.ended(now(), phase, useful);
            else if (!useful) patience.vain(now(), phase);
            if (!useful) backLater(phase);
        } else if (!beside && patience.silentMs() > timing.stuckMs && !stuck.contains(task)) {
            log("request " + task + " gave no result for " + minutes(patience.silentMs()) + ": cancelling it");
            if (cancel(task)) stuck.add(task);
        }
        return true;
    }

    /** What a request of the suite says about a tester: why it spoils cases, or nothing. */
    private void spoils(String task, String tester, String why) {
        if (why.isEmpty()) {
            if (!spoiled.containsKey(tester) || !task.equals(spoiledBy.getOrDefault(tester, task))) return;
            spoiled.remove(tester);
            spoiledBy.remove(tester);
            log("tester " + tester + " no longer spoils cases");
        } else {
            String by = spoiledBy.get(tester);
            if (by != null && !by.equals(task) && state.following().containsKey(by)) return;   // one says it already
            spoiledBy.put(tester, task);
            if (why.equals(spoiled.put(tester, why))) return;
            log("tester " + tester + " spoils cases, nothing runs again there: " + why);
        }
        lastTesters = 0;   // the next look leaves it out, or takes it back
    }

    /**
     * The testers that have a case of an open request or may still get one; null: that can be any. The Builder sends a case
     * once: when none of them waits any more, a tester without one gets none either. While the suite has cases that wait, no
     * tester is free, not even one that its request does not name. A Builder that does not say so much: as if some waited.
     */
    private static Set<String> testersOf(Judge.Phase phase, BuilderClient.Page p) {
        if (p.waiting < 0 || p.more || p.testers == null || phase == Judge.Phase.SUITE && p.waiting > 0) return null;
        Set<String> out = new HashSet<>();
        for (int i = 0; i < p.testers.length(); i++) {
            JSONObject t = p.testers.optJSONObject(i);
            if (t == null || !t.has("running")) return null;
            if (p.waiting > 0 || t.optInt("running", 1) > 0) out.add(t.optString("node"));
        }
        return out;
    }

    /** The usable testers that no open request has or may still take, with a disk fast enough for a run alone. */
    private List<String> freeTesters() {
        if (cfg.testers.size() < 2) return Collections.emptyList();   // one tester: one request after the other, as ever
        List<String> free = new ArrayList<>(usable);
        for (String task : state.following().keySet()) {
            Set<String> of = taken.get(task);
            if (of == null || !cfg.testers.containsAll(of)) return Collections.emptyList();
            free.removeAll(of);
        }
        free.removeAll(slowDisks);
        return free;
    }

    /** Whether a request of the suite is open. */
    private boolean suiteRuns() {
        for (String task : state.following().keySet()) {
            if (state.phaseOfRequest(task) == Judge.Phase.SUITE) return true;
        }
        return false;
    }

    /**
     * Whether the testers hold failed cases back, for their disks are too slow. They do so for some time only: then the cases run
     * all the same (DiskProbe.holds), and a night with a slow disk must not take the limit off the failures of a broken build.
     * A disk can be slow in waves: it is one time for all of them. It is the disks of the request's testers that count; when none
     * of those is usable, all.
     */
    private boolean heldBack(String task) {
        List<String> on = new ArrayList<>(usable);
        if (asked.containsKey(task)) on.retainAll(asked.get(task));
        return !slowDisks.isEmpty() && slowDisks.containsAll(on.isEmpty() ? usable : on) && heldMs < timing.slowDiskWaitMs;
    }

    /** The time that failed cases have used so far goes with the events of their requests, for a restart. */
    private JSONObject used(Judge.Phase phase, JSONObject event) {
        return phase == Judge.Phase.ALONE ? event.put("aloneMs", aloneUsedMs) : event;
    }

    /**
     * An entry of a journal as the ledger may have it. The ledger is read again at every start, so an entry that
     * nothing can be made of would end them all: it is a system fault of its case instead.
     */
    private static JSONObject readable(JSONObject entry) {
        try {
            if (!entry.has("at")) entry.put("at", System.currentTimeMillis());
            entry.getLong("at");
            JSONObject result = entry.optJSONObject("result");
            JSONObject seen = result == null ? null : result.optJSONObject("regression");
            if (Judge.fault(result, seen) == null || seen != null && seen.optBoolean("diskFault")) Judge.row(entry, 0);
            new CrashReport().add(entry, true);
            new RunNumbers().add(Judge.Phase.SUITE, entry, null);
            return entry;
        } catch (RuntimeException e) {
            return new JSONObject().put("test", entry.optString("test")).put("node", entry.optString("node")).put("at", System.currentTimeMillis())
                .put("result", new JSONObject().put("status", "error").put("message", "the result cannot be read: " + e.getMessage()));
        }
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

    /** The time for alone runs: cases still waiting are recorded from their last run. */
    private void budget() throws IOException {
        JSONObject over = new JSONObject().put("e", "budget")
            .put("reason", "the time for alone runs (" + minutes(timing.aloneBudgetMs) + ") was up");
        if (state.budgetOver()) {
            cancelAlone();   // the Builder may have been away the first time
            if (!state.toSubmit(Judge.Phase.ALONE).isEmpty()) {
                apply(over);   // cases of an alone request that ended after the budget
            }
            return;
        }
        boolean suiteThrough = state.phases().get(Judge.Phase.SUITE) == 0;
        boolean noTime = timing.aloneBudgetMs == 0 && suiteThrough && !state.toSubmit(Judge.Phase.ALONE).isEmpty();
        if (noTime || timing.aloneBudgetMs > 0 && aloneUsedMs >= timing.aloneBudgetMs) {
            cancelAlone();
            log("the time for alone runs (" + minutes(timing.aloneBudgetMs) + ") is up");
            apply(over);
        }
    }

    private void cancelAlone() throws IOException {
        for (String task : state.following().keySet()) {
            if (state.phaseOfRequest(task) == Judge.Phase.ALONE && !overBudget.contains(task) && cancel(task)) overBudget.add(task);
        }
    }

    /**
     * What to send next, or null. Failed cases run when no case of the suite is left. They do not wait for a suite
     * whose rest cannot run (request after request brought nothing); but a pause of seconds, while a tester starts
     * again, is no reason to send them first: there is one request at a time, and they can take hours. But when half of
     * their patience is gone, they all go first: the suite's last case may take the only tester away for an hour at every
     * try, and they would be recorded as failures although a tester was there in between. While all disks are slow, as
     * after an outage, the suite goes on until three quarters are gone.
     */
    private Judge.Phase next() {
        if (!state.following().isEmpty()) return null;
        boolean suite = !state.toSubmit(Judge.Phase.SUITE).isEmpty();
        boolean alone = timing.aloneBudgetMs > 0 && !state.budgetOver() && !state.toSubmit(Judge.Phase.ALONE).isEmpty()
            && !patience.pausing(now(), Judge.Phase.ALONE);
        if (alone && aloneFirst()) return Judge.Phase.ALONE;
        if (suite && !patience.pausing(now(), Judge.Phase.SUITE)) return Judge.Phase.SUITE;
        return alone && (!suite || patience.stuck(Judge.Phase.SUITE)) ? Judge.Phase.ALONE : null;
    }

    /**
     * The testers for a request beside the open ones: those that these leave free for good; none when no case waits. The last
     * look at them can be minutes old, from when they were busy.
     */
    private List<String> freeTestersNow() throws LedgerBroken {
        if (state.following().isEmpty() || state.toSubmit(Judge.Phase.SUITE).isEmpty() && state.toSubmit(Judge.Phase.ALONE).isEmpty()) {
            return Collections.emptyList();
        }
        if (!freeTesters().isEmpty() && now() - lastTesters >= timing.testerCheckMs / 20) lookAtTesters();
        return freeTesters();
    }

    /**
     * The cases of a phase that go to free testers although requests are open. The suite's go first, those that came back with a
     * system fault from another tester, but no more than start there at once: while one waits, no tester is free, and with all of
     * them at one tester that breaks, the others would have nothing to do until the cases are given up. As long as the suite is
     * not through, there is one failed case for each tester: one of the suite that comes back later does not wait for more than
     * that. After that the free testers get their part of all, for the others follow when their cases have ended.
     */
    private List<String> beside(Judge.Phase phase, List<String> free) {
        if (free.isEmpty() || patience.pausing(now(), phase)) return Collections.emptyList();
        List<String> all = state.nextBatch(phase, free, slowDisks, true);
        if (all.isEmpty()) return all;
        List<String> on = state.testersFor(all, free, slowDisks);
        if (phase == Judge.Phase.SUITE) return all.subList(0, Math.min(on.stream().mapToInt(places::get).sum(), all.size()));
        // When the suite's last cases wait for a tester that none of the free ones is, they get all as soon as the open requests end
        int suite = state.phases().get(Judge.Phase.SUITE);
        boolean suiteWaits = suite > 0 && suite == state.toSubmit(Judge.Phase.SUITE).size();
        if (timing.aloneBudgetMs == 0 || state.budgetOver() || suiteWaits) return Collections.emptyList();
        int most = suite > 0 ? on.size() : (all.size() * on.size() + usable.size() - 1) / usable.size();
        return all.subList(0, Math.min(most, all.size()));
    }

    /**
     * A failed case that runs again while the suite still has cases for every tester; null: none. One that takes minutes would else
     * begin when the suite is through, and at the end the run would wait for it alone: for 15 to 17 of 74 to 82 minutes on 25 December.
     * Its tester takes only a few tests meanwhile, as in every run alone, and so there is one such request at a time, two from
     * {@link #TWO_QUIET} testers on where the Builder has one queue. The run that can make the case a failure never comes this early: until the suite ends, its load
     * is on the storage that the testers may share.
     */
    private String early() {
        if (timing.aloneEarlyMs <= 0 || timing.aloneBudgetMs == 0 || state.budgetOver() || !suiteRuns() || patience.pausing(now(), Judge.Phase.ALONE)) return null;
        if (open(Judge.Phase.ALONE).size() >= (builder.oneQueue && usable.size() >= TWO_QUIET ? 2 : 1)) return null;
        for (String t : state.longFailed(timing.aloneEarlyMs)) {
            if (!quietTester(t).isEmpty()) return t;
        }
        return null;
    }

    private static final int TWO_QUIET = 8, BACK_AT_ONCE = 2;
    private long backNotBefore;

    private List<String> open(Judge.Phase phase) {
        List<String> tasks = new ArrayList<>(state.following().keySet());
        tasks.removeIf(t -> state.phaseOfRequest(t) != phase);
        return tasks;
    }

    /**
     * The cases of the suite that need a run although a request is open, most of them because a system fault sent them back. A Builder
     * with one queue gives them their place among the others, the long ones first; sent at the suite's end, the run would wait for
     * them. Without that queue they would wait at a tester. A few such requests at a time: where every case meets a fault, there is no end.
     *
     * <p>Once for each case, and never after a timeout: the load that brought the fault is still there, and a case has only so many
     * tries. The others are for the time after the suite, when a slow disk is waited for.
     */
    private List<String> back() {
        List<String> on = backOn();
        if (on.isEmpty() || now() < backNotBefore || patience.pausing(now(), Judge.Phase.SUITE) || open(Judge.Phase.SUITE).size() > BACK_AT_ONCE) return Collections.emptyList();
        List<String> cases = new ArrayList<>(state.nextBatch(Judge.Phase.SUITE, on, slowDisks, true));
        cases.removeIf(t -> state.state(t).faults() > 1 || state.state(t).timeouts > 0);
        return cases;
    }

    /** The testers for {@link #back}: none with a slow disk, and none where a failed case runs alone. */
    private List<String> backOn() {
        if (!builder.oneQueue) return Collections.emptyList();
        return notAlone(new ArrayList<>(usable));
    }

    /** Those of these testers with a quick disk where no failed case runs alone; none as long as nobody knows where one does. */
    private List<String> notAlone(List<String> on) {
        on.removeAll(slowDisks);
        for (String task : open(Judge.Phase.ALONE)) {
            if (!asked.containsKey(task)) return Collections.emptyList();
            on.removeAll(asked.get(task));
        }
        return on;
    }

    /** A request brought nothing. What the others of the suite give meanwhile must not make the next one follow at once. */
    private void backLater(Judge.Phase phase) {
        if (phase == Judge.Phase.SUITE) backNotBefore = now() + timing.maxPauseMs / 5;
    }

    /**
     * The tester for such a case, or none: one whose disk is quick, rather not that where the case failed, and of those the one that is
     * the first to have few tests. With one tester alone the whole suite would wait for the case.
     */
    private List<String> quietTester(String test) {
        if (usable.size() < 2) return Collections.emptyList();
        List<String> on = notAlone(state.testersFor(Collections.singletonList(test), usable, slowDisks));   // each has its own
        if (on.size() > 1) on.remove(state.state(test).lastFailureNode);
        return on.stream().min(Comparator.comparingInt(this::suiteCases)).map(Collections::singletonList)
            .orElse(Collections.emptyList());
    }

    /** How many cases of the suite a tester has, as the open requests said last; when they said nothing: as many as it takes. */
    private int suiteCases(String tester) {
        int sum = 0;
        boolean said = false;
        for (Map<String, Integer> on : suiteOn.values()) {
            said |= on.containsKey(tester);
            sum += on.getOrDefault(tester, 0);
        }
        return said ? sum : places.getOrDefault(tester, 0);
    }

    private boolean aloneFirst() {
        return lost(Judge.Phase.ALONE, 2) && !slowDisks.containsAll(usable) || lost(Judge.Phase.ALONE, 3);
    }

    /** Whether so many quarters of the patience with the cases of a phase are gone. */
    private boolean lost(Judge.Phase phase, int quarters) {
        return patience.lostMs(phase) >= timing.infraWaitMs / 4 * quarters;
    }

    /** The cases of the next request. While the suite has open cases, a few failed ones at a time, unless they go first: then it gets its turn. */
    private List<String> batch(Judge.Phase phase) {
        List<String> all = state.nextBatch(phase, usable, slowDisks);
        int most = phase == Judge.Phase.ALONE && state.phases().get(Judge.Phase.SUITE) > 0 && !aloneFirst() ? 2 * quickOnes(all).size() : all.size();
        return all.subList(0, Math.min(most, all.size()));
    }

    /** The testers for these cases whose disk is not slow; all of them when it is on each. */
    private List<String> quickOnes(List<String> tests) {
        List<String> on = state.testersFor(tests, usable, slowDisks);
        List<String> quick = new ArrayList<>(on);
        quick.removeAll(slowDisks);
        return quick.isEmpty() ? on : quick;
    }

    /** Whether a slow disk may spoil these cases: alone a failure would be recorded, and after a system fault the next one uses up a try. */
    private boolean again(Judge.Phase phase, List<String> tests) {
        return phase == Judge.Phase.ALONE || tests.stream().allMatch(t -> state.state(t).faults() > 0);
    }

    /**
     * Submits what needs a run. The ledger has the submission before the Builder gets it, and until the Builder's
     * answer is known it is sent again and again under its key: the Builder starts it once, whatever got lost.
     */
    private void submit() throws IOException {
        if (usable.isEmpty()) {
            waitIsOver();
            return;
        }
        List<String> free = null;   // for a request beside the open ones
        if (state.pending() == null) {
            Judge.Phase phase = next();
            List<String> cases;
            if (phase != null) {
                if (again(phase, batch(phase)) && waitsForDisk(phase)) return;
                cases = batch(phase);
            } else {
                free = freeTestersNow();
                phase = Judge.Phase.SUITE;
                cases = beside(phase, free);
                if (cases.isEmpty()) {
                    phase = Judge.Phase.ALONE;
                    cases = beside(phase, free);
                }
                if (cases.isEmpty()) {
                    cases = back();
                    if (!cases.isEmpty()) {
                        phase = Judge.Phase.SUITE;
                        free = backOn();
                    }
                }
                if (cases.isEmpty()) {
                    phase = Judge.Phase.ALONE;
                    String t = early();
                    if (t == null) return;
                    cases = Collections.singletonList(t);
                    free = quietTester(t);
                }
            }
            waitIsOver();
            apply(new JSONObject().put("e", "submit").put("key", state.nextKey()).put("phase", phase.name()).put("cases", new JSONArray(cases)));
        } else if (!state.following().isEmpty()) {
            // The Builder may not have it yet, and then only a tester without other cases will do. The one it was meant for is
            // free still: what is open gets nothing new. After a restart it takes a look at every request to know
            free = freeTesters();
            if (free.isEmpty() && early(state.pending())) free = quietTester(state.pending().cases.get(0));
            if (free.isEmpty() && state.pending().phase == Judge.Phase.SUITE) free = backOn();
            if (free.isEmpty()) return;
        }
        RunState.Submission s = state.pending();
        boolean alone = s.phase == Judge.Phase.ALONE;
        boolean again = again(s.phase, s.cases);
        // an older Builder would send them to slow disks, too: it gets the names of the quick ones only
        List<String> on = free != null ? state.testersFor(s.cases, free, slowDisks)
            : again && !builder.quickDiskFirst ? quickOnes(s.cases) : state.testersFor(s.cases, usable, slowDisks);
        JSONObject request = request(s.key, s.cases, on, alone);
        if (on.size() > 1 && again) request.getJSONObject("regression").put("quickDiskFirst", true);
        // CTP as it was when the run began, whatever is merged meanwhile
        if (!state.ctpCommit().isEmpty()) request.getJSONObject("regression").put("ctpCommit", state.ctpCommit());
        String id;
        try {
            id = builder.submit(request);
        } catch (IOException e) {
            trouble = "the Builder did not take " + s.cases.size() + " cases: " + e.getMessage();
            log(trouble);
            if (e instanceof BuilderClient.Refused && ((BuilderClient.Refused) e).permanent()) {
                apply(new JSONObject().put("e", "refused").put("key", s.key).put("message", String.valueOf(e.getMessage())));
                // One tester that does not answer makes the Builder refuse the whole request. Asked now, and not in some
                // minutes, it is left out, and the others get the cases at once.
                if (!lookAtTesters()) {
                    if (state.following().isEmpty()) patience.ended(now(), s.phase, false);
                    else patience.vain(now(), s.phase);   // the time without a result is that of the open ones
                    backLater(s.phase);
                }
            }
            return;
        }
        asked.put(id, on);
        apply(new JSONObject().put("e", "request").put("key", s.key).put("taskId", id));
        log("request " + id + ": " + s.cases.size() + " cases " + (alone ? "alone" : "in the suite") + " on " + on);
    }

    /** Whether a submission without an answer may be one of {@link #early}: a tester that is not free will do for it. */
    private boolean early(RunState.Submission s) {
        return timing.aloneEarlyMs > 0 && s.phase == Judge.Phase.ALONE && s.cases.size() == 1 && state.isLongFailed(s.cases.get(0), timing.aloneEarlyMs);
    }

    /**
     * Whether the next cases wait, for the disk of every tester that can take them is slow. Not until they are given up, for a
     * run at a slow disk is better than none.
     */
    private boolean waitsForDisk(Judge.Phase phase) throws LedgerBroken {
        // the last look can be minutes old, from when the suite kept the disks busy
        if (waitingForDisk == 0 && slowDisks.containsAll(quickOnes(batch(phase)))) lookAtTesters();
        if (usable.isEmpty()) return true;
        List<String> quick = quickOnes(batch(phase));
        boolean slow = slowDisks.containsAll(quick);
        if (slow && waitedForDisk + (waitingForDisk == 0 ? 0 : now() - waitingForDisk) < timing.slowDiskWaitMs && !lost(phase, 3)) {
            if (waitingForDisk == 0) {
                waitingForDisk = now();
                log("the disk of every tester " + (slowDisks.containsAll(usable) ? "" : "that can take them ")
                    + "is slow: the cases that run again wait, at most " + minutes(timing.slowDiskWaitMs - waitedForDisk));
            }
            return true;
        }
        if (waitingForDisk != 0) log(slow ? "the disks are slow still: the cases run all the same" : "fast enough again: " + quick);
        return false;
    }

    /** No case waits for a disk any more. What it took counts for the whole run. */
    private void waitIsOver() {
        if (waitingForDisk == 0) return;
        waitedForDisk += now() - waitingForDisk;
        waitingForDisk = 0;
    }

    /** One look at the speed of a tester's disk. */
    private void lookAtDisk(String tester, JSONObject disk) {
        if (disk == null) return;
        boolean slow = disk.optBoolean("slow");
        long median = disk.optLong("syncMs", -1);
        long paused = disk.optLong("pausedMs");
        long[] d = disks.computeIfAbsent(tester, t -> new long[] {0, 0, -1, paused, paused});
        if (waitingForDisk == 0) {   // while cases wait for a disk there are more looks: they would weigh too much
            d[0]++;
            if (slow) d[1]++;
        }
        d[2] = Math.max(d[2], median);
        if (paused < d[4]) d[3] = 0;   // the tester started anew
        d[4] = paused;
        boolean slowForAlone = disk.optBoolean("slowForAlone", slow);   // an older tester has one limit
        if (slowForAlone ? slowDisks.add(tester) : slowDisks.remove(tester)) {
            log("tester " + tester + ": its disk is " + (slowForAlone ? "too slow for a run alone" : "fast enough again")
                + " (a synced 4 KB write takes " + median + " ms)");
        }
    }

    /** For the report: how the testers' disks did. */
    String disks() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, long[]> e : disks.entrySet()) {
            long[] d = e.getValue();
            b.append("Disk of ").append(e.getKey()).append(": slow at ").append(d[1]).append(" of ").append(d[0])
                .append(" looks; a synced 4 KB write took at most ").append(d[2]).append(" ms (median of 2 min)");
            if (d[4] > d[3]) b.append("; cases waited there for ").append(minutes(d[4] - d[3])).append(" because of it");
            b.append('\n');
        }
        long waited = waitedForDisk + (waitingForDisk == 0 ? 0 : now() - waitingForDisk);
        if (waited > 0) b.append("Cases that ran again waited ").append(minutes(waited)).append(" for a disk fast enough for a run alone\n");
        return b.toString();
    }

    /**
     * The open cases of a phase got no result for infra_wait_minutes: one that never ran on a healthy tester is "not
     * tested" (section 5), one that failed there is recorded from that run.
     */
    private void giveUp(Judge.Phase phase) throws IOException {
        String reason = "no result for " + minutes(patience.lostMs(phase)) + (trouble == null ? "" : " (" + trouble + ")");
        log("giving up the open cases " + (phase == Judge.Phase.ALONE ? "that failed" : "of the suite") + ": " + reason);
        JSONArray cancelled = new JSONArray();   // the Builder may have the others still
        for (String task : state.following().keySet()) {
            if (state.phaseOfRequest(task) == phase && cancel(task)) cancelled.put(task);
        }
        apply(new JSONObject().put("e", "giveup").put("phase", phase.name()).put("reason", reason).put("cancelled", cancelled));
    }

    // ------------------------------------------------------------------ ledger

    /** An event of the ledger that is opened: rebuilds the state. */
    private void replay(JSONObject e, long at) {
        if ("testers".equals(e.optString("e"))) {
            take(warnings, e.getJSONObject("warnings"));
            take(excluded, e.getJSONObject("leftOut"));
            if (e.has("spoiled")) take(spoiled, e.getJSONObject("spoiled"));
            if (e.has("spoiledBy")) take(spoiledBy, e.getJSONObject("spoiledBy"));
            return;
        }
        if (!RunState.isStateEvent(e)) {
            own(e);
            return;
        }
        aloneUsedMs = Math.max(aloneUsedMs, e.optLong("aloneMs"));
        mostTesters = Math.max(mostTesters, e.optInt("testers"));
        List<Judge.Decision> decisions = state.apply(e, at);
        for (Judge.Decision d : decisions) decided(d, false);
        note(e, at, decisions);
    }

    /** Appends to the ledger first, then applies and acts. */
    List<Judge.Decision> apply(JSONObject event) throws IOException {
        long at = append(event);
        List<Judge.Decision> decisions = state.apply(event, at);
        for (Judge.Decision d : decisions) decided(d, true);
        note(event, at, decisions);
        return decisions;
    }

    private void note(JSONObject event, long at, List<Judge.Decision> decisions) {
        if ("entry".equals(event.optString("e"))) {
            JSONObject entry = event.getJSONObject("entry");
            JSONObject result = entry.optJSONObject("result");
            boolean counts = decisions.get(0).at == at;   // the judge may count what the tester took for a fault
            String fault = counts ? null : Judge.fault(result, result == null ? null : result.optJSONObject("regression"));
            crashes.add(entry, fault == null);
            numbers.add(state.phaseOfRequest(event.optString("taskId")), entry, fault);
        }
    }

    long append(JSONObject event) throws IOException {
        if (timing.crashBeforeEvent > 0 && ++appended >= timing.crashBeforeEvent) {
            throw new Crash();
        }
        try {
            return ledger.append(event);
        } catch (IOException e) {
            throw new LedgerBroken(e);
        }
    }

    /** In a run's directory: none of its Builder requests is open. */
    private static final String NO_OPEN_REQUESTS = "no_open_requests";

    /** In a run's directory while its run_shell_docker.sh lives, also in the pause before it starts the runner again: process id and start time. */
    private static final String STARTER = "starter";

    /** All that a run's directory can have: the runner's files and those of run_shell_docker.sh. A directory with another file stays. */
    private static final String[] FILES_OF_A_RUN = {"run.jsonl", "report.txt", "message.env", "message.env.tmp", "runner.log",
        "shell_docker.conf", NO_OPEN_REQUESTS, STARTER, "lock"};

    private static void noOpenRequests(File dir, PrintStream out) {
        try {
            Files.write(new File(dir, NO_OPEN_REQUESTS).toPath(), (stamp(System.currentTimeMillis()) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log(out, "cannot mark " + dir + ": " + e.getMessage());   // the next run looks once more
        }
    }

    /**
     * Cancels the open Builder requests of earlier runs (QAHome's cancel kills a runner without telling the
     * Builder), and deletes the directories of runs older than state_keep_days.
     */
    void earlierRuns() {
        File[] dirs = cfg.stateRoot.listFiles(File::isDirectory);
        if (dirs == null) return;
        for (File d : dirs) {
            File journal = new File(d, "run.jsonl");
            // One that did not start has no ledger, only its log and the reason
            boolean started = journal.isFile();
            long last = journal.lastModified();
            for (String f : started ? new String[0] : new String[] {"runner.log", "report.txt", "shell_docker.conf"}) {
                last = Math.max(last, new File(d, f).lastModified());
            }
            if (d.getName().equals(cfg.runDir().getName()) || last == 0) continue;
            boolean old = System.currentTimeMillis() - last > cfg.stateKeepDays * 24L * 3_600_000L;
            boolean closed = !started || new File(d, NO_OPEN_REQUESTS).exists();
            if (closed && !old) continue;
            if (starterLives(d)) {
                log("run " + d.getName() + " will be started again: left alone");
                continue;
            }
            try (FileChannel ch = FileChannel.open(new File(d, "lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock l = tryLock(ch);
                if (l == null) {
                    log("run " + d.getName() + " has a runner: left alone");
                    continue;
                }
                try {
                    if (!closed) closed = cancelOpenRequests(builder, d, journal, out);
                    if (closed && old) {
                        for (String f : FILES_OF_A_RUN) Files.deleteIfExists(new File(d, f).toPath());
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

    /** Whether the script that starts this run's runner again still runs. The start time tells it from a later process with the same id. */
    private static boolean starterLives(File dir) {
        try {
            String[] w = new String(Files.readAllBytes(new File(dir, STARTER).toPath()), StandardCharsets.UTF_8).trim().split(" ");
            if (w.length != 2 || !w[0].matches("\\d{1,10}")) return false;
            String stat = new String(Files.readAllBytes(new File("/proc/" + w[0] + "/stat").toPath()), StandardCharsets.UTF_8);
            return stat.substring(stat.lastIndexOf(')') + 2).split(" ")[19].equals(w[1]);   // field 22; the name before it can have blanks
        } catch (IOException | RuntimeException e) {
            return false;   // no such file or process
        }
    }

    private static boolean cancelOpenRequests(BuilderClient builder, File dir, File journal, PrintStream out) throws IOException {
        boolean all = true;
        for (String[] r : openRequests(journal)) {
            String what = "cancelling request " + (r[0] != null ? r[0] : "with the key " + r[1]) + " of run " + dir.getName() + ": ";
            try {
                boolean had = r[0] != null ? builder.remove(r[0]) : builder.removeKey(dir.getName(), r[1]);
                log(out, what + (had ? "cancelled" : "the Builder does not have it any more"));
            } catch (IOException e) {
                all = false;
                log(out, what + e.getMessage());
            }
        }
        if (all) noOpenRequests(dir, out);
        return all;
    }

    /** Cancels the open Builder requests of a run whose runner was killed; false when some may be open still. */
    static boolean cancel(BuilderClient builder, File dir, PrintStream out) throws IOException, InterruptedException {
        File journal = new File(dir, "run.jsonl");
        if (!journal.isFile() || new File(dir, NO_OPEN_REQUESTS).exists()) {
            log(out, "run " + dir.getName() + " has no open request");
            return true;
        }
        try (FileChannel ch = FileChannel.open(new File(dir, "lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock l = tryLock(ch);
            for (int i = 0; l == null && i < 50; i++) {
                Thread.sleep(200);   // the runner is being killed
                l = tryLock(ch);
            }
            if (l == null) {
                log(out, "run " + dir.getName() + " has a runner: nothing cancelled");
                return false;
            }
            try {
                return cancelOpenRequests(builder, dir, journal, out);
            } finally {
                l.release();
            }
        }
    }

    /** What the Builder may have still, by the ledger: {request id, null}, or {null, key} where its answer never came. */
    static List<String[]> openRequests(File journal) throws IOException {
        Set<String> open = new LinkedHashSet<>();
        Set<String> keys = new LinkedHashSet<>();
        // not Files.newBufferedReader: it stops at a line that was cut inside a character
        try (BufferedReader in = new BufferedReader(new InputStreamReader(Files.newInputStream(journal.toPath()), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.contains("\"e\":\"entry\"")) continue;   // the results, some hundred MB in all
                JSONObject e;
                try {
                    e = new JSONObject(line);
                } catch (JSONException x) {
                    continue;
                }
                switch (e.optString("e")) {
                    case "submit": keys.add(e.optString("key")); break;
                    case "refused": keys.remove(e.optString("key")); break;
                    case "request":
                        keys.remove(e.optString("key"));
                        open.add(e.optString("taskId"));
                        break;
                    case "ended": open.remove(e.optString("taskId")); break;
                    case "giveup": open.removeAll(BuilderClient.list(e.optJSONArray("cancelled"))); break;
                    default: break;
                }
            }
        }
        List<String[]> out = new ArrayList<>();
        for (String task : open) out.add(new String[] {task, null});
        for (String key : keys) out.add(new String[] {null, key});
        return out;
    }

    // ------------------------------------------------------------------ testers

    /** Asks the testers' health; null when at least one can take cases, else why none can. */
    String refreshTesters() throws IOException {
        Map<String, JSONObject> health = builder.testers(cfg.testers);
        List<String> ok = new ArrayList<>();
        Map<String, String> bad = new LinkedHashMap<>();
        Map<String, String> warned = new LinkedHashMap<>(warnings);
        for (Map.Entry<String, JSONObject> h : health.entrySet()) {
            lookAtDisk(h.getKey(), BuilderClient.diskSpeed(h.getValue()));
            String p = BuilderClient.testerProblem(h.getValue());
            if (p != null) {
                bad.put(h.getKey(), p);
                continue;
            }
            ok.add(h.getKey());
            places.put(h.getKey(), BuilderClient.places(h.getValue()));
            String w = BuilderClient.testerWarning(h.getValue());
            if (w != null && !w.equals(warned.put(h.getKey(), w))) log("tester " + h.getKey() + ": " + w);
        }
        for (String t : spoiled.keySet()) {   // but the last one there is will do
            if (ok.size() > 1 && ok.remove(t)) bad.put(t, spoiled.get(t));
        }
        if (!warned.equals(warnings) || !bad.keySet().equals(excluded.keySet())) {
            // For the run's comment and report: a later start may have only rows or the import left, and asks no tester
            append(new JSONObject().put("e", "testers").put("warnings", new JSONObject(warned)).put("leftOut", new JSONObject(bad))
                .put("spoiled", new JSONObject(spoiled)).put("spoiledBy", new JSONObject(spoiledBy)));
        }
        if (!ok.equals(usable) || !bad.equals(excluded)) {
            log("testers: " + (ok.isEmpty() ? "none usable" : "using " + ok) + (bad.isEmpty() ? "" : "; left out: " + bad));
        }
        usable = ok;
        seenUsable.addAll(ok);
        warnings.putAll(warned);
        excluded.clear();
        excluded.putAll(bad);
        return ok.isEmpty() ? "no usable tester: " + bad : null;
    }

    private static void take(Map<String, String> to, JSONObject from) {
        to.clear();
        for (String tester : from.keySet()) to.put(tester, from.getString(tester));
    }

    // ------------------------------------------------------------------ plumbing

    /** A question asked until it has no problem; returns null, or the last problem after infra_wait_minutes. */
    interface Check {
        String problem() throws IOException;
    }

    interface Stop {
        boolean now();
    }

    String waitFor(String what, Check check) throws InterruptedException, IOException {
        return waitFor(what, check, () -> false);
    }

    String waitFor(String what, Check check, Stop stop) throws InterruptedException, IOException {
        return waitFor(what, timing.infraWaitMs, check, stop);
    }

    String waitFor(String what, long limitMs, Check check, Stop stop) throws InterruptedException, IOException {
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

    /** Milliseconds of a clock that nobody sets. */
    static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    private void progressLine() {
        if (lastProgressLine != 0 && now() - lastProgressLine < timing.progressMs) return;
        lastProgressLine = now();
        log("progress: " + state.phases() + ", in flight " + state.inFlight() + progress() + (trouble == null ? "" : "; " + trouble));
    }

    void log(String s) {
        log(out, s);
    }

    private static void log(PrintStream out, String s) {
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

    static String stamp(long t) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(t));
    }

    static String minutes(long ms) {
        return ms % 60_000 == 0 || ms >= 600_000 ? Math.round(ms / 60_000.0) + " min" : (ms / 1000.0) + " s";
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

}
