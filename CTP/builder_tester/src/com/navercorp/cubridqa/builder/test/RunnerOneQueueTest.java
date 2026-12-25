package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import static com.navercorp.cubridqa.builder.test.QahomeRunnerTest.check;

/**
 * The runner with a Builder that has one queue for its testers: what a fault sent back goes there at once, two failed cases run
 * again at a time where there are many testers, a tester that spoils cases gets no repeats, and the report has the history of
 * the cases that failed first and passed alone.
 */
public final class RunnerOneQueueTest {
    private static final String ONE = "10.0.0.1:8090", TWO = "10.0.0.2:8090";

    private RunnerOneQueueTest() {
    }

    public static void main(String[] args) throws Exception {
        QahomeRunnerTest.root = QahomeRunnerTest.scratch("runner_one_queue_test");
        try {
            faultsGoBackAtOnce();
            faultsAndKilled();
            faultsWithoutEnd();
            quietLanes();
            spoilsCases();
            firstFailures();
        } finally {
            SafeIo.deleteDirectory(QahomeRunnerTest.root);
        }
        System.out.println("RunnerOneQueueTest: passed");
    }

    /** A suite that keeps its testers busy for about a second; the named cases are its first ones. */
    private static QahomeRunnerTest.Run suite(String msg, int testers, String... first) throws IOException {
        Properties p = new Properties();
        List<String> names = new ArrayList<>();
        for (int i = 1; i <= testers; i++) names.add("10.0.0." + i + ":8090");
        p.setProperty("testers", String.join(",", names));
        QahomeRunnerTest.Run r = new QahomeRunnerTest.Run(msg, p);
        r.builder.there = testers;
        r.builder.tells = true;
        r.builder.oneQueue = true;
        r.builder.caseMs = 20;
        r.builder.plan.clear();
        r.builder.plan.addAll(Arrays.asList(first));
        for (int i = 10; i < 10 + 35 * testers; i++) r.builder.plan.add("pass_" + i);
        r.builder.mayBeEarly = true;
        return r;
    }

    private static void whole(QahomeRunnerTest.Run r, QahomeRunner.Outcome o, String what) {
        Map<String, String> rows = new TreeMap<>(r.items());
        check(o == QahomeRunner.Outcome.IMPORTED && r.builder.plan.stream().allMatch(c -> rows.getOrDefault(c, "").equals(
            c.startsWith("flaky") ? "OK/1/N/N" : c.equals("fail") ? "NOK/2/N/N" : "OK/0/N/N")), what + ": " + o + " " + rows + "\n" + r.log());
        check(r.builder.notAlone.isEmpty(), what + ": nothing runs beside a case that runs alone: " + r.builder.notAlone);
    }

    private static int cases(QahomeRunnerTest.Run r) {
        return r.builder.plan.size();
    }

