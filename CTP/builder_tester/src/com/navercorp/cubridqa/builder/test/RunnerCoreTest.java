package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.Judge;
import com.navercorp.cubridqa.builder.qahome.RunLedger;
import com.navercorp.cubridqa.builder.qahome.RunState;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * The runner's core (docs/QAHOME_REGRESSION.md, sections 4 and 5): the judge's table, the ledger that
 * survives a crash, and a replay of the ledger that reaches the same state and decisions as the run.
 */
public class RunnerCoreTest {
    private static int checks;
    private static final Judge JUDGE = new Judge(new Judge.Rules(4, true));

    public static void main(String[] args) throws Exception {
        table();
        faults();
        Path dir = Files.createTempDirectory("runner_core_test");
        try {
            ledger(dir);
            replay(dir);
        } finally {
            SafeIo.deleteDirectory(dir.toFile());
        }
        System.out.println("RunnerCoreTest: " + checks + " checks passed");
    }

    static final String T = "shell/_06_issues/_10_1h/bug_1/cases/bug_1.sh";

    static JSONObject ran(String result, boolean timedOut) {
        return new JSONObject().put("test", T).put("node", "192.168.2.154:8090").put("at", 1_798_000_000_000L)
            .put("result", new JSONObject().put("status", "x").put("regression", new JSONObject()
                .put("caseRan", true).put("result", result).put("console", "the console").put("timedOut", timedOut)
                .put("elapseMs", 1234).put("fault", "")
                .put("address", new JSONObject().put("host", "192.168.2.154").put("port", 22).put("user", "qa"))));
    }

    static JSONObject fault(String node, String why) {
        return new JSONObject().put("test", T).put("node", node).put("at", 1L)
            .put("result", new JSONObject().put("status", "execution_error").put("regression", new JSONObject().put("fault", why)));
    }

    static void table() {
        Judge.CaseState s = new Judge.CaseState(T);
        Judge.Decision d = JUDGE.apply(s, ran("bug_1-1 : OK\n", false), 2);
        check(d.action == Judge.Action.RECORD && d.row.passed() && d.row.retryCount() == 0, "passed: OK row " + d);
        check(d.row.caseFile().equals("cubrid-testcases-private-ex/" + T), "CTP's case_file");
        check(d.row.envNode().equals("EnvId=154[qa@192.168.2.154:22]"), "CTP's env_node: " + d.row.envNode());
        check(s.phase() == Judge.Phase.DONE, "done");
        check(JUDGE.apply(s, ran("bug_1-1 : NOK\n", false), 2).action == Judge.Action.IGNORE, "a late duplicate changes nothing");

        s = new Judge.CaseState(T);
        d = JUDGE.apply(s, ran("bug_1-1 : NOK\n", false), 2);
        check(d.action == Judge.Action.FIRST_FAILURE && !d.row.passed() && d.row.retryCount() == 0, "failed once: retry log row " + d);
        check(d.row.resultCont().contains("CONSOLE OUTPUT") && d.row.resultCont().contains("the console"), "a failure keeps its console");
        check(s.phase() == Judge.Phase.ALONE && s.firstFailure() == d.row, "then alone");
        d = JUDGE.apply(s, ran("bug_1-1 : OK\n", false), 2);
        check(d.action == Judge.Action.RECORD && d.row.passed() && d.row.retryCount() == 1, "passed alone: OK row, retry_count 1 (U1)");

        s = new Judge.CaseState(T);
        JUDGE.apply(s, ran("bug_1-1 : NOK\n", false), 2);
        d = JUDGE.apply(s, ran("bug_1-1 : NOK\n", false), 2);
        check(d.action == Judge.Action.RECORD && !d.row.passed() && d.row.retryCount() == 1, "failed alone too: NOK row, retry_count 1");

        s = new Judge.CaseState(T);
        d = JUDGE.apply(s, ran("bug_1-1 : OK\n: NOK found core file on host 192.168.2.154(/home/qa/ERROR_BACKUP/AUTO_x)\n", false), 2);
        check(d.action == Judge.Action.RECORD && d.row.core() && !d.row.passed() && d.row.retryCount() == 0, "a crash: NOK row with core, never again");

        s = new Judge.CaseState(T);
        d = JUDGE.apply(s, ran("", false), 2);
        check(d.action == Judge.Action.FIRST_FAILURE && d.row.resultCont().contains("NOK blank result"), "a blank result fails, as CTP");

        s = new Judge.CaseState(T);
        d = JUDGE.apply(s, ran("bug_1-1 : OK\n", true), 2);
        check(d.action == Judge.Action.FIRST_FAILURE && d.row.timedOut() && d.row.resultCont().startsWith(" : NOK timeout"),
            "a timeout fails with CTP's line and runs alone (D8)");
        Judge noAlone = new Judge(new Judge.Rules(4, false));
        s = new Judge.CaseState(T);
        check(noAlone.apply(s, ran("", true), 2).action == Judge.Action.RECORD, "alone_timeouts=no: recorded at once, as CTP");

        s = new Judge.CaseState(T);
        Judge.Decision first = JUDGE.apply(s, ran("bug_1-1 : NOK\n", false), 2);
        d = JUDGE.budgetEnded(s);
        check(d != null && d.action == Judge.Action.RECORD && d.row == first.row && d.row.retryCount() == 0 && s.phase() == Judge.Phase.DONE,
            "the time for alone runs is up: recorded from the first run");
        check(JUDGE.budgetEnded(new Judge.CaseState(T)) == null, "only cases waiting to run alone");
    }

