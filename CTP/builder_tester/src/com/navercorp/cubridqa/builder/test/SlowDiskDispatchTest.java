package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderTask;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.ResultJournal;
import com.navercorp.cubridqa.builder.scheduler.ClusterScheduler;
import com.navercorp.cubridqa.builder.scheduler.SlotArbiter;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Which tester gets the cases of a regression request while a disk is slow: the Builder's own dispatch, with testers that only say what theirs is like. */
public class SlowDiskDispatchTest {
    private static int checks;
    private static final StringBuffer LOG = new StringBuffer();
    /** The testers' numbers in the order in which the cases came, the cases there now, and the most there ever were. */
    private static final StringBuffer came = new StringBuffer();
    private static final AtomicInteger now = new AtomicInteger();
    private static final AtomicInteger most = new AtomicInteger();
    /** What a case does before it is over. */
    private static volatile Runnable run = () -> { };
    private static Path dir;
    private static Config config;
    private static int requests;

    public static void main(String[] args) throws Exception {
        dir = QahomeRunnerTest.scratch("slow_disk_dispatch").toPath();
        Path conf = dir.resolve("builder.conf");
        Files.write(conf, ("cubrid_src_dir=" + dir + "\nshell_tc_dir=" + dir + "\nwork_dir=" + dir + "\nscheduling_node_poll_interval_seconds=1\n")
            .getBytes(StandardCharsets.UTF_8));
        config = new Config(conf.toString());
        Tester one = new Tester(1);
        Tester two = new Tester(2);
        try {
            alone(one, two);
            suite(one, two);
            oneTester(one);
        } finally {
            one.server.stop(0);
            two.server.stop(0);
            SafeIo.deleteDirectory(dir.toFile());
        }
        System.out.println("SlowDiskDispatchTest: " + checks + " checks passed");
        System.exit(0);
    }

    private static void alone(Tester one, Tester two) throws Exception {
        JSONObject alone = new JSONObject().put("maxPerTester", 1).put("testerMaxTests", 4);
        one.slow = 1;
        check(send(alone, 5, one, two).equals("22222"), "a tester with a slow disk gets no case alone while a quick one takes them: " + came);

        // the second one's disk turns slow under its second case, and the first one's quick: that case ends when the Builder has seen it
        run = () -> {
            if (!came.toString().equals("22")) return;
            one.slow = 0;
            two.slow = 1;
            int seen = one.looks.get() + 2;
            until(() -> one.looks.get() >= seen);
        };
        check(send(alone, 6, one, two).equals("221111"), "the disks change places: the rest of the request goes to the one that is quick now: " + came);

        one.slow = 2;
        run = () -> { };
        check(send(alone, 4, one, two).equals("2222"), "slow for long, and so it would run them at once: they go where they wait for the disk: " + came);

        two.slow = 0;
        SlotArbiter arbiter = ClusterScheduler.get(config).arbiter();
        SlotArbiter.Lease[] others = {arbiter.acquire("other", two.node, false, null), arbiter.acquire("other", two.node, false, null)};
        int then = two.looks.get() + 3;
        new Thread(() -> {
            until(() -> two.looks.get() >= then);
            for (SlotArbiter.Lease l : others) l.release();
        }).start();
        check(send(alone, 3, one, two).equals("222"), "somebody else's tests fill the quick one: they wait for its first free place: " + came);
        two.full = true;
        new Thread(() -> {
            until(() -> came.length() == 3);
            two.full = false;
        }).start();
        check(send(alone, 3, one, two).equals("111"), "a quick one that takes no tests, for its disk is full, keeps them from nobody: " + came);
        two.full = false;
        two.slow = 1;
        one.slow = 1;
        run = () -> until(() -> came.length() == 2);
        String both = send(alone, 2, one, two);
        check(both.contains("1") && both.contains("2") && most.get() == 2, "both slow: that is better than none, and each has one: " + came);
        two.slow = -1;
        run = () -> { };
        check(send(alone, 3, one, two).equals("222"), "a tester that says nothing of its disk counts as a quick one: " + came);
    }

    private static void suite(Tester one, Tester two) throws Exception {
        two.slow = 0;
        JSONObject suite = new JSONObject();
        run = () -> until(() -> came.length() == 2);
        check(send(suite, 2, one, two).equals("22") && most.get() == 2, "the suite: first the places at quick disks: " + came);
        run = () -> until(() -> came.length() == 4);
        String all = send(suite, 4, one, two);
        check(most.get() == 4 && all.replace("1", "").length() == 2, "but a slow disk takes no place away: four at once, two at each: " + came);
        run = () -> { };
        check(send(suite.put("quickDiskFirst", true), 6, one, two).equals("222222") && most.get() <= 2,
            "cases that a slow disk has spoiled before wait for a place at a quick one: " + came);
    }

