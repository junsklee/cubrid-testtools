package com.navercorp.cubridqa.builder.test;

import static com.navercorp.cubridqa.builder.test.RunnerTroubleTest.later;
import static com.navercorp.cubridqa.builder.test.RunnerTroubleTest.until;

import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The runner in random trouble, with the fakes of {@link QahomeRunnerTest}. A run has a few cases. Its first starts die
 * before some event, lose answers, and have the Builder, the testers, the database or QAHome come and go; then it is
 * started without new trouble, and in the end nothing may be lost, doubled or wrong. In every third run the testers' disks
 * are slow now and then, to the end. Three kinds:
 * hasty: limits of a second and system faults without end, so cases are given up, but none silently;
 * patient: limits that no trouble reaches, so every case has the row of a healthy run;
 * rerun: failed cases once more for QAHome's button, with one right verdict each.
 *
 * <p>The seed says which cases and troubles. Arguments: first seed, how many, kind. Without: the same runs every time.
 */
public class RunnerRandomTest {
    private static final String[] KINDS = {"hasty", "patient", "rerun"};
    /** A case and its verdict in a re-run. What it has in a daily run: {@link OneRun#healthy}. */
    private static final String[][] CASES = {
        {"pass", "PASS"},
        {"flaky", "FAIL"},
        {"stubborn", "FAIL"},
        {"fail", "FAIL"},
        {"slow", "FAIL timeout"},
        {"core", "FAIL core file or fatal error found"},
    };
    private static final AtomicInteger checks = new AtomicInteger();
    /** Kept here: Java forgets the level of a logger that nobody holds. */
    private static final Logger LOG = Logger.getLogger("com.navercorp.cubridqa.builder");

    public static void main(String[] args) throws Exception {
        long first = args.length > 0 ? Long.parseLong(args[0]) : 1;
        int number = args.length > 1 ? Integer.parseInt(args[1]) : args.length > 0 ? 1 : 80;
        List<OneRun> runs = new ArrayList<>();
        for (int k = 0; k < KINDS.length; k++) {
            // without arguments most are hasty, which get into the most states: every seed, of the others every 2nd and 4th
            for (long seed = first; seed < first + number; seed += args.length > 0 ? 1 : 1 << k) {
                if (args.length < 3 || args[2].equals(KINDS[k])) runs.add(new OneRun(KINDS[k], seed));
            }
        }
        check(!runs.isEmpty(), "nothing to run: the kinds are " + Arrays.toString(KINDS));
        LOG.setLevel(Level.OFF);   // every write that fails says so
        File root = QahomeRunnerTest.scratch("runner_random_test");
        QahomeRunnerTest.root = root;
        QahomeRerunTest.root = root;
        AtomicInteger next = new AtomicInteger();
        for (int i = 0; i < 12; i++) later(() -> {   // more than processors: a run mostly waits
            for (int n; (n = next.getAndIncrement()) < runs.size(); ) runs.get(n).run();
        });
        int wrong = 0;
        for (OneRun r : runs) {
            boolean ended = until(100_000, () -> r.ended);   // when all before it have ended, it has begun
            if (r.failure != null && ++wrong <= 3) System.out.println(r.tell());
            if (!ended) break;
        }
        if (wrong > 0) throw new AssertionError("WRONG: " + wrong + " of " + runs.size() + " runs, see above; their files are in " + root);
        SafeIo.deleteDirectory(root);
        System.out.println("RunnerRandomTest: " + checks + " checks passed");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks.incrementAndGet();
    }

