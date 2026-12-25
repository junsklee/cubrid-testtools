package com.navercorp.cubridqa.builder.tester;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpExchange;
import com.navercorp.cubridqa.builder.BuildStamp;
import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.tester.demand.UtilizationSnapshot;
import org.json.JSONObject;
import org.json.JSONArray;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.logging.Level;

/**
 * Extended health handler for smart scheduling.
 *
 * <p>Returns node capacity, utilization, cached artifacts, and health flags.
 * This endpoint is polled by the builder's NodeDirectory to maintain
 * cluster state for scheduling decisions.</p>
 */
public class HealthHandler implements HttpHandler {
    private static final Logger logger = Logger.getLogger(HealthHandler.class.getName());

    private final HttpResponseWriter responseWriter;
    private final BuilderConfig config;
    private final NodeCapacity nodeCapacity;
    private final TestOrchestrator testOrchestrator; // For running test count
    private final ActualSampler actualSampler; // For actual resource sampling

    public HealthHandler(BuilderConfig config, HttpResponseWriter responseWriter,
                         NodeCapacity nodeCapacity, TestOrchestrator testOrchestrator,
                         ActualSampler actualSampler) {
        this.config = config;
        this.responseWriter = responseWriter;
        this.nodeCapacity = nodeCapacity;
        this.testOrchestrator = testOrchestrator;
        this.actualSampler = actualSampler;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            JSONObject healthStatus = buildHealthResponse();
            JSONObject fit = admissionFit(exchange.getRequestURI().getRawQuery());
            if (fit != null) healthStatus.put("admission", fit);
            responseWriter.sendJson(exchange, 200, healthStatus);
        } catch (Exception e) {
            logger.log(Level.SEVERE, "Error in health check: " + e.getMessage(), e);
            responseWriter.sendJson(exchange, 500,
                new JSONObject().put("status", "error").put("message", e.getMessage()));
        }
    }

    /**
     * With ?fitMemMb=M[&amp;fitCpuPct=C][&amp;fitConfidence=F][&amp;fitMax=N]: how many more tests of that
     * predicted demand this tester would admit now (TestOrchestrator.admissibleCount: the admission
     * bookkeeping, as AdmissionFit computes it), and its free slots. The demand is read exactly as a
     * test request's "predicted" object is (PredictedDemand.fromRequest), so the builder's full-SQL-suite
     * shard count asks with what it will send. Without fitMemMb: null (the field is left out).
     */
    JSONObject admissionFit(String rawQuery) {
        if (rawQuery == null || testOrchestrator == null) return null;
        double memMb = -1, cpuPct = -1, confidence = 0.0;
        int max = 64;
        for (String kv : rawQuery.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq), v = kv.substring(eq + 1);
            try {
                if ("fitMemMb".equals(k)) memMb = Double.parseDouble(v);
                else if ("fitCpuPct".equals(k)) cpuPct = Double.parseDouble(v);
                else if ("fitConfidence".equals(k)) confidence = Double.parseDouble(v);
                else if ("fitMax".equals(k)) max = Math.max(1, Math.min(1024, Integer.parseInt(v)));
            } catch (NumberFormatException ignore) {
                // a malformed value is left at its default
            }
        }
        if (!(memMb > 0)) return null;
        JSONObject predicted = new JSONObject().put("memMb", memMb).put("confidence", confidence);
        if (cpuPct >= 0) predicted.put("cpuPct", cpuPct);
        com.navercorp.cubridqa.builder.tester.demand.PredictedDemand pd =
            com.navercorp.cubridqa.builder.tester.demand.PredictedDemand.fromRequest(new JSONObject().put("predicted", predicted), null);
        int running = testOrchestrator.getRunningTestCount();
        int limit = Math.max(1, testOrchestrator.getActiveConcurrencyLimit());
        return new JSONObject()
            .put("fits", testOrchestrator.admissibleCount(pd, max))
            .put("freeSlots", Math.max(0, limit - running))
            .put("running", running)
            .put("requiredMemMb", Math.round(AdmissionFit.requiredMemMb(pd)))
            .put("demandMemMb", pd.getMemBytes() / (1024 * 1024))
            .put("demandCpuMillicores", pd.getCpuMillicores())
            .put("confidence", pd.getConfidence());
    }

    private JSONObject buildHealthResponse() {
        JSONObject response = new JSONObject();

        // Basic info
        response.put("v", 1);
        response.put("nodeId", getNodeId());
        response.put("executionMode", config.getExecutionMode());
        response.put("ts", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        response.put("status", "healthy");
        response.put("code", new JSONObject().put("fingerprint", BuildStamp.fingerprint())
            .put("built", BuildStamp.built()).put("startedAt", BuildStamp.startedAt()));
        // Whether this tester can run the cases of a regression run, and how QAHome reaches its crashes
        if (testOrchestrator != null && testOrchestrator.getRegressionExecutor() != null) {
            response.put("regression", testOrchestrator.getRegressionExecutor().health());
        }

        // Concurrency
        int runningTests = testOrchestrator != null ? testOrchestrator.getRunningTestCount() : 0;
        JSONObject concurrency = new JSONObject();
        int peakLimit = Math.max(1, config.getMaxConcurrentTests());
        int heavyLimit = Math.max(1, config.getMaxConcurrentTestsWhileHeavy());
        int postHeavyLimit = Math.max(heavyLimit, config.getMaxConcurrentTestsAfterHeavy());
        int activeLimit = testOrchestrator != null
                ? Math.max(1, testOrchestrator.getActiveConcurrencyLimit())
                : heavyLimit;

        concurrency.put("max", activeLimit); // Advertise current usable capacity (heavy vs post-heavy)
        concurrency.put("maxWhileHeavy", heavyLimit);
        concurrency.put("maxAfterHeavy", postHeavyLimit);
        concurrency.put("maxPeak", peakLimit);
        if (testOrchestrator != null) {
            concurrency.put("activeLimit", activeLimit);
            concurrency.put("heavyRunning", Math.max(0, testOrchestrator.getHeavyInFlightCount()));
        }
        concurrency.put("running", runningTests);
        concurrency.put("queued", testOrchestrator != null ? testOrchestrator.getQueuedTestCount() : 0);
        DevicePressure gate = testOrchestrator != null ? testOrchestrator.getDevicePressure() : null;
        if (gate != null) {
            JSONObject io = new JSONObject();
            io.put("floor", gate.floor());
            io.put("pauses", gate.pauses());
            io.put("pausedMs", gate.pausedMs());
            concurrency.put("devicePressure", io);
        }
        HostPressure host = testOrchestrator != null ? testOrchestrator.getHostPressure() : null;
        if (host != null) {
            JSONObject hp = new JSONObject();
            hp.put("floor", host.floor());
            hp.put("logOnly", host.logOnly());
            hp.put("paused", host.paused());
            hp.put("pauses", host.pauses());
            hp.put("pausedMs", host.pausedMs());
            HostPressure.Reading r = host.lastReading();
            if (r != null) {
                hp.put("memAvailMb", r.memAvailMb).put("swapFreeMb", r.swapFreeMb)
                  .put("ramDevicePct", r.ramDevicePct).put("diskFreeMb", r.diskFreeMb);
            }
            concurrency.put("hostPressure", hp);
        }
        com.navercorp.cubridqa.builder.exec.MemoryEviction ev = testOrchestrator != null ? testOrchestrator.getMemoryEviction() : null;
        if (ev != null) {
            concurrency.put("memoryEviction", new JSONObject()
                .put("floorMb", ev.floorMb()).put("resumeBaseMb", ev.resumeBaseMb())
                .put("logOnly", ev.logOnly()).put("evictions", ev.evictions())
                .put("logOnlyChoices", ev.logOnlyChoices()).put("restarts", ev.restarts())
                .put("waiting", ev.waiting()).put("memAvailMb", ev.lastAvailMb())
                .put("restartFirstAfterS", ev.restartFirstAfterMs() / 1000)
                .put("admissionHolds", ev.admissionHolds()).put("admissionHeldMs", ev.admissionHeldMs())
                .put("stopsUnderWay", ev.stopsUnderWay()).put("stopsEnded", ev.stopsEnded())
                .put("slowStops", ev.slowStops()).put("longestStopMs", ev.longestStopMs())
                .put("longestFreeMs", ev.longestFreeMs()).put("longestCheckGapMs", ev.longestCheckGapMs()));
        }
        response.put("concurrency", concurrency);
        // The host's free memory, for the builder's full-SQL-suite shard count (always, not only with the pause)
        response.put("host", new JSONObject()
            .put("memAvailMb", com.navercorp.cubridqa.builder.exec.MemoryEviction.systemMemAvailMb())
            .put("cpus", Runtime.getRuntime().availableProcessors()));

        // Back-compat: expose current limit at top level for legacy builders
        response.put("maxConcurrentTests", activeLimit);

        // Capacity (canonical units) - EFFECTIVE capacity with overcommit factors applied
        // This ensures builder sees the same capacity that tester uses for admission control
        double overcommitCpu = config.getSchedulingOvercommitCpu();
        double overcommitMem = config.getSchedulingOvercommitMem();
        
        JSONObject capacity = new JSONObject();
        // NodeCapacity.getCpuPct() is cores×100, so divide by 100 to get cores, then multiply by 1000 for millicores
        // Apply CPU overcommit factor
        capacity.put("cpu_millicores", (int) (nodeCapacity.getCpuPct() / 100.0 * 1000.0 * overcommitCpu));
        // Apply MEM overcommit factor
        capacity.put("mem_bytes", (long) (nodeCapacity.getMemMb() * 1024 * 1024 * overcommitMem));
        // I/O and Network are NOT overcommitted (hard physical limits)
        capacity.put("io_read_bytes_per_sec", nodeCapacity.getIoReadCapacityBytesPerSec());
        capacity.put("io_write_bytes_per_sec", nodeCapacity.getIoWriteCapacityBytesPerSec());
        capacity.put("iops", (long) nodeCapacity.getIops());
        capacity.put("net_bytes_per_sec", (long) (nodeCapacity.getNetMbPerSec() * 1024 * 1024));
        response.put("capacity", capacity);

        // Utilization Reserved (sum of predicted demands from running tests)
        JSONObject utilizationReserved = new JSONObject();
        if (testOrchestrator != null) {
            UtilizationSnapshot reserved = testOrchestrator.getCurrentUtilization();
            utilizationReserved.put("cpu_millicores", (long) reserved.getTotalCpuMillicores());
            utilizationReserved.put("mem_bytes", reserved.getTotalMemBytes());
            utilizationReserved.put("io_read_bytes_per_sec", reserved.getTotalIoReadBytesPerSec());
            utilizationReserved.put("io_write_bytes_per_sec", reserved.getTotalIoWriteBytesPerSec());
            utilizationReserved.put("iops", reserved.getTotalIops());
            utilizationReserved.put("net_bytes_per_sec", reserved.getTotalNetBytesPerSec());
            utilizationReserved.put("tests", reserved.getTestCount());
            utilizationReserved.put("defaults", reserved.getDefaultCount());

            // Log if tests are using conservative defaults (no predictions)
            if (reserved.hasDefaults()) {
                logger.log(Level.FINE, "{0}/{1} running tests using default predictions",
                        new Object[]{reserved.getDefaultCount(), reserved.getTestCount()});
            }
        } else {
            // Fallback if orchestrator not available
            utilizationReserved.put("cpu_millicores", 0);
            utilizationReserved.put("mem_bytes", 0L);
            utilizationReserved.put("io_read_bytes_per_sec", 0L);
            utilizationReserved.put("io_write_bytes_per_sec", 0L);
            utilizationReserved.put("iops", 0L);
            utilizationReserved.put("net_bytes_per_sec", 0L);
            utilizationReserved.put("tests", 0);
            utilizationReserved.put("defaults", 0);
        }
        response.put("utilization_reserved", utilizationReserved);

        // Utilization Actual (sampled from Docker stats)
        // Uses cached snapshot to prevent blocking the health check on slow docker calls
        UtilizationSnapshot actual = actualSampler != null
            ? actualSampler.getLatestSnapshot()
            : UtilizationSnapshot.empty();

        JSONObject utilizationActual = new JSONObject();
        utilizationActual.put("cpu_millicores", (long) actual.getTotalCpuMillicores());
        utilizationActual.put("mem_bytes", actual.getTotalMemBytes());
        utilizationActual.put("io_read_bytes_per_sec", actual.getTotalIoReadBytesPerSec());
        utilizationActual.put("io_write_bytes_per_sec", actual.getTotalIoWriteBytesPerSec());
        utilizationActual.put("iops", actual.getTotalIops());
        utilizationActual.put("net_bytes_per_sec", actual.getTotalNetBytesPerSec());
        response.put("utilization_actual", utilizationActual);

        // Error ratios (actual - reserved) / reserved
        // Shows prediction accuracy for feedback loops
        JSONObject errorRatio = new JSONObject();

        // Get reserved values from utilizationReserved object
        long reservedCpu = utilizationReserved.optLong("cpu_millicores", 0);
        long reservedMem = utilizationReserved.optLong("mem_bytes", 0);
        long reservedIoRead = utilizationReserved.optLong("io_read_bytes_per_sec", 0);
        long reservedIoWrite = utilizationReserved.optLong("io_write_bytes_per_sec", 0);
        long reservedIops = utilizationReserved.optLong("iops", 0);
        long reservedNet = utilizationReserved.optLong("net_bytes_per_sec", 0);

        errorRatio.put("cpu", calculateErrorRatio(actual.getTotalCpuMillicores(), reservedCpu));
        errorRatio.put("mem", calculateErrorRatio(actual.getTotalMemBytes(), reservedMem));
        errorRatio.put("io_r", calculateErrorRatio(actual.getTotalIoReadBytesPerSec(), reservedIoRead));
        errorRatio.put("io_w", calculateErrorRatio(actual.getTotalIoWriteBytesPerSec(), reservedIoWrite));
        errorRatio.put("iops", calculateErrorRatio(actual.getTotalIops(), reservedIops));
        errorRatio.put("net", calculateErrorRatio(actual.getTotalNetBytesPerSec(), reservedNet));
        response.put("error_ratio", errorRatio);

        // Optional: publish safety headroom as an advisory value
        double ioReadCap = capacity.optDouble("io_read_bytes_per_sec", 0);
        double ioWriteCap = capacity.optDouble("io_write_bytes_per_sec", 0);
        double headroom = config.getIoSafetyHeadroomRatio(); // Default 15%
        JSONObject safety = new JSONObject();
        safety.put("io_read_keep_free", (long) (ioReadCap * headroom));
        safety.put("io_write_keep_free", (long) (ioWriteCap * headroom));
        response.put("safety_headroom", safety);

        // Docker images
        // Uses a simple cache mechanism to prevent slow docker image listing on every health check
        JSONObject images = new JSONObject();
        List<String> imageList = getCachedDockerImages();
        images.put("present", new JSONArray(imageList));
        images.put("cache_size", imageList.size());
        response.put("images", images);

        // Build packages
        JSONObject packages = new JSONObject();
        List<String> packageList = listBuildPackages();
        packages.put("present", new JSONArray(packageList));
        response.put("packages", packages);

        // Health flags
        JSONObject flags = new JSONObject();
        flags.put("degraded", false); // TODO: Could check load average
        flags.put("disk_pressure", nodeCapacity.isDiskPressure());
        response.put("flags", flags);

        return response;
    }

    private String getNodeId() {
        // Behind a published port (e.g. a tester in a container) the local address is not the one
        // other nodes reach it on.
        String advertised = config.getTesterAdvertisedAddress();
        if (advertised != null) {
            return advertised;
        }
        try {
            String hostname = InetAddress.getLocalHost().getHostAddress();
            return hostname + ":" + config.getTesterPort();
        } catch (Exception e) {
            return "unknown:" + config.getTesterPort();
        }
    }

    private volatile List<String> cachedImages = new ArrayList<>();
    private volatile long lastImageCacheTime = 0;
    private static final long IMAGE_CACHE_TTL_MS = 30000; // Cache image list for 30 seconds

    private List<String> getCachedDockerImages() {
        long now = System.currentTimeMillis();
        if (now - lastImageCacheTime < IMAGE_CACHE_TTL_MS) {
            return cachedImages;
        }
        
        // Update cache
        List<String> images = listDockerImages();
        cachedImages = images;
        lastImageCacheTime = now;
        return images;
    }

    private List<String> listDockerImages() {
        List<String> images = new ArrayList<>();
        if (!config.useDockerForTester()) {
            return images;
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(
                "docker", "images", "--filter", "reference=cubrid-test:*",
                "--format", "{{.Repository}}:{{.Tag}}"
            );
            Process process = pb.start();

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty() && !line.contains("<none>")) {
                        images.add(line);
                    }
                }
            }

            process.waitFor();
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to list Docker images: " + e.getMessage(), e);
        }

        return images;
    }

    private List<String> listBuildPackages() {
        List<String> packages = new ArrayList<>();

        try {
            File cacheDir = new File(config.getWorkDir(), "cache");
            if (!cacheDir.exists() || !cacheDir.isDirectory()) {
                return packages;
            }

            File[] files = cacheDir.listFiles((dir, name) -> name.endsWith(".tar.gz"));
            if (files != null) {
                for (File file : files) {
                    packages.add(file.getName());
                }
            }
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to list build packages: " + e.getMessage(), e);
        }

        return packages;
    }

    /**
     * Calculates error ratio: (actual - reserved) / reserved
     * Returns 0.0 if reserved is 0 (no prediction to compare against)
     */
    private double calculateErrorRatio(double actual, long reserved) {
        if (reserved <= 0) {
            return 0.0;
        }
        return (actual - reserved) / (double) reserved;
    }
}
