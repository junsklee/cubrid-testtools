package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Failed cases of a run once more, for QAHome's rerun button (docs/QAHOME_REGRESSION.md, section 11). Every case
 * runs once, on a tester with little else to do, and gets one verdict. A system fault is no verdict: the case runs
 * again, and after too many faults it is an ERROR, which says nothing about the product.
 *
 * <p>Nothing goes to QAHome from here. rerun_shell_docker.sh, called by CTP's run_rerun.sh, puts the input into a
 * directory, and turns the files that come out into case logs; run_rerun.sh uploads and reports them.
 */
public final class QahomeRerun extends BuilderRun {
    /** In: the cases, one path a line. */
    static final String CASES = "cases.txt";
    /** In, may be missing: the files of a fix, "path TAB sha256 TAB base64" a line (QAHome's rerunFiles). */
    static final String FIX_FILES = "fix_files.tsv";
    /** In, may be missing: CTP's log capture (rerun_capture_script); its directory below $HOME is $RERUN_CAPTURE_DIR. */
    static final String CAPTURE = "capture.sh";
    /** Out: "case TAB PASS|FAIL|ERROR TAB note" a line, each written when the case's files are complete. */
    static final String VERDICTS = "verdicts.tsv";
    /** Out: results/CASE/ with the files of {@link #write}. */
    static final String RESULTS = "results";

    private static final String CHECKOUT = "/home/shell/" + Judge.CASE_FILE_PREFIX;

    private final File dir;
    private final List<String> cases;
    private final JSONArray files;
    private final JSONObject capture;
    /** Where the testcases come from, for "case not found at ..." (rerun_tc_where). */
    private final String tcWhere;
    /** System faults of each case, for its log. */
    private final Map<String, List<String>> faults = new LinkedHashMap<>();
    private final List<Judge.Decision> replayed = new ArrayList<>();

    public QahomeRerun(RunnerConfig cfg, BuilderClient builder, File dir, Map<String, String> env, Timing timing, PrintStream out)
            throws IOException {
        super(cfg, builder, timing, out);
        this.dir = dir;
        Set<String> all = new LinkedHashSet<>(lines(CASES));
        all.remove("");
        cases = Collections.unmodifiableList(new ArrayList<>(all));
        files = fixFiles(lines(FIX_FILES));
        String script = String.join("\n", lines(CAPTURE));
        capture = script.isEmpty() ? null
            : new JSONObject().put("dir", env.getOrDefault("RERUN_CAPTURE_DIR", "ctp_rerun_work")).put("script", script + "\n");
        tcWhere = env.getOrDefault("RERUN_TC_WHERE", cfg.tcBranch);
    }

    private List<String> lines(String name) throws IOException {
        File f = new File(dir, name);
        return f.isFile() ? Files.readAllLines(f.toPath(), StandardCharsets.UTF_8) : Collections.<String>emptyList();
    }

    private static JSONArray fixFiles(List<String> lines) {
        if (lines.isEmpty()) return null;
        JSONArray a = new JSONArray();
        for (String line : lines) {
            String[] f = line.split("\t", -1);
            if (f.length != 3) throw new IllegalArgumentException(FIX_FILES + " has a line without path, sha256 and data");
            a.put(new JSONObject().put("path", f[0]).put("sha256", f[1]).put("data", f[2]));
        }
        return a;
    }

    @Override
    Outcome work() throws IOException, InterruptedException {
        opened("");
        Files.deleteIfExists(new File(dir, VERDICTS).toPath());
        if (!state.planned()) {
            String problem = plan();
            if (problem != null) {
                log("NOT STARTED: " + problem);
                for (String c : cases) verdict(c, "ERROR", problem);
                return Outcome.DONE;
            }
        }
        for (String c : cases) {
            if (state.state(c) != null) continue;
            verdict(c, "ERROR", state.skippedByMacro().contains(c) ? "skipped by its " + cfg.excludeMacro + " line (exclude_macro)"
                : "case not found at " + tcWhere + " (" + cfg.tcCommit.substring(0, 10) + ")");
        }
        for (Judge.Decision d : replayed) write(d);
        follow();
        return Outcome.DONE;
    }

    /** Checks and the plan: which of the cases exist and run; null, or why none can. */
    private String plan() throws IOException, InterruptedException {
        String problem = waitFor("a usable tester", this::refreshTesters);
        if (problem != null) {
            return "no usable tester for " + minutes(timing.infraWaitMs) + ": " + problem;
        }
        // The run had its package: one that is gone now (HTTP 404) does not come back, and somebody waits for the answer
        problem = waitForPackage(timing.packageWaitMs / 10);
        if (problem != null) {
            return "the package " + cfg.packageUrl + " is not there: " + problem;
        }
        String[] why = new String[1];
        JSONObject plan = casePlan("", Collections.<String>emptyList(), files, why);
        if (plan == null) {
            return why[0];
        }
        apply(new JSONObject().put("e", "plan").put("tcCommit", cfg.tcCommit).put("ctpCommit", plan.optString("ctpCommit"))
            .put("rules", rules().toJson()).put("run", asked(plan.getJSONArray("run")))
            .put("macro", asked(plan.optJSONArray("skippedByMacro"))));
        log(cases.size() + " cases asked for, " + state.plannedCount() + " to run");
        return null;
    }

    private JSONArray asked(JSONArray plan) {
        Set<String> there = new LinkedHashSet<>(BuilderClient.list(plan));
        JSONArray a = new JSONArray();
        for (String c : cases) if (there.contains(c)) a.put(c);
        return a;
    }

    @Override
    Judge.Rules rules() {
        return Judge.Rules.once(cfg.infraMaxTries);
    }