    private static final class OneRun {
        private final String kind;
        private final long seed;
        private final Random rnd;
        private final boolean hasty;
        /** A hasty run whose only trouble is a case that takes its tester down at every try. */
        private final boolean killer;
        /** testcase_retry_num and alone_timeouts of a daily run. */
        private int repeats = 2;
        private boolean aloneTimeouts;
        /** Names of the cases: their lines of CASES. */
        private final Map<String, String[]> cases = new TreeMap<>();
        private final Map<String, Integer> executions = new TreeMap<>();
        /** This part of the results is a system fault, or nothing that can be read. */
        private double spoiled = 0.1;
        private QahomeRunnerTest.Run daily;
        private QahomeRerunTest.Rerun rerun;
        private QahomeRunnerTest.FakeBuilder builder;
        private QahomeRunner.Timing timing;
        private Path ledger;
        /** Starts in which the database refuses a row. */
        private int refusals;
        private volatile boolean nobodyAsks;
        private final StringBuffer story = new StringBuffer();
        volatile Throwable failure = new AssertionError("it does not come to its end");
        volatile boolean ended;

        OneRun(String kind, long seed) {
            this.kind = kind;
            this.seed = seed;
            rnd = random("");
            hasty = kind.equals("hasty");
            killer = hasty && rnd.nextInt(8) == 0;
        }

        private Random random(String what) {
            return new Random((kind + seed + what).hashCode() * 7919L);
        }

        void run() {
            try {
                settings();
                int troubled = killer ? 0 : 1 + rnd.nextInt(3);
                String end = "";
                for (int n = 1; Arrays.asList("", "died", "STOPPED", hasty ? "IMPORT_FAILED" : "").contains(end); n++) {
                    check(n <= troubled + 3, "a start without new trouble does not end the run: " + end);
                    end = start(n, n <= troubled);
                }
                check(end.equals(rerun != null ? "DONE" : "IMPORTED") || hasty && end.equals("NOTHING_TESTED"), "it ends " + end);
                if (rerun == null) rows(end);
                else verdicts();
                // a request that is given up may have cases still when the next one comes
                check(hasty || rerun != null || builder.notAlone.isEmpty(), "beside a case that runs alone: " + builder.notAlone);
                // a run that is marked as one without open requests is never looked at again
                Set<String> left = new TreeSet<>(builder.requests.keySet());
                left.removeAll(tasks("ended"));
                left.removeAll(builder.removed);
                check(left.isEmpty() || !Files.exists(ledger.resolveSibling("no_open_requests")), "forgotten at the Builder: " + left);
                failure = null;
            } catch (Throwable e) {
                failure = e;
            } finally {
                if (builder != null) builder.stop();
                ended = true;
            }
        }