    /** With one tester a slow disk changes nothing in the Builder: it gets every case, and the log has the scores of ever. */
    private static void oneTester(Tester one) throws Exception {
        one.slow = 2;
        for (JSONObject o : new JSONObject[] {new JSONObject(), new JSONObject().put("quickDiskFirst", true)}) {
            LOG.setLength(0);
            check(send(o, 3, one).equals("111"), "one tester, and its disk is slow: it gets them all");
            check(LOG.toString().split("score=\\d{1,3}\\.").length == 4, "with a score as before:\n" + LOG);
        }
    }

    /** Sends cases with these options to the testers and waits for the end; the testers' numbers in the order in which the cases came. */
    private static String send(JSONObject options, int cases, Tester... to) throws Exception {
        came.setLength(0);
        most.set(0);
        String id = "req_" + ++requests;
        String url = "http://store/CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64-debug.tar.gz";
        JSONObject request = new JSONObject().put("requestId", id).put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d"))
            .put("runMode", "fixed-runs").put("minRuns", 1).put("maxRuns", 1)
            .put("regression", new JSONObject(options, options.keySet().toArray(new String[0])).put("run", "r").put("key", id).put("packageUrl", url));
        JSONArray tests = new JSONArray();
        for (int i = 1; i <= cases; i++) tests.put("shell/_t/c" + i + "/cases/c" + i + ".sh");
        List<String> nodes = new ArrayList<>();
        Map<String, Integer> places = new LinkedHashMap<>();
        for (Tester t : to) {
            nodes.add(t.node);
            places.put(t.node, 2);
        }
        BuilderTask task = new BuilderTask(id, request, config, null);
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override
            public void publish(LogRecord r) {
                if (r.getMessage().contains("Assignment ")) LOG.append(r.getMessage()).append('\n');
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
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
            check(journal.size() == cases, "every case has its result: " + journal.size() + " of " + cases);
        } finally {
            shared.arbiter().unregister(id);
        }
        return came.toString();
    }

    private static final class Tester {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String node = "127.0.0.1:" + server.getAddress().getPort();
        final AtomicInteger looks = new AtomicInteger();
        /** What /health says of its disk, 0: quick; 1: too slow for a case alone, which waits; 2: for so long that it does not; -1: nothing. */
        volatile int slow;
        volatile boolean full;

        Tester(int number) throws IOException {
            JSONObject big = new JSONObject().put("cpu_millicores", 64_000).put("mem_bytes", 1L << 38).put("io_read_bytes_per_sec", 1L << 34)
                .put("io_write_bytes_per_sec", 1L << 34);
            JSONObject none = new JSONObject().put("cpu_millicores", 0).put("mem_bytes", 0);
            server.createContext("/health", ex -> {
                answer(ex, new JSONObject().put("status", "healthy").put("concurrency", new JSONObject().put("max", 2)).put("capacity", big)
                    .put("utilization_reserved", none).put("flags", new JSONObject().put("disk_pressure", full))
                    .put("regression", new JSONObject().put("disk", slow < 0 ? null : new JSONObject().put("slowForAlone", slow > 0).put("holdsAlone", slow == 1))));
                looks.incrementAndGet();
            });
            server.createContext("/score", ex -> answer(ex, new JSONObject().put("predictions", new JSONObject())));
            server.createContext("/test", ex -> {
                came.append(number);
                most.accumulateAndGet(now.incrementAndGet(), Math::max);
                run.run();
                now.decrementAndGet();
                answer(ex, new JSONObject().put("status", "pass").put("regression", new JSONObject().put("caseRan", true).put("fault", "").put("result", "x-1 : OK")));
            });
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "tester " + number);
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        private static void answer(HttpExchange ex, JSONObject what) throws IOException {
            for (java.io.InputStream in = ex.getRequestBody(); in.read() >= 0; ) {
                // the case's request, to its end
            }
            byte[] b = what.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        }
    }

    /** Waits for it, at most 20 seconds: a wrong Builder makes a check fail, not the test hang. */
    private static void until(java.util.function.BooleanSupplier what) {
        long end = System.nanoTime() + 20_000_000_000L;
        while (!what.getAsBoolean() && System.nanoTime() < end) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