    static void faults() {
        Judge.CaseState s = new Judge.CaseState(T);
        for (int i = 1; i <= 3; i++) {
            check(JUDGE.apply(s, fault("a:8090", "disk full"), 2).action == Judge.Action.AGAIN, "fault " + i + ": again");
        }
        check(JUDGE.apply(s, fault("a:8090", "disk full"), 2).action == Judge.Action.AGAIN, "4 faults on one of two testers: again");
        Judge.Decision d = JUDGE.apply(s, fault("b:8090", "oom"), 2);
        check(d.action == Judge.Action.NOT_TESTED && s.phase() == Judge.Phase.NOT_TESTED && d.row == null,
            "faults on two testers: not tested, no row " + d);
        check(d.reason.contains("5 system faults") && d.reason.contains("oom on b:8090"), "the reason names the last fault");

        s = new Judge.CaseState(T);
        for (int i = 1; i <= 3; i++) JUDGE.apply(s, fault("a:8090", "x"), 1);
        check(JUDGE.apply(s, fault("a:8090", "x"), 1).action == Judge.Action.NOT_TESTED, "with one tester: 4 faults");

        s = new Judge.CaseState(T);
        Judge.Action last = null;
        int n = 0;
        while (last != Judge.Action.NOT_TESTED && n < 20) {
            last = JUDGE.apply(s, fault("a:8090", "x"), 3).action;
            n++;
        }
        check(n == 8, "never more than twice the limit on one tester: " + n);

        s = new Judge.CaseState(T);
        JSONObject noAnswer = new JSONObject().put("test", T).put("node", "a").put("result", new JSONObject().put("status", "rejected"));
        check(JUDGE.apply(s, noAnswer, 2).action == Judge.Action.AGAIN && s.lastFault().contains("no answer from the tester (rejected"),
            "a result without the tester's answer is a fault");
        JSONObject notRan = ran("bug_1-1 : OK\n", false);
        notRan.getJSONObject("result").getJSONObject("regression").put("caseRan", false);
        check(JUDGE.apply(s, notRan, 2).action == Judge.Action.AGAIN, "an answer of a case that did not run to its end");

        // A fault during the alone run stays alone
        s = new Judge.CaseState(T);
        JUDGE.apply(s, ran("x : NOK\n", false), 2);
        JUDGE.apply(s, fault("a", "x"), 2);
        check(s.phase() == Judge.Phase.ALONE, "a fault in the alone run: still to run alone");
    }