    @Override
    JSONObject request(String key, List<String> tests, List<String> testers, boolean alone) {
        JSONObject r = cfg.rerunRequest(key, tests, testers);
        if (files != null) r.getJSONObject("regression").put("files", files);
        if (capture != null) r.getJSONObject("regression").put("capture", capture);
        return r;
    }

    @Override
    void own(JSONObject e) {
        // a re-run has no events of its own
    }

    @Override
    void decided(Judge.Decision d, boolean live) {
        if (d.action == Judge.Action.AGAIN) {
            faults.computeIfAbsent(d.test, k -> new ArrayList<>()).add(d.reason);
        }
        if (d.action != Judge.Action.RECORD && d.action != Judge.Action.NOT_TESTED) {
            if (live) log((d.test == null ? "" : d.test + ": ") + d);
        } else if (live) {
            write(d);
        } else {
            replayed.add(d);
        }
    }

    /** The files of a case with its end, then its verdict. */
    private void write(Judge.Decision d) {
        try {
            Path to = Files.createDirectories(new File(new File(dir, RESULTS), d.test).toPath());
            StringBuilder facts = new StringBuilder();
            for (String f : faults.getOrDefault(d.test, Collections.<String>emptyList())) {
                facts.append("system fault, run again: ").append(f).append('\n');
            }
            if (d.action == Judge.Action.NOT_TESTED) {
                text(to, "facts.txt", facts.append("no verdict: ").append(d.reason).append('\n').toString());
                verdict(d.test, "ERROR", "not tested: " + d.reason);
                return;
            }
            JSONObject entry = ledger.read(d.at).getJSONObject("entry");
            JSONObject seen = entry.getJSONObject("result").getJSONObject("regression");
            CaseRow row = Judge.row(entry, 0);
            StringBuilder items = new StringBuilder();
            for (String item : Judge.text(d.test, entry, seen).items()) items.append(item).append('\n');
            String file = CHECKOUT + d.test;
            text(to, "result.txt", items.toString());
            // as CTP's worker log and feedback.log have the case: QAHome's AI analysis reads both sections
            text(to, "worker.txt", "[TESTCASE] " + file + "\n" + seen.optString("console") + "\n" + items + "\n");
            text(to, "feedback.txt", (row.passed() ? "[OK] " : "[NOK] ") + file + " " + seen.optLong("elapseMs") + " " + row.envNode() + "\n" + items);
            text(to, "tester.txt", seen.optString("tester", "tester"));
            facts.append(facts(seen));
            JSONObject kept = seen.optJSONObject("capture");
            if (kept != null && kept.has("tgz")) {
                try {
                    Files.write(to.resolve("capture.tgz"), Base64.getDecoder().decode(kept.getString("tgz")));
                } catch (IllegalArgumentException e) {
                    facts.append("log capture: cannot be read: ").append(e.getMessage()).append('\n');
                }
            }
            text(to, "facts.txt", facts.toString());
            String note = row.timedOut() ? "timeout" : "";
            if (row.core()) note += (note.isEmpty() ? "" : ", ") + "core file or fatal error found";
            verdict(d.test, row.passed() ? "PASS" : "FAIL", note);
        } catch (IOException e) {
            log("cannot write the result of " + d.test + ": " + e.getMessage());   // no verdict: the script says so
        }
    }

    private static String facts(JSONObject seen) {
        StringBuilder b = new StringBuilder();
        b.append("tester: ").append(seen.optString("tester")).append(", container ").append(seen.optString("container")).append('\n');
        b.append("time: ").append(seen.optLong("elapseMs") / 1000).append(" s").append(seen.optBoolean("timedOut") ? ", ended at its timeout" : "");
        if (seen.has("exitCode")) b.append(", exit status ").append(seen.getInt("exitCode"));
        b.append('\n');
        JSONObject h = seen.optJSONObject("health");
        if (h != null) {
            b.append("tester's free disk: at least ").append(h.optLong("diskFreeMinMb")).append(" MB; processes killed for memory: ")
                .append(h.optLong("oomKills")).append("; process limit hits: ").append(h.optLong("pidsLimitHits")).append('\n');
        }
        if (seen.optInt("coresFound") > 0) b.append("core files: ").append(seen.getInt("coresFound")).append('\n');
        JSONArray crashes = seen.optJSONArray("crashes");
        for (int i = 0; crashes != null && i < crashes.length(); i++) b.append("crash: ").append(crashes.get(i)).append('\n');
        if (seen.optLong("consoleBytesLeftOut") > 0) b.append("console: ").append(seen.getLong("consoleBytesLeftOut")).append(" bytes in its middle left out\n");
        if (!seen.optString("finalCheck").trim().isEmpty()) b.append("after-case check: ").append(seen.getString("finalCheck").trim()).append('\n');
        JSONObject kept = seen.optJSONObject("capture");
        if (kept != null && kept.has("problem")) b.append("log capture: ").append(kept.getString("problem")).append('\n');
        return b.toString();
    }

    private static void text(Path to, String name, String text) throws IOException {
        Files.write(to.resolve(name), text.getBytes(StandardCharsets.UTF_8));
    }

    private void verdict(String test, String status, String note) {
        String line = test + "\t" + status + "\t" + note.replaceAll("[\\t\\r\\n]+", " ") + "\n";
        try {
            Files.write(new File(dir, VERDICTS).toPath(), line.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log("cannot write the verdict of " + test + ": " + e.getMessage());
        }
        log(test + ": " + status + (note.isEmpty() ? "" : " (" + note + ")"));
    }

    @Override
    void report(Outcome o) {
        if (crashes.count() > 0) log(crashes.text().trim());
        for (Map.Entry<String, String> w : excluded.entrySet()) log("left out " + w.getKey() + ": " + w.getValue());
    }
}