        private void settings() throws IOException {
            for (int i = (hasty ? 4 : 1) + rnd.nextInt(10); i > 0; i--) {
                String[] c = CASES[rnd.nextInt(CASES.length)];
                cases.put(c[0] + "_" + (100 + i), c);
            }
            String msg = kind + "_" + seed;
            ledger = QahomeRunnerTest.root.toPath().resolve("state-" + msg + "/" + msg + "/run.jsonl");
            if (kind.equals("rerun")) rerun = new QahomeRerunTest.Rerun(msg, new ArrayList<>(cases.keySet()));
            else {
                repeats = rnd.nextInt(3) == 0 ? rnd.nextInt(4) : 2;
                aloneTimeouts = rnd.nextInt(3) == 0;
                Properties p = new Properties();
                p.setProperty("testcase_retry_num", "" + repeats);
                p.setProperty("alone_timeouts", aloneTimeouts ? "yes" : "no");
                daily = new QahomeRunnerTest.Run(msg, p);
            }
            builder = daily == null ? rerun.builder : daily.builder;
            builder.plan.clear();
            builder.plan.addAll(cases.keySet());
            Collections.shuffle(builder.plan, rnd);
            builder.entries = this::spoil;
            builder.caseMs = 2 + rnd.nextInt(20);
            builder.coresHidden = rerun == null && rnd.nextInt(3) == 0;
            timing = daily == null ? rerun.timing : daily.timing;
            timing.pollWaitMs = 20 + rnd.nextInt(80);
            timing.testerCheckMs = rnd.nextBoolean() ? 30 : 60_000;
            timing.importMs = 60_000;
            timing.importUnknownMs = 3_000;
            timing.packageWaitMs = rerun == null ? 100 : 1_000;   // a re-run takes a tenth of it
            if (killer) {
                timing.infraWaitMs = 5_000;
                builder.killerMs = 1_500;
                builder.plan.add("killer_01");
                spoiled = 0;
            } else if (hasty) {
                timing.infraWaitMs = 500 + rnd.nextInt(1_000);
                if (rnd.nextInt(3) == 0) timing.aloneBudgetMs = rnd.nextInt(150);
                builder.aloneHangs = timing.aloneBudgetMs < 150 && rnd.nextBoolean();
                spoiled = new double[] {0, 0.1, 0.3, 0.7}[rnd.nextInt(4)];
            }
            if (!killer && !builder.aloneHangs) timing.stuckMs = 400;
            Random free = random("free testers");
            builder.tells = free.nextInt(2) == 0;
            builder.lastMs = 100L * free.nextInt(4);
            if (builder.tells && timing.stuckMs == 400) timing.stuckMs += builder.lastMs;
            // every case says it took a second: so all failed ones go early, or none
            timing.aloneEarlyMs = random("early").nextInt(2) == 0 ? 0 : 1_000;
            builder.mayBeEarly = timing.aloneEarlyMs > 0;
            Random disks = random("disks");
            boolean slow = disks.nextInt(3) == 0;
            if (slow) {
                int spell = 1 + disks.nextInt(8);
                timing.slowDiskWaitMs = 50 + disks.nextInt(700);
                builder.disks = n -> new JSONObject[] {disk(1, n / spell), disk(2, n / spell)};
            }
            story.append("plan ").append(builder.plan).append(", ").append(repeats).append(" repeats").append(aloneTimeouts ? ", also of timeouts" : "").append(", limit ").append(timing.infraWaitMs).append(" ms, for runs alone ").append(timing.aloneBudgetMs)
                .append(builder.aloneHangs ? " ms, and they hang" : " ms").append(builder.tells ? ", free testers known, the suite's last case " + builder.lastMs + " ms longer" : "").append(builder.coresHidden ? ", cores hidden" : "").append(timing.aloneEarlyMs > 0 ? ", failed cases early" : "")
                .append(slow ? ", slow disks, waited for " + timing.slowDiskWaitMs + " ms" : "");
        }

        private JSONObject disk(int tester, int spell) {
            int r = random("disk" + tester + "/" + spell).nextInt(4);
            return r == 0 ? QahomeRunnerTest.disk(false, 9, "") : r == 1 ? QahomeRunnerTest.disk(true, 12_000, "") : QahomeRunnerTest.slowForAlone(840);
        }

        /** Only a hasty run may give a case up: in the others a case gets no more than two spoiled results. */
        private synchronized JSONObject spoil(JSONObject entry) {
            int n = executions.merge(entry.getString("test"), 1, Integer::sum);
            Random r = random(entry.getString("test") + n);
            if (n > 2 && !hasty || r.nextDouble() >= spoiled) return entry;
            JSONObject seen = entry.getJSONObject("result").getJSONObject("regression");
            switch (r.nextInt(5)) {
                case 0: return new JSONObject().put("unreadable", "{\"test\":\"she");
                case 1: return entry.put("result", r.nextBoolean() ? "text" : new JSONObject().put("status", "error").put("message", "no answer"));
                case 2: return entry.put("at", "yesterday");
                case 3: seen.put("crashes", "text"); return entry;
                default: seen.put("fault", "free disk space fell to 3 MB"); return entry;
            }
        }

        /** How the start ended. */
        private String start(int n, boolean trouble) throws Exception {
            story.append("\nstart ").append(n).append(": ");
            rnd.setSeed(random("/" + n).nextLong());   // whatever the starts before it came to
            timing.crashBeforeEvent = 0;
            if (daily != null) daily.db.refuse = null;
            AtomicBoolean over = new AtomicBoolean();
            Thread weather = later(trouble ? troubles(over) : () -> { });
            String end;
            try {
                end = String.valueOf(daily == null ? rerun.go() : daily.go());
            } catch (QahomeRunner.Crash c) {
                end = "died";
            } finally {
                over.set(true);
                weather.join();
            }
            story.append("-> ").append(end);
            check(!nobodyAsks, "no tester answers, and nobody asks for the results of the open request: the Builder will end it");
            return end;
        }

