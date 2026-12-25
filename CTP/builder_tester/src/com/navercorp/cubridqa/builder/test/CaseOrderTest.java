package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderTask;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.ResultJournal;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/** The order in which the Builder sends the cases of a regression run to a tester that takes one at a time. */
public class CaseOrderTest {
    private static final List<String> CASES = Arrays.asList("shell/a.sh", "shell/b.sh", "shell/c.sh", "shell/d.sh", "shell/e.sh");
    private static final Map<String, Integer> limits = new java.util.concurrent.ConcurrentHashMap<>();
    private static final List<String> sent = Collections.synchronizedList(new ArrayList<>());

    public static void main(String[] args) throws Exception {
        HttpServer tester = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String node = "127.0.0.1:" + tester.getAddress().getPort();
        JSONObject none = new JSONObject().put("cpu_millicores", 0L).put("mem_bytes", 0L).put("io_read_bytes_per_sec", 0L)
            .put("io_write_bytes_per_sec", 0L).put("iops", 0L).put("net_bytes_per_sec", 0L);
        JSONObject all = new JSONObject().put("cpu_millicores", 16_000L).put("mem_bytes", 32L << 30).put("io_read_bytes_per_sec", 500L << 20)
            .put("io_write_bytes_per_sec", 500L << 20).put("iops", 20_000L).put("net_bytes_per_sec", 125L << 20);
        page(tester, "/health", body -> new JSONObject().put("nodeId", node).put("ts", java.time.Instant.now().toString()).put("status", "healthy")
            .put("executionMode", "docker").put("concurrency", new JSONObject().put("max", 1).put("maxWhileHeavy", 1).put("maxAfterHeavy", 1)
                .put("activeLimit", 1).put("running", 0).put("queued", 0)).put("capacity", all).put("utilization_reserved", none));
        // It has run only d, and says of the others what a tester says of a case it has never seen
        page(tester, "/score", body -> {
            JSONObject p = new JSONObject();
            for (Object test : body.getJSONArray("tests")) {
                boolean known = "shell/d.sh".equals(test);
                p.put((String) test, new JSONObject().put("tpred_ms", known ? 60_000 : 30_000).put("mem_mb", 512).put("confidence", known ? 0.05 : 0.0));
            }
            return new JSONObject().put("predictions", p);
        });
        page(tester, "/test", body -> {
            sent.add("shell/" + body.getString("testName") + ".sh");
            limits.put(body.getString("testName"), body.getJSONObject("regression").getInt("caseTimeoutMinutes"));
            return new JSONObject().put("status", "pass").put("regression", new JSONObject().put("tester", node).put("elapseMs", 1));
        });
        tester.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "tester");
            t.setDaemon(true);
            return t;
        }));
        tester.start();
        Path tmp = Files.createTempDirectory("case_order");
        try {
            check(run(tmp, node, null).equals(Arrays.asList("shell/d.sh", "shell/a.sh", "shell/b.sh", "shell/c.sh", "shell/e.sh")),
                "without times: the one the tester knows, then the names in turn: " + sent);
            check(run(tmp, node, new JSONObject().put("shell/b.sh", 5_000).put("shell/c.sh", 1_800_000).put("shell/d.sh", 1_000).put("shell/e.sh", 45_000))
                    .equals(Arrays.asList("shell/c.sh", "shell/d.sh", "shell/e.sh", "shell/a.sh", "shell/b.sh")),
                "with the runner's times: the longest first; the tester's own time counts for d, and its 30 s for a, which nobody knows: " + sent);
            check(limits.size() == 5 && limits.get("c") == 90 && Collections.frequency(limits.values(), 60) == 4, "c, which took 30 minutes, may take 90, the others 60: " + limits);
        } finally {
            tester.stop(0);
            SafeIo.deleteDirectory(tmp.toFile());
        }
        System.out.println("CaseOrderTest passed");
        System.exit(0);
    }

    /** What the tester got, in this order. */
    private static List<String> run(Path tmp, String node, JSONObject caseMs) throws Exception {
        sent.clear();
        Path conf = tmp.resolve("builder.conf");
        Files.write(conf, ("cubrid_src_dir=" + tmp + "\nshell_tc_dir=" + tmp + "\nwork_dir=" + tmp + "\ntester_profiles_dir=" + tmp
            + "\nscheduling_order=longest\nscheduling_node_poll_interval_seconds=1\n").getBytes(StandardCharsets.UTF_8));
        JSONObject request = new JSONObject().put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d")).put("buildType", "release")
            .put("tests", new JSONArray(CASES)).put("workerIps", new JSONArray().put(node)).put("runMode", "fixed-runs").put("minRuns", 1).put("maxRuns", 1)
            .put("regression", new JSONObject().put("run", "order").put("packageUrl", "http://store/CUBRID.tar.gz").put("caseTimeoutFactor", 3).putOpt("caseMs", caseMs));
        BuilderTask task = new BuilderTask("order", request, new Config(conf.toString()), null);
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        set(task, "taskLogger", log);
        try (ResultJournal journal = ResultJournal.open(tmp.resolve(caseMs == null ? "a.jsonl" : "b.jsonl").toFile())) {
            set(task, "regression", new RegressionRequest("order", RegressionOptions.of(request), journal, 0, System.currentTimeMillis()));
            Method distribute = BuilderTask.class.getDeclaredMethod("distributeTestsWithSmartScheduling", Map.class, JSONArray.class, List.class,
                String.class, String.class, Map.class, Map.class, Set.class);
            distribute.setAccessible(true);
            Map<String, Integer> one = Collections.singletonMap(node, 1);
            distribute.invoke(task, Collections.singletonMap("d0cfb4d", "http://store/CUBRID.tar.gz"), request.getJSONArray("tests"),
                Collections.singletonList(node), "release", "order", one, one, new HashSet<String>());
            JSONArray results = journal.read(0, 1 << 20).entries;
            for (Object r : results) {
                if (RegressionRequest.isFault(((JSONObject) r).getJSONObject("result"))) throw new AssertionError("the fake tester did not do its job: " + r);
            }
            if (results.length() != CASES.size()) throw new AssertionError(results.length() + " results: " + results);
        }
        return new ArrayList<>(sent);
    }

    private static void set(Object o, String field, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, value);
    }

    private static void page(HttpServer server, String path, java.util.function.Function<JSONObject, JSONObject> answer) {
        server.createContext(path, (HttpExchange ex) -> {
            ByteArrayOutputStream in = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = ex.getRequestBody().read(buf)) > 0; ) in.write(buf, 0, n);
            byte[] out;
            try {
                String body = new String(in.toByteArray(), StandardCharsets.UTF_8);
                out = answer.apply(body.isEmpty() ? new JSONObject() : new JSONObject(body)).toString().getBytes(StandardCharsets.UTF_8);
            } catch (RuntimeException e) {
                e.printStackTrace(System.out);
                throw new IOException(e);
            }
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