    static void ledger(Path dir) throws Exception {
        Path f = dir.resolve("run/run.jsonl");
        try (RunLedger l = RunLedger.open(f)) {
            check(l.entries().isEmpty(), "a new ledger");
            l.append(new JSONObject().put("e", "a").put("text", "한글\nline"));
            l.append(new JSONObject().put("e", "b"));
        }
        // a crash in the middle of a line
        Files.write(f, "{\"e\":\"c\",\"half".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        try (RunLedger l = RunLedger.open(f)) {
            check(l.entries().size() == 2 && l.dropped() == 1, "the torn last line is dropped: " + l.entries().size());
            check(l.entries().get(0).getString("text").equals("한글\nline"), "text survives");
            l.append(new JSONObject().put("e", "d"));
        }
        try (RunLedger l = RunLedger.open(f)) {
            check(l.entries().size() == 3 && l.entries().get(2).getString("e").equals("d") && l.dropped() == 0,
                "appends after the cut are whole");
        }
    }

    /** A random run applied live (with the ledger) and replayed from the ledger: same state, same decisions. */
    static void replay(Path dir) throws Exception {
        Random r = new Random(11);
        for (int round = 0; round < 30; round++) {
            Path f = dir.resolve("replay" + round + ".jsonl");
            List<String> tests = new ArrayList<>();
            for (int i = 0; i < 40; i++) tests.add("shell/_x/c" + i + "/cases/c" + i + ".sh");
            RunState live = new RunState(JUDGE);
            List<String> liveDecisions = new ArrayList<>();
            int task = 0;
            try (RunLedger l = RunLedger.open(f)) {
                JSONObject plan = new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(tests))
                    .put("macro", new JSONArray().put("shell/_x/m/cases/m.sh")).put("list", new JSONArray());
                l.append(plan);
                live.apply(plan);
                for (int step = 0; step < 12 && !live.finished(); step++) {
                    Judge.Phase phase = live.toSubmit(Judge.Phase.SUITE).isEmpty() ? Judge.Phase.ALONE : Judge.Phase.SUITE;
                    if (step == 8) {
                        JSONObject b = new JSONObject().put("e", "budget");
                        l.append(b);
                        for (Judge.Decision d : live.apply(b)) liveDecisions.add(d.toString());
                    }
                    List<String> batch = live.toSubmit(phase);
                    if (batch.isEmpty()) continue;
                    String id = "req_" + (++task);
                    JSONObject req = new JSONObject().put("e", "request").put("taskId", id).put("phase", phase.name())
                        .put("cases", new JSONArray(batch));
                    l.append(req);
                    live.apply(req);
                    int n = 0;
                    for (String t : batch) {
                        if (r.nextInt(10) == 0) continue;   // no result: the request ends first
                        int k = r.nextInt(10);
                        JSONObject entry = k < 2 ? fault("n" + r.nextInt(2), "f") : ran(k < 6 ? "x : OK\n" : k < 9 ? "x : NOK\n"
                            : "x : OK\n: NOK found core file on host h(/x)\n", r.nextInt(8) == 0);
                        entry.put("test", t);
                        JSONObject ev = new JSONObject().put("e", "entry").put("taskId", id).put("n", ++n).put("testers", 2).put("entry", entry);
                        l.append(ev);
                        for (Judge.Decision d : live.apply(ev)) liveDecisions.add(d.toString());
                    }
                    JSONObject end = new JSONObject().put("e", "ended").put("taskId", id).put("state", "done");
                    l.append(end);
                    live.apply(end);
                }
            }
            RunState again = new RunState(JUDGE);
            List<String> replayed = new ArrayList<>();
            try (RunLedger l = RunLedger.open(f)) {
                for (JSONObject ev : l.entries()) for (Judge.Decision d : again.apply(ev)) replayed.add(d.toString());
            }
            boolean same = liveDecisions.equals(replayed) && live.phases().equals(again.phases())
                && live.notTested().equals(again.notTested()) && live.toSubmit(Judge.Phase.SUITE).equals(again.toSubmit(Judge.Phase.SUITE))
                && live.toSubmit(Judge.Phase.ALONE).equals(again.toSubmit(Judge.Phase.ALONE));
            if (!same) check(false, "round " + round + ": the replay differs: " + live.phases() + " vs " + again.phases());
        }
        check(true, "30 random runs: the replay reaches the same decisions and state");

        // A request that ends without results gives its cases back, without counting a try
        RunState s = new RunState(JUDGE);
        s.apply(new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T, "shell/_x/b/cases/b.sh"))));
        s.apply(new JSONObject().put("e", "request").put("taskId", "req_1").put("phase", "SUITE").put("cases", new JSONArray().put(T)));
        check(s.toSubmit(Judge.Phase.SUITE).equals(Arrays.asList("shell/_x/b/cases/b.sh")) && s.inFlight() == 1, "in flight");
        check(s.following().equals(java.util.Collections.singletonMap("req_1", 0)), "followed from entry 0");
        s.apply(new JSONObject().put("e", "ended").put("taskId", "req_1").put("state", "interrupted"));
        check(s.toSubmit(Judge.Phase.SUITE).size() == 2 && s.state(T).faults() == 0 && s.following().isEmpty(),
            "interrupted: open again, no try counted");
        try {
            s.apply(new JSONObject().put("e", "request").put("taskId", "req_2").put("phase", "SUITE").put("cases", new JSONArray().put("shell/nope.sh")));
            check(false, "a case outside the plan was accepted");
        } catch (IllegalArgumentException expected) {
            check(true, "only cases of the plan");
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
        checks++;
    }
}