    private static void faultsGoBackAtOnce() throws Exception {
        QahomeRunnerTest.Run r = suite("msg-back", 2, "fault_01", "pass_1", "fault_02", "pass_2", "fault_03");
        try {
            whole(r, r.go(), "back");
            check(!r.builder.suiteBeside.isEmpty() && r.builder.suiteBeside.size() <= 3, "back: requests beside the suite, few at a time: " + r.builder.suiteBeside);
            check(r.builder.suiteBeside.toString().replaceAll("[^@,]*(pass|long)", "!").indexOf('!') < 0, "back: with the cases that a fault sent back only: " + r.builder.suiteBeside);
            for (String faulted : r.builder.faultedAt) {
                String[] at = faulted.split("@");
                for (String beside : r.builder.suiteBeside.values()) {
                    String[] b = beside.split("@");
                    check(!Arrays.asList(b[0].split(",")).contains(at[0]) || !b[1].contains(at[1]), "back: on a tester where it met no fault: " + faulted + ", " + beside);
                }
            }
            check(r.builder.executions.get() == cases(r) + 3, "back: each of them once more: " + r.builder.executions);
        } finally {
            r.stop();
        }
        // a Builder that places cases at the testers, and a single tester: they wait for the suite's end
        for (int testers : new int[] {2, 1}) {
            QahomeRunnerTest.Run none = suite("msg-back-none" + testers, testers, "fault_01", "fault_02");
            none.builder.oneQueue = testers == 1;
            try {
                whole(none, none.go(), "back, none");
                check(none.builder.suiteBeside.isEmpty(), "back, none: " + testers + " tester(s): " + none.builder.suiteBeside);
            } finally {
                none.stop();
            }
        }
        // the request itself gets lost, or the Builder's answer to it: sent again under its key while the suite goes on
        for (boolean dropped : new boolean[] {true, false}) {
            QahomeRunnerTest.Run lost = suite("msg-back-lost-" + dropped, 2, "fault_01", "pass_1");
            try {
                lost.builder.onAccept = () -> {
                    if (dropped && lost.builder.bodies.size() == 1) lost.builder.drop.set(2);
                    if (!dropped && lost.builder.bodies.size() == 2) lost.builder.loseAnswers.set(1);
                };
                whole(lost, lost.go(), "back, lost");
                check(lost.builder.suiteBeside.size() == 1 && lost.builder.requests.size() == 2 && lost.builder.bodies.size() > 2 && lost.builder.executions.get() == cases(lost) + 1,
                    "back, lost: " + lost.builder.suiteBeside + ", " + lost.builder.bodies.size() + " sent, " + lost.builder.executions + " runs\n" + lost.log());
            } finally {
                lost.stop();
            }
        }
    }

    /** Killed before any event around these requests and started again: the same rows, and no case runs once more because of it. */
    private static void faultsAndKilled() throws Exception {
        List<String> events = Files.readAllLines(new File(QahomeRunnerTest.root, "state-msg-back/msg-back/run.jsonl").toPath());
        int some = 0;
        for (int n = 1; n <= events.size(); n++) {
            if (events.get(n - 1).contains("/pass_") && events.get(n - 1).contains("\"entry\"") && some++ % 9 != 0) continue;
            QahomeRunnerTest.Run r = suite("msg-back-" + n, 2, "fault_01", "pass_1", "fault_02", "flaky_01", "fault_03");
            r.timing.crashBeforeEvent = n;
            try {
                try {
                    r.go();
                } catch (QahomeRunner.Crash c) {
                    // the next start goes on
                }
                r.timing.crashBeforeEvent = 0;
                whole(r, r.go(), "back, killed before event " + n);
                check(r.builder.executions.get() == cases(r) + 4, "back, killed before event " + n + ": " + r.builder.executions + " runs");
            } finally {
                r.stop();
            }
        }
    }

    /** Where every case meets a fault there is no flood of requests. */
    private static void faultsWithoutEnd() throws Exception {
        String[] all = new String[60];
        for (int i = 0; i < all.length; i++) all[i] = "fault_" + (100 + i);
        QahomeRunnerTest.Run many = suite("msg-back-many", 4, all);
        many.builder.caseMs = 60;
        many.builder.lastMs = 1_000;   // so each request beside the suite stays open for a while
        try {
            whole(many, many.go(), "many faults");
            check(many.builder.mostSuite.get() == 4, "many faults: three requests beside the suite's at most: " + many.builder.mostSuite);
        } finally {
            many.stop();
        }
        QahomeRunnerTest.Run r = suite("msg-back-all", 2);
        try {
            r.builder.onlyFaults = true;
            r.timing.infraWaitMs = 2_000;
            QahomeRunner.Outcome o = r.go();
            check(r.items().values().stream().noneMatch(v -> v.startsWith("OK")), "all faults: " + o);
            check(r.builder.requests.size() <= 60, "all faults: " + r.builder.requests.size() + " requests for " + cases(r) + " cases");
        } finally {
            r.stop();
        }
    }

