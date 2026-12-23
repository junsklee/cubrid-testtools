import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A tester that runs no container: it answers /health and /test as a tester with regression support does, with the
 * outcome a check chooses. Requests that were cancelled answer nothing more.
 */
final class FakeTester {
    interface Case {
        /** @return OK, NOK, CORE or FAULT (a system fault), for the attempt-th run of the case in its run */
        String outcome(String name, int attempt, JSONObject request);
    }

    final HttpServer server;
    final String node;
    final long caseMs;
    /** By "run path"; testers of one check share it. */
    final Map<String, AtomicInteger> attempts;
    final AtomicInteger cases = new AtomicInteger();
    /** Tests at once, in its own words; with more than 4 it is a machine that never runs short. */
    volatile int slots = 4;
    /** Per path: Long.MAX_VALUE while the case is here, then when it was answered. */
    final Map<String, Long> answered = new ConcurrentHashMap<>();
    /** The /test requests as they came. */
    final List<JSONObject> requests = new CopyOnWriteArrayList<>();
    final List<String> cancelled = new CopyOnWriteArrayList<>();
    /** The case's answer beside its result: a check may add fields (console, capture). */
    interface Extra {
        void add(String name, JSONObject request, JSONObject regression);
    }

    volatile Extra extra = (name, request, regression) -> { };

    FakeTester(Map<String, AtomicInteger> attempts, long caseMs, Case outcomes) throws IOException {
        this.attempts = attempts;
        this.caseMs = caseMs;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        node = "127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/health", ex -> send(ex, 200, new JSONObject()
            .put("nodeId", node).put("status", "healthy").put("executionMode", "docker")
            .put("concurrency", new JSONObject().put("max", slots).put("maxWhileHeavy", slots).put("maxAfterHeavy", slots).put("activeLimit", slots)
                .put("running", 0).put("queued", 0))
            .put("capacity", new JSONObject().put("cpu_millicores", 8_000L * size()).put("mem_bytes", (16L << 30) * size())
                .put("io_read_bytes_per_sec", (500L << 20) * size()).put("io_write_bytes_per_sec", (500L << 20) * size()).put("iops", 20_000L * size())
                .put("net_bytes_per_sec", (125L << 20) * size()))
            .put("utilization_reserved", new JSONObject().put("cpu_millicores", 0L).put("mem_bytes", 0L).put("io_read_bytes_per_sec", 0L)
                .put("io_write_bytes_per_sec", 0L).put("iops", 0L).put("net_bytes_per_sec", 0L))
            .put("regression", new JSONObject().put("tester", node).put("diskOk", true).put("cores", new JSONObject().put("ok", true))
                .put("address", new JSONObject().put("host", "127.0.0.1").put("port", 22).put("user", "qdr")))));
        server.createContext("/test", ex -> test(ex, outcomes));
        server.createContext("/cancel-request", ex -> {
            cancelled.add(body(ex));
            send(ex, 200, new JSONObject().put("status", "ok"));
        });
        server.createContext("/finalize-request", ex -> {
            body(ex);
            send(ex, 200, new JSONObject().put("status", "ok"));
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-tester");
            t.setDaemon(true);
            return t;
        }));
        server.start();
    }

    private long size() {
        return slots > 4 ? 1_000 : 1;
    }

    private void test(HttpExchange ex, Case outcomes) throws IOException {
        JSONObject req = new JSONObject(body(ex));
        requests.add(req);
        String test = req.optString("testName", req.optString("testKey"));
        String name = test.replaceAll(".*/", "").replaceAll("\\.sh$", "");
        String path = req.optString("testKey", test);
        JSONObject asked = req.optJSONObject("regression");
        String run = asked == null ? "?" : asked.optString("run");
        int attempt = attempts.computeIfAbsent(run + " " + path, k -> new AtomicInteger()).incrementAndGet();
        cases.incrementAndGet();
        answered.put(path, Long.MAX_VALUE);
        try {
            Thread.sleep(caseMs);
        } catch (InterruptedException e) {
            return;
        }
        String o = outcomes.outcome(name, attempt, req);
        JSONObject seen = new JSONObject().put("caseRan", true).put("console", "console of " + name + " attempt " + attempt)
            .put("timedOut", false).put("elapseMs", caseMs).put("exitCode", 0).put("fault", "").put("tester", node)
            .put("address", new JSONObject().put("host", "127.0.0.1").put("port", 22).put("user", "qdr"));
        JSONObject reply = new JSONObject().put("test", test);
        switch (o) {
            case "FAULT":
                reply.put("status", "execution_error").put("message", "System fault: docker run failed")
                    .put("regression", new JSONObject().put("caseRan", false).put("fault", "docker run failed (exit 125)"));
                break;
            case "CORE":
                reply.put("status", "fail").put("regression", seen.put("result", name + "-1 : OK\n : NOK found core file on host 127.0.0.1(AUTO_"
                    + "11.5.0.9990-0e2e0e2_qdr.tar.gz)\n"));
                break;
            default:
                reply.put("status", "OK".equals(o) ? "pass" : "fail").put("regression", seen.put("result", name + "-1 : " + o + "\n"));
        }
        extra.add(name, req, reply.getJSONObject("regression"));
        answered.put(path, System.currentTimeMillis());
        send(ex, 200, reply);
    }

    static String body(HttpExchange ex) throws IOException {
        return read(ex.getRequestBody());
    }

    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void send(HttpExchange ex, int code, JSONObject o) throws IOException {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }
}
