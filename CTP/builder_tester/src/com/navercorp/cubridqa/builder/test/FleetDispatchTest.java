package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderTask;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.regression.CaseProfile;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.ResultJournal;
import com.navercorp.cubridqa.builder.scheduler.ClusterScheduler;
import com.navercorp.cubridqa.builder.scheduler.NodeDirectory;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetCase;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.TestResult;
import com.navercorp.cubridqa.builder.tester.stats.TestExecutionMetrics;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/** regression_scheduling=fleet from end to end in the Builder: its own dispatch, with testers that take cases, refuse them, and tell what they took. */
public class FleetDispatchTest {
    private static int checks;
    private static Path dir, profile;
    private static Config config;
    private static int requests;
    /** "tester:case" in the order in which the cases started. */
    private static final List<String> STARTED = Collections.synchronizedList(new ArrayList<>());

    public static void main(String[] args) throws Exception {
        dir = QahomeRunnerTest.scratch("fleet_dispatch").toPath();
        profile = dir.resolve("profile.json.gz");
        config = config("regression_scheduling=fleet\nregression_profile_file=" + profile + "\n");
        Tester fast = new Tester(1, "Fast CPU, 8 CPUs, 16 GB", 1), slow = new Tester(2, "Slow CPU, 8 CPUs, 16 GB", 3), twin = new Tester(3, "Fast CPU, 8 CPUs, 16 GB", 1);
        try {
            longestFirst(fast);
            refuses(fast, twin);
            goesWhereItIsFast(fast, slow);
            repeats(fast);
            failures(fast);
            illTester(fast, twin);
            olderTester(fast);
            switchedOff(fast);
            exactAccounting(fast);
        } finally {
            fast.server.stop(0);
            slow.server.stop(0);
            twin.server.stop(0);
            SafeIo.deleteDirectory(dir.toFile());
        }
        System.out.println("FleetDispatchTest: " + checks + " checks passed");
        System.exit(0);
    }

    /** The first run has the runner's times; the second one those of the first. */
    private static void longestFirst(Tester fast) throws Exception {
        fast.places = 1;
        JSONObject times = new JSONObject().put(name(10), 1000).put(name(20), 5000).put(name(30), 3000).put(name(40), 2000);
        send(config, new JSONObject().put("caseMs", times), new int[] {10, 20, 30, 40}, fast);
        check(started().equals("1:20 1:30 1:40 1:10"), "nothing known: by the runner's times: " + started());
        FleetCase c = new CaseProfile(profile).view("debug", t -> 0).on(fast.kind, name(30));
        check(c.known && c.seconds == 30 && c.cpuSeconds == 15 && c.meanMb == 300 && c.peakMb == 500, "what the tester told is in the profile's file: " + c.seconds + " " + c.cpuSeconds + " " + c.meanMb + " " + c.peakMb);
        send(config, new JSONObject().put("caseMs", times), new int[] {10, 20, 30, 40}, fast);
        check(started().equals("1:40 1:30 1:20 1:10"), "then by what the cases took: " + started());
        check(fast.last.getJSONObject("regression").getLong("startWithinMs") == 2000, "the tester starts a case at once or refuses it");
    }

    private static void refuses(Tester fast, Tester twin) throws Exception {
        fast.places = 2;
        twin.places = 2;
        twin.refuses = 1000;
        fast.holdMs = 200;
        ResultJournal.Page all = send(config, new JSONObject(), new int[] {11, 12, 13, 14, 15, 16}, fast, twin);
        check(!started().contains("3:") && twin.refused.get() >= 1 && twin.refused.get() <= 3, "a tester that refuses gets none, and is not asked all the time: " + twin.refused.get());
        check(new TreeSet<>(names(all)).size() == 6 && all.entries.length() == 6, "the others are done elsewhere, each one once: " + names(all));
        for (int i = 0; i < all.entries.length(); i++) check(!all.entries.getJSONObject(i).toString().contains("noRoom"), "a refusal is no result");
        twin.refuses = 1;
        twin.refused.set(0);
        fast.away = true;
        send(config, new JSONObject(), new int[] {11, 12}, fast, twin);
        check(twin.refused.get() == 1 && STARTED.size() == 2, "it refuses once: it is asked again when it has ended another one, or after a while: " + started());
        fast.away = false;
        fast.holdMs = 0;
        twin.refuses = 0;
    }

