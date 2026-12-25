package com.navercorp.cubridqa.builder.tester;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpExchange;
import com.navercorp.cubridqa.builder.BuildStamp;
import com.navercorp.cubridqa.builder.JvmFigures;
import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.exec.DockerCtl;
import com.navercorp.cubridqa.builder.exec.RegressionExecutor;
import com.navercorp.cubridqa.builder.tester.demand.UtilizationSnapshot;
import org.json.JSONObject;
import org.json.JSONArray;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
    /** Seconds between two looks at the free disk space, and between two at the images and packages. */
    private static final long DISK_SECONDS = 5;
    private static final long LISTS_SECONDS = Long.getLong("bt.health.lists.seconds", 30);
    private static final int DOCKER_LIMIT_SECONDS = 60;

    private final HttpResponseWriter responseWriter;
    private final BuilderConfig config;
    private final NodeCapacity nodeCapacity;
    private final TestOrchestrator testOrchestrator; // For running test count
    private final ActualSampler actualSampler; // For actual resource sampling

    // What needs the disk, Docker or a name server is looked up beside the answers, which give what the last look found. On
    // busy storage each of them can take minutes, and a Builder that gets no answer gives up the cases that run here
    private volatile List<String> images = Collections.emptyList();
    private volatile List<String> packages = Collections.emptyList();
    private volatile boolean diskPressure;
    private volatile String nodeId;

    public HealthHandler(BuilderConfig config, HttpResponseWriter responseWriter,
                         NodeCapacity nodeCapacity, TestOrchestrator testOrchestrator,
                         ActualSampler actualSampler) {
        this.config = config;
        this.responseWriter = responseWriter;
        this.nodeCapacity = nodeCapacity;
        this.testOrchestrator = testOrchestrator;
        this.actualSampler = actualSampler;
        this.nodeId = lookUpNodeId();
        lookAtDisk();
        ScheduledExecutorService looks = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "health-look");
            t.setDaemon(true);
            return t;
        });
        looks.scheduleWithFixedDelay(this::lookAtDisk, DISK_SECONDS, DISK_SECONDS, TimeUnit.SECONDS);
        looks.scheduleWithFixedDelay(this::lookAtLists, 0, LISTS_SECONDS, TimeUnit.SECONDS);
    }

    /** GET /alive: which process this is, and whether its disk hangs. Only a tester that is gone or stands still as a whole does not answer. */
    public HttpHandler alive() {
        return exchange -> {
            JSONObject answer = new JSONObject().put("startedAt", BuildStamp.startedAt());
            RegressionExecutor regression = testOrchestrator == null ? null : testOrchestrator.getRegressionExecutor();
            if (regression != null && regression.diskHangs()) answer.put("diskHangs", true);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            responseWriter.sendText(exchange, 200, answer.toString());
        };
    }

    private void lookAtDisk() {
        try {
            diskPressure = nodeCapacity.isDiskPressure();
            RegressionExecutor regression = testOrchestrator == null ? null : testOrchestrator.getRegressionExecutor();
            if (regression != null) regression.lookAtDisk();
        } catch (Throwable e) {   // an Error too: after what is thrown here there is no next look
            logger.log(Level.WARNING, "Could not look at the disk for /health", e);
        }
    }

    private void lookAtLists() {
        try {
            nodeId = lookUpNodeId();
            packages = listBuildPackages();
            images = listDockerImages();
        } catch (Throwable e) {
            logger.log(Level.WARNING, "Could not list images and packages for /health", e);
        }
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
        response.put("nodeId", nodeId);
        response.put("executionMode", config.getExecutionMode());
        response.put("ts", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        response.put("status", "healthy");
        response.put("code", new JSONObject().put("fingerprint", BuildStamp.fingerprint())
            .put("built", BuildStamp.built()).put("startedAt", BuildStamp.startedAt()));
        response.put("jvm", JvmFigures.json());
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
                .put("waiting", ev.waiting()).put("memAvailMb", ev.lastAvailMb()).put("unwrittenMb", ev.lastUnwrittenMb())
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
            .put("cpus", Runtime.getRuntime().availableProcessors())
            .put("kind", MachineKind.here())
            .put("storage", config.getStorageName()));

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

        List<String> imageList = images;
        response.put("images", new JSONObject().put("present", new JSONArray(imageList)).put("cache_size", imageList.size()));
        response.put("packages", new JSONObject().put("present", new JSONArray(packages)));

        // Health flags
        JSONObject flags = new JSONObject();
        flags.put("degraded", false); // TODO: Could check load average
        flags.put("disk_pressure", diskPressure);
        response.put("flags", flags);

        return response;
    }

    private String lookUpNodeId() {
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

    /** The images of builds here; those of the last look when Docker does not say. */
    private List<String> listDockerImages() {
        List<String> found = new ArrayList<>();
        if (!config.useDockerForTester()) {
            return found;
        }
        try {
            for (String line : DockerCtl.output(DOCKER_LIMIT_SECONDS, Arrays.asList("docker", "images", "--filter", "reference=cubrid-test:*",
                    "--format", "{{.Repository}}:{{.Tag}}")).split("\n")) {
                line = line.trim();
                if (line.startsWith("cubrid-test:") && !line.contains("<none>")) {
                    found.add(line);
                }
            }
            return found;
        } catch (IOException e) {
            logger.warning("Failed to list Docker images: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