        /** Draws the troubles of a start. What it returns lets something come and go until the start is over. */
        private Runnable troubles(AtomicBoolean over) throws IOException {
            maybe(hasty ? 3 : 2, "dies before event", 10 + 2 * cases.size(), n -> timing.crashBeforeEvent = n);
            maybe(3, "lost answers", 3, builder.loseAnswers::set);
            maybe(4, "lost requests", 3, builder.drop::set);
            maybe(4, "refused requests", 3, builder.refuse::set);
            maybe(4, "failed suite requests", 2, builder.failSuite::set);
            maybe(4, "failed alone requests", 2, builder.failAlone::set);
            if (!builder.aloneHangs) maybe(6, "hanging requests", 1, builder.hang::set);
            maybe(3, "Builder restarts after results", 2 * cases.size(), builder.interruptAfter::set);
            maybe(4, "odd pages", 3, n -> {
                builder.oddPages.set(n);
                builder.resultsBody = new String[] {"<html>502 Bad Gateway</html>", "{}", "", "{\"state\":\"running\",\"entries\":[{\"te"}[rnd.nextInt(4)];
            });
            // longer than packageWaitMs; and as it comes back, it says once that it has nothing. Two seconds at most: on a busy
            // machine the looks come slowly, and it would still be away in the starts without trouble
            maybe(4, "package store away for looks", 30, n -> {
                AtomicInteger looks = new AtomicInteger();
                AtomicBoolean empty = new AtomicBoolean(true);
                long back = System.nanoTime() + 2_000_000_000L;
                builder.packageCodes = () -> looks.incrementAndGet() <= n && System.nanoTime() < back ? 503 : empty.getAndSet(false) ? 404 : 200;
            });
            Map<String, Consumer<Boolean>> things = new TreeMap<>();
            things.put("the Builder", away -> builder.down = away);
            things.put("its answer to a cancel", away -> builder.removeAway = away);
            things.put("a tester", away -> builder.deadTester = away ? "10.0.0.2:8090" : null);
            things.put("every tester", away -> builder.testers = away ? "error" : "ok");
            if (daily != null) {
                things.put("the database", away -> daily.db.away = away);
                things.put("QAHome", away -> daily.importWorks = !away);
                maybe(3, "connection breaks at step", 12 * cases.size(), n -> daily.db.breakAt(n, rnd.nextBoolean()));
                maybe(2, "import of kind", 5, n -> daily.import_ = url -> qahomesImport(n, url));
                String some = new ArrayList<>(cases.keySet()).get(rnd.nextInt(cases.size()));
                // in two starts at most: in the third the runner would import without the row, and say so
                if (refusals < 2) maybe(3, some + " refused in table", 2, n -> {
                    refusals++;
                    daily.db.refuse = (sql, p) -> sql.startsWith(n == 1 ? "insert into shell_items" : "insert into shell_retry_log")
                        && String.valueOf(p.values()).contains("/" + some + ".sh") ? "lock timeout" : null;
                });
            }
            int asked = builder.calls.get();
            if (rnd.nextBoolean() && !tasks("ended").containsAll(tasks("request"))) {
                story.append("no tester until somebody asks for the results of the open request ");
                builder.testers = "error";
                return () -> {
                    nobodyAsks = !until(20_000, () -> over.get() || builder.calls.get() > asked);
                    builder.testers = "ok";
                };
            }
            String name = builder.aloneHangs ? "its answer to a cancel" : rnd.nextInt(hasty ? 2 : 3) == 0 ? "the Builder"
                : new ArrayList<>(things.keySet()).get(rnd.nextInt(things.size()));
            Consumer<Boolean> thing = things.get(name);
            boolean longer = hasty && (builder.aloneHangs || rnd.nextInt(3) > 0);
            int question = rnd.nextInt(cases.size());   // for results: so a long one mostly begins inside a request
            story.append(name).append(longer ? " away for longer than the limit from question " + question + " on " : " away now and then ");
            return () -> {
                if (longer) {
                    until(20_000, () -> over.get() || builder.calls.get() - asked > question);
                    thing.accept(true);
                    until(timing.infraWaitMs * 3 / 2, over::get);
                }
                for (int i = 0; !longer && i < 12 && !until(rnd.nextInt(100), over::get); i++) thing.accept(rnd.nextBoolean());
                thing.accept(false);
            };
        }