    private static void goesWhereItIsFast(Tester fast, Tester slow) throws Exception {
        CaseProfile p = ClusterScheduler.get(config).profile();
        for (int i = 1; i <= 120; i++) {
            p.ran("debug", name(1000 + i), fast.kind, true, 30_000, 90, 300, 500, 1);
            p.ran("debug", name(1000 + i), slow.kind, true, 90_000, 90, 300, 500, 1);
        }
        p.ran("debug", name(1200), fast.kind, true, 600_000, 90, 300, 500, 1);
        fast.places = 1;
        slow.places = 1;
        fast.holdMs = 100;
        slow.holdMs = 300;
        int[] cases = new int[31];
        for (int i = 0; i < 30; i++) cases[i] = 1001 + i;
        cases[30] = 1200;
        send(config, new JSONObject(), cases, slow, fast);
        fast.holdMs = 0;
        slow.holdMs = 0;
        check(STARTED.contains("1:1200") && STARTED.get(0).equals("1:1200") || STARTED.get(1).equals("1:1200"), "the longest case goes to the fast tester, though the slow one has only half the cases on it: " + started());
        check(started().contains("2:"), "the slow one works too: " + started());
        check(!STARTED.get(STARTED.size() - 1).startsWith("2:"), "but gets nothing at the end: " + started());
    }

    /** A repeat alone has the tester nearly to itself: its time is not the suite's. */
    private static void repeats(Tester fast) throws Exception {
        send(config, new JSONObject().put("alone", true).put("maxPerTester", 1).put("testerMaxTests", 4), new int[] {77}, fast);
        check(started().equals("1:77") && !ClusterScheduler.get(config).profile().has("debug", name(77), fast.kind), "a repeat runs, and is not in the profile");
        send(config, new JSONObject(), new int[] {77}, fast);
        check(ClusterScheduler.get(config).profile().has("debug", name(77), fast.kind), "a case of the suite is");
    }

    /** Every case fails on one of two equal testers: it gets its share until that is clear, and the other one does the rest. */
    private static void illTester(Tester fast, Tester twin) throws Exception {
        int[] cases = new int[120];
        for (int i = 0; i < cases.length; i++) cases[i] = 1 + i;
        fast.places = twin.places = 2;
        fast.holdMs = twin.holdMs = 40;
        twin.verdict = "fail";
        ResultJournal.Page all = send(config, new JSONObject(), cases, fast, twin);
        int ill = 0;
        for (String s : started().split("[^0-9:]+")) if (s.startsWith("3:")) ill++;
        check(new TreeSet<>(names(all)).size() == 120 && all.entries.length() == 120, "ill tester: every case has one result: " + all.entries.length());
        check(ill >= 8 && ill <= 45, "ill tester: it had " + ill + " of 120");
        twin.verdict = "pass";
        fast.holdMs = twin.holdMs = 0;
        fast.places = twin.places = 1;
    }

    private static void failures(Tester fast) throws Exception {
        CaseProfile p = ClusterScheduler.get(config).profile();
        fast.verdict = "fail";
        send(config, new JSONObject(), new int[] {78, 77}, fast);
        check(p.has("debug", name(78), fast.kind), "a failed run is better than nothing");
        double before = p.view("debug", t -> 0).on(fast.kind, name(77)).seconds;
        fast.factor = 10;
        send(config, new JSONObject(), new int[] {77}, fast);
        fast.factor = 1;
        fast.verdict = "pass";
        check(p.view("debug", t -> 0).on(fast.kind, name(77)).seconds == before, "but it does not change what a passed one said");
    }

