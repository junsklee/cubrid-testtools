package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.URL;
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
    /** Failed cases that did not run alone, by the reason. */
    private final Map<String, Integer> notAlone = new LinkedHashMap<>();
    /** Rows decided before this start, written once the writer is ready. */
    private final Map<String, Judge.Decision> replayedRows = new LinkedHashMap<>();
    private final Map<String, Judge.Decision> replayedFirst = new LinkedHashMap<>();
    private final List<String> accountingProblems = new ArrayList<>();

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
        try {
            RunnerConfig cfg = null;
            String cannot = null;
            try {
                cfg = cancel ? null : RunnerConfig.load(conf, System.getenv());
            } catch (IllegalArgumentException e) {
                cannot = e.getMessage();
            }
            if (cannot != null) {
                System.out.println("[runner] cannot start: " + cannot);
                o = Outcome.NOT_STARTED;
            } else if (cancel) {
                File dir = new File(RunnerConfig.stateRoot(conf, System.getenv()), args[2]);
                o = cancel(new BuilderClient(RunnerConfig.builderUrl(conf)), dir, System.out) ? Outcome.DONE : Outcome.STOPPED;
            } else if (rerun) {
                o = new QahomeRerun(cfg, new BuilderClient(cfg.builderUrl), new File(args[2]), System.getenv(), Timing.of(cfg), System.out).run();
            } else {
                QahomeDatabase database = QahomeDatabase.of(new File(System.getenv().getOrDefault("CTP_HOME", ".")), cfg.ctpConf());
                o = new QahomeRunner(cfg, new BuilderClient(cfg.builderUrl), database, database, QahomeRunner::httpGet, Timing.of(cfg),
                    System.out).run();
            }
        } catch (Throwable e) {
            // java's own exit code for this would be that of NOT_STARTED
            e.printStackTrace(System.out);
            o = Outcome.FAILED;
        }
        System.out.println("[runner] " + o + " (exit " + o.code + ")");
        System.exit(o.code);
    }

    // ------------------------------------------------------------------ the run

    @Override
    Outcome work() throws IOException, InterruptedException {
        opened(mainId > 0 ? ", shell_main " + mainId : "");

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
        String[] problem = new String[1];
        JSONObject plan = casePlan(cfg.excludeFile, cfg.extraExcludes, null, problem);
        if (plan == null) {
            return "no case plan of " + cfg.tcCommit + ": " + problem[0];
        }
        apply(new JSONObject().put("e", "plan").put("tcCommit", cfg.tcCommit).put("run", plan.getJSONArray("run"))
            .put("macro", plan.optJSONArray("skippedByMacro")).put("list", plan.optJSONArray("skippedByList")));
        log("plan: " + state.plannedCount() + " cases to run, " + state.skippedByMacro().size() + " skipped by macro, "
            + state.skippedByList().size() + " by the list");
        return null;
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

    @Override
    void own(JSONObject e) {
        switch (e.optString("e")) {
            case "start": startTime = e.getLong("startTime"); break;
            case "main": mainId = e.getInt("mainId"); break;
            case "imported": imported = true; break;
            default: break;   // "import": an attempt; verify_main tells whether it went through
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

    // ------------------------------------------------------------------ plumbing

    @Override
    Judge.Rules rules() {
        return cfg.rules();
    }

    @Override
    JSONObject request(String key, List<String> tests, List<String> testers, boolean alone) {
        return cfg.request(key, tests, testers, alone);
    }

    @Override
    String progress() {
        return queue == null ? "" : ", writes waiting " + queue.pending() + (queue.trouble() == null ? "" : " (" + queue.trouble() + ")");
    }

    @Override
    void close() {
        if (queue != null) queue.close();
    }

    private Outcome notStarted(String why) {
        log("NOT STARTED: " + why + (mainId == 0 ? " (nothing was written to QAHome)" : ""));
        return Outcome.NOT_STARTED;
    }

    /** report.txt in the run's directory: what the run did, for the owner. */
    @Override
    void report(Outcome o) {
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
            b.append(crashes.text()).append(numbers.text());
        }
        for (String note : cfg.notes) b.append("Configuration: ").append(note).append('\n');
        for (Map.Entry<String, String> w : warnings.entrySet()) b.append("Tester ").append(w.getKey()).append(": ").append(w.getValue()).append('\n');
        for (Map.Entry<String, String> w : excluded.entrySet()) b.append("Left out ").append(w.getKey()).append(": ").append(w.getValue()).append('\n');
        b.append(disks());
        if (queue != null) for (String f : queue.failed()) b.append("Write given up: ").append(f).append('\n');
        for (String p : accountingProblems) b.append("Accounting problem: ").append(p).append('\n');
        try {
            Files.write(new File(cfg.runDir(), "report.txt").toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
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