        /** In one of so many starts; n says how often, or when. What is left of it goes on in the next start. */
        private void maybe(int oneIn, String what, int most, IntConsumer trouble) {
            int n = 1 + rnd.nextInt(most);
            if (rnd.nextInt(oneIn) > 0) return;
            trouble.accept(n);
            story.append(what).append(' ').append(n).append(", ");
        }

        /**
         * 1: the import is through, but its answer gets lost; 2: a gateway says 502 first; 3: it is slow, and the gateway gives up;
         * QAHome hangs before its first row, 4: and the answer does not come in time, 5: and the runner dies meanwhile.
         */
        private String qahomesImport(int n, String url) throws IOException {
            int id = Integer.parseInt(url.replaceAll(".*main_id=", ""));
            if (!daily.db.table("verify_main").isEmpty()) return "HTTP 200 [Fail] The imported data exist! srcId=" + id;
            if (n == 2 && daily.imports.get() % 3 != 0) return "HTTP 502 <html>Bad Gateway</html>";
            if (n > 3) {
                later(() -> {
                    until(100, () -> false);
                    daily.imported(id, 2);
                });
                if (n == 5) throw new QahomeRunner.Crash();
                throw new IOException("Read timed out");
            }
            daily.imported(id, n == 3 ? null : (Integer) 2);
            if (n == 1) throw new IOException("Read timed out");
            if (n == 2) return "HTTP 200 [Success] Data Import Complete! srcId=" + id;
            later(() -> {
                until(100, () -> false);
                daily.db.set("verify_main", "num_new_fail", 2);
            });
            return "HTTP 504 <html>Gateway Time-out</html>";
        }

        /** What must be in QAHome's tables in the end. */
        private void rows(String end) {
            Map<String, String> items = daily.items();
            Map<String, Object> main = daily.main();
            String comment = String.valueOf(main.get("comment"));
            Map<String, List<Integer>> failedRuns = daily.failedRuns();
            int passed = 0;
            int notAlone = 0;
            int notTested = killer ? 1 : 0;
            for (Map.Entry<String, String[]> c : cases.entrySet()) {
                String row = items.remove(c.getKey());
                List<Integer> failed = failedRuns.remove(c.getKey());
                String has = c.getKey() + " has the row " + row + " and in shell_retry_log " + failed + "; the comment: " + comment;
                check((row == null) == comment.contains("/" + c.getKey() + ".sh: "), has);
                if (row == null) {
                    check(hasty && !killer && failed == null, has);
                    notTested++;
                    continue;
                }
                if (row.startsWith("OK")) passed++;
                int retry = Integer.parseInt(row.split("/")[1]);
                // recorded from a run that is in shell_retry_log too, for it was to run again
                boolean givenUp = failed != null && failed.size() == retry + 1;
                List<Integer> before = new ArrayList<>();
                for (int i = 0; i < (givenUp ? retry + 1 : retry); i++) before.add(i);
                check(before.isEmpty() ? failed == null : before.equals(failed), has);
                check(givenUp ? hasty && !killer && givenUp(c.getValue()[0], row, retry) : healthy(c.getValue()[0]).contains(row), has);
                if (givenUp) notAlone++;
            }
            check(items.toString().equals("{l1=SKIP2, m1=SKIP1}"), "besides the plan's cases there are the two skipped ones: " + items);
            check(failedRuns.isEmpty(), "failed runs of other cases: " + failedRuns);
            check(sum(" failed case(s) were not run alone: ", comment) == notAlone && sum(" case(s) could not be tested ", comment) == notTested,
                notAlone + " not run alone, " + notTested + " not tested, and the comment says: " + comment);
            check(builder.coresHidden == comment.contains(": core files are not found there"), "cores hidden: " + builder.coresHidden + ", and the comment says: " + comment);
            int tested = builder.plan.size() - notTested;
            check(!comment.contains("ACCOUNTING") && (tested == 0 || main.get("success_num").equals(passed) && main.get("fail_num").equals(tested - passed)), "the counters: " + main);
            boolean enough = tested > 0 && tested * 2 >= builder.plan.size();
            check(end.equals(enough ? "IMPORTED" : "NOTHING_TESTED"), end + " with " + tested + " of " + builder.plan.size() + " cases");
            List<Map<String, Object>> imports = daily.db.table("verify_main");
            check(daily.db.table("shell_main").size() == 1 && imports.size() == (enough ? 1 : 0) && (!enough || imports.get(0).get("num_new_fail") != null),
                "one run and one import: " + daily.db.table("shell_main") + ", " + imports);
        }

