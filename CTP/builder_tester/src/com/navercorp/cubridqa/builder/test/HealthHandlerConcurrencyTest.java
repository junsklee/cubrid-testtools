package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.tester.ActualSampler;
import com.navercorp.cubridqa.builder.tester.HealthHandler;
import com.navercorp.cubridqa.builder.tester.NodeCapacity;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.HttpResponseWriter;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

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

        System.out.println("HealthHandlerConcurrencyTest passed");
    }
}
