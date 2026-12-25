package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.tester.ActualSampler;
import com.navercorp.cubridqa.builder.tester.HealthHandler;
import com.navercorp.cubridqa.builder.tester.TestHandler;
import com.navercorp.cubridqa.builder.tester.NodeCapacity;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.HttpResponseWriter;
import com.navercorp.cubridqa.builder.tester.demand.PredictedDemand;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Smoke test to ensure the tester advertises the correct concurrency cap
 * before and after heavy tests drain. Uses the same reflection pattern as
 * other lightweight tests to avoid HTTP plumbing.
 */
public class HealthHandlerConcurrencyTest {

    public static void main(String[] args) throws Exception {
        Path tmpDir = Files.createTempDirectory("tester_concurrency");
        Path configFile = tmpDir.resolve("tester.conf");

        // Minimal config with distinct heavy/post-heavy limits
        String cfg = ""
                + "cubrid_src_dir=" + tmpDir + "\n"
                + "shell_tc_dir=" + tmpDir + "\n"
                + "work_dir=" + tmpDir + "\n"
                + "max_concurrent_tests_heavy_queue=2\n"
                + "max_concurrent_tests_post_heavy=5\n"
                // func45's capacity (16 cores, 31,884 MiB) and overcommit, for the admission answer
                + "node_cpu_capacity=16000\n"
                + "node_mem_mb_capacity=31884\n"
                + "node_io_mb_capacity=5000.0\n"
                + "node_iops_capacity=50000\n"
                + "node_net_mb_capacity=1000.0\n"
                + "scheduling_overcommit_cpu=1.5\n"
                + "scheduling_overcommit_mem=0.80\n";
        Files.write(configFile, cfg.getBytes());

        Config config = new Config(configFile.toString());
        NodeCapacity capacity = NodeCapacity.measure(config.getWorkDir(), config);

        // Stub sampler that returns empty utilization without touching Docker
        ActualSampler sampler = new ActualSampler(config) {
            @Override
            public com.navercorp.cubridqa.builder.tester.demand.UtilizationSnapshot sampleCurrentUtilization() {
                return com.navercorp.cubridqa.builder.tester.demand.UtilizationSnapshot.empty();
            }
        };

        TestOrchestrator orchestrator = new TestOrchestrator(
                config,
                null,
                null,
                null,
                false,
                null,
                null,
                null,
                null,
                capacity,
                sampler
        );

        HealthHandler handler = new HealthHandler(config, new HttpResponseWriter(), capacity, orchestrator, sampler);
        Method buildHealth = HealthHandler.class.getDeclaredMethod("buildHealthResponse");
        buildHealth.setAccessible(true);

        // Simulate heavy tests inflight
        orchestrator.tryAcquireSlot(true); // heavy slot #1
        JSONObject heavyHealth = (JSONObject) buildHealth.invoke(handler);
        int heavyAdvertised = heavyHealth.getInt("maxConcurrentTests");
        int heavyMax = heavyHealth.getJSONObject("concurrency").getInt("max");
        if (heavyAdvertised != 2) {
            throw new IllegalStateException("Expected heavy cap 2, got " + heavyAdvertised);
        }
        if (heavyMax != 2) {
            throw new IllegalStateException("Expected concurrency.max heavy cap 2, got " + heavyMax);
        }

        // Drain heavies and expect post-heavy limit
        orchestrator.releaseSlot(true);
        JSONObject postHealth = (JSONObject) buildHealth.invoke(handler);
        int postAdvertised = postHealth.getInt("maxConcurrentTests");
        int postMax = postHealth.getJSONObject("concurrency").getInt("max");
        if (postAdvertised != 5) {
            throw new IllegalStateException("Expected post-heavy cap 5, got " + postAdvertised);
        }
        if (postMax != 5) {
            throw new IllegalStateException("Expected concurrency.max post-heavy cap 5, got " + postMax);
        }

        // /health?fitMemMb=...: how many shards the admission bookkeeping takes now (work list 3a)
        Method fit = HealthHandler.class.getDeclaredMethod("admissionFit", String.class);
        fit.setAccessible(true);
        if (fit.invoke(handler, (Object) null) != null || fit.invoke(handler, "foo=1") != null) {
            throw new IllegalStateException("No fitMemMb: no admission field");
        }
        JSONObject a0 = (JSONObject) fit.invoke(handler, "fitMemMb=4096&fitCpuPct=200.0&fitConfidence=0.00&fitMax=28");
        if (a0.getInt("fits") != 5 || a0.getInt("freeSlots") != 5 || a0.getLong("requiredMemMb") != 6963
                || a0.getLong("demandMemMb") != 4096 || a0.getInt("demandCpuMillicores") != 2000) {
            throw new IllegalStateException("Expected 5 shards of 4,096 MiB at confidence 0 on func45's capacity: " + a0);
        }
        JSONObject a1 = (JSONObject) fit.invoke(handler, "fitMemMb=4096&fitCpuPct=200.0&fitConfidence=1.00&fitMax=28");
        if (a1.getInt("fits") != 6) {
            throw new IllegalStateException("Expected 6 at confidence 1: " + a1);
        }
        JSONObject a2 = (JSONObject) fit.invoke(handler, "fitMemMb=4096&fitCpuPct=200.0&fitConfidence=1.00&fitMax=3");
        if (a2.getInt("fits") != 3) {
            throw new IllegalStateException("Expected at most fitMax: " + a2);
        }

        // a look that gets an Error, as when there is no memory for a thread, does not end the looks: nothing leaves it
        TestOrchestrator broken = new TestOrchestrator(config, null, null, null, false, null, null, null, null, capacity, sampler) {
            @Override
            public com.navercorp.cubridqa.builder.exec.RegressionExecutor getRegressionExecutor() {
                throw new OutOfMemoryError("unable to create new native thread");
            }
        };
        Method look = HealthHandler.class.getDeclaredMethod("lookAtDisk");
        look.setAccessible(true);
        look.invoke(new HealthHandler(config, new HttpResponseWriter(), capacity, broken, sampler));

        everyCaseGetsAnAnswer(config, capacity, sampler);
        admissionWaitsForNoLog(tmpDir, cfg, capacity, sampler);
        System.out.println("HealthHandlerConcurrencyTest passed");
    }

