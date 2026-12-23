package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.Builder;
import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.BuilderTask;
import com.navercorp.cubridqa.builder.QueuedBuildRequest;
import com.navercorp.cubridqa.builder.logging.LogConfig;
import com.navercorp.cubridqa.builder.logging.LogRotationManager;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Which queued request the Builder starts when several may run at once: up to
 * max_concurrent_requests, at most max_concurrent_bulk_requests bulk ones, and a bulk request
 * waiting for its turn does not hold up small requests queued behind it.
 */
public class ConcurrentAdmissionTest {

    private static int passed;

    /** Takes the tasks the Builder starts without running them. */
    private static final class HoldingExecutor extends AbstractExecutorService {
        final List<Runnable> held = new ArrayList<>();

        @Override
        public void execute(Runnable command) {
            held.add(command);
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return held;
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== ConcurrentAdmissionTest ===\n");
        Path root = Files.createTempDirectory("concurrent_admission_test");
        try {
            Builder builder = bareBuilder(root, 2, 1, 10);
            bulkRule(builder);
            queueSkipsWaitingBulk(builder);
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        System.out.println("\n=== ConcurrentAdmissionTest: " + passed + " checks passed ===");
    }

    private static void bulkRule(Builder builder) throws Exception {
        Method isBulk = Builder.class.getDeclaredMethod("isBulkRequest", JSONObject.class);
        isBulk.setAccessible(true);
        check((Boolean) isBulk.invoke(builder, new JSONObject().put("sqlFullSuite", true)), "the full SQL suite is bulk");
        check((Boolean) isBulk.invoke(builder, request(5, 2)), "5 cases x 2 commits = 10 executions: bulk (bulk_request_min_cases=10)");
        check(!(Boolean) isBulk.invoke(builder, request(9, 1)), "9 cases x 1 commit: not bulk");
        JSONObject official = new JSONObject().put("tests", cases(3))
            .put("officialBuilds", new JSONArray().put("11.4.0.1778-0f6ba42").put("11.4.0.1779-0a1b2c3"));
        check(!(Boolean) isBulk.invoke(builder, official), "3 cases x 2 official builds: not bulk");
        check(!(Boolean) isBulk.invoke(builder, request(50, 1).put("buildOnly", true)), "a build-only request is not bulk");
    }

    @SuppressWarnings("unchecked")
    private static void queueSkipsWaitingBulk(Builder builder) throws Exception {
        Map<String, BuilderTask> active = (Map<String, BuilderTask>) field(builder, "activeTasks");
        Set<String> bulk = (Set<String>) field(builder, "bulkTasks");
        LinkedBlockingQueue<QueuedBuildRequest> queue = (LinkedBlockingQueue<QueuedBuildRequest>) field(builder, "pendingRequests");
        BuilderConfig config = (BuilderConfig) field(builder, "config");

        // A full suite runs; another full suite and then a one-case request arrive
        active.put("req_20261216_100000_bulk", new BuilderTask("req_20261216_100000_bulk", request(500, 1), config, null));
        bulk.add("req_20261216_100000_bulk");
        queue.offer(new QueuedBuildRequest("req_20261216_100100_bul2", request(500, 1)));
        queue.offer(new QueuedBuildRequest("req_20261216_100200_smal", request(1, 2)));
        invoke(builder, "processNextQueuedRequest");
        check(active.containsKey("req_20261216_100200_smal"), "the one-case request started beside the running full suite");
        check(!active.containsKey("req_20261216_100100_bul2") && queue.size() == 1
            && "req_20261216_100100_bul2".equals(queue.peek().getRequestId()),
            "the second full suite waits for the bulk slot, still first in the queue");

        // Two run (the limit): a new small request waits too
        queue.offer(new QueuedBuildRequest("req_20261216_100300_sma2", request(1, 1)));
        invoke(builder, "processNextQueuedRequest");
        check(active.size() == 2 && queue.size() == 2, "max_concurrent_requests=2: nothing else starts");

        // The full suite ends: the waiting full suite, first in the queue, starts
        active.remove("req_20261216_100000_bulk");
        bulk.remove("req_20261216_100000_bulk");
        invoke(builder, "processNextQueuedRequest");
        check(active.containsKey("req_20261216_100100_bul2") && bulk.contains("req_20261216_100100_bul2"),
            "the waiting full suite starts when the running one ends (arrival order kept)");
        check(queue.size() == 1 && "req_20261216_100300_sma2".equals(queue.peek().getRequestId()), "the second small one waits for a slot");
    }

    private static JSONObject request(int cases, int commits) {
        JSONArray c = new JSONArray();
        for (int i = 0; i < commits; i++) {
            c.put("abc000" + i);
        }
        return new JSONObject().put("tests", cases(cases)).put("commits", c).put("callbackUrl", "http://127.0.0.1:1/cb");
    }

    private static JSONArray cases(int n) {
        JSONArray t = new JSONArray();
        for (int i = 0; i < n; i++) {
            t.put("shell/_01_x/cases/case_" + i + ".sh");
        }
        return t;
    }

    private static Builder bareBuilder(Path root, int maxRequests, int maxBulk, int bulkMin) throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeType.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Builder builder = (Builder) unsafeType.getMethod("allocateInstance", Class.class)
            .invoke(unsafeField.get(null), Builder.class);
        Files.createDirectories(root.resolve("src"));
        Files.createDirectories(root.resolve("tc"));
        Path conf = root.resolve("builder.conf");
        Files.write(conf, ("cubrid_src_dir=" + root.resolve("src") + "\nshell_tc_dir=" + root.resolve("tc")
            + "\nwork_dir=" + root.resolve("work")
            + "\nmax_concurrent_requests=" + maxRequests + "\nmax_concurrent_bulk_requests=" + maxBulk
            + "\nbulk_request_min_cases=" + bulkMin + "\n").getBytes(StandardCharsets.UTF_8));
        BuilderConfig config = new BuilderConfig(conf.toString());
        setField(builder, "config", config);
        setField(builder, "activeTasks", new ConcurrentHashMap<String, BuilderTask>());
        setField(builder, "pendingRequests", new LinkedBlockingQueue<QueuedBuildRequest>());
        setField(builder, "taskDispatchLock", new Object());
        setField(builder, "bulkTasks", ConcurrentHashMap.newKeySet());
        setField(builder, "maxConcurrentRequests", config.getMaxConcurrentRequests());
        setField(builder, "maxConcurrentBulkRequests", config.getMaxConcurrentBulkRequests());
        setField(builder, "buildExecutor", new HoldingExecutor());
        LogConfig logConfig = new LogConfig(10, 10, root.toString(), true);
        setField(builder, "logConfig", logConfig);
        setField(builder, "logRotationManager", new LogRotationManager(logConfig));
        setField(builder, "endedRequests", java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, JSONObject>()));
        setField(builder, "regressions", new com.navercorp.cubridqa.builder.regression.RegressionRequests(
            new java.io.File(logConfig.getLogRootDir(), "regression"), 300_000L, null));
        return builder;
    }

    private static void invoke(Builder builder, String method) throws Exception {
        Method m = Builder.class.getDeclaredMethod(method);
        m.setAccessible(true);
        m.invoke(builder);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = Builder.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = Builder.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        passed++;
        System.out.println("  ✓ " + what);
    }
}