        /**
         * The rows a case may have when nothing keeps it from running again. One that passes in its third run does so in what
         * the runner takes for the second when the result of a run before was lost.
         */
        private List<String> healthy(String kind) {
            switch (kind) {
                case "pass": return Arrays.asList("OK/0/N/N");
                case "flaky": return Arrays.asList(repeats > 0 ? "OK/1/N/N" : "NOK/0/N/N");
                case "stubborn": return repeats > 1 ? Arrays.asList("OK/2/N/N", "OK/1/N/N") : repeats > 0 ? Arrays.asList("NOK/1/N/N", "OK/1/N/N") : Arrays.asList("NOK/0/N/N");
                case "fail": return Arrays.asList("NOK/" + repeats + "/N/N");
                case "slow": return Arrays.asList(aloneTimeouts ? "OK/1/N/N" : "NOK/0/Y/N");
                default: return Arrays.asList("NOK/0/N/Y");
            }
        }

        /** Whether a case that did not get all its runs may have this row. */
        private boolean givenUp(String kind, String row, int retry) {
            if (kind.equals("slow")) return aloneTimeouts && row.equals("NOK/0/Y/N");
            return row.equals("NOK/" + retry + "/N/N") && retry < repeats
                && (kind.equals("fail") || kind.equals("stubborn") && retry < 2 || kind.equals("flaky") && retry == 0);
        }

        /** The comment's lines "N words", one for each reason: N in all. */
        private static int sum(String words, String comment) {
            int sum = 0;
            for (String line : comment.split("\n")) if (line.contains(words)) sum += Integer.parseInt(line.substring(0, line.indexOf(' ')));
            return sum;
        }

        private void verdicts() throws IOException {
            Map<String, String> expected = new TreeMap<>();
            for (Map.Entry<String, String[]> c : cases.entrySet()) expected.put(c.getKey(), c.getValue()[1]);
            check(rerun.verdicts().equals(expected), "verdicts " + rerun.verdicts() + " instead of " + expected);
            for (String c : cases.keySet()) check(rerun.result(c, "worker.txt").contains("console of " + c), "the files of " + c);
        }

        /** The requests of the ledger's events of this kind. */
        private Set<String> tasks(String event) throws IOException {
            Set<String> tasks = new TreeSet<>();
            for (String line : Files.exists(ledger) ? Files.readAllLines(ledger) : new ArrayList<String>()) {
                if (line.contains("\"e\":\"" + event + "\"")) tasks.add(new JSONObject(line).getString("taskId"));
            }
            return tasks;
        }

        /** What is needed to repeat a run and to understand it. */
        String tell() {
            return "WRONG: " + kind + " run of seed " + seed + ": " + (failure instanceof AssertionError ? failure.getMessage() : failure + " at " + Arrays.toString(failure.getStackTrace()))
                + "\nagain: RunnerRandomTest " + seed + " 1 " + kind + " (the same troubles, but not to the millisecond: it may take a few tries)\n" + story
                + "\nits ledger: " + ledger + "; the runner's log:\n" + (daily != null ? daily.log() : rerun != null ? rerun.log() : "");
        }
    }
}