    /** Failed cases that take minutes run again beside the suite: one at a time with a few testers, two with eight, each on its own. */
    private static void quietLanes() throws Exception {
        for (int testers : new int[] {7, 8}) {
            QahomeRunnerTest.Run r = suite("msg-lanes" + testers, testers, "flaky_01", "flaky_02", "flaky_03", "flaky_04");
            for (int i = 1; i <= 4; i++) r.builder.elapse.put("flaky_0" + i, 200_000L);
            r.timing.aloneEarlyMs = r.cfg.aloneEarlyMinutes * 60_000L;
            r.builder.caseMs = 50;
            r.builder.aloneMs = 600;   // longer than the runner waits for its result
            try {
                whole(r, r.go(), testers + " testers");
                check(r.builder.whileSuiteWaits.size() >= 2 && r.builder.mostAlone.get() == (testers == 8 ? 2 : 1), testers + " testers: "
                    + r.builder.mostAlone + " at a time: " + r.builder.whileSuiteWaits + "\n" + r.log());
                check(r.builder.executions.get() == cases(r) + 4, testers + " testers: " + r.builder.executions + " runs");
            } finally {
                r.stop();
            }
        }
    }

    private static List<String> testersOfRepeats(QahomeRunnerTest.Run r) {
        List<String> on = new ArrayList<>();
        for (JSONObject b : r.builder.bodies) {
            JSONArray ips = b.getJSONArray("workerIps");
            if (b.getJSONObject("regression").optInt("maxPerTester") == 1) on.add(ips.join(",").replace("\"", ""));
        }
        return on;
    }

    private static void spoilsCases() throws Exception {
        String why = "7 of 7 cases failed there, 1 of 40 on the others";
        QahomeRunnerTest.Run r = suite("msg-spoils", 2, "flaky_01", "flaky_02", "flaky_03", "fail");
        try {
            r.builder.spoils = (id, tester) -> ONE.equals(tester) ? why : null;
            whole(r, r.go(), "spoils");
            check(!testersOfRepeats(r).isEmpty() && testersOfRepeats(r).stream().allMatch(TWO::equals), "spoils: no failed case runs again there: " + testersOfRepeats(r));
            check(r.log().split("tester " + ONE + " spoils cases, nothing runs again there: " + why, -1).length == 2, "spoils: the log says it once: " + r.log());
            check(r.report().contains(why), "spoils: and the report: " + r.report());
        } finally {
            r.stop();
        }
        // killed after the suite: the next runner knows it from the ledger, for nobody says it again
        List<String> events = Files.readAllLines(new File(QahomeRunnerTest.root, "state-msg-spoils/msg-spoils/run.jsonl").toPath());
        int ended = 0;
        while (!events.get(ended).contains("\"ended\"")) ended++;
        QahomeRunnerTest.Run killed = suite("msg-spoils-killed", 2, "flaky_01", "flaky_02", "flaky_03", "fail");
        try {
            killed.builder.spoils = r.builder.spoils;
            killed.timing.crashBeforeEvent = ended + 2;
            boolean died = false;
            try {
                killed.go();
            } catch (QahomeRunner.Crash c) {
                died = true;
            }
            int before = testersOfRepeats(killed).size();
            killed.builder.spoils = (id, tester) -> null;
            killed.timing.crashBeforeEvent = 0;
            whole(killed, killed.go(), "spoils, killed");
            check(died && testersOfRepeats(killed).size() > before && testersOfRepeats(killed).stream().allMatch(TWO::equals), "spoils, killed: " + testersOfRepeats(killed));
        } finally {
            killed.stop();
        }
        // it is back before the suite ends
        QahomeRunnerTest.Run back = suite("msg-spoils-back", 2, "flaky_01", "flaky_02", "flaky_03", "fail");
        try {
            back.builder.spoils = (id, tester) -> ONE.equals(tester) && back.builder.executions.get() < 30 ? why : null;
            whole(back, back.go(), "spoils, back");
            check(testersOfRepeats(back).toString().contains(ONE) && back.log().contains("tester " + ONE + " no longer spoils cases"), "spoils, back: "
                + testersOfRepeats(back) + "\n" + back.log());
        } finally {
            back.stop();
        }
        // another request of the suite has the tester, too, and has seen nothing: that does not count
        QahomeRunnerTest.Run two = suite("msg-spoils-two", 3, "fault_01", "flaky_01", "flaky_02", "flaky_03", "fail");
        two.builder.lastMs = 500;
        try {
            String[] ill = new String[1];
            two.builder.spoils = (id, tester) -> {
                QahomeRunnerTest.FakeBuilder.Req other = two.builder.requests.get("req_2");
                if (other == null || !"req_1".equals(id) || !tester.equals(other.nodes.get(0))) return null;
                ill[0] = tester;
                return why;
            };
            whole(two, two.go(), "spoils, two requests");
            check(ill[0] != null && !testersOfRepeats(two).isEmpty() && !testersOfRepeats(two).toString().contains(ill[0]) && !two.log().contains("no longer spoils"),
                "spoils, two requests: " + ill[0] + ", " + testersOfRepeats(two) + "\n" + two.log());
        } finally {
            two.stop();
        }
        // all of them: one is better than none
        QahomeRunnerTest.Run all = suite("msg-spoils-all", 2, "flaky_01", "flaky_02");
        try {
            all.builder.spoils = (id, tester) -> why;
            whole(all, all.go(), "spoils, all");
            check(testersOfRepeats(all).stream().allMatch(t -> t.equals(ONE) || t.equals(TWO)), "spoils, all: " + testersOfRepeats(all));
        } finally {
            all.stop();
        }
    }

