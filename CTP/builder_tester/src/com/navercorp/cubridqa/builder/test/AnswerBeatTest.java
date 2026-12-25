package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderTask;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.ResultJournal;
import com.navercorp.cubridqa.builder.regression.TesterWatch;
import com.navercorp.cubridqa.builder.tester.AnswerBeat;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * The connection of a case that takes long: the tester's signs of life (tester.AnswerBeat), and a connection that dies although
 * the tester lives. The Builder's own code sends the cases, a stand-in answers them.
 */
public class AnswerBeatTest {
    private static final Logger LOG = Logger.getAnonymousLogger();
    private static final Map<String, Integer> asked = new ConcurrentHashMap<>();
    private static final String TEXT = "case-1 : OK  \uac80\uc99d";

    public static void main(String[] args) throws Exception {
        LOG.setUseParentHandlers(false);
        HttpServer tester = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String node = "127.0.0.1:" + tester.getAddress().getPort();
        JSONObject none = new JSONObject().put("cpu_millicores", 0L).put("mem_bytes", 0L).put("io_read_bytes_per_sec", 0L)
            .put("io_write_bytes_per_sec", 0L).put("iops", 0L).put("net_bytes_per_sec", 0L);
        JSONObject all = new JSONObject().put("cpu_millicores", 16_000L).put("mem_bytes", 32L << 30).put("io_read_bytes_per_sec", 500L << 20)
            .put("io_write_bytes_per_sec", 500L << 20).put("iops", 20_000L).put("net_bytes_per_sec", 125L << 20);
        page(tester, "/health", new JSONObject().put("nodeId", node).put("ts", java.time.Instant.now().toString()).put("status", "healthy")
            .put("executionMode", "docker").put("concurrency", new JSONObject().put("max", 8).put("maxWhileHeavy", 8).put("maxAfterHeavy", 8)
                .put("activeLimit", 8).put("running", 0).put("queued", 0)).put("capacity", all).put("utilization_reserved", none));
        page(tester, "/score", new JSONObject().put("predictions", new JSONObject()));
        page(tester, "/alive", new JSONObject().put("startedAt", "09:00"));
        tester.createContext("/test", AnswerBeatTest::test);
        tester.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "tester");
            t.setDaemon(true);
            return t;
        }));
        tester.start();
        Path tmp = Files.createTempDirectory("answer_beat");
        try {
            Map<String, JSONObject> r = run(tmp, node, 1, "quick", "long", "busy_now", "busy_later", "breaks", "deaf", "old");
            check(asked.get("quick") == 1, "the Builder asks for a sign of life every second: " + asked);
            good(r, "quick", "an answer within a second");
            good(r, "long", "an answer after 3.5 s, with blanks before it");
            good(r, "old", "a tester that sends no signs of life has all the time it wants (14 s here)");
            JSONObject now = r.get("busy_now"), later = r.get("busy_later");
            now.remove("test");
            later.remove("test");
            check(now.similar(later) && "rejected".equals(now.optString("status")), "a refusal is the same with and without blanks before it: " + now + " " + later);
            check(RegressionRequest.isFault(r.get("breaks")), "a tester that ends after signs of life has not answered: " + r.get("breaks"));
            check(RegressionRequest.isFault(r.get("deaf")) && r.get("deaf").toString().contains("the connection of the case is dead: no sign of life on it for 1"),
                "the tester lives, but nothing comes any more: a system fault: " + r.get("deaf"));
            asked.clear();
            r = run(tmp, node, 0, "quick", "long");
            check(asked.get("quick") == 0, "0: the Builder asks for none: " + asked);
            good(r, "quick", "quick");
            good(r, "long", "and gets the answer all the same");
        } finally {
            tester.stop(0);
            SafeIo.deleteDirectory(tmp.toFile());
        }
        System.out.println("AnswerBeatTest passed");
        System.exit(0);
    }

    private static void good(Map<String, JSONObject> r, String name, String what) {
        JSONObject x = r.get(name);
        check("pass".equals(x.optString("status")) && !RegressionRequest.isFault(x) && TEXT.equals(x.getJSONObject("regression").optString("console")), what + ": " + x);
    }

    /** The tester's side, as TestHandler has it. */
    private static void test(HttpExchange ex) throws IOException {
        JSONObject request = new JSONObject(new String(all(ex), StandardCharsets.UTF_8));
        String name = request.getString("testName");
        asked.put(name, request.optInt(AnswerBeat.FIELD, -1));
        AnswerBeat beat = new AnswerBeat(ex, LOG);
        if (!name.equals("old")) beat.start(request.optInt(AnswerBeat.FIELD, 0) * 1000L);
        JSONObject good = new JSONObject().put("status", "pass").put("regression", new JSONObject().put("tester", "t").put("elapseMs", 1).put("console", TEXT));
        JSONObject busy = new JSONObject().put("status", "rejected").put("message", "busy");
        try {
            switch (name) {
                case "quick": beat.answer(200, good); break;
                case "long": Thread.sleep(3500); beat.answer(200, good); break;
                case "old": Thread.sleep(14_000); beat.answer(200, good); break;
                case "busy_now": beat.answer(409, busy); break;
                case "busy_later": Thread.sleep(2500); beat.answer(409, busy); break;
                case "breaks": Thread.sleep(2500); beat.close(); ex.close(); break;
                case "deaf": Thread.sleep(2500); beat.close(); Thread.sleep(60_000); break;
                default: throw new IOException(name);
            }
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private static Map<String, JSONObject> run(Path tmp, String node, int beatSeconds, String... names) throws Exception {
        Path conf = tmp.resolve("builder.conf");
        Files.write(conf, ("cubrid_src_dir=" + tmp + "\nshell_tc_dir=" + tmp + "\nwork_dir=" + tmp + "\ntester_profiles_dir=" + tmp
            + "\nscheduling_order=longest\nscheduling_node_poll_interval_seconds=1\nregression_beat_seconds=" + beatSeconds + "\n").getBytes(StandardCharsets.UTF_8));
        JSONArray cases = new JSONArray();
        for (String n : names) cases.put("shell/" + n + ".sh");
        JSONObject request = new JSONObject().put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d")).put("buildType", "release")
            .put("tests", cases).put("workerIps", new JSONArray().put(node)).put("runMode", "fixed-runs").put("minRuns", 1).put("maxRuns", 1)
            .put("regression", new JSONObject().put("run", "beat").put("packageUrl", "http://store/CUBRID.tar.gz"));
        BuilderTask task = new BuilderTask("beat", request, new Config(conf.toString()), null);
        set(task, "taskLogger", LOG);
        Map<String, JSONObject> out = new HashMap<>();
        try (ResultJournal journal = ResultJournal.open(tmp.resolve(beatSeconds + ".jsonl").toFile());
             TesterWatch watch = new TesterWatch(n -> TesterWatch.startedAt(n, 1000, 1000), 2000, 60_000).start("beat")) {
            set(task, "regression", new RegressionRequest("beat", RegressionOptions.of(request), journal, 0, System.currentTimeMillis()));
            set(task, "testerWatch", watch);
            Method distribute = BuilderTask.class.getDeclaredMethod("distributeTestsWithSmartScheduling", Map.class, JSONArray.class, List.class,
                String.class, String.class, Map.class, Map.class, Set.class);
            distribute.setAccessible(true);
            Map<String, Integer> eight = Collections.singletonMap(node, 8);
            distribute.invoke(task, Collections.singletonMap("d0cfb4d", "http://store/CUBRID.tar.gz"), cases,
                Collections.singletonList(node), "release", "beat", eight, eight, new HashSet<String>());
            for (Object r : journal.read(0, 1 << 20).entries) {
                JSONObject result = ((JSONObject) r).getJSONObject("result");
                String test = result.getString("test");
                out.put(test.substring(test.indexOf('/') + 1, test.length() - 3), result);
            }
        }
        check(out.keySet().equals(new HashSet<>(Arrays.asList(names))), "one result for each case: " + out.keySet());
        return out;
    }

    private static void set(Object o, String field, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, value);
    }

    private static byte[] all(HttpExchange ex) throws IOException {
        ByteArrayOutputStream in = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = ex.getRequestBody().read(buf)) > 0; ) in.write(buf, 0, n);
        return in.toByteArray();
    }

    private static void page(HttpServer server, String path, JSONObject answer) {
        server.createContext(path, (HttpExchange ex) -> {
            all(ex);
            byte[] out = answer.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok     " : "WRONG  ") + what);
        if (!ok) throw new AssertionError(what);
    }
}