    /** An Error while a case is handled, or while its answer is written: the Builder hears of it at once, not when its limit of hours is over. */
    private static void everyCaseGetsAnAnswer(Config config, NodeCapacity capacity, ActualSampler sampler) throws Exception {
        TestOrchestrator noMemory = new TestOrchestrator(config, null, null, null, false, null, null, null, null, capacity, sampler) {
            @Override
            public JSONObject runTestWithRetry(JSONObject request, Logger log) {
                if (request.getString("testPath").equals("case")) throw new OutOfMemoryError("unable to create new native thread");
                return new JSONObject() {
                    @Override
                    public String toString() {
                        throw new OutOfMemoryError("Java heap space");
                    }
                };
            }
        };
        Logger quiet = Logger.getLogger("everyCaseGetsAnAnswer");
        quiet.setUseParentHandlers(false);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test", new TestHandler(config, noMemory, quiet));
        server.setExecutor(pool);
        server.start();
        try {
            for (String where : new String[] {"case", "answer"}) {
                HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + server.getAddress().getPort() + "/test").openConnection();
                c.setReadTimeout(20_000);
                c.setDoOutput(true);
                String heard;
                try {
                    c.getOutputStream().write(new JSONObject().put("testPath", where).put("buildPackage", "b").toString().getBytes("UTF-8"));
                    heard = c.getResponseCode() + " " + new Scanner(c.getErrorStream(), "UTF-8").useDelimiter("\\A").next();
                } catch (SocketTimeoutException e) {
                    heard = "nothing";
                } catch (IOException e) {
                    heard = "closed";
                }
                boolean right = where.equals("case") ? heard.startsWith("500 {") && heard.contains("\"status\":\"execution_error\"")
                    && heard.contains("\"message\":\"unable to create new native thread\"") : heard.equals("closed");
                if (!right) throw new IllegalStateException("An Error in the " + where + ": the Builder hears " + heard);
            }
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    /** What an admission says about a tripped circuit breaker, it says while all other admissions wait for it. */
    private static void admissionWaitsForNoLog(Path tmpDir, String cfg, NodeCapacity capacity, ActualSampler sampler) throws Exception {
        Path configFile = tmpDir.resolve("breaker.conf");
        Files.write(configFile, (cfg + "scheduling_circuit_breaker_cpu=-1\n").getBytes());
        TestOrchestrator orchestrator = new TestOrchestrator(
                new Config(configFile.toString()), null, null, null, false, null, null, null, null, capacity, sampler);
        Method reserve = TestOrchestrator.class.getDeclaredMethod("waitForReservation", String.class, String.class, boolean.class,
                boolean.class, PredictedDemand.class, boolean.class, Logger.class, long.class, String.class, boolean.class, String[].class);
        reserve.setAccessible(true);
        PredictedDemand demand = PredictedDemand.fromRequest(new JSONObject().put("predicted", new JSONObject().put("durationMs", 1000)), null);

        List<String> said = Collections.synchronizedList(new ArrayList<>());
        Logger log = Logger.getLogger(TestOrchestrator.class.getName());
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override
            public void publish(LogRecord r) {
                said.add(r.getMessage());
            }

            @Override
            public void flush() { }

            @Override
            public void close() { }
        });
        AtomicReference<Object> admitted = new AtomicReference<>();
        Thread test = new Thread(() -> {
            try {
                admitted.set(reserve.invoke(orchestrator, "id", "a test", false, false, demand, false, log, 60_000L, "request", false, new String[1]));
            } catch (Exception e) {
                admitted.set(e);
            }
        });
        test.setDaemon(true);
        PrintStream console = System.err;
        System.setErr(new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                LockSupport.park();   // a file on a disk that hangs
            }
        }));
        try {
            test.start();
            test.join(10_000);
        } finally {
            System.setErr(console);
        }
        if (!Boolean.TRUE.equals(admitted.get()) || said.stream().noneMatch(s -> s.startsWith("[CircuitBreaker] Tripped: CPU "))) {
            throw new IllegalStateException("Expected an idle tester to admit a test and to log the tripped breaker: " + admitted + " " + said);
        }
    }
}
