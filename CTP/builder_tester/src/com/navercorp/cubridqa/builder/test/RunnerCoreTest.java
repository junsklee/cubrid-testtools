package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.CaseRow;
import com.navercorp.cubridqa.builder.qahome.Judge;
import com.navercorp.cubridqa.builder.qahome.Patience;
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
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * The runner's core (docs/QAHOME_REGRESSION.md, sections 4 and 5): the judge's table, the ledger that
 * survives a crash, and a replay of the ledger that reaches the same state and decisions as the run.
 */
public class RunnerCoreTest {
    private static int checks;
    private static final Judge JUDGE = new Judge(new Judge.Rules(4, 2, true));
    /** Testers with a slow disk: none. */
    private static final Set<String> QUICK = Collections.emptySet();

    public static void main(String[] args) throws Exception {
        table();
        faults();
        slowTimeouts();
        patience();
        anotherTester();
        quickAgain();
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

    /** The entries of a test, as a ledger would have them: a decision names one by its position. */
    private static final List<JSONObject> LEDGER = new ArrayList<>();

    static Judge.Decision judge(Judge judge, Judge.CaseState s, JSONObject entry, int testers) {
        LEDGER.add(entry);
        return judge.apply(s, entry, testers, LEDGER.size() - 1);
    }

    static Judge.Decision judge(Judge.CaseState s, JSONObject entry, int testers) {
        return judge(JUDGE, s, entry, testers);
    }

    static CaseRow row(Judge.Decision d) {
        return Judge.row(LEDGER.get((int) d.at), d.retryCount);
    }

    static void table() {
        Judge.CaseState s = new Judge.CaseState(T);
        Judge.Decision d = judge(s, ran("bug_1-1 : OK\n", false), 2);
        check(d.action == Judge.Action.RECORD && row(d).passed() && row(d).retryCount() == 0, "passed: OK row " + d);
        check(d.test.equals(T) && row(d).caseFile().equals("cubrid-testcases-private-ex/" + T), "CTP's case_file");
        check(row(d).envNode().equals("EnvId=154[qa@192.168.2.154:22]"), "CTP's env_node: " + row(d).envNode());
        check(s.phase() == Judge.Phase.DONE, "done");
        check(judge(s, ran("bug_1-1 : NOK\n", false), 2).action == Judge.Action.IGNORE, "a late duplicate changes nothing");

        s = new Judge.CaseState(T);
        d = judge(s, ran("bug_1-1 : NOK\n", false), 2);
        check(d.action == Judge.Action.FAILED_RUN && !row(d).passed() && row(d).retryCount() == 0, "failed once: retry log row " + d);
        check(row(d).resultCont().contains("CONSOLE OUTPUT") && row(d).resultCont().contains("the console"), "a failure keeps its console");
        check(s.phase() == Judge.Phase.ALONE && s.lastFailureAt() == d.at, "then alone");
        d = judge(s, ran("bug_1-1 : OK\n", false), 2);
        check(d.action == Judge.Action.RECORD && row(d).passed() && row(d).retryCount() == 1, "passed alone: OK row, retry_count 1 (U1)");

        for (String last : new String[] {"OK", "NOK"}) {
            s = new Judge.CaseState(T);
            judge(s, ran("bug_1-1 : NOK\n", false), 2);
            d = judge(s, ran("bug_1-1 : NOK\n", false), 2);
            check(d.action == Judge.Action.FAILED_RUN && !row(d).passed() && row(d).retryCount() == 1 && s.phase() == Judge.Phase.ALONE
                && s.lastFailureAt() == d.at, "failed alone too: a second retry log row, and a second run alone, as CTP with testcase_retry_num=2 " + d);
            d = judge(s, ran("bug_1-1 : " + last + "\n", false), 2);
            check(d.action == Judge.Action.RECORD && row(d).passed() == last.equals("OK") && row(d).retryCount() == 2 && s.phase() == Judge.Phase.DONE,
                "the third run counts, whatever it says: " + d);
        }
        s = new Judge.CaseState(T);
        judge(s, ran("bug_1-1 : NOK\n", false), 2);
        d = judge(s, ran("bug_1-1 : OK\n: NOK found core file on host 192.168.2.154(/home/qa/ERROR_BACKUP/AUTO_x)\n", false), 2);
        check(d.action == Judge.Action.RECORD && row(d).core() && row(d).retryCount() == 1, "a crash alone: recorded at once");
        s = new Judge.CaseState(T);
        judge(s, ran("bug_1-1 : NOK\n", false), 2);
        d = judge(s, ran("", true), 2);
        check(d.action == Judge.Action.RECORD && row(d).timedOut() && row(d).retryCount() == 1, "a timeout alone: recorded at once " + d);

        s = new Judge.CaseState(T);
        d = judge(s, ran("bug_1-1 : OK\n: NOK found core file on host 192.168.2.154(/home/qa/ERROR_BACKUP/AUTO_x)\n", false), 2);
        check(d.action == Judge.Action.RECORD && row(d).core() && !row(d).passed() && row(d).retryCount() == 0, "a crash: NOK row with core, never again");

        s = new Judge.CaseState(T);
        d = judge(s, ran("", false), 2);
        check(d.action == Judge.Action.FAILED_RUN && row(d).resultCont().contains("NOK blank result"), "a blank result fails, as CTP");

        s = new Judge.CaseState(T);
        d = judge(s, ran("bug_1-1 : OK\n", true), 2);
        check(d.action == Judge.Action.FAILED_RUN && row(d).timedOut() && row(d).resultCont().startsWith(" : NOK timeout"),
            "a timeout fails with CTP's line and runs alone (D8)");
        Judge noAlone = new Judge(new Judge.Rules(4, 2, false));
        s = new Judge.CaseState(T);
        d = judge(noAlone, s, ran("", true), 2);
        check(d.action == Judge.Action.RECORD && row(d).timedOut() && row(d).retryCount() == 0, "alone_timeouts=no: recorded at once, as CTP");
        Judge never = new Judge(new Judge.Rules(4, 0, false));
        check(judge(never, new Judge.CaseState(T), ran("x : NOK\n", false), 2).action == Judge.Action.RECORD, "testcase_retry_num=0: no repeat");
        for (JSONObject entry : new JSONObject[] {ran("x : NOK\n", false), ran("x : OK\n", false), ran("", true)}) {
            Judge once = new Judge(Judge.Rules.once(4));
            s = new Judge.CaseState(T);
            check(judge(once, s, fault("a:8090", "x"), 2).action == Judge.Action.AGAIN && judge(once, s, entry, 2).action == Judge.Action.RECORD
                && s.phase() == Judge.Phase.DONE, "a re-run: the first result counts, a system fault is none");
        }

        s = new Judge.CaseState(T);
        Judge.Decision first = judge(s, ran("bug_1-1 : NOK\n", false), 2);
        d = JUDGE.notAlone(s, "the time was up");
        check(d != null && d.action == Judge.Action.RECORD && d.at == first.at && d.retryCount == 0 && s.phase() == Judge.Phase.DONE
            && d.reason.equals("not run alone: the time was up"), "the time for alone runs is up: recorded from the first run");
        s = new Judge.CaseState(T);
        judge(s, ran("bug_1-1 : NOK\n", false), 2);
        Judge.Decision second = judge(s, ran("bug_1-2 : NOK\n", false), 2);
        d = JUDGE.notAlone(s, "the time was up");
        check(d.action == Judge.Action.RECORD && d.at == second.at && d.retryCount == 1, "after two failed runs: recorded from the second " + d);
        check(JUDGE.notAlone(new Judge.CaseState(T), "") == null, "only cases waiting to run alone");
    }

    static void faults() {
        Judge.CaseState s = new Judge.CaseState(T);
        for (int i = 1; i <= 3; i++) {
            check(judge(s, fault("a:8090", "disk full"), 2).action == Judge.Action.AGAIN, "fault " + i + ": again");
        }
        check(judge(s, fault("a:8090", "disk full"), 2).action == Judge.Action.AGAIN, "4 faults on one of two testers: again");
        Judge.Decision d = judge(s, fault("b:8090", "oom"), 2);
        check(d.action == Judge.Action.NOT_TESTED && s.phase() == Judge.Phase.NOT_TESTED && d.at == -1,
            "faults on two testers: not tested, no row " + d);
        check(d.reason.equals("5 system fault(s) on 2 tester(s), last: oom on b:8090"), "the reason names the last fault");

        s = new Judge.CaseState(T);
        for (int i = 1; i <= 3; i++) judge(s, fault("a:8090", "x"), 1);
        check(judge(s, fault("a:8090", "x"), 1).action == Judge.Action.NOT_TESTED, "with one tester: 4 faults");

        s = new Judge.CaseState(T);
        Judge.Action last = null;
        int n = 0;
        while (last != Judge.Action.NOT_TESTED && n < 20) {
            last = judge(s, fault("a:8090", "x"), 3).action;
            n++;
        }
        check(n == 8, "never more than twice the limit on one tester: " + n);

        s = new Judge.CaseState(T);
        JSONObject noAnswer = new JSONObject().put("test", T).put("node", "a").put("result", new JSONObject().put("status", "rejected"));
        check(judge(s, noAnswer, 2).action == Judge.Action.AGAIN && s.lastFault().contains("no answer from the tester (rejected"),
            "a result without the tester's answer is a fault");
        JSONObject notRan = ran("bug_1-1 : OK\n", false);
        notRan.getJSONObject("result").getJSONObject("regression").put("caseRan", false);
        check(judge(s, notRan, 2).action == Judge.Action.AGAIN, "an answer of a case that did not run to its end");

        // A fault during the alone run stays alone
        s = new Judge.CaseState(T);
        judge(s, ran("x : NOK\n", false), 2);
        judge(s, fault("a", "x"), 2);
        check(s.phase() == Judge.Phase.ALONE, "a fault in the alone run: still to run alone");

        // It failed on a healthy tester, and alone it met nothing but faults: that first run is recorded
        s = new Judge.CaseState(T);
        for (int i = 1; i <= 3; i++) judge(s, fault("a:8090", "x"), 1);
        Judge.Decision first = judge(s, ran("x : NOK\n", false), 1);
        check(first.action == Judge.Action.FAILED_RUN && s.faults() == 0, "the run alone has its own tries");
        for (int i = 1; i <= 3; i++) {
            check(judge(s, fault("a:8090", "disk full"), 1).action == Judge.Action.AGAIN, "fault " + i + " alone: again");
        }
        d = judge(s, fault("a:8090", "disk full"), 1);
        check(d.action == Judge.Action.RECORD && d.at == first.at && d.retryCount == 0 && s.phase() == Judge.Phase.DONE
            && d.reason.equals("not run alone: 4 system fault(s) on 1 tester(s), last: disk full on a:8090"), "4 faults alone: recorded from the first run " + d);

        s = new Judge.CaseState(T);
        first = judge(s, ran("x : NOK\n", false), 1);
        for (int i = 1; i <= 11; i++) check(JUDGE.unplaced(s) == null, "alone, request " + i + " without its result");
        d = JUDGE.unplaced(s);
        check(d != null && d.action == Judge.Action.RECORD && d.at == first.at && d.reason.equals("not run alone: no result in 12 requests"),
            "never placed alone: recorded from the first run " + d);
    }

    /** A timeout that the tester does not count, because its disk was slow. */
    static JSONObject slowTimeout() {
        JSONObject e = ran("", true);
        e.getJSONObject("result").getJSONObject("regression").put("diskFault", true)
            .put("fault", "the disk was slow in 83% of the time (a synced 4 KB write took up to 42 s), and the case timed out");
        return e;
    }

    /** A slow disk excuses the first timeout of a case. The second one counts, or a case that hangs would take an hour at every try. */
    static void slowTimeouts() {
        Judge judge = new Judge(new Judge.Rules(4, 2, false));
        for (JSONObject second : new JSONObject[] {slowTimeout(), ran("", true)}) {
            Judge.CaseState s = new Judge.CaseState(T);
            check(judge(judge, s, slowTimeout(), 2).action == Judge.Action.AGAIN && s.phase() == Judge.Phase.SUITE && s.lastFault().contains("slow in 83%"),
                "the first timeout on a slow disk: again in the suite");
            Judge.Decision d = judge(judge, s, second, 2);
            check(d.action == Judge.Action.RECORD && d.at == LEDGER.size() - 1 && row(d).timedOut() && !row(d).passed() && row(d).retryCount() == 0
                && s.phase() == Judge.Phase.DONE, "the second counts, whatever the disk did: " + d);
        }
        Judge.CaseState s = new Judge.CaseState(T);
        judge(judge, s, slowTimeout(), 2);
        Judge.Decision d = judge(judge, s, ran("x : OK\n", false), 2);
        check(d.action == Judge.Action.RECORD && row(d).passed() && row(d).retryCount() == 0, "a pass after the first: passed");

        // it failed in the suite, and alone it reaches the limit twice
        s = new Judge.CaseState(T);
        judge(judge, s, ran("x : NOK\n", false), 2);
        check(judge(judge, s, slowTimeout(), 2).action == Judge.Action.AGAIN && s.phase() == Judge.Phase.ALONE, "alone: again alone");
        d = judge(judge, s, slowTimeout(), 2);
        check(d.action == Judge.Action.RECORD && row(d).timedOut() && row(d).retryCount() == 1, "alone: the second counts " + d);

        // alone_timeouts=yes does not give it a third hour
        s = new Judge.CaseState(T);
        judge(s, slowTimeout(), 2);
        check(judge(s, ran("", true), 2).action == Judge.Action.RECORD, "a timeout in the suite after one on a slow disk: final");
        s = new Judge.CaseState(T);
        check(judge(s, ran("", true), 2).action == Judge.Action.FAILED_RUN && judge(s, slowTimeout(), 2).action == Judge.Action.RECORD,
            "one on a slow disk after a timeout in the suite: final");

        // a tester that was short of memory, or could not end the case, has not seen a timeout
        JSONObject killed = fault("a:8090", "the kernel killed 1 process(es) for memory while the case ran");
        killed.getJSONObject("result").getJSONObject("regression").put("timedOut", true).put("diskFault", false);
        s = new Judge.CaseState(T);
        check(judge(judge, s, slowTimeout(), 2).action == Judge.Action.AGAIN && judge(judge, s, killed, 2).action == Judge.Action.AGAIN
            && judge(judge, s, slowTimeout(), 2).action == Judge.Action.RECORD, "other faults stay faults");

        Judge once = new Judge(Judge.Rules.once(4));
        s = new Judge.CaseState(T);
        check(judge(once, s, slowTimeout(), 2).action == Judge.Action.AGAIN && judge(once, s, slowTimeout(), 2).action == Judge.Action.RECORD,
            "a re-run: the same");

        // the ledger of a run that began before: every timeout on a slow disk was a system fault, up to the fourth
        JSONObject before = new JSONObject().put("repeats", 2).put("aloneTimeouts", false);
        for (Object[] c : new Object[][] {{new Judge.Rules(4, 2, false), null, 4}, {new Judge.Rules(4, 2, false), before, 4}, {Judge.Rules.once(4), null, 4},
                {new Judge.Rules(4, 2, false), new Judge.Rules(4, 2, false).toJson(), 2}, {Judge.Rules.once(4), Judge.Rules.once(4).toJson(), 2}}) {
            RunState st = new RunState(new Judge((Judge.Rules) c[0]));
            st.apply(new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T))).put("rules", c[1]), 0);
            int n = 0;
            Judge.Decision last = null;
            while (!st.finished()) {
                last = st.apply(new JSONObject().put("e", "entry").put("taskId", "r").put("n", ++n).put("testers", 1).put("entry", slowTimeout()), n).get(0);
            }
            check(n == (int) c[2] && last.action == (n == 2 ? Judge.Action.RECORD : Judge.Action.NOT_TESTED), "timeouts with the plan " + c[1] + ": " + n + " " + last);
        }
    }

    /** Opens the ledger and returns its events with their positions as "at". */
    static List<JSONObject> events(Path f) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        RunLedger.open(f, (e, at) -> out.add(e.put("at", at))).close();
        return out;
    }

    static void ledger(Path dir) throws Exception {
        Path f = dir.resolve("run/run.jsonl");
        char[] many = new char[300_000];
        Arrays.fill(many, '\uD55C');
        String big = new String(many);
        long a;
        long b;
        long c;
        try (RunLedger l = RunLedger.open(f, (e, at) -> check(false, "a new ledger has an event"))) {
            check(l.events() == 0, "a new ledger");
            a = l.append(new JSONObject().put("e", "a").put("text", "\uD55C\uAE00\nline"));
            b = l.append(new JSONObject().put("e", "b").put("text", big));
            c = l.append(new JSONObject().put("e", "c"));
            check(a == 0 && l.read(b).getString("text").equals(big) && l.read(c).getString("e").equals("c") && l.read(a).getString("e").equals("a"),
                "an event is read again by its position, whatever its size");
            try {
                l.read(c + 5);
                check(false, "a position inside an event is refused");
            } catch (java.io.IOException e) {
                check(e.getMessage().contains("no event at"), "a position inside an event is refused: " + e.getMessage());
            }
        }
        // a crash in the middle of a line
        Files.write(f, "{\"e\":\"d\",\"half".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        List<JSONObject> seen = new ArrayList<>();
        try (RunLedger l = RunLedger.open(f, (e, at) -> seen.add(e.put("at", at)))) {
            check(l.events() == 3 && seen.size() == 3 && l.dropped() == 1, "the torn last line is dropped: " + l.events());
            check(seen.get(0).getString("text").equals("\uD55C\uAE00\nline"), "text survives");
            check(seen.get(1).getLong("at") == b && seen.get(2).getLong("at") == c, "the same positions when it is opened again");
            long d = l.append(new JSONObject().put("e", "d"));
            check(l.read(d).getString("e").equals("d"), "a new event after the cut");
        }
        check(events(f).size() == 4 && events(f).get(3).getString("e").equals("d"), "appends after the cut are whole");
        // a line that is broken in the middle is skipped, the ones after it keep their positions
        Path g = dir.resolve("run/broken.jsonl");
        Files.write(g, "{\"e\":\"a\"}\n{\"e\":\n{\"e\":\"b\"}\n".getBytes(StandardCharsets.UTF_8));
        try (RunLedger l = RunLedger.open(g, (e, at) -> { })) {
            check(l.events() == 2 && l.dropped() == 1, "a broken line in the middle is skipped");
        }
        check(events(g).get(1).getLong("at") == 16, "the event after it is where it was: " + events(g).get(1));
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
            try (RunLedger l = RunLedger.open(f, (e, at) -> { })) {
                JSONObject plan = new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(tests))
                    .put("rules", round % 3 == 0 ? null : new Judge.Rules(4, round % 3, round % 2 == 0).toJson())   // null: an old run's ledger
                    .put("macro", new JSONArray().put("shell/_x/m/cases/m.sh")).put("list", new JSONArray());
                live.apply(plan, l.append(plan));
                for (int step = 0; step < 12 && !live.finished(); step++) {
                    Judge.Phase phase = live.toSubmit(Judge.Phase.SUITE).isEmpty() ? Judge.Phase.ALONE : Judge.Phase.SUITE;
                    if (step == 8) {
                        JSONObject b = new JSONObject().put("e", "budget");
                        for (Judge.Decision d : live.apply(b, l.append(b))) liveDecisions.add(d + " " + d.test + " " + d.at + " " + d.retryCount);
                    }
                    List<String> batch = live.nextBatch(phase, Arrays.asList("n0", "n1"), QUICK);
                    if (batch.isEmpty()) continue;
                    String id = "req_" + (++task);
                    String key = live.nextKey();
                    JSONObject sub = new JSONObject().put("e", "submit").put("key", key).put("phase", phase.name())
                        .put("cases", new JSONArray(batch));
                    live.apply(sub, l.append(sub));
                    if (r.nextInt(6) == 0) {
                        JSONObject no = new JSONObject().put("e", "refused").put("key", key);
                        live.apply(no, l.append(no));
                        continue;
                    }
                    JSONObject req = new JSONObject().put("e", "request").put("key", key).put("taskId", id);
                    live.apply(req, l.append(req));
                    int n = 0;
                    for (String t : batch) {
                        if (r.nextInt(10) == 0) continue;   // no result: the request ends first
                        int k = r.nextInt(10);
                        JSONObject entry = k == 0 ? slowTimeout().put("node", "n" + r.nextInt(2)) : k < 2 ? fault("n" + r.nextInt(2), "f")
                            : ran(k < 6 ? "x : OK\n" : k < 9 ? "x : NOK\n"
                            : "x : OK\n: NOK found core file on host h(/x)\n", r.nextInt(8) == 0);
                        entry.put("test", t);
                        JSONObject ev = new JSONObject().put("e", "entry").put("taskId", id).put("n", ++n).put("testers", 2).put("entry", entry);
                        for (Judge.Decision d : live.apply(ev, l.append(ev))) liveDecisions.add(d + " " + d.test + " " + d.at + " " + d.retryCount);
                    }
                    JSONObject end = new JSONObject().put("e", "ended").put("taskId", id).put("state", r.nextBoolean() ? "done" : "error");
                    live.apply(end, l.append(end));
                }
                if (round % 5 == 0) {
                    for (String phase : round % 10 == 0 ? new String[] {"SUITE"} : new String[] {"SUITE", "ALONE"}) {
                        JSONObject g = new JSONObject().put("e", "giveup").put("phase", phase).put("reason", "no result");
                        for (Judge.Decision d : live.apply(g, l.append(g))) liveDecisions.add(d + " " + d.test + " " + d.at + " " + d.retryCount);
                    }
                }
            }
            RunState again = new RunState(JUDGE);
            List<String> replayed = new ArrayList<>();
            RunLedger.open(f, (ev, at) -> {
                for (Judge.Decision d : again.apply(ev, at)) replayed.add(d + " " + d.test + " " + d.at + " " + d.retryCount);
            }).close();
            boolean same = liveDecisions.equals(replayed) && live.phases().equals(again.phases())
                && live.notTested().equals(again.notTested()) && live.toSubmit(Judge.Phase.SUITE).equals(again.toSubmit(Judge.Phase.SUITE))
                && live.toSubmit(Judge.Phase.ALONE).equals(again.toSubmit(Judge.Phase.ALONE)) && live.nextKey().equals(again.nextKey());
            if (!same) check(false, "round " + round + ": the replay differs: " + live.phases() + " vs " + again.phases());
        }
        check(true, "30 random runs: the replay reaches the same decisions and state");
        // what the plan says holds, whatever the settings say when the run goes on; an old run repeats a failure once
        for (Object[] c : new Object[][] {{new Judge.Rules(4, 2, false).toJson(), 2}, {new Judge.Rules(4, 0, false).toJson(), 0}, {null, 1}}) {
            RunState st = new RunState(new Judge(new Judge.Rules(4, 5, true)));
            st.apply(new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T))).put("rules", c[0]), 0);
            int failedRuns = 0;
            for (int n = 1; !st.finished(); n++) {
                List<Judge.Decision> d = st.apply(new JSONObject().put("e", "entry").put("taskId", "r").put("n", n).put("testers", 1)
                    .put("entry", ran("x : NOK\n", false).put("test", T)), n);
                if (d.get(0).action == Judge.Action.FAILED_RUN) failedRuns++;
            }
            check(failedRuns == (int) c[1], "repeats of the plan " + c[0] + ": " + failedRuns);
        }
        // the same for a timeout. An old run repeated it once, and the settings of today never do; a re-run never did
        for (Object[] c : new Object[][] {{new Judge.Rules(4, 2, false), null, 1}, {new Judge.Rules(4, 2, false), new Judge.Rules(4, 2, false).toJson(), 0},
                {new Judge.Rules(4, 2, false), new Judge.Rules(4, 2, true).toJson(), 1}, {Judge.Rules.once(4), null, 0}}) {
            RunState st = new RunState(new Judge((Judge.Rules) c[0]));
            st.apply(new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T))).put("rules", c[1]), 0);
            List<Judge.Decision> first = st.apply(new JSONObject().put("e", "entry").put("taskId", "r").put("n", 1).put("testers", 1)
                .put("entry", ran("x : NOK\n", true).put("test", T)), 1);
            boolean again = first.get(0).action == Judge.Action.FAILED_RUN;
            check(again == ((int) c[2] == 1) && again != st.finished(), "a timeout with the plan " + c[1] + ": " + first);
            if (!again) continue;
            List<Judge.Decision> second = st.apply(new JSONObject().put("e", "entry").put("taskId", "r").put("n", 2).put("testers", 1)
                .put("entry", ran("x : OK\n", false).put("test", T)), 2);
            check(second.get(0).action == Judge.Action.RECORD && second.get(0).at == 2 && second.get(0).retryCount == 1, "... and its pass alone counts: " + second);
        }

        // A request that ends without results gives its cases back, without counting a try
        String other = "shell/_x/b/cases/b.sh";
        RunState s = new RunState(JUDGE);
        apply(s, new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T, other))));
        check(s.nextKey().equals("s1"), "the first key");
        submit(s, Judge.Phase.SUITE, T);
        check(s.pending() != null && s.pending().key.equals("s1") && s.pending().cases.equals(Arrays.asList(T)) && s.following().isEmpty(),
            "submitted, the answer not known");
        check(s.toSubmit(Judge.Phase.SUITE).isEmpty(), "nothing else is sent before the answer");
        apply(s, new JSONObject().put("e", "request").put("key", "s1").put("taskId", "req_1"));
        check(s.pending() == null && s.toSubmit(Judge.Phase.SUITE).equals(Arrays.asList(other)) && s.inFlight() == 1, "in flight");
        check(s.following().equals(java.util.Collections.singletonMap("req_1", 0)), "followed from entry 0");
        check(s.phaseOfRequest("req_1") == Judge.Phase.SUITE && s.nextKey().equals("s2"), "its phase, the next key");
        ended(s, "req_1", "interrupted");
        check(s.toSubmit(Judge.Phase.SUITE).size() == 2 && s.state(T).faults() == 0 && s.following().isEmpty(),
            "interrupted: open again, no try counted");
        submit(s, Judge.Phase.SUITE, T);
        apply(s, new JSONObject().put("e", "refused").put("key", "s2"));
        check(s.toSubmit(Judge.Phase.SUITE).size() == 2 && s.pending() == null && s.nextKey().equals("s3"), "refused: open again, its key is spent");
        try {
            submit(s, Judge.Phase.SUITE, "shell/nope.sh");
            check(false, "a case outside the plan was accepted");
        } catch (IllegalArgumentException expected) {
            check(true, "only cases of the plan");
        }
        try {
            apply(s, new JSONObject().put("e", "request").put("key", "s9").put("taskId", "req_9"));
            check(false, "an answer to no submission was accepted");
        } catch (IllegalStateException expected) {
            check(true, "an answer belongs to the submission that waits");
        }

        // Only a request the Builder calls done counts against a case it gave no result of
        for (int i = 0; i < 20; i++) {
            submit(s, Judge.Phase.SUITE, T, other);
            apply(s, new JSONObject().put("e", "request").put("key", s.pending().key).put("taskId", "e" + i));
            ended(s, "e" + i, i % 3 == 0 ? "error" : i % 3 == 1 ? "cancelled" : "interrupted");
        }
        check(s.toSubmit(Judge.Phase.SUITE).size() == 2, "20 requests that failed or were cut short: no case is given up for them");
        for (int i = 1; i <= 12; i++) {
            check(s.state(T).open(), "open before the 12th request without its result: " + i);
            submit(s, Judge.Phase.SUITE, T);
            apply(s, new JSONObject().put("e", "request").put("key", s.pending().key).put("taskId", "d" + i));
            ended(s, "d" + i, "done");
        }
        check(s.state(T).phase() == Judge.Phase.NOT_TESTED && s.notTested().get(T).startsWith("no result in 12 requests"),
            "never run by a Builder that says done: not tested " + s.notTested());

        // Nothing can run any more: what failed on a healthy tester is recorded, what never ran is not tested
        submit(s, Judge.Phase.SUITE, other);
        apply(s, new JSONObject().put("e", "request").put("key", s.pending().key).put("taskId", "g"));
        JSONObject failed = ran("x : NOK\n", false).put("test", other);
        long at = LEDGER.size();
        apply(s, new JSONObject().put("e", "entry").put("taskId", "g").put("n", 1).put("testers", 1).put("entry", failed));
        ended(s, "g", "done");
        submit(s, Judge.Phase.ALONE, other);
        check(apply(s, new JSONObject().put("e", "giveup").put("phase", "SUITE").put("reason", "no result for 120 min")).isEmpty()
            && s.pending() != null && !s.finished(), "the suite given up: a failed case and its submission stay");
        List<Judge.Decision> d = apply(s, new JSONObject().put("e", "giveup").put("phase", "ALONE").put("reason", "no result for 120 min"));
        check(d.size() == 1 && d.get(0).action == Judge.Action.RECORD && d.get(0).at == at && d.get(0).retryCount == 0
            && d.get(0).reason.equals("not run alone: no result for 120 min"), "given up: the failed case is recorded from its first run " + d);
        check(s.finished() && s.pending() == null && s.following().isEmpty(), "given up: nothing is open");

        // The suite's rest is given up while its request runs; the failed case is not touched
        s = new RunState(JUDGE);
        apply(s, new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T, other))));
        run(s, Judge.Phase.SUITE, "r1", "done", ran("x : NOK\n", false).put("test", other));
        submit(s, Judge.Phase.SUITE, T);
        apply(s, new JSONObject().put("e", "request").put("key", s.pending().key).put("taskId", "r2"));
        d = apply(s, new JSONObject().put("e", "giveup").put("phase", "SUITE").put("reason", "no result for 120 min"));
        check(d.size() == 1 && d.get(0).action == Judge.Action.NOT_TESTED && d.get(0).test.equals(T) && s.following().isEmpty() && s.inFlight() == 0
            && s.toSubmit(Judge.Phase.ALONE).equals(Arrays.asList(other)), "the suite given up: its request is not followed any more, the failed case waits still: " + d);
    }

    /** A case that met a system fault goes to a tester where it has not met one, in a request of its own. */
    static void anotherTester() {
        String b = "shell/_x/b/cases/b.sh";
        String c = "shell/_x/c/cases/c.sh";
        String d = "shell/_x/d/cases/d.sh";
        List<String> two = Arrays.asList("t1:1", "t2:1");
        Judge.Phase suite = Judge.Phase.SUITE;
        RunState s = new RunState(JUDGE);
        apply(s, new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T, b, c, d))));
        check(s.nextBatch(suite, two, QUICK).equals(Arrays.asList(T, b, c, d)) && s.testersFor(Arrays.asList(T, b, c, d), two, QUICK).equals(two),
            "no fault yet: everything on every tester");
        run(s, suite, "r1", "interrupted", fault("t1:1", "disk").put("test", T), fault("t2:1", "disk").put("test", b), fault("t1:1", "disk").put("test", c));
        check(s.nextBatch(suite, two, QUICK).equals(Arrays.asList(d)), "first the cases without a fault: " + s.nextBatch(suite, two, QUICK));
        check(s.nextBatch(suite, Arrays.asList("t1:1"), QUICK).equals(Arrays.asList(T, b, c, d))
            && s.testersFor(Arrays.asList(T, b, c, d), Arrays.asList("t1:1"), QUICK).equals(Arrays.asList("t1:1")), "one usable tester: it gets everything");
        run(s, suite, "r2", "done", ran("x : OK\n", false).put("test", d));
        check(s.nextBatch(suite, two, QUICK).equals(Arrays.asList(T, c)) && s.testersFor(Arrays.asList(T, c), two, QUICK).equals(Arrays.asList("t2:1")),
            "then those that failed on t1, on t2: " + s.nextBatch(suite, two, QUICK) + " " + s.testersFor(Arrays.asList(T, c), two, QUICK));
        run(s, suite, "r3", "done", fault("t2:1", "disk").put("test", T), ran("x : NOK\n", false).put("test", c));
        check(s.nextBatch(suite, two, QUICK).equals(Arrays.asList(T)) && s.testersFor(Arrays.asList(T), two, QUICK).equals(two), "a fault on both: any tester again");
        run(s, suite, "r4", "done", ran("x : OK\n", false).put("test", T));
        check(s.nextBatch(suite, two, QUICK).equals(Arrays.asList(b)) && s.testersFor(Arrays.asList(b), two, QUICK).equals(Arrays.asList("t1:1")), "the last one on t1");
        check(s.nextBatch(Judge.Phase.ALONE, two, QUICK).equals(Arrays.asList(c)) && s.testersFor(Arrays.asList(c), two, QUICK).equals(two),
            "the run alone starts with a clean sheet");
        check(s.nextBatch(suite, two, QUICK).size() == 1 && s.nextBatch(Judge.Phase.NOT_TESTED, two, QUICK).isEmpty(), "nothing open: no request");

        // failed cases: the longest first, whatever their place in the plan; after a restart, too, for the ledger has the times
        s = new RunState(JUDGE);
        apply(s, new JSONObject().put("e", "plan").put("tcCommit", "abc").put("rules", new JSONObject().put("repeats", 2).put("aloneTimeouts", false)).put("run", new JSONArray(Arrays.asList(T, b, c, d))));
        run(s, suite, "r1", "done", took(7_000, T), took(900_000, b), took(7_000, c), took(60_000, d));
        check(s.nextBatch(Judge.Phase.ALONE, two, QUICK).equals(Arrays.asList(b, d, T, c)), "the longest failed run first, equal ones as in the plan: "
            + s.nextBatch(Judge.Phase.ALONE, two, QUICK));
        run(s, Judge.Phase.ALONE, "r2", "done", took(1_000, b), fault("t1:1", "disk").put("test", d));
        check(s.nextBatch(Judge.Phase.ALONE, two, QUICK).equals(Arrays.asList(T, c, b)), "the last run counts: " + s.nextBatch(Judge.Phase.ALONE, two, QUICK));

        // d fits nowhere: its requests end without a result. The cases with a fault do not wait behind it for ever
        s = new RunState(JUDGE);
        apply(s, new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T, b, d))));
        run(s, suite, "r1", "interrupted", fault("t1:1", "disk").put("test", T), fault("t2:1", "disk").put("test", b));
        List<List<String>> batches = new ArrayList<>();
        for (int i = 2; i < 8; i++) {
            List<String> batch = s.nextBatch(suite, two, QUICK);
            batches.add(batch);
            submit(s, suite, batch.toArray(new String[0]));
            apply(s, new JSONObject().put("e", "request").put("key", s.pending().key).put("taskId", "r" + i));
            ended(s, "r" + i, "error");
        }
        check(batches.contains(Arrays.asList(T)) && batches.contains(Arrays.asList(b)) && batches.contains(Arrays.asList(d)),
            "requests in vain: every group gets its turn: " + batches);
    }

    private static JSONObject took(long ms, String test) {
        JSONObject e = ran("x : NOK\n", false).put("test", test);
        e.getJSONObject("result").getJSONObject("regression").put("elapseMs", ms);
        return e;
    }

    /** A tester whose disk spoiled a case once takes it again when its disk is quick, and those of the others are slow. */
    static void quickAgain() {
        String b = "shell/_x/b/cases/b.sh";
        Judge.Phase suite = Judge.Phase.SUITE;
        List<String> two = Arrays.asList("t1:1", "t2:1");
        List<String> second = Arrays.asList("t2:1");
        Set<String> t1 = Collections.singleton("t1:1");
        Set<String> t2 = Collections.singleton("t2:1");
        RunState s = new RunState(JUDGE);
        apply(s, new JSONObject().put("e", "plan").put("tcCommit", "abc").put("run", new JSONArray(Arrays.asList(T, b))));
        run(s, suite, "r1", "done", diskFault("t1:1"), fault("t1:1", "docker").put("test", b));
        for (String test : new String[] {T, b}) {
            for (Set<String> slow : Arrays.asList(QUICK, t1, new HashSet<>(two))) {
                check(s.testersFor(Arrays.asList(test), two, slow).equals(second), "slow " + slow + ": " + test + " goes where it met no fault");
            }
        }
        check(s.testersFor(Arrays.asList(T), two, t2).equals(two), "that one is slow, and the disk of the first quick again: both can have it");
        check(s.testersFor(Arrays.asList(b), two, t2).equals(second) && s.testersFor(Arrays.asList(T, b), two, t2).equals(second),
            "but not after a fault that was not the disk's");
        check(s.nextBatch(suite, two, QUICK).equals(Arrays.asList(T, b)) && s.nextBatch(suite, two, t2).equals(Arrays.asList(T)), "so it is a request of its own");
        check(s.testersFor(Arrays.asList(T), Arrays.asList("t2:1", "t3:1"), t2).equals(Arrays.asList("t2:1", "t3:1")), "a quick one without a fault, too");

        run(s, suite, "r2", "done", diskFault("t1:1"), ran("x : NOK\n", false).put("node", "t2:1").put("test", b));
        check(s.testersFor(Arrays.asList(T), two, t2).equals(second), "a second fault of the disk there: not again");
        run(s, suite, "r3", "done", diskFault("t2:1"));
        check(s.testersFor(Arrays.asList(T), two, t2).equals(two), "a fault on both: any tester again");
        run(s, Judge.Phase.ALONE, "r4", "done", diskFault("t2:1").put("test", b));
        check(s.testersFor(Arrays.asList(b), two, t1).equals(two) && s.testersFor(Arrays.asList(b), two, QUICK).equals(Arrays.asList("t1:1")),
            "alone it starts with a clean sheet");
    }

    /** A failure beside a disk that hung. */
    static JSONObject diskFault(String node) {
        JSONObject e = fault(node, "the disk hung while the case ran (a synced 4 KB write took 71 s), and it failed");
        e.getJSONObject("result").getJSONObject("regression").put("diskFault", true);
        return e;
    }

    /** One request with these results; the cases are those of the results. */
    static void run(RunState s, Judge.Phase phase, String task, String end, JSONObject... entries) {
        String[] tests = new String[entries.length];
        for (int i = 0; i < tests.length; i++) tests[i] = entries[i].getString("test");
        submit(s, phase, tests);
        apply(s, new JSONObject().put("e", "request").put("key", s.pending().key).put("taskId", task));
        for (int i = 0; i < tests.length; i++) {
            apply(s, new JSONObject().put("e", "entry").put("taskId", task).put("n", i + 1).put("testers", 2).put("entry", entries[i]));
        }
        ended(s, task, end);
    }

    static List<Judge.Decision> apply(RunState s, JSONObject event) {
        LEDGER.add(event);
        return s.apply(event, LEDGER.size() - 1);
    }

    static void submit(RunState s, Judge.Phase phase, String... cases) {
        apply(s, new JSONObject().put("e", "submit").put("key", s.nextKey()).put("phase", phase.name()).put("cases", new JSONArray(Arrays.asList(cases))));
    }

    static void ended(RunState s, String task, String how) {
        apply(s, new JSONObject().put("e", "ended").put("taskId", task).put("state", how));
    }

    /** When the runner stops waiting for a result; minutes as ms. */
    static void patience() {
        Judge.Phase suite = Judge.Phase.SUITE;
        Judge.Phase alone = Judge.Phase.ALONE;
        Patience p = new Patience(0, 120, 1, 60);
        p.passed(100, Patience.Builder.IDLE);
        check(!p.over(suite) && !p.over(alone) && p.lostMs(suite) == 100 && p.lostMs(alone) == 100, "patience: 100 of 120 without the Builder, for both phases");
        p.result(suite);
        check(p.lostMs(suite) == 0 && p.lostMs(alone) == 0, "patience: a result starts it again");
        p.passed(1000, Patience.Builder.QUEUED);
        check(!p.over(suite), "patience: waiting in the Builder's queue has a limit of its own");
        p.result(suite);
        p.passed(1090, Patience.Builder.RUNNING);
        check(p.lostMs(suite) == 0 && p.silentMs() == 90, "patience: a running request may be silent");
        p.result(suite);
        check(p.silentMs() == 0, "patience: until its first result");
        p.passed(1110, Patience.Builder.RUNNING);
        p.fault(suite);
        check(p.lostMs(suite) == 20 && !p.over(suite), "patience: a system fault says the time was lost");
        p.passed(1210, Patience.Builder.RUNNING);
        p.fault(suite);
        check(p.lostMs(suite) == 50, "patience: one fault takes at most a quarter of it, so a long case gets its four tries: " + p.lostMs(suite));
        p.passed(1310, Patience.Builder.RUNNING);
        p.fault(suite);
        p.passed(1410, Patience.Builder.RUNNING);
        p.fault(suite);
        check(p.lostMs(suite) == 110 && !p.over(suite), "patience: four of them");
        p.passed(1510, Patience.Builder.RUNNING);
        p.fault(suite);
        check(p.over(suite), "patience: only faults: over");
        check(p.lostMs(alone) == 0 && !p.over(alone), "patience: but not for the failed cases, which had no turn yet");
        p.passed(1610, Patience.Builder.RUNNING);
        p.ended(1610, alone, false);
        p.passed(1669, Patience.Builder.IDLE);
        check(p.lostMs(alone) == 119 && !p.over(alone), "patience: their own request in vain counts for them, at most half the limit: " + p.lostMs(alone));
        p.passed(1670, Patience.Builder.IDLE);
        check(p.over(alone), "patience: then they are given up too");
        p.result(alone);
        check(!p.over(suite) && !p.over(alone), "patience: a result of either phase says that testers work");

        p = new Patience(0, 120, 1, 60);
        p.passed(1_439, Patience.Builder.QUEUED);
        check(!p.over(suite), "patience: a request may wait in the Builder's queue for 12 times as long");
        p.passed(1_440, Patience.Builder.QUEUED);
        check(p.over(suite) && p.over(alone) && p.lostMs(suite) == 1_440, "patience: but not for ever: " + p.lostMs(suite));
        p.result(suite);
        check(!p.over(suite), "patience: a result starts that again too");

        p = new Patience(0, 120, 1, 60);
        int requests = 0;
        long t = 0;
        // every request fails after 1 without a result: 12 of them used to be the end of the whole run
        while (!p.over(suite)) {
            check(!p.pausing(t, suite), "patience: no pause left at " + t);
            t++;
            p.passed(t, Patience.Builder.RUNNING);
            p.ended(t, suite, false);
            requests++;
            while (p.pausing(t, suite) && !p.over(suite)) {
                check(!p.pausing(t, alone), "patience: the other phase does not wait");
                t++;
                p.passed(t, Patience.Builder.IDLE);
            }
        }
        check(t == 120 && requests == 7, "patience: requests that fail at once: a doubling pause, over after 120: " + requests + " requests, " + t);
        p = new Patience(0, 1_000_000, 1, 60);
        for (int i = 1; i <= 6; i++) {
            p.ended(0, suite, false);
            check(!p.stuck(suite) && !p.stuck(alone), "patience: " + i + " in vain: nothing to conclude from yet");
        }
        p.ended(0, suite, false);
        check(p.stuck(suite) && !p.stuck(alone), "patience: the seventh makes the pause the longest: the phase is stuck");
        for (int i = 0; i < 40; i++) p.ended(0, suite, false);
        check(p.pausing(59, suite) && !p.pausing(60, suite), "patience: the pause ends at its maximum");
        p.ended(0, suite, true);
        check(p.pausing(59, suite), "patience: a request that ended keeps the pause until a result");
        p.result(suite);
        check(!p.pausing(1, suite) && !p.stuck(suite), "patience: a result ends the pause");
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
        checks++;
    }
}