    private static void olderTester(Tester fast) throws Exception {
        fast.old = true;
        ResultJournal.Page all = send(config, new JSONObject(), new int[] {21, 22}, fast);
        check(all.entries.length() == 2, "a tester that says neither its kind nor what cases used runs them too");
        check(!ClusterScheduler.get(config).profile().has("debug", name(21), ""), "and nothing is learnt");
        fast.old = false;
    }

    /** The other scheduler's books get no credit for a case that they never had: a tester would look emptier than it is. */
    private static void exactAccounting(Tester fast) throws Exception {
        Field f = NodeDirectory.class.getDeclaredField("recentCompletions");
        f.setAccessible(true);
        for (Config c : new Config[] {config, config("")}) {
            NodeDirectory all = ClusterScheduler.get(c).directory();
            ((Map<?, ?>) f.get(all)).clear();
            boolean before = all.isExactAccounting();
            all.setExactAccounting(true);
            send(c, new JSONObject(), new int[] {41, 42}, fast);
            all.setExactAccounting(before);
            check(((Map<?, ?>) f.get(all)).isEmpty() == (c == config), "ended cases in the other scheduler's books: " + ((Map<?, ?>) f.get(all)).size());
        }
    }

    private static void switchedOff(Tester fast) throws Exception {
        Config off = config("");
        send(off, new JSONObject(), new int[] {31, 32}, fast);
        check(STARTED.size() == 2 && !fast.last.getJSONObject("regression").has("startWithinMs"), "without the setting a tester lets a case wait, as ever");
        check(ClusterScheduler.get(off).profile().has("debug", name(31), fast.kind), "what cases take is learnt all the same, for the day it is switched on");
    }

    // ------------------------------------------------------------------

    private static Config config(String more) throws Exception {
        Path conf = dir.resolve("builder" + more.length() + ".conf");
        Files.write(conf, ("cubrid_src_dir=" + dir + "\nshell_tc_dir=" + dir + "\nwork_dir=" + dir + "\nscheduling_node_poll_interval_seconds=1\n" + more).getBytes(StandardCharsets.UTF_8));
        return new Config(conf.toString());
    }

    private static String name(int number) {
        return "shell/_t/c" + number + "/cases/c" + number + ".sh";
    }

    private static int number(String name) {
        return Integer.parseInt(name.replaceAll(".*/c(\\d+)\\.sh", "$1"));
    }

    private static String started() {
        return String.join(" ", STARTED);
    }

