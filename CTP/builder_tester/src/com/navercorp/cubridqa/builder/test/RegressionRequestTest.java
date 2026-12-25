package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.RegressionRequests;
import com.navercorp.cubridqa.builder.regression.ResultJournal;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** A regression request in the Builder: its options, journal, lease, and which tester may take a case. */
public class RegressionRequestTest {

    private static final long MIN = 60_000L;
    private static int passed;

    public static void main(String[] args) throws Exception {
        System.out.println("=== RegressionRequestTest ===\n");
        Path dir = Files.createTempDirectory("regression-request");
        try {
            optionsAreChecked();
            journalSurvives(dir);
            journalAnswersInPages(dir);
            journalWakesItsReader(dir);
            testersRestAfterFaults(dir);
            testersThatSpoilCases(dir);
            quickDisksFirst(dir);
            testersWithoutACase(dir);
            resultsOfEveryState(dir);
            keysAreTakenOnce(dir);
            leaseCancels(dir);
            oldJournalsArePacked(dir);
        } finally {
            for (File f : deep(dir.toFile())) {
                f.delete();
            }
        }
        System.out.println("\n=== RegressionRequestTest: " + passed + " checks passed ===");
    }

    /** What /results says about cases that wait and testers that have some: by it a runner uses the free testers. */
    private static void testersWithoutACase(Path dir) throws Exception {
        try (ResultJournal j = ResultJournal.open(dir.resolve("free.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("free", RegressionOptions.of(request()), j, 5 * MIN, 0);
            r.started();
            check(!r.results(0, 0, 1000).has("waiting"), "nothing is known before the cases are ready to go");
            r.offered(3, Arrays.asList("a", "b", "c"), 0);
            check(free(r).equals("3 {a=0, b=0, c=0}"), "all wait: " + free(r));
            int first = r.sent("a");
            int second = r.sent("b");
            check(free(r).equals("1 {a=1, b=1, c=0}"), "one waits: " + free(r));
            r.finished("a", "t1", first, seen(true), 1);
            int third = r.sent("b");
            check(free(r).equals("0 {a=0, b=2, c=0}"), "none waits, and a and c have none: " + free(r));
            r.finished("b", "t2", second, unhealthy(), 2);
            check(free(r).equals("0 {a=0, b=1, c=0}"), "a system fault is an end too, for the case does not come back by itself: " + free(r));
            r.finished("b", "t3", third, noAnswer(), 3);
            check(free(r).equals("0 {a=0, b=1, c=0}"), "a tester that gave no answer may have the case still: " + free(r));
        }
        // The testers may refuse a case: the last one is not at its tester for good until that time is over
        try (ResultJournal j = ResultJournal.open(dir.resolve("refusable.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("refusable", RegressionOptions.of(request()), j, 5 * MIN, 0);
            r.started();
            r.offered(1, Arrays.asList("a", "b"), 300);
            r.sent("a");
            check(free(r).equals("1 {a=1, b=0}"), "it may come back: " + free(r));
            r.refused("a");
            check(free(r).equals("1 {a=0, b=0}"), "it came back: " + free(r));
            r.sent("b");
            check(free(r).equals("1 {a=0, b=1}"), "it may come back again: " + free(r));
            Thread.sleep(400);
            check(free(r).equals("0 {a=0, b=1}"), "now it stays there: " + free(r));
        }
    }

    private static String free(RegressionRequest r) throws Exception {
        JSONObject answer = r.results(0, 0, 100_000);
        Map<String, Integer> running = new TreeMap<>();
        for (int i = 0; i < answer.getJSONArray("testers").length(); i++) {
            JSONObject t = answer.getJSONArray("testers").getJSONObject(i);
            running.put(t.getString("node"), t.getInt("running"));
        }
        return answer.getInt("waiting") + " " + running;
    }

    private static JSONObject request() {
        return new JSONObject("{'officialBuilds':['11.5.0.3390-d0cfb4d'],'regression':{'run':'261223-193000-012-000001',"
            + "'packageUrl':'http://store/CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64-debug.tar.gz'}}");
    }

    private static void optionsAreChecked() {
        check(RegressionOptions.of(new JSONObject()) == null, "a request without the object is none");
        RegressionOptions o = RegressionOptions.of(request());
        check(o.readTimeoutMs() - com.navercorp.cubridqa.builder.tester.TestOrchestrator.QueueToken.LONG_WAIT_NANOS / 1_000_000 == (o.caseTimeoutMinutes + 180) * 60_000L,
            "a case that a tester lets wait for as long as it may still has its own limit, and three hours for what a slow disk may take around it: set-up 20 "
            + "minutes, Docker's end of it 30, its own 30, the check with a core 60, the container 10");
        check(o.build.equals("11.5.0.3390-d0cfb4d") && o.maxPerTester == 0 && o.caseTimeoutMinutes == 60
            && o.scratchOnDisk && o.leaseMs == 30 * MIN && o.crashFullArchives == 3 && o.ctpCommit.isEmpty(), "defaults");
        String[][] bad = {
            {"run", "a/b"}, {"run", ""}, {"packageUrl", "ftp://x/y.tar.gz"}, {"packageUrl", "http://x/y.sh"},
            {"packageUrl", "http://x/$(id).tar.gz"}, {"maxPerTester", "many"}, {"scratch", "ram"}, {"ctpCommit", "develop"}};
        for (String[] b : bad) {
            JSONObject r = request();
            r.getJSONObject("regression").put(b[0], b[1]);
            check(refused(r), b[0] + "=" + b[1] + " is refused");
        }
        JSONObject r = request();
        r.getJSONObject("regression").put("caseEnv", new JSONObject().put("TEST_BIG_SPACE", "/tmp/big"));
        check(RegressionOptions.of(r).forTester("shell/a.sh").getJSONObject("caseEnv").getString("TEST_BIG_SPACE").equals("/tmp/big"),
            "CTP's settings reach the tester");
        r.getJSONObject("regression").put("caseEnv", new JSONObject().put("A;rm", "x"));
        check(refused(r), "a bad variable name is refused");
        r = request();
        check(!RegressionOptions.of(r).forTester("shell/a.sh").has("cubridConf"), "without settings the cases get the build's configuration files");
        r.getJSONObject("regression").put("cubridConf", new JSONObject("{'cubrid':{'cubrid_port_id':'1568'}}"));
        check(RegressionOptions.of(r).forTester("shell/a.sh").getJSONObject("cubridConf").getJSONObject("cubrid").getString("cubrid_port_id").equals("1568"),
            "CUBRID's settings reach the tester");
        for (String conf : new String[] {"'x'", "{'broker3':{'A':'1'}}", "{'cubrid':'1568'}", "{'cubrid':{'a b':'1'}}", "{'cubrid':{'a':1568}}",
                "{'cubrid':{'a':''}}", "{'cubrid':{'a':'1||b=2'}}", "{'cubrid':{'a':'$(id)'}}", "{'cubrid':{'a':'\\'; id'}}"}) {
            r.getJSONObject("regression").put("cubridConf", new JSONObject("{'v':" + conf + "}").get("v"));
            check(refused(r), "refused: " + conf);
        }
        r = request();
        check(RegressionOptions.of(r).expectedMs("shell/a.sh", 30_000, 0) == 30_000, "a case that nobody knows: what the testers say");
        r.getJSONObject("regression").put("caseMs", new JSONObject("{'shell/a.sh':900000,'shell/b.sh':'long','shell/c.sh':-1}"));
        o = RegressionOptions.of(r);
        check(o.expectedMs("shell/a.sh", 30_000, 0) == 900_000 && o.expectedMs("shell/a.sh", 0, -1) == 900_000, "no tester has run it: the runner's time");
        check(o.expectedMs("shell/a.sh", 14_000, 0.05) == 14_000, "one has run it: the tester's time");
        check(o.expectedMs("shell/b.sh", 30_000, 0) == 30_000 && o.expectedMs("shell/c.sh", 30_000, 0) == 30_000 && o.expectedMs("shell/d.sh", -1, -1) == 0,
            "a time that is none counts as unknown, and refuses no run");
        check(!o.forTester("shell/a.sh").has("caseMs"), "the testers do not get the times of all cases with every case");
        // The limit: 60 minutes, but for a case that took long before three times that, 120 at most
        r = request();
        r.getJSONObject("regression").put("caseMs", new JSONObject("{'s':1140000,'m':1201000,'l':2056955,'h':3300000,'t':3604000}"));
        o = RegressionOptions.of(r);
        long plain = o.readTimeoutMs();
        check(o.timeoutMinutes("l") == 60, "without a factor all have the one limit");
        r.getJSONObject("regression").put("caseTimeoutFactor", 3);
        o = RegressionOptions.of(r);
        check(o.timeoutMinutes("s") == 60 && o.timeoutMinutes("m") == 61 && o.timeoutMinutes("l") == 103 && o.timeoutMinutes("h") == 120,
            "19, 20, 34 and 55 minutes: " + o.timeoutMinutes("s") + " " + o.timeoutMinutes("m") + " " + o.timeoutMinutes("l") + " " + o.timeoutMinutes("h"));
        check(o.timeoutMinutes("t") == 60 && o.timeoutMinutes("nobody knows") == 60, "one that reached the limit, one that is new");
        check(o.forTester("l").getInt("caseTimeoutMinutes") == 103 && o.forTester("s").getInt("caseTimeoutMinutes") == 60, "the tester is told");
        check(o.readTimeoutMs() == plain + 60 * MIN, "and the Builder waits for it that much longer");
        r = request();
        r.put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d").put("11.5.0.3391-d0cfb4e"));
        check(refused(r), "two builds are refused");
    }

    private static boolean refused(JSONObject request) {
        try {
            RegressionOptions.of(request);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    private static void journalSurvives(Path dir) throws Exception {
        File file = dir.resolve("a.jsonl").toFile();
        try (ResultJournal j = ResultJournal.open(file)) {
            check(j.append(entry("one")) == 1 && j.append(entry("zwei \u00e4 \ud55c\uae00\n\ttext")) == 2, "entries are numbered from 1");
        }
        try (RandomAccessFile torn = new RandomAccessFile(file, "rw")) {
            torn.seek(torn.length());
            torn.write("{\"test\":\"cut sh".getBytes("UTF-8"));
        }
        try (ResultJournal j = ResultJournal.open(file)) {
            check(j.size() == 2 && j.endState() == null, "a line cut short by a crash is dropped");
            check(j.read(1, 1).entries.getJSONObject(0).getString("test").equals("zwei \u00e4 \ud55c\uae00\n\ttext"),
                "an entry comes back as it was");
            j.append(entry("three"));
            j.end("done", "all through");
            j.end("error", "later");
        }
        try (ResultJournal j = ResultJournal.open(file)) {
            check(j.size() == 4 && "done".equals(j.endState()) && "all through".equals(j.endMessage()),
                "the end is kept, and only the first one");
            boolean refused = false;
            try {
                j.append(entry("late"));
            } catch (IllegalStateException e) {
                refused = true;
            }
            check(refused && j.size() == 4, "nothing is added after the end");
        }
        byte[] content = Files.readAllBytes(file.toPath());
        content[2] = 0;  // a damaged first entry
        Files.write(file.toPath(), content);
        try (ResultJournal j = ResultJournal.open(file)) {
            JSONArray all = j.read(0, 1 << 20).entries;
            check(all.length() == 4 && all.getJSONObject(1).has("test"), "a damaged entry does not hide the others");
        }
    }

    private static void journalAnswersInPages(Path dir) throws Exception {
        try (ResultJournal j = ResultJournal.open(dir.resolve("b.jsonl").toFile())) {
            for (int i = 1; i <= 300; i++) {
                j.append(entry("case " + i));
            }
            int after = 0;
            int pages = 0;
            int expected = 1;
            boolean ordered = true;
            while (true) {
                ResultJournal.Page page = j.read(after, 1000);
                for (int i = 0; i < page.entries.length(); i++) {
                    ordered &= page.entries.getJSONObject(i).getString("test").equals("case " + expected++);
                }
                pages++;
                after = page.next;
                if (!page.more) {
                    break;
                }
            }
            check(ordered && expected == 301 && after == 300 && pages > 5, "every entry once, in order, in " + pages + " pages");
            check(j.read(300, 1000).entries.length() == 0 && j.read(9999, 1000).next == 300, "after the last one there is nothing");
            check(j.read(0, 1).entries.length() == 1, "an entry larger than a page still comes");
        }
    }

    private static void journalWakesItsReader(Path dir) throws Exception {
        try (ResultJournal j = ResultJournal.open(dir.resolve("c.jsonl").toFile())) {
            long begin = System.nanoTime();
            j.await(0, 50);
            check(ms(begin) >= 45, "without an entry it waits as long as asked");
            Thread writer = new Thread(() -> {
                try {
                    Thread.sleep(50);
                    // an interrupted thread is what a cancelled request has: the journal must stay usable
                    Thread.currentThread().interrupt();
                    j.append(entry("x"));
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
            begin = System.nanoTime();
            writer.start();
            j.await(0, 20_000);
            check(ms(begin) < 10_000 && j.size() == 1, "a new entry wakes it");
            writer.join();
            j.append(entry("y"));
            check(j.size() == 2, "an interrupted writer does not close the journal");
        }
    }

    /** A tester gets no case while one with a quicker disk takes tests and does not rest: for cases alone, and where the request asks for it. */
    private static void quickDisksFirst(Path dir) throws Exception {
        List<String> nodes = Arrays.asList("quick", "slow", "slow for long");
        java.util.function.ToIntFunction<String> disk = nodes::indexOf;
        for (Object[] option : new Object[][] {{"testerMaxTests", 4}, {"quickDiskFirst", true}, {"maxPerTester", 4}}) {
            JSONObject asked = request();
            asked.getJSONObject("regression").put((String) option[0], option[1]);
            boolean asks = !option[0].equals("maxPerTester");
            try (ResultJournal j = ResultJournal.open(dir.resolve("q" + option[0] + ".jsonl").toFile())) {
                RegressionRequest r = new RegressionRequest("q", RegressionOptions.of(asked), j, 5 * MIN, 0);
                for (int first = 0; first < 3; first++) {
                    List<String> there = nodes.subList(first, 3);
                    for (String node : there) {
                        check(r.leftToQuicker(node, there, disk, 0) == (asks && !node.equals(there.get(0))), option[0] + ": of " + there + " the one that is " + node);
                    }
                }
                check(!r.leftToQuicker("slow", nodes, n -> 1, 0), "all are slow: better than not at all");
                for (int i = 0; i < 3; i++) r.finished("quick", "a", r.sent("quick"), noAnswer(), 0);
                check(!r.leftToQuicker("slow", nodes, disk, 4 * MIN), "the quick one rests: the next one's turn");
                check(r.leftToQuicker("slow for long", nodes, disk, 4 * MIN) == asks, "and not the last one's");
                check(r.leftToQuicker("slow", nodes, disk, 5 * MIN) == asks, "after its rest");
            }
        }
    }

    private static void testersRestAfterFaults(Path dir) throws Exception {
        JSONObject asked = request();
        asked.getJSONObject("regression").put("maxPerTester", 2);
        try (ResultJournal j = ResultJournal.open(dir.resolve("d.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("d", RegressionOptions.of(asked), j, 5 * MIN, 0);
            check(r.admits("a", 1, 0) && !r.admits("a", 2, 0), "at most maxPerTester cases on a tester");
            finished(r, "1", noAnswer(), 0);
            finished(r, "2", unhealthy(), 0);
            check(r.admits("a", 0, 0), "two system faults are not enough to rest");
            finished(r, "3", seen(false), 0);
            finished(r, "4", noAnswer(), 0);
            finished(r, "5", noAnswer(), 0);
            check(r.admits("a", 0, 0), "a result between them starts the count again");
            finished(r, "6", noAnswer(), 0);
            check(!r.admits("a", 0, 0) && !r.admits("a", 0, 5 * MIN - 1) && r.admits("b", 0, 0),
                "three in a row: this tester rests, others go on");
            check(r.admits("a", 0, 5 * MIN), "after its rest it gets a case to try");
            finished(r, "7", noAnswer(), 5 * MIN);
            check(!r.admits("a", 0, 6 * MIN), "which fails: it rests again");
            JSONObject small = finished(r, "8", seen(true), 11 * MIN);
            check(r.admits("a", 1, 11 * MIN), "which works: it is back");
            check(!small.has("regression") && small.getString("status").equals("pass"), "the texts stay out of memory");
            check(j.size() == 8 && j.read(7, 1).entries.getJSONObject(0).getJSONObject("result").has("regression"),
                "and are in the journal");
        }

        // one event hits all cases that are at the tester
        try (ResultJournal j = ResultJournal.open(dir.resolve("d24.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("d24", RegressionOptions.of(request()), j, 5 * MIN, 0);
            for (int event = 1; event <= 3; event++) {
                int[] sent = new int[24];
                for (int i = 0; i < 24; i++) sent[i] = r.sent("a");
                for (int i = 0; i < 24; i++) r.finished("a", event + "/" + i, sent[i], noAnswer(), event);
                check(r.admits("a", 0, event) == (event < 3), "24 cases lost at once are one fault; after event " + event
                    + (event < 3 ? " it goes on" : " it rests"));
            }
            check(r.results(0, 0, 1).getJSONArray("testers").getJSONObject(0).getInt("faults") == 72, "/results counts them all");
            long rested = 3 + 5 * MIN;
            check(r.admits("a", 2, rested) && !r.admits("a", 3, rested), "after its rest it gets up to three cases at a time");
            int before = r.sent("a"), beside = r.sent("a"), third = r.sent("a");
            r.finished("a", "t1", before, noAnswer(), rested);
            r.finished("a", "t2", beside, noAnswer(), rested + 1);
            check(!r.admits("a", 0, rested + 5 * MIN - 1) && r.admits("a", 0, rested + 5 * MIN), "they fail together: one more rest, from the first of them");
            r.finished("a", "t3", third, seen(true), rested + 2);
            check(r.admits("a", 23, rested + 2), "one of them has a result: it is back with all its places");
            for (int i = 0; i < 2; i++) r.finished("a", "u" + i, r.sent("a"), noAnswer(), rested + 3);
            check(r.admits("a", 0, rested + 3), "and starts to count anew");
        }

        // the Builder's own time for it: regression_tester_rest_seconds
        Path conf = dir.resolve("builder.conf");
        String needed = "cubrid_src_dir=" + dir + "\nshell_tc_dir=" + dir + "\nwork_dir=" + dir + "\n";
        Files.write(conf, needed.getBytes("UTF-8"));
        check(new BuilderConfig(conf.toString()).getRegressionTesterRestSeconds() == 300, "five minutes by default");
        Files.write(conf, (needed + "regression_tester_rest_seconds=10\n").getBytes("UTF-8"));
        long restMs = new BuilderConfig(conf.toString()).getRegressionTesterRestSeconds() * 1000L;
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger log = Logger.getLogger(RegressionRequest.class.getName());
        Handler listener = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        log.addHandler(listener);
        try (ResultJournal j = ResultJournal.open(dir.resolve("e.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("e", RegressionOptions.of(asked), j, restMs, 0);
            for (int i = 0; i < 3; i++) finished(r, "" + i, noAnswer(), 0);
            check(!r.admits("a", 0, 9_999) && r.admits("a", 0, 10_000), "ten seconds of rest");
            check(logged.size() == 1 && logged.get(0).equals("[e] 3 system faults in a row on a; no new case there for 10 s"), "the log says so: " + logged);
        } finally {
            log.removeHandler(listener);
        }
    }

    /** A case that goes to tester a and comes back before the next one goes. */
    private static JSONObject finished(RegressionRequest r, String test, JSONObject result, long now) {
        return r.finished("a", test, r.sent("a"), result, now);
    }

    private static void gives(RegressionRequest r, String node, int cases, boolean pass, long now) {
        for (int i = 0; i < cases; i++) r.finished(node, node + now + "/" + i + pass, r.sent(node), seen(pass), now);
    }

    private static String spoils(RegressionRequest r, String node) throws Exception {
        for (Object t : r.results(0, 0, 1).getJSONArray("testers")) {
            if (node.equals(((JSONObject) t).getString("node"))) return ((JSONObject) t).optString("spoils");
        }
        return "";
    }

    /** A tester where clearly more cases fail than on the others rests as well, and is back when cases pass there. */
    private static void testersThatSpoilCases(Path dir) throws Exception {
        JSONObject alone = request();
        alone.getJSONObject("regression").put("testerMaxTests", 4);
        int[][] numbers = {   // the others' passes and failures, its own, and whether it rests
            {29, 0, 0, 20, 0},      // too few to compare it with
            {30, 0, 0, 20, 1},
            {200, 0, 0, 7, 0},      // too few failures
            {200, 0, 0, 8, 1},
            {100, 100, 0, 40, 0},   // the build is bad everywhere
            {180, 20, 60, 20, 0},   // more than on the others, but not by far
            {198, 2, 92, 8, 0},     // five times as many: that can be chance
            {198, 2, 92, 11, 0},
            {198, 2, 92, 12, 1},    // that not
            {198, 2, 50, 14, 1},
            {99, 1, 123, 15, 0}};   // 15 or more: 1.09 in ten million, exactly 15: 0.93
        for (int[] n : numbers) {
            String what = Arrays.toString(n);
            try (ResultJournal j = ResultJournal.open(dir.resolve("s" + what.replaceAll("[^0-9]+", "-") + ".jsonl").toFile())) {
                RegressionRequest r = new RegressionRequest("s", RegressionOptions.of(request()), j, 5 * MIN, 0);
                gives(r, "b", n[0], true, 0);
                gives(r, "b", n[1], false, 0);
                gives(r, "a", n[2], true, 1);
                gives(r, "a", n[3], false, 1);
                check(r.admits("a", 20, 1) == (n[4] == 0) && spoils(r, "a").isEmpty() == (n[4] == 0), what + ": " + spoils(r, "a"));
            }
        }
        try (ResultJournal j = ResultJournal.open(dir.resolve("s1.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("s1", RegressionOptions.of(request()), j, 5 * MIN, 0);
            gives(r, "a", 8, false, 0);
            check(r.admits("a", 20, 0) && spoils(r, "a").isEmpty(), "nobody to compare it with");
            gives(r, "b", 40, true, 0);
            check(r.admits("a", 20, 0), "looked at when a case fails there");
            int late = r.sent("a");
            gives(r, "a", 1, false, 1);
            check(!r.admits("a", 0, 1) && r.admits("b", 20, 1) && spoils(r, "a").equals("9 of 9 cases failed there, 0 of 40 on the others"), "it rests: " + spoils(r, "a"));
            for (int i = 0; i < 4; i++) r.finished("a", "late" + i, late, seen(true), 2 + i);
            check(!r.admits("a", 0, 5 * MIN), "cases that were there before say nothing");
            long t = 1 + 5 * MIN;
            check(r.admits("a", 2, t) && !r.admits("a", 3, t), "after its rest a few to try");
            gives(r, "a", 2, true, t);
            gives(r, "a", 1, false, t + 1);
            check(!r.admits("a", 0, t + 2) && r.admits("a", 0, t + 1 + 5 * MIN), "one of them fails: it rests again");
            t += 1 + 5 * MIN;
            gives(r, "a", 2, true, t);
            check(!r.admits("a", 3, t) && !spoils(r, "a").isEmpty(), "two that pass are not enough");
            gives(r, "a", 1, true, t);
            check(r.admits("a", 20, t) && spoils(r, "a").isEmpty(), "three are: it is back with all its places");
            gives(r, "a", 3, false, t + 1);
            check(r.admits("a", 20, t + 1), "and counts anew");
            gives(r, "a", 9, false, t + 1);
            check(!r.admits("a", 0, t + 1), "but is no exception");
            // the build breaks what all long cases use, and they go to one tester after the other: some go on at any time
            gives(r, "b", 40, false, t + 2);
            check(r.admits("b", 20, t + 2), "b alone has nobody to be compared with");
        }
        try (ResultJournal j = ResultJournal.open(dir.resolve("s4.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("s4", RegressionOptions.of(request()), j, 5 * MIN, 0);
            gives(r, "b", 40, true, System.currentTimeMillis());
            gives(r, "a", 8, false, System.currentTimeMillis());
            String said = r.results(0, 0, 1).getJSONArray("testers").toString();
            check(said.split("\"restingSeconds\":0").length == 2 && said.matches(".*\"restingSeconds\":(29\\d|300).*"), "/results says that it rests: " + said);
        }
        try (ResultJournal j = ResultJournal.open(dir.resolve("s2.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("s2", RegressionOptions.of(alone), j, 5 * MIN, 0);
            gives(r, "b", 40, true, 0);
            gives(r, "a", 20, false, 0);
            check(r.admits("a", 0, 0) && spoils(r, "a").isEmpty(), "repeats alone are few and fail often: no comparison");
        }
        try (ResultJournal j = ResultJournal.open(dir.resolve("s3.jsonl").toFile())) {
            RegressionRequest r = new RegressionRequest("s3", RegressionOptions.of(request()), j, 5 * MIN, 0);
            gives(r, "b", 40, true, 0);
            gives(r, "a", 9, false, 0);
            gives(r, "c", 9, false, 0);
            check(!r.admits("a", 0, 0) && !r.admits("c", 0, 0) && spoils(r, "c").equals("8 of 8 cases failed there, 0 of 40 on the others"),
                "one that rests is no measure for the next: " + spoils(r, "c"));
        }
    }

    private static void resultsOfEveryState(Path dir) throws Exception {
        Path home = dir.resolve("states");
        JSONObject ended = new JSONObject().put("status", "removed").put("message", "by someone");
        RegressionRequests.Host host = new RegressionRequests.Host() {
            @Override
            public void cancel(String requestId, String why) {
            }

            @Override
            public JSONObject endedRequest(String requestId) {
                return "gone".equals(requestId) ? ended : null;
            }
        };
        RegressionRequests all = new RegressionRequests(home.toFile(), 5 * MIN, host);
        check(all.accept("other", new JSONObject()) == null && all.get("other") == null, "other requests are not held");
        RegressionRequest r = all.accept("r1", request());
        check(ask(all, "r1", 0).getString("state").equals("queued"), "queued");
        r.started();
        finished(r, "t1", seen(true), 1);
        JSONObject answer = ask(all, "r1", 0);
        check(answer.getString("state").equals("running") && answer.getJSONArray("entries").length() == 1
            && answer.getInt("next") == 1 && answer.getJSONArray("testers").getJSONObject(0).getInt("results") == 1, "running");
        check(!answer.has("waiting"), "how many cases wait is not known before they are ready to go: " + answer);
        RegressionRequests afterRestart = new RegressionRequests(home.toFile(), 5 * MIN, host);
        answer = ask(afterRestart, "r1", 0);
        check(answer.getString("state").equals("interrupted") && answer.getJSONArray("entries").length() == 1,
            "a Builder that does not hold it any more: interrupted, results readable");
        r.stopping("interrupted", "restart");
        check(ask(all, "r1", 1).getString("state").equals("running"), "being stopped is not the end yet");
        all.ended("r1", "done", null);
        answer = ask(all, "r1", 1);
        check(all.get("r1") == null && answer.getString("state").equals("interrupted")
            && answer.getString("message").equals("restart"), "it ends as the stop said");
        check(ask(all, "gone", 0).getString("state").equals("removed"), "removed before it had a journal");
        check(ask(all, "never", 0).getString("state").equals("not_found"), "unknown");
        boolean refused = false;
        try {
            ask(all, "../x", 0);
        } catch (IllegalArgumentException e) {
            refused = true;
        }
        check(refused, "an id that is a path is refused");
    }

    /** A request whose answer got lost comes again under its key: it is the first one, whoever asks and whenever. */
    private static void keysAreTakenOnce(Path dir) throws Exception {
        Path home = dir.resolve("keys");
        RegressionRequests all = new RegressionRequests(home.toFile(), 5 * MIN, null);
        JSONObject first = keyed("run-1", "s1");
        check(known(all, first) == null && all.take("req_1", first) == null && all.get("req_1") != null, "a new key");
        check("req_1".equals(known(all, first)) && "req_1".equals(all.take("req_2", first)) && all.get("req_2") == null, "the key again: the first request");
        check(all.take("req_3", keyed("run-1", "s2")) == null && all.take("req_4", keyed("run-2", "s1")) == null,
            "another key, or another run: a request of its own");
        check(all.take("req_5", keyed("run-1", "")) == null && all.get("req_5") != null && known(all, keyed("run-1", "")) == null,
            "without a key nothing is remembered");
        RegressionRequests afterRestart = new RegressionRequests(home.toFile(), 5 * MIN, null);
        check("req_1".equals(known(afterRestart, first)) && "req_4".equals(afterRestart.take("req_6", keyed("run-2", "s1"))), "a restarted Builder knows them");
        File key = home.resolve("keys/run-1~s1").toFile();
        check(key.isFile() && key.setLastModified(System.currentTimeMillis() - 15 * 24 * 60 * MIN), "age one");
        afterRestart.tidy(System.currentTimeMillis());
        check(!key.exists() && home.resolve("keys/run-1~s2").toFile().isFile(), "deleted after two weeks");
        for (String bad : new String[] {"../x", "a~b", "a b"}) {
            boolean refused = false;
            try {
                keyed("run-1", bad);
            } catch (IllegalArgumentException e) {
                refused = true;
            }
            check(refused, "a key that is no id is refused: " + bad);
        }
        // two at the same moment: one wins, both get its id
        for (int round = 0; round < 20; round++) {
            JSONObject o = keyed("run-3", "r" + round);
            java.util.Set<String> ids = java.util.concurrent.ConcurrentHashMap.newKeySet();
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            Thread[] threads = new Thread[6];
            for (int t = 0; t < threads.length; t++) {
                String id = "req_" + round + "_" + t;
                threads[t] = new Thread(() -> {
                    try {
                        go.await();
                        String before = all.take(id, o);
                        ids.add(before == null ? id : before);
                    } catch (Exception e) {
                        ids.add(e.toString());
                    }
                });
                threads[t].start();
            }
            go.countDown();
            for (Thread t : threads) t.join();
            if (ids.size() != 1) check(false, "claims at the same moment: " + ids);
        }
        check(true, "claims at the same moment: one request");

        // a runner that sends its request again finds it as soon as it is known
        for (int round = 0; round < 200; round++) {
            JSONObject r = keyed("run-4", "r" + round);
            String id = "req_4_" + round;
            Thread taker = new Thread(() -> {
                try {
                    all.take(id, r);
                } catch (IOException e) {
                    e.printStackTrace();
                }
            });
            taker.start();
            while (known(all, r) == null) Thread.yield();
            if (all.get(id) == null) check(false, "known, but not to be found, round " + round);
            taker.join();
        }
        // and one whose key cannot be written is not taken
        Path full = Files.createDirectories(dir.resolve("full"));
        Files.write(full.resolve("keys"), new byte[1]);
        RegressionRequests none = new RegressionRequests(full.toFile(), 5 * MIN, null);
        boolean refused = false;
        try {
            none.take("req_9", first);
        } catch (IOException e) {
            refused = true;
        }
        check(refused && none.get("req_9") == null, "no key, no request");
    }

    private static String known(RegressionRequests all, JSONObject request) throws IOException {
        return all.known(RegressionOptions.of(request));
    }

    private static JSONObject keyed(String run, String key) {
        JSONObject r = request();
        r.getJSONObject("regression").put("run", run).put("key", key);
        RegressionOptions.of(r);
        return r;
    }

    private static void leaseCancels(Path dir) throws Exception {
        List<String> cancelled = new CopyOnWriteArrayList<>();
        RegressionRequests all = new RegressionRequests(dir.resolve("lease").toFile(), 5 * MIN, new RegressionRequests.Host() {
            @Override
            public void cancel(String requestId, String why) {
                cancelled.add(requestId);
            }

            @Override
            public JSONObject endedRequest(String requestId) {
                return null;
            }
        });
        JSONObject shortLease = request();
        shortLease.getJSONObject("regression").put("leaseMinutes", 0.02);
        all.accept("left", shortLease);
        RegressionRequest asked = all.accept("asked", request());
        check(!asked.leaseOver(asked.options.leaseMs) || asked.leaseOver(System.currentTimeMillis() + 31 * MIN), "the lease is the request's");
        long until = System.currentTimeMillis() + 20_000;
        while (cancelled.isEmpty() && System.currentTimeMillis() < until) {
            Thread.sleep(100);
        }
        check(cancelled.equals(Collections.singletonList("left")), "a request nobody asks about is cancelled, others not: " + cancelled);
        long now = System.currentTimeMillis();
        check(asked.leaseOver(now + 31 * MIN), "its lease would be over in 31 minutes");
        ask(all, "asked", 0);
        asked.stopping("cancelled", "x");
        check(!asked.leaseOver(now + 31 * MIN), "a request that is being stopped has no lease");
    }

    private static void oldJournalsArePacked(Path dir) throws Exception {
        Path home = dir.resolve("old");
        RegressionRequests all = new RegressionRequests(home.toFile(), 5 * MIN, new RegressionRequests.Host() {
            @Override
            public void cancel(String requestId, String why) {
            }

            @Override
            public JSONObject endedRequest(String requestId) {
                return null;
            }
        });
        for (String id : new String[] {"four-days", "fresh"}) {
            all.accept(id, request()).journal().append(entry("a result"));
            all.ended(id, "done", null);
        }
        all.accept("running", request());
        File plain = home.resolve("four-days.jsonl").toFile();
        File packed = home.resolve("four-days.jsonl.gz").toFile();
        long old = System.currentTimeMillis() - 4 * 24 * 60 * MIN;
        check(plain.setLastModified(old) && home.resolve("running.jsonl").toFile().setLastModified(old), "age two");
        all.tidy(System.currentTimeMillis());
        check(!plain.exists() && packed.isFile() && home.resolve("fresh.jsonl").toFile().isFile() && home.resolve("running.jsonl").toFile().isFile(),
            "old journals are compressed");
        for (int round = 0; round < 2; round++) {
            JSONObject page = ask(all, "four-days", 0);
            check(page.getString("state").equals("done") && page.getJSONArray("entries").length() == 2
                && page.getJSONArray("entries").getJSONObject(0).getString("test").equals("a result"), "and still answer: " + page);
        }
        check(plain.isFile() && !packed.exists() && plain.setLastModified(old), "unpacked again");
        all.tidy(System.currentTimeMillis());
        check(packed.isFile() && !plain.exists(), "until the next time");
        check(packed.setLastModified(System.currentTimeMillis() - 15 * 24 * 60 * MIN), "age it more");
        all.tidy(System.currentTimeMillis());
        check(!packed.exists() && ask(all, "four-days", 0).getString("state").equals("not_found"), "and deleted after two weeks");

        // what cannot be packed or unpacked to the end leaves nothing half done
        plain = home.resolve("fresh.jsonl").toFile();
        packed = home.resolve("fresh.jsonl.gz").toFile();
        File part = home.resolve("fresh.jsonl.part").toFile();
        Files.createDirectories(packed.toPath().resolve("in the way"));
        check(plain.setLastModified(old), "age the last one");
        all.tidy(System.currentTimeMillis());
        check(plain.isFile() && !part.exists(), "not packed");
        Files.delete(packed.toPath().resolve("in the way"));
        Files.delete(packed.toPath());
        all.tidy(System.currentTimeMillis());
        byte[] whole = Files.readAllBytes(packed.toPath());
        Files.write(packed.toPath(), java.util.Arrays.copyOf(whole, whole.length - 12));
        String failed = null;
        try {
            ask(all, "fresh", 0);
        } catch (java.io.IOException e) {
            failed = e.toString();
        }
        check(failed != null && packed.isFile() && !plain.exists() && !part.exists(), "not unpacked: " + failed);
    }

    // ------------------------------------------------------------------

    private static JSONObject ask(RegressionRequests all, String id, int after) throws Exception {
        Map<String, String> params = new HashMap<>();
        params.put("taskId", id);
        params.put("after", String.valueOf(after));
        return all.results(params);
    }

    private static JSONObject entry(String test) {
        return new JSONObject().put("test", test);
    }

    private static JSONObject noAnswer() {
        return new JSONObject().put("status", "error");
    }

    private static JSONObject unhealthy() {
        return seen(true).put("regression", new JSONObject().put("fault", "disk full"));
    }

    private static JSONObject seen(boolean pass) {
        return new JSONObject().put("status", pass ? "pass" : "fail").put("regression", new JSONObject().put("result", "x"));
    }

    private static long ms(long since) {
        return (System.nanoTime() - since) / 1_000_000;
    }

    private static List<File> deep(File dir) {
        List<File> all = new java.util.ArrayList<>();
        File[] files = dir.listFiles();
        for (File f : files == null ? new File[0] : files) {
            all.addAll(deep(f));
        }
        all.add(dir);
        return all;
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        passed++;
        System.out.println("  ok: " + what);
    }
}