    /** The report's part about cases that failed first and passed alone, run after run in one state directory. */
    private static void firstFailures() throws Exception {
        File history = new File(QahomeRunnerTest.root, "history");
        String a = QahomeRunnerTest.path("flaky_01"), b = QahomeRunnerTest.path("flaky_02");
        for (int i = 1; i <= 12; i++) {
            String[] first = i == 2 ? new String[] {"flaky_02", "fail"} : i == 5 ? new String[] {"fail"} : i >= 10 ? new String[] {"flaky_01", "flaky_02"} : new String[] {"flaky_02"};
            Properties p = new Properties();
            p.setProperty("state_dir", history.getPath());
            QahomeRunnerTest.Run r = new QahomeRunnerTest.Run("msg-first-" + i, p);
            r.builder.plan.clear();
            r.builder.plan.addAll(Arrays.asList(first));
            r.builder.plan.add("pass");
            try {
                check(r.go() == QahomeRunner.Outcome.IMPORTED, "history: run " + i + ": " + r.log());
                String text = r.report();
                if (i == 1) check(text.contains("\nFailed first, passed alone: 1 case(s)\n  " + b + ": in 1 of the last 1 run(s)\n"), "history: the first run: " + text);
                if (i == 5) check(!text.contains("Failed first"), "history: a run without such a case, for one that fails three times is none: " + text);
                if (i == 7) {
                    check(text.contains("  " + b + ": in 4 of the last 5 run(s), 2 of the 2 before\n"), "history: the case is not new: " + text);
                    // a full disk cut a line, and another build type has its own history
                    Files.write(new File(history, "first_failures.jsonl").toPath(), ("{\"run\":\"cut\n" + new JSONObject().put("run", "debug-1").put("type", "debug")
                        .put("cases", new JSONArray().put(a)) + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
                }
                if (i == 12) {
                    check(text.contains("\nFailed first, passed alone: 2 case(s)\n  " + a + ": in 3 of the last 5 run(s), 0 of the 7 before; MORE OFTEN THAN BEFORE: a race in the server looks like this\n  "
                        + b + ": in 5 of the last 5 run(s), 6 of the 7 before\n"), "history: one comes more often: " + text);
                    check(new File(r.cfg.runDir(), "report.txt").delete() && r.go() == QahomeRunner.Outcome.IMPORTED && r.report().contains(a + ": in 3 of the last 5 run(s), 0 of the 7 before"),
                        "history: written again it says the same: " + r.report());
                }
            } finally {
                r.stop();
            }
        }
        long lines = Files.readAllLines(new File(history, "first_failures.jsonl").toPath()).stream().filter(l -> l.contains("msg-first-")).count();
        check(lines == 12, "history: a line for each run, also one without such a case: " + lines);
    }
}