    private static List<String> names(ResultJournal.Page page) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < page.entries.length(); i++) names.add(page.entries.getJSONObject(i).getString("test"));
        return names;
    }

    /** Sends cases to the testers and waits for the end; what the journal has then. */
    private static ResultJournal.Page send(Config config, JSONObject options, int[] cases, Tester... to) throws Exception {
        STARTED.clear();
        String id = "req_" + ++requests, url = "http://store/CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64-debug.tar.gz";
        JSONObject request = new JSONObject().put("requestId", id).put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d"))
            .put("runMode", "fixed-runs").put("minRuns", 1).put("maxRuns", 1)
            .put("regression", new JSONObject(options, options.keySet().toArray(new String[0])).put("run", "r").put("key", id).put("packageUrl", url));
        JSONArray tests = new JSONArray();
        for (int c : cases) tests.put(name(c));
        List<String> nodes = new ArrayList<>();
        Map<String, Integer> places = new LinkedHashMap<>();
        for (Tester t : to) {
            nodes.add(t.node);
            places.put(t.node, 20);
        }
        BuilderTask task = new BuilderTask(id, request, config, null);
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        Field taskLogger = BuilderTask.class.getDeclaredField("taskLogger");
        taskLogger.setAccessible(true);
        taskLogger.set(task, log);
        ClusterScheduler shared = ClusterScheduler.get(config);
        shared.arbiter().register(id, 1.0);
        try (ResultJournal journal = ResultJournal.open(dir.resolve(id + ".jsonl").toFile())) {
            Method set = BuilderTask.class.getDeclaredMethod("setRegression", RegressionRequest.class);
            set.setAccessible(true);
            set.invoke(task, new RegressionRequest(id, RegressionOptions.of(request), journal, 300_000, System.currentTimeMillis()));
            Method distribute = BuilderTask.class.getDeclaredMethod("distributeTestsWithSmartScheduling", Map.class, JSONArray.class, List.class,
                String.class, String.class, Map.class, Map.class, java.util.Set.class);
            distribute.setAccessible(true);
            distribute.invoke(task, Collections.singletonMap("11.5.0.3390-d0cfb4d", url), tests, nodes, "debug", null, places, places, new HashSet<String>());
            check(journal.size() == cases.length, "every case has its result once: " + journal.size() + " of " + cases.length);
            return journal.read(0, 1 << 24);
        } finally {
            shared.arbiter().unregister(id);
        }
    }

    private static final class Tester {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String node = "127.0.0.1:" + server.getAddress().getPort();
        final String kind;
        final AtomicInteger refused = new AtomicInteger();
        volatile int places = 1, refuses;
        volatile long holdMs;
        volatile boolean away, old;
        volatile double factor;
        volatile String verdict = "pass";
        volatile JSONObject last;

        /** Case N takes N seconds here, times factor, as it says. */
        Tester(int number, String kind, double factor) throws IOException {
            this.kind = kind;
            this.factor = factor;
            JSONObject big = new JSONObject().put("cpu_millicores", 8_000).put("mem_bytes", 16L << 30).put("io_read_bytes_per_sec", 1L << 34).put("io_write_bytes_per_sec", 1L << 34);
            JSONObject none = new JSONObject().put("cpu_millicores", 0).put("mem_bytes", 0);
            server.createContext("/health", ex -> answer(ex, 200, new JSONObject().put("status", away ? "gone" : "healthy").put("concurrency", new JSONObject().put("max", places))
                .put("capacity", big).put("utilization_reserved", none).put("flags", new JSONObject()).put("host", old ? new JSONObject() : new JSONObject().put("kind", kind).put("cpus", 8))));
            server.createContext("/score", ex -> answer(ex, 200, new JSONObject().put("predictions", new JSONObject())));
            server.createContext("/test", ex -> {
                JSONObject request = new JSONObject(text(ex));
                last = request;
                int c = number(request.getString("testPath"));
                if (refuses > 0) {
                    refuses--;
                    refused.incrementAndGet();
                    answer(ex, 409, new JSONObject().put("status", "rejected").put("error", "No capacity").put("noRoom", "the disk is busy"));
                    return;
                }
                STARTED.add(number + ":" + c);
                try {
                    Thread.sleep(holdMs);
                } catch (InterruptedException e) {
                    return;
                }
                TestResult.Builder r = TestResult.builder().testName(name(c)).status(verdict)
                    .regression(new JSONObject().put("caseRan", true).put("fault", "").put("result", "x-1 : OK"));
                if (!old) r.executionMetrics(TestExecutionMetrics.builder().durationMs((long) (c * 1000 * this.factor)).cpuPctMean(50).memMbMean(300).memMbPeak(500).build());
                answer(ex, 200, TestOrchestrator.convertToJSONObject(r.build()));
            });
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "tester " + number);
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        private static String text(HttpExchange ex) throws IOException {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            InputStream in = ex.getRequestBody();
            for (int n; (n = in.read(b)) > 0; ) all.write(b, 0, n);
            return new String(all.toByteArray(), StandardCharsets.UTF_8);
        }

        private static void answer(HttpExchange ex, int code, JSONObject what) throws IOException {
            text(ex);
            byte[] b = what.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
