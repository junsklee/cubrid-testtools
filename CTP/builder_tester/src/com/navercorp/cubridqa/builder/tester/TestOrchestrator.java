package com.navercorp.cubridqa.builder.tester;

import com.navercorp.cubridqa.builder.exec.DirectExecutor;
import com.navercorp.cubridqa.builder.exec.StandardDockerExecutor;
import com.navercorp.cubridqa.builder.exec.OptimizedDockerExecutor;
import com.navercorp.cubridqa.builder.exec.RegressionExecutor;
import com.navercorp.cubridqa.builder.exec.SqlDockerExecutor;
import com.navercorp.cubridqa.builder.exec.VmShellExecutor;
import com.navercorp.cubridqa.builder.exec.VmSqlExecutor;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.tester.stats.TestExecutionMetrics;
import com.navercorp.cubridqa.builder.tester.stats.TestObservation;
import com.navercorp.cubridqa.builder.tester.stats.TestObservationWriter;
import com.navercorp.cubridqa.builder.tester.stats.TestStatsStore;
import com.navercorp.cubridqa.builder.tester.demand.PredictedDemand;
import com.navercorp.cubridqa.builder.tester.demand.RunningTestTracker;
import com.navercorp.cubridqa.builder.tester.demand.UtilizationSnapshot;
import com.navercorp.cubridqa.builder.scheduler.NodeMetrics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.time.Instant;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.PriorityBlockingQueue;

public class TestOrchestrator {
    private static final double BYTES_PER_MB = 1024.0 * 1024.0;

    private final Config config;
    private final ShellStorage shellStorage;
    /** Opt-in device-pressure admission gate; null when admission_io_device is empty. */
    private final DevicePressure devicePressure;
    private final HostPressure hostPressure;
    private final com.navercorp.cubridqa.builder.exec.MemoryEviction memoryEviction;
    private final DirectExecutor directExecutor;
    private final StandardDockerExecutor standardDockerExecutor;
    private final OptimizedDockerExecutor optimizedDockerExecutor;
    private final SqlDockerExecutor sqlDockerExecutor;
    private volatile VmShellExecutor vmShellExecutor;
    private volatile VmSqlExecutor vmSqlExecutor;
    private volatile com.navercorp.cubridqa.builder.exec.SqlBatchDockerExecutor sqlBatchDockerExecutor;
    private final boolean useDocker;
    private final Object dockerManager; // DockerManager - using Object to avoid compile dependency
    private final Object dockerUtils; // DockerUtils - using Object to avoid compile dependency
    private final TestObservationWriter observationWriter;
    private final TestStatsStore testStatsStore;
    private final AtomicInteger runningTestCount = new AtomicInteger(0);
    /** Those of the running tests whose needs the Builder has counted (regression_scheduling=fleet). */
    private final java.util.Set<String> placedTests = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicInteger heavyInFlight = new AtomicInteger(0);
    private final AtomicInteger queuedTestCount = new AtomicInteger(0);
    private final int maxConcurrencyHeavy;
    private final int maxConcurrencyPostHeavy;
    private final RunningTestTracker runningTestTracker = new RunningTestTracker();
    private final NodeCapacity nodeCapacity;
    private final ActualSampler actualSampler; // Used for Circuit Breaker logic
    private final Object reservationLock = new Object();
    private final PriorityBlockingQueue<QueueToken> waitQueue = new PriorityBlockingQueue<>();

    public TestOrchestrator(Config config, DirectExecutor directExecutor,
                          StandardDockerExecutor standardDockerExecutor,
                          OptimizedDockerExecutor optimizedDockerExecutor,
                          boolean useDocker, Object dockerManager, Object dockerUtils,
                          TestObservationWriter observationWriter, TestStatsStore testStatsStore,
                          NodeCapacity nodeCapacity, ActualSampler actualSampler) {
        this(config, directExecutor, standardDockerExecutor, optimizedDockerExecutor, null,
            useDocker, dockerManager, dockerUtils, observationWriter, testStatsStore, nodeCapacity, actualSampler);
    }

    public TestOrchestrator(Config config, DirectExecutor directExecutor,
                          StandardDockerExecutor standardDockerExecutor,
                          OptimizedDockerExecutor optimizedDockerExecutor,
                          SqlDockerExecutor sqlDockerExecutor,
                          boolean useDocker, Object dockerManager, Object dockerUtils,
                          TestObservationWriter observationWriter, TestStatsStore testStatsStore,
                          NodeCapacity nodeCapacity, ActualSampler actualSampler) {
        this.config = config;
        this.shellStorage = new ShellStorage(config.getShellRamSlots());
        this.devicePressure = createDevicePressure(config);
        this.hostPressure = createHostPressure(config);
        this.directExecutor = directExecutor;
        this.standardDockerExecutor = standardDockerExecutor;
        this.optimizedDockerExecutor = optimizedDockerExecutor;
        this.sqlDockerExecutor = sqlDockerExecutor;
        this.useDocker = useDocker;
        this.dockerManager = dockerManager;
        this.dockerUtils = dockerUtils;
        this.observationWriter = observationWriter;
        this.testStatsStore = testStatsStore;
        this.maxConcurrencyHeavy = Math.max(1, config.getMaxConcurrentTestsWhileHeavy());
        this.maxConcurrencyPostHeavy = Math.max(this.maxConcurrencyHeavy, config.getMaxConcurrentTestsAfterHeavy());
        this.nodeCapacity = nodeCapacity;
        this.actualSampler = actualSampler;
        this.memoryEviction = createMemoryEviction(config, useDocker);
    }

    /** shell_evict_mem_avail_floor_mb > 0 on a Docker tester: the eviction and its 1 s check. */
    private static com.navercorp.cubridqa.builder.exec.MemoryEviction createMemoryEviction(Config config, boolean useDocker) {
        long floor = config.getShellEvictMemAvailFloorMb();
        if (floor <= 0 || config.isVmMode() || !useDocker) return null;
        final Logger log = Logger.getLogger(TestOrchestrator.class.getName());
        warnFloorTooHigh("shell_evict_mem_avail_floor_mb", floor);
        com.navercorp.cubridqa.builder.exec.MemoryEviction eviction = new com.navercorp.cubridqa.builder.exec.MemoryEviction(
            floor, config.getAdmissionMemAvailFloorMb(), config.getShellEvictMaxPerCase(),
            config.getShellEvictGapSeconds() * 1000L, config.getShellEvictWaitMaxMinutes() * 60_000L, 2000,
            config.isShellEvictLogOnly(), com.navercorp.cubridqa.builder.exec.MemoryEviction::systemMemAvailMb,
            container -> stopEvicted(container, log),
            System::currentTimeMillis,
            com.navercorp.cubridqa.builder.exec.MemoryEviction.ownThread("memory-eviction-stop"));
        eviction.setRestartFirstAfterMs(config.getShellEvictRestartFirstAfterSeconds() * 1000L);
        eviction.setUnwrittenMb(com.navercorp.cubridqa.builder.exec.MemoryEviction::systemUnwrittenMb);
        com.navercorp.cubridqa.builder.exec.MemoryEviction.install(eviction);
        eviction.startMonitor(1000);
        log.info(String.format(
            "Memory eviction%s: MemAvailable floor %d MiB, resume level %d MiB, at most %d stops per case, %d s between stops, a stopped case waits at most %d min, restart first after %d s (0 = off)",
            eviction.logOnly() ? " (log only)" : "", floor, eviction.resumeBaseMb(), eviction.maxPerCase(),
            config.getShellEvictGapSeconds(), config.getShellEvictWaitMaxMinutes(), config.getShellEvictRestartFirstAfterSeconds()));
        return eviction;
    }

    /** The longest a stop's docker kill may take before the removal takes over. */
    static final int EVICT_KILL_SECONDS = 30;
    /** The longest the removal of a stopped case's container may take. */
    static final int EVICT_REMOVE_SECONDS = 600;

    /**
     * A stopped case (on the eviction's stop thread). docker kill waits until the container's state is
     * on the disk before it kills; a regression case's processes are gone by then, for its container
     * ends them itself (RegressionScript.endsOnALine). The container is removed afterwards on another
     * thread, since on busy storage that took up to 115 s. The case's own executor removes it as well
     * when its client ends, and Docker by itself (--rm): "already in progress" and "No such container"
     * count as done.
     */
    public static void stopEvicted(String container, Logger log) {
        boolean killed = com.navercorp.cubridqa.builder.exec.DockerCtl.kill(EVICT_KILL_SECONDS, container, log);
        Runnable remove = () -> com.navercorp.cubridqa.builder.exec.DockerCtl.remove(EVICT_REMOVE_SECONDS, container, log);
        if (killed) {
            com.navercorp.cubridqa.builder.exec.MemoryEviction.ownThread("memory-eviction-remove").execute(remove);
        } else {
            remove.run();   // docker rm -f kills too; the stop has not ended until it has
        }
    }

    /** The memory eviction, or null when it is off (for health reporting). */
    public com.navercorp.cubridqa.builder.exec.MemoryEviction getMemoryEviction() {
        return memoryEviction;
    }

    private static DevicePressure createDevicePressure(Config config) {
        String device = config.getAdmissionIoDevice();
        if (device.isEmpty() || config.isVmMode()) return null;
        DevicePressure gate = new DevicePressure(device, config.getAdmissionIoFloor(),
            config.getAdmissionIoUtilPct(), config.getAdmissionIoAwaitMs(),
            config.getAdmissionIoWindowSeconds() * 1000L, config.getAdmissionIoSettleSeconds() * 1000L,
            config.getAdmissionIoSettleUtilPct(), config.getAdmissionIoSettleAwaitMs());
        java.util.concurrent.ScheduledExecutorService sampler =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "device-pressure-sampler");
                t.setDaemon(true);
                return t;
            });
        sampler.scheduleAtFixedRate(gate::sample, 0, 1, java.util.concurrent.TimeUnit.SECONDS);
        Logger.getLogger(TestOrchestrator.class.getName()).info(String.format(
            "Device-pressure admission on %s: floor %d, util >= %.0f%% and write await >= %.1f ms over %d s, settle %d s while util >= %.0f%% and write await >= %.1f ms",
            device, config.getAdmissionIoFloor(), config.getAdmissionIoUtilPct(), config.getAdmissionIoAwaitMs(),
            config.getAdmissionIoWindowSeconds(), config.getAdmissionIoSettleSeconds(),
            config.getAdmissionIoSettleUtilPct(), config.getAdmissionIoSettleAwaitMs()));
        return gate;
    }

    private static void warnFloorTooHigh(String key, long floorMb) {
        String warning = HostPressure.floorTooHigh(key, floorMb, HostPressure.memTotalMb());
        if (warning != null) Logger.getLogger(TestOrchestrator.class.getName()).warning(warning);
    }

    private static HostPressure createHostPressure(Config config) {
        long mem = config.getAdmissionMemAvailFloorMb();
        int dev = config.getAdmissionRamDeviceMaxPct();
        long disk = config.getAdmissionDiskFreeMinGb();
        long swap = config.getAdmissionSwapFreeMinMb();
        if (config.isVmMode() || !HostPressure.anyLimit(mem, dev, disk, swap)) return null;
        warnFloorTooHigh("admission_mem_avail_floor_mb", mem);
        String scratch = config.getShellScratchDir();
        java.util.function.Supplier<String> mmStat = scratch.isEmpty() ? () -> null
            : () -> com.navercorp.cubridqa.builder.exec.ShellScratch.deviceMemoryStat(Paths.get(scratch));
        HostPressure gate = new HostPressure(mem, dev, disk, swap, config.getAdmissionHostFloor(),
            config.isAdmissionHostLogOnly(), HostPressure.system(mmStat, config.getWorkDir()), System::currentTimeMillis);
        Logger.getLogger(TestOrchestrator.class.getName()).info(String.format(
            "Host-pressure admission%s: MemAvailable floor %d MiB, RAM device max %d%%, disk free min %d GiB, SwapFree min %d MiB (0 = off); never below %d running",
            gate.logOnly() ? " (log only)" : "", mem, dev, disk, swap, gate.floor()));
        return gate;
    }

    /** The host-pressure gate, or null when it is off (for health reporting). */
    public HostPressure getHostPressure() {
        return hostPressure;
    }

    /** The device-pressure gate, or null when it is off (for health reporting). */
    public DevicePressure getDevicePressure() {
        return devicePressure;
    }

    /** Executor for execution_mode=vm (shell cases on a dedicated QA VM). */
    public void setVmShellExecutor(VmShellExecutor vmShellExecutor) {
        this.vmShellExecutor = vmShellExecutor;
    }

    /** Executor for SQL cases under execution_mode=vm (the VM's own CTP SQL tool). */
    public void setVmSqlExecutor(VmSqlExecutor vmSqlExecutor) {
        this.vmSqlExecutor = vmSqlExecutor;
    }

    private volatile RegressionExecutor regressionExecutor;

    public RegressionExecutor getRegressionExecutor() {
        return regressionExecutor;
    }

    /** Executor for the cases of a regression run (docs/QAHOME_REGRESSION.md). */
    public void setRegressionExecutor(RegressionExecutor executor) {
        this.regressionExecutor = executor;
    }

    /** Executor for full-suite SQL shards in Docker (one CTP run over a shard's directories). */
    public void setSqlBatchDockerExecutor(com.navercorp.cubridqa.builder.exec.SqlBatchDockerExecutor executor) {
        this.sqlBatchDockerExecutor = executor;
    }

    /**
     * Runs a test with configurable retry/repeat logic based on run_mode.
     * Now collects log file paths instead of content for multipart sending.
     */
    public JSONObject runTestWithRetry(JSONObject request, Logger testLogger) throws Exception {
        if (request.has("regression")) {
            // A case of a regression run runs once, on disk: its runner decides what runs again
            request = new JSONObject(request.toString());
            request.put("runMode", "fixed-runs");
            request.put("minRuns", 1);
            request.put("maxRuns", 1);
            request.remove("timeBudgetMs");
            request.put("shellStorage", "disk");
            request.remove("keepAlive");
        }
        String storage = ShellStorage.validate(request.optString("shellStorage", "disk"),
            "shell".equals(request.optString("testType", "shell")) && useDocker && !config.isVmMode()
            && !request.optBoolean("keepAlive", false));
        // Generate unique test ID for tracking
        String testId = generateTestId(request);
        String testKey = request.optString("testKey", "unknown");
        String requestId = request.optString("requestId", null);

        if (CancelledRequests.isCancelled(requestId)) {
            return cancelledResponse(requestId, "Request cancelled before reservation");
        }

        // Extract predicted demand from request
        // Pass null for NodeHardware since TestOrchestrator doesn't have access to it
        // This will use conservative defaults if no prediction is provided
        PredictedDemand predictedDemand = PredictedDemand.fromRequest(request, null);

        // Wait for resources and admit to tracker (prevents TOCTOU overload)
        boolean heavyTest = isHeavyTest(predictedDemand);   // classified on the prediction, as before
        final boolean regressionCase = request.has(RegressionOptions.FIELD);
        final boolean aloneCase = regressionCase && request.getJSONObject(RegressionOptions.FIELD).optBoolean("alone");
        final PredictedDemand booked = admissionDemand(statsKey(request, testKey), predictedDemand, testLogger)
            .withCpuAndMemoryAt(bookedPercent(regressionCase, aloneCase, memoryEviction, config));
        final PredictedDemand demand = !regressionCase || aloneCase || nodeCapacity == null ? booked
            : booked.withCpuAtMost(AdmissionFit.suiteCpuShare(nodeCapacity.getCpuMillicores() * config.getSchedulingOvercommitCpu(), config.getMaxConcurrentTests()));
        
        // Use timeout from request if available, otherwise default to 24 hours
        long reqTimeoutSec = request.optLong("timeout", 0);
        final long startWithinMs = regressionCase ? request.getJSONObject(RegressionOptions.FIELD).optLong(RegressionOptions.START_WITHIN, 0) : 0;
        long waitTimeoutMs = startWithinMs > 0 ? startWithinMs : reqTimeoutSec > 0 ? reqTimeoutSec * 1000L : 24 * 60 * 60 * 1000L;
        
        String[] heldBy = new String[1];
        boolean reserved = waitForReservation(testId, testKey, regressionCase, aloneCase, demand, heavyTest, testLogger, waitTimeoutMs, requestId, startWithinMs > 0, heldBy);
        
        if (!reserved) {
            if (CancelledRequests.isCancelled(requestId)) {
                return cancelledResponse(requestId, "Request cancelled while waiting for resources");
            } else {
                JSONObject response = new JSONObject();
                response.put("status", "rejected");
                response.put("error", "No capacity - node oversubscribed (timeout waiting for resources)");
                if (startWithinMs > 0) {
                    response.put(RegressionOptions.NO_ROOM, heldBy[0] == null ? "" : heldBy[0]);
                }
                return response;
            }
        }

        java.util.concurrent.ExecutorService attemptPool = null;
        try {
            // Unified execution semantics (v2): minRuns, maxRuns, optional timeBudgetMs
            String runMode = request.optString("runMode", "until-pass").toLowerCase();
        if (!runMode.equals("until-pass") && !runMode.equals("until-fail") && !runMode.equals("fixed-runs")) {
            testLogger.warning("Invalid run_mode '" + runMode + "' in request. Using default 'until-pass'");
            runMode = "until-pass";
        }

        int minRuns = Math.max(1, request.optInt("minRuns", 1));
        int maxRuns = Math.max(minRuns, request.optInt("maxRuns", minRuns));
        Long timeBudgetMs = null;
        if (request.has("timeBudgetMs")) {
            long tb = request.optLong("timeBudgetMs", -1);
            if (tb >= 1) timeBudgetMs = tb;
        }

        JSONObject lastResponse = null;
        List<Path> attemptLogFiles = new ArrayList<>();
        JSONArray attemptLogMetadata = new JSONArray();
        JSONArray storageRuns = new JSONArray();
        long startTime = System.currentTimeMillis();
        boolean sawFailure = false;
        boolean sawPass = false;

        testLogger.info("Starting test execution with mode '" + runMode + "', minRuns=" + minRuns + ", maxRuns=" + maxRuns + (timeBudgetMs != null ? ", timeBudgetMs=" + timeBudgetMs : ""));

        // fixed-runs wants every run whatever the others say, so they need not wait for each other
        // (85% of shell requests ask for 2-3 runs). Opt-in (attempt_parallelism > 1). Run 1 uses this
        // test's reservation; every further run takes its own through the same admission queue, so
        // no container runs unaccounted, and it starts only when the node admits it. Verdicts are
        // still read in run order below.
        final java.util.Map<Integer, java.util.concurrent.Future<RunOutcome>> launched = new java.util.HashMap<>();
        int parallelism = attemptParallelism(request, runMode, maxRuns, timeBudgetMs);
        if (parallelism > 1) {
            attemptPool = java.util.concurrent.Executors.newFixedThreadPool(parallelism, r -> {
                Thread t = new Thread(r, "attempt-runner");
                t.setDaemon(true);
                return t;
            });
            final String contextRequestId = com.navercorp.cubridqa.builder.logging.RequestContext.getRequestId();
            final String requestText = request.toString();
            testLogger.info("Running " + maxRuns + " runs, up to " + parallelism + " at a time, each with its own reservation");
            for (int n = 1; n <= maxRuns; n++) {
                final int run = n;
                launched.put(n, attemptPool.submit(() -> {
                    com.navercorp.cubridqa.builder.logging.RequestContext.setRequestId(contextRequestId);
                    String runId = testId + "#run" + run;
                    boolean ownReservation = false;
                    try {
                        if (run > 1) {
                            ownReservation = waitForReservation(runId, testKey, regressionCase, aloneCase, demand, heavyTest, testLogger, waitTimeoutMs, requestId, false, new String[1]);
                            if (!ownReservation) {
                                throw new IllegalStateException(CancelledRequests.isCancelled(requestId)
                                    ? "Request cancelled" : "No capacity for run " + run);
                            }
                        }
                        if (CancelledRequests.isCancelled(requestId)) {
                            throw new IllegalStateException("Request cancelled");
                        }
                        JSONObject parallelRequest = new JSONObject(requestText);
                        parallelRequest.put("attemptNumber", run);
                        parallelRequest.remove("observedPeakMemMb"); // only the tester sets it
                        parallelRequest.remove("useRamDisk");
                        double peak = observedPeakMemMb(testKey);
                        if (peak > 0) parallelRequest.put("observedPeakMemMb", peak);
                        parallelRequest.remove("caseTimeoutMinutes"); // only the tester sets it
                        int caseTimeout = caseTimeoutMinutes(testKey);
                        if (caseTimeout > 0) parallelRequest.put("caseTimeoutMinutes", caseTimeout);
                        return runTest(parallelRequest, testLogger);
                    } finally {
                        if (ownReservation) {
                            releaseSlot(heavyTest);
                            runningTestTracker.unregister(runId);
                            synchronized (reservationLock) {
                                reservationLock.notifyAll();
                            }
                        }
                        com.navercorp.cubridqa.builder.logging.RequestContext.clear();
                    }
                }));
            }
        }

        int attempt = 0;
        while (true) {
            if (CancelledRequests.isCancelled(requestId)) {
                return cancelledResponse(requestId, "Request cancelled before test attempt");
            }
            attempt++;
            if (attempt > maxRuns) break; // Guard, should not happen due to checks after attempt

            if (maxRuns > 1) {
                testLogger.info("Running test attempt " + attempt + "/" + maxRuns + " (mode: " + runMode + ")");
            }

            JSONObject requestWithAttempt = new JSONObject(request.toString());
            requestWithAttempt.put("attemptNumber", attempt);
            requestWithAttempt.remove("observedPeakMemMb"); // only the tester sets it, from its own stats
            double observedPeak = observedPeakMemMb(testKey);
            if (observedPeak > 0) requestWithAttempt.put("observedPeakMemMb", observedPeak);
            requestWithAttempt.remove("observedWriteMb"); // only the tester sets it, from its own stats
            if (regressionCase) requestWithAttempt.put("observedWriteMb", observedWriteMb(testKey));
            requestWithAttempt.remove("caseTimeoutMinutes"); // only the tester sets it, from its own stats
            int caseTimeout = caseTimeoutMinutes(testKey);
            if (caseTimeout > 0) requestWithAttempt.put("caseTimeoutMinutes", caseTimeout);

            RunOutcome outcome;
            try {
                requestWithAttempt.remove("useRamDisk"); // only the tester may grant a slot
                boolean ram = !"disk".equals(storage) && optimizedDockerExecutor != null
                    && config.isOptimizedDockerEnabled() && shellStorage.acquire();
                if (!ram && "ramdisk".equals(storage)) {
                    outcome = storageError("No RAM disk slot available or insufficient memory");
                } else if (ram) {
                    try {
                        requestWithAttempt.put("useRamDisk", true);
                        outcome = runStorageCase(requestWithAttempt, testLogger);
                    } finally {
                        requestWithAttempt.remove("useRamDisk");
                        shellStorage.release();
                    }
                    String first = outcome.response.optString("status", "execution_error");
                    if (ShellStorage.confirm(storage, first) && !CancelledRequests.isCancelled(requestId)) {
                        addStorageRun(outcome, "ramdisk", attempt, storageRuns, attemptLogFiles, attemptLogMetadata);
                        if ("fail".equals(first) || "execution_error".equals(first)) sawFailure = true;
                        recordObservation(outcome.testRequest, outcome.result, testLogger);
                        testLogger.info("Confirming RAM disk " + first + " on disk in attempt " + attempt);
                        outcome = runStorageCase(requestWithAttempt, testLogger);
                        ram = false;
                    }
                } else {
                    java.util.concurrent.Future<RunOutcome> inFlight = launched.get(attempt);
                    if (inFlight == null) {
                        outcome = runTest(requestWithAttempt, testLogger);
                    } else {
                        try {
                            outcome = inFlight.get();
                        } catch (java.util.concurrent.ExecutionException ee) {
                            Throwable cause = ee.getCause();
                            throw cause instanceof Exception ? (Exception) cause : new RuntimeException(cause);
                        }
                    }
                }
                if (!"disk".equals(storage)) {
                    addStorageRun(outcome, ram ? "ramdisk" : ("ramdisk".equals(storage) ? "unavailable" : "disk"),
                        attempt, storageRuns, attemptLogFiles, attemptLogMetadata);
                    outcome.response.put("storageRuns", storageRuns);
                }
            } catch (Exception e) {
                if (lastResponse == null) {
                    throw e;  // nothing to keep: TestHandler answers execution_error, as before
                }
                // A later attempt that could not run (disk full staging CTP, a cancel deleting the
                // request's tests/ directory) threw past the attempts before it, whose verdicts
                // and logs were then lost with the HTTP 500
                testLogger.log(Level.WARNING, "Attempt " + attempt + " could not run", e);
                JSONObject failed = new JSONObject(lastResponse.toString());
                failed.put("status", CancelledRequests.isCancelled(requestId) ? "cancelled" : TestStatus.EXECUTION_ERROR.getValue());
                failed.put("message", "Attempt " + attempt + " could not run: " + e.getMessage());
                outcome = new RunOutcome(null, null, failed);
            }
            JSONObject attemptResponse = outcome.response;
            lastResponse = attemptResponse;
            String status = attemptResponse.optString("status", "");

            // Collect log file metadata
            if (attemptResponse.has("logFilePath")) {
                Path logPath = Paths.get(attemptResponse.getString("logFilePath"));
                attemptLogFiles.add(logPath);
                JSONObject attemptMeta = new JSONObject();
                attemptMeta.put("attempt", attempt);
                attemptMeta.put("logFileName", attemptResponse.optString("logFileName", logPath.getFileName().toString()));
                attemptMeta.put("status", status);
                attemptLogMetadata.put(attemptMeta);
                attemptResponse.remove("logFilePath");
            }

            // Extra artifacts (SQL diffs, case bundles): their metadata entries carry artifactType so
            // the report can render them; the Builder fetches each file by logFileName.
            if (attemptResponse.has("artifactMetadata")) {
                try {
                    JSONArray artifactMetadata = attemptResponse.getJSONArray("artifactMetadata");
                    for (int i = 0; i < artifactMetadata.length(); i++) {
                        JSONObject meta = artifactMetadata.getJSONObject(i);
                        if (!meta.has("attempt")) {
                            meta.put("attempt", attempt);
                        }
                        attemptLogMetadata.put(meta);
                    }
                } catch (Exception ignore) {
                }
                attemptResponse.remove("artifactMetadata");
            }

            // Track failures and passes to decide flakiness later
            boolean isPass = TestStatus.PASS.getValue().equalsIgnoreCase(status);
            // Only verdicts on the case count toward flakiness. An attempt that never ran it (no
            // package, no environment, an install that failed, a cancel) says nothing about it: a
            // package download failure then a pass was reported flaky, and in until-fail mode
            // environment errors alone counted as a reproduced failure. execution_error stays:
            // it includes timeouts, which CTP fails like any NOK.
            boolean couldNotRun = TestStatus.ENVIRONMENT_ERROR.getValue().equalsIgnoreCase(status) ||
                                  TestStatus.BUILD_ERROR.getValue().equalsIgnoreCase(status) ||
                                  "cancelled".equalsIgnoreCase(status);
            boolean isFailLike = !isPass && !couldNotRun && !status.equalsIgnoreCase("started");  // unknown statuses are fail-like
            
            if (isFailLike) {
                sawFailure = true;
            }
            if (isPass) {
                sawPass = true;
            }

            // For keepAlive runs where tester returns 'started', end immediately
            recordObservation(outcome.testRequest, outcome.result, testLogger);

            if ("started".equalsIgnoreCase(status)) {
                attemptResponse.put("attempts", attempt);
                attemptResponse.put("attemptLogMetadata", attemptLogMetadata);
                // Note: keepAlive mode doesn't check for flakiness since it's not meant for testing
                return attemptResponse;
            }

            // Stop conditions (first true wins):
            // 1) attempt == maxRuns
            if (attempt >= maxRuns) break;

            // 2) time_budget_ms reached
            if (timeBudgetMs != null && (System.currentTimeMillis() - startTime) >= timeBudgetMs) {
                testLogger.info("Time budget reached after attempt " + attempt + "; stopping");
                break;
            }

            // 3) until-pass early exit after minRuns on PASS
            // For flaky detection: only exit early if we have confidence about the test's behavior
            if (runMode.equals("until-pass") && attempt >= minRuns && isPass) {
                // If we've seen both pass and failure, mark as flaky and exit
                if (sawFailure && sawPass) {
                    attemptResponse.put("attempts", attempt);
                    attemptResponse.put("flaky", true);
                    attemptResponse.put("status", "flaky");  // Override status to indicate flakiness
                    testLogger.info("Test marked as flaky - saw both pass and failure in " + attempt + " attempts");
                    attemptResponse.put("attemptLogMetadata", attemptLogMetadata);
                    return attemptResponse;
                }
                // If we've only seen passes and we have sufficient data, exit as stable
                else if (!sawFailure && attempt >= minRuns) {
                    attemptResponse.put("attempts", attempt);
                    testLogger.info("Test appears stable - only passes in " + attempt + " attempts");
                    attemptResponse.put("attemptLogMetadata", attemptLogMetadata);
                    return attemptResponse;
                }
                // If we've only seen failures + this pass, continue running to see if it's consistently passing now
                // If we've only seen one pass so far, continue to gather more data for confidence
                // (don't exit early - let it run more attempts to gather more data)
            }

            // 4) until-fail early exit after minRuns on FAIL-like
            // For flaky detection: only exit early if we have confidence about the test's behavior
            if (runMode.equals("until-fail") && attempt >= minRuns && isFailLike) {
                // If we've seen both pass and failure, mark as flaky and exit
                if (sawFailure && sawPass) {
                    attemptResponse.put("attempts", attempt);
                    attemptResponse.put("flaky", true);
                    attemptResponse.put("status", "flaky");  // Override status to indicate flakiness
                    testLogger.info("Test marked as flaky in until-fail mode - saw both pass and failure in " + attempt + " attempts");
                    attemptResponse.put("attemptLogMetadata", attemptLogMetadata);
                    return attemptResponse;
                }
                // If we've only seen failures and we have sufficient data (at least 2 failures), exit as reproducible
                else if (!sawPass && attempt >= Math.max(2, minRuns)) {
                    attemptResponse.put("attempts", attempt);
                    testLogger.info("Test failure reproduced - only failures in " + attempt + " attempts (reproduce mode)");
                    attemptResponse.put("attemptLogMetadata", attemptLogMetadata);
                    return attemptResponse;
                }
                // If we've only seen passes + this failure, continue running to see if it's consistently failing now
                // If we've only seen one failure so far, continue to gather more data for confidence
                // (don't exit early - let it run more attempts to gather more data)
            }

            // fixed-runs ignores early exits 3) & 4), continue to next attempt
        }

        // A cancel during the last attempt: the request is over, not flaky or failed
        if (CancelledRequests.isCancelled(requestId)) {
            return cancelledResponse(requestId, "Request cancelled");
        }

        // Completed due to maxRuns or time budget
        JSONObject finalResponse = lastResponse != null ? new JSONObject(lastResponse.toString()) : new JSONObject();
        finalResponse.put("attempts", Math.max(1, attempt));
        finalResponse.put("attemptLogMetadata", attemptLogMetadata);
        finalResponse.put("runMode", runMode);
        
        // Synchronously verify all log files are accessible before sending response
        verifyAllLogFilesAccessible(attemptLogFiles, testLogger);

        // Check for flakiness when completing without early exit
        if (runMode.equals("until-pass") && sawFailure && sawPass) {
            finalResponse.put("flaky", true);
            finalResponse.put("status", "flaky");  // Override status to indicate flakiness
            testLogger.info("Test marked as flaky - saw both pass and failure across " + attempt + " attempts");
        }

        if (runMode.equals("until-fail")) {
            // Check for flakiness first
            if (sawFailure && sawPass) {
                finalResponse.put("flaky", true);
                finalResponse.put("status", "flaky");  // Override status to indicate flakiness
                testLogger.info("Test marked as flaky in until-fail mode - saw both pass and failure");
            }
            // Only set "could not reproduce" summary if we didn't see any failures at all
            else if (!sawFailure) {
                testLogger.info("Test did not fail after " + attempt + " attempts (reproduce mode)");
                finalResponse.put("summary", "Could not reproduce failure after " + attempt + " attempts");
            }
        } else if (runMode.equals("fixed-runs")) {
            testLogger.info("Completed " + attempt + " run(s)");
            finalResponse.put("summary", "Completed " + attempt + " runs");
            // Check for flakiness in fixed-runs mode too
            if (sawFailure && sawPass) {
                finalResponse.put("flaky", true);
                finalResponse.put("status", "flaky");  // Override status to indicate flakiness
                testLogger.info("Test marked as flaky in fixed-runs mode - saw both pass and failure");
            }
        }

            return finalResponse;
        } finally {
            if (attemptPool != null) {
                // Run 1 uses this test's reservation: it must have ended before the slot is released
                // (a cancel stops the containers, so the runners return soon)
                attemptPool.shutdownNow();
                try {
                    if (!attemptPool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS)) {
                        testLogger.warning("Runs of " + testKey + " still ending after 60 s; releasing its reservation");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            // Release concurrency slot
            placedTests.remove(testId);
            releaseSlot(heavyTest);
            
            // Unregister test from tracker (releases reserved capacity)
            runningTestTracker.unregister(testId);
            
            // Notify waiting threads that capacity/slots are available
            synchronized (reservationLock) {
                reservationLock.notifyAll();
            }
        }
    }
    
    /**
     * Synchronously verify that all log files are accessible via HTTP before sending response.
     * This ensures the builder can fetch them immediately without timing issues.
     */
    private void verifyAllLogFilesAccessible(List<Path> logFiles, Logger testLogger) {
        if (logFiles == null || logFiles.isEmpty()) {
            return; // Nothing to verify
        }
        
        testLogger.info("Verifying " + logFiles.size() + " log files are accessible before sending response...");
        
        // Create a LogLocator to test file accessibility
        com.navercorp.cubridqa.builder.logs.LogLocator logLocator = 
            new com.navercorp.cubridqa.builder.logs.LogLocator();
        
        int timeoutSeconds = config.getLogFileVerificationTimeoutSeconds();
        long startTime = System.currentTimeMillis();
        long timeoutMs = timeoutSeconds * 1000L;
        
        // Verify each log file
        for (Path logFile : logFiles) {
            String fileName = logFile.getFileName().toString();
            testLogger.info("Verifying log file accessibility: " + fileName);
            
            boolean verified = false;
            int attempts = 0;
            
            while (!verified && (System.currentTimeMillis() - startTime) < timeoutMs) {
                attempts++;
                
                try {
                    Path foundFile = logLocator.findLogFile(fileName);
                    if (foundFile != null && Files.exists(foundFile) && Files.isReadable(foundFile)) {
                        // Additional check: try to read file size to ensure it's fully written
                        long fileSize = Files.size(foundFile);
                        testLogger.info("Log file verified accessible: " + fileName + 
                                       " (" + fileSize + " bytes, attempt " + attempts + ")");
                        verified = true;
                        break;
                    }
                } catch (Exception e) {
                    testLogger.fine("Log file verification attempt " + attempts + " failed for " + fileName + ": " + e.getMessage());
                }
                
                // Wait before next attempt (exponential backoff: 100ms, 200ms, 400ms, etc.)
                try {
                    long delay = Math.min(100L * (1L << (attempts - 1)), 1000L); // Cap at 1 second
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    testLogger.warning("Log file verification interrupted for " + fileName);
                    return;
                }
            }
            
            if (!verified) {
                testLogger.warning("Log file verification timed out after " + timeoutSeconds + 
                                  "s for: " + fileName + " (attempts: " + attempts + ")");
            }
        }
        
        testLogger.info("Log file verification completed");
    }

    private RunOutcome storageError(String message) {
        return new RunOutcome(null, null, new JSONObject()
            .put("status", TestStatus.ENVIRONMENT_ERROR.getValue()).put("message", message));
    }

    private RunOutcome runStorageCase(JSONObject request, Logger log) throws Exception {
        try {
            return runTest(request, log);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            log.log(Level.WARNING, "Shell storage execution failed", e);
            return storageError("Shell storage execution failed: " + e.getMessage());
        }
    }

    private void addStorageRun(RunOutcome outcome, String storage, int attempt, JSONArray runs,
                               List<Path> files, JSONArray metadata) {
        JSONObject response = outcome.response;
        JSONObject row = new JSONObject().put("attempt", attempt).put("storage", storage)
            .put("status", response.optString("status", "execution_error"));
        if (response.has("logFilePath")) {
            Path path = Paths.get(response.getString("logFilePath"));
            files.add(path);
            row.put("logFileName", path.getFileName().toString());
            metadata.put(row);
            response.remove("logFilePath");
        }
        runs.put(row);
    }

    /**
     * How much of its expected CPU and memory a test counts in the tester's books: a case of a suite
     * regression_reserve_percent, where the memory eviction can stop it; every other test all of it.
     */
    public static int bookedPercent(boolean regression, boolean alone, com.navercorp.cubridqa.builder.exec.MemoryEviction eviction,
                                    com.navercorp.cubridqa.builder.BuilderConfig config) {
        return regression && !alone && eviction != null && !eviction.logOnly() ? config.getRegressionReservePercent() : 100;
    }

    /** Where the statistics of this request's test are: a regression run's have a series of their own. */
    private String statsKey(JSONObject request, String testKey) {
        return testStatsStore == null || !request.has(RegressionOptions.FIELD) ? testKey
            : testStatsStore.keyIn(RegressionOptions.statsSeries(request.optString("buildType")), testKey);
    }

    /**
     * The demand the tester reserves for a test. With admission_memory_source=peak the memory is
     * raised to the tester's observed peak for the test (x admission_memory_peak_factor): the
     * builder's prediction is a mean at high confidence and understates what the test needs at
     * its peak. Default (predicted): unchanged.
     */
    private PredictedDemand admissionDemand(String testKey, PredictedDemand demand, Logger logger) {
        if (!config.isAdmissionMemoryFromPeak() || testStatsStore == null) return demand;
        try {
            com.navercorp.cubridqa.builder.tester.stats.TestStats stats = testStatsStore.getStats(testKey);
            double peakMb = stats != null ? stats.getMaxMemMbPeak() : -1;
            if (peakMb <= 0) return demand;
            long reserve = (long) (peakMb * config.getAdmissionMemoryPeakFactor() * 1024.0 * 1024.0);
            PredictedDemand raised = demand.withMemBytesAtLeast(reserve);
            if (raised != demand) {
                logger.fine(String.format("Admission memory from observed peak %.1f MB: reserving %d MB instead of %d MB",
                        peakMb, raised.getMemBytes() / (1024 * 1024), demand.getMemBytes() / (1024 * 1024)));
            }
            return raised;
        } catch (RuntimeException e) {
            return demand;
        }
    }

    /** The tester's observed memory peak for a test (MiB), or -1; only read for peak limits. */
    private double observedPeakMemMb(String testKey) {
        if (!config.isDockerEnforceMemoryLimits() || !config.isDockerMemoryLimitFromPeak() || testStatsStore == null) return -1;
        try {
            com.navercorp.cubridqa.builder.tester.stats.TestStats stats = testStatsStore.getStats(testKey);
            return stats != null && stats.getMaxMemMbPeak() > 0 ? stats.getMaxMemMbPeak() : -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * What a regression case writes by the tester's observations (MiB), or -1. From the runs of other requests, for a
     * regression case hides its writes (ShellScratch.hidesWrites) and its own series knows no real rate.
     */
    private long observedWriteMb(String testKey) {
        com.navercorp.cubridqa.builder.tester.stats.TestStats stats = testStatsStore == null ? null : testStatsStore.getStats(testKey);
        return stats == null ? -1
            : com.navercorp.cubridqa.builder.exec.ShellScratch.predictedWriteMb((long) (stats.getAvgIoMbPerSecMean() * 1024 * 1024), (long) stats.getDurationEwmaMs());
    }

    /** Per-case shell timeout from the tester's longest observed time (shell_case_timeout_factor), or -1. */
    private int caseTimeoutMinutes(String testKey) {
        if (config.getShellCaseTimeoutFactor() <= 0 || testStatsStore == null) return -1;
        try {
            com.navercorp.cubridqa.builder.tester.stats.TestStats stats = testStatsStore.getStats(testKey);
            return stats == null ? -1
                : com.navercorp.cubridqa.builder.exec.CaseTimeout.minutes(stats.getDurationMaxMs(), config);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * One run of the case. With shell_evict_mem_avail_floor_mb set, a Docker shell run that the
     * memory eviction stops is run again from the start once there is room (MemoryEviction); the
     * caller's reservation stays held meanwhile, so one case fewer runs. The stopped run's
     * verdict, logs and statistics are dropped; the response counts the stops (memoryEvictions)
     * and lists them (memoryEvictionLog).
     */
    private RunOutcome runTest(JSONObject requestJson, Logger testLogger) throws Exception {
        com.navercorp.cubridqa.builder.exec.MemoryEviction eviction = memoryEviction;
        if (eviction == null || !"shell".equals(requestJson.optString("testType", "shell"))
                || requestJson.optBoolean("keepAlive", false) || requestJson.has("sqlBatch")) {
            return runTestOnce(requestJson, testLogger);
        }
        String testKey = requestJson.optString("testKey", "unknown");
        String requestId = requestJson.optString("requestId", null);
        JSONArray stops = new JSONArray();
        while (true) {
            com.navercorp.cubridqa.builder.exec.MemoryEviction.Run run = eviction.begin(testKey, stops.length());
            RunOutcome outcome = null;
            boolean evicted;
            try {
                outcome = runTestOnce(requestJson, testLogger);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                if (!run.evicted()) throw e;
                testLogger.info("The stopped run ended with " + e);   // its result is dropped anyway
            } finally {
                evicted = eviction.end(run);
            }
            if (evicted && outcome != null && cameToItsEnd(outcome.response)) {
                testLogger.info("Stopped under memory pressure when it was over already, or had found a crash: its result counts");
                evicted = false;
            }
            if (!evicted) {
                if (stops.length() > 0 && outcome != null && outcome.response != null) {
                    outcome.response.put("memoryEvictions", stops.length());
                    outcome.response.put("memoryEvictionLog", stops);
                }
                return outcome;
            }
            double needMb = Math.max(run.memAtEvictMb(), observedPeakMb(statsKey(requestJson, testKey)));
            JSONObject stop = new JSONObject()
                .put("at", Instant.ofEpochMilli(run.evictedAtMs()).toString())
                .put("container", run.container())
                .put("memMb", Math.round(run.memAtEvictMb()))
                .put("memAvailMb", run.availAtEvictMb())
                .put("ranSeconds", Math.round(run.runningAtEvictMs() / 1000.0));
            testLogger.warning(String.format(
                "Stopped under memory pressure after %.0f s (MemAvailable %d MiB, the case used %.0f MiB); this result is dropped and the case runs again when about %.0f MiB more is free",
                run.runningAtEvictMs() / 1000.0, run.availAtEvictMb(), run.memAtEvictMb(), needMb));
            long waitStart = System.currentTimeMillis();
            String reason = eviction.awaitRestart(run, needMb, () -> CancelledRequests.isCancelled(requestId));
            stop.put("waitedSeconds", Math.round((System.currentTimeMillis() - waitStart) / 1000.0));
            stops.put(stop);
            if (reason == null) {
                return new RunOutcome(null, null, cancelledResponse(requestId,
                    "Request cancelled while the case waited to run again after a memory eviction"));
            }
            testLogger.info("Running " + testKey + " again after memory eviction " + stops.length() + " (" + reason + ")");
        }
    }

    /**
     * Whether a stopped regression case has an answer all the same: the stop came after its last check, or the case had
     * found a crash before. To run it again would hide that crash: a case with a core never runs twice.
     */
    public static boolean cameToItsEnd(JSONObject response) {
        JSONObject answer = response == null ? null : response.optJSONObject(RegressionOptions.FIELD);
        return answer != null && answer.optBoolean("caseRan") && answer.optString("fault").isEmpty();
    }

    /** The tester's observed memory peak of a test (MiB), or -1 (for memory eviction). */
    private double observedPeakMb(String testKey) {
        if (testStatsStore == null) return -1;
        try {
            com.navercorp.cubridqa.builder.tester.stats.TestStats stats = testStatsStore.getStats(testKey);
            return stats != null && stats.getMaxMemMbPeak() > 0 ? stats.getMaxMemMbPeak() : -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private RunOutcome runTestOnce(JSONObject requestJson, Logger testLogger) throws Exception {
        TestRequest testRequest = new TestRequest(requestJson);
        Path workDir = Files.createTempDirectory(Paths.get(config.getWorkDir()), "test_");
        testLogger.info("Working directory: " + workDir);
        
        boolean keepAliveRequested = testRequest.isKeepAlive();
        try {
            // A full-suite SQL shard: one CTP SQL run over its directories (the VM's CTP on a VM
            // tester, the test image's entrypoint in Docker), as cubridci runs its shards
            if (testRequest.isSqlBatch()) {
                TestResult result;
                if (config.isVmMode()) {
                    if (vmSqlExecutor == null) {
                        throw new IllegalStateException("execution_mode=vm but no VM SQL executor is configured");
                    }
                    testLogger.info("Running full-suite SQL shard " + testRequest.getSqlBatchShard() + " on this VM (ctp.sh sql)");
                    result = vmSqlExecutor.executeBatch(testRequest, workDir, testLogger);
                } else if (sqlBatchDockerExecutor != null && useDocker && isDockerAvailable()) {
                    result = sqlBatchDockerExecutor.execute(testRequest, workDir, testLogger);
                } else {
                    result = TestResult.builder()
                        .testName(testRequest.getTestName())
                        .commit(testRequest.getCommit())
                        .commitShort(testRequest.getCommitShort())
                        .status(TestStatus.ENVIRONMENT_ERROR)
                        .message("A full-suite SQL shard needs Docker on this tester node")
                        .timestamp(System.currentTimeMillis())
                        .build();
                }
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            }
            // SQL testcases: the VM's own CTP on a VM tester, else a dedicated Docker path (no direct fallback)
            if (testRequest.isSqlTest() && config.isVmMode()) {
                if (vmSqlExecutor == null) {
                    throw new IllegalStateException("execution_mode=vm but no VM SQL executor is configured");
                }
                testLogger.info("Using VM SQL execution (the VM's CTP SQL tool, one case at a time)");
                TestResult result = vmSqlExecutor.execute(testRequest, workDir, testLogger);
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            }
            if (testRequest.isSqlTest()) {
                if (sqlDockerExecutor == null || !useDocker || !isDockerAvailable()) {
                    TestResult result = TestResult.builder()
                        .testName(testRequest.getTestName())
                        .commit(testRequest.getCommit())
                        .commitShort(testRequest.getCommitShort())
                        .status(TestStatus.ENVIRONMENT_ERROR)
                        .message("SQL test execution requires Docker on this tester node")
                        .timestamp(System.currentTimeMillis())
                        .build();
                    return new RunOutcome(testRequest, result, convertToJSONObject(result));
                }
                TestResult result = sqlDockerExecutor.execute(testRequest, workDir, testLogger);
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            }
            if (testRequest.isRegression()) {
                TestResult result = runRegression(testRequest, workDir, testLogger);
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            }
            if (config.isVmMode()) {
                if (vmShellExecutor == null) {
                    throw new IllegalStateException("execution_mode=vm but no VM executor is configured");
                }
                testLogger.info("Using VM execution (CTP per-case steps, one case at a time)");
                TestResult result = vmShellExecutor.execute(testRequest, workDir, testLogger);
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            }
            // Check if we should use Docker for test execution
            if (useDocker && dockerManager != null && isDockerAvailable()) {
                TestResult result = executeDockerTest(testRequest, workDir, testLogger);
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            } else if (useDocker) {
                // A Docker tester must not quietly run the case on the host instead: a different
                // environment (and a shared ~/CUBRID) whose verdict would be reported as the docker run's.
                TestResult result = dockerUnavailable(testRequest, testLogger);
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            } else {
                testLogger.info("Using direct test execution");
                TestResult result = executeDirectTest(testRequest, workDir, testLogger);
                return new RunOutcome(testRequest, result, convertToJSONObject(result));
            }
        } finally {
            // Cleanup unless keep-alive requested or a keep marker is present
            try {
                if (com.navercorp.cubridqa.builder.exec.SlotRelease.takesOver(workDir)) {
                    // shell_release_slot_at_script_end: the container is still exiting; the
                    // background teardown removes the directory after it
                } else if (!keepAliveRequested && !Files.exists(workDir.resolve("KEEP_WORKSPACE"))) {
                    // Plain delete first: on a tester without passwordless sudo (VM_MODE asks only
                    // for a non-root user) the sudo-only delete failed and every workDir leaked.
                    // Files left root-owned by a container still need the privileged delete.
                    SafeIo.deleteDirectory(workDir.toFile());
                    if (Files.exists(workDir)) {
                        SafeIo.deleteDirectoryWithPrivileges(workDir.toFile(), testLogger);
                    }
                } else {
                    testLogger.info("Preserving workDir for debugging: " + workDir);
                }
            } catch (Exception ignore) {
                // best effort
            }
        }
    }

    /** A case of a regression run: its own executor, or a system fault when this tester has none. */
    private TestResult runRegression(TestRequest request, Path workDir, Logger testLogger) {
        RegressionExecutor executor = regressionExecutor;
        if (executor != null && useDocker && !config.isVmMode() && isDockerAvailable()) {
            return executor.execute(request, workDir, testLogger);
        }
        String why = executor == null ? "this tester does not run regression cases (no Docker, or VM mode)"
            : "Docker is not available on this tester";
        testLogger.severe("Regression case " + request.getTestName() + " not run: " + why);
        return TestResult.builder()
            .testName(request.getTestName())
            .commit(request.getCommit())
            .commitShort(request.getCommitShort())
            .status(TestStatus.ENVIRONMENT_ERROR)
            .message("System fault: " + why)
            .timestamp(System.currentTimeMillis())
            .regression(new JSONObject().put("caseRan", false).put("fault", why))
            .build();
    }

    private TestResult executeDockerTest(TestRequest request, Path workDir, Logger testLogger) throws Exception {
        // Try to use optimized Docker execution with pre-built images
        if (optimizedDockerExecutor != null && config.isOptimizedDockerEnabled()) {
            try {
                testLogger.info("Attempting optimized Docker execution with pre-built image...");
                TestResult result = optimizedDockerExecutor.execute(request, workDir, testLogger);
                return result;
            } catch (Exception e) {
                if (request.isRamDisk()) throw e;
                testLogger.warning("Optimized Docker execution failed, falling back to standard: " + e.getMessage());
                // Fall through to standard execution
            }
        }
        
        // Standard Docker execution
        try {
            TestResult result = standardDockerExecutor.execute(request, workDir, testLogger);
            return result;
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("Docker not available")) {
                return dockerUnavailable(request, testLogger);
            }
            throw e;
        }
    }

    private TestResult dockerUnavailable(TestRequest request, Logger testLogger) {
        testLogger.severe("Docker is configured for this tester but not available; not running the case");
        return TestResult.builder()
            .testName(request.getTestName())
            .status(TestStatus.ENVIRONMENT_ERROR)
            .message("Docker not available on the tester")
            .commit(request.getCommit() != null ? request.getCommit() : "unknown")
            .commitShort(request.getCommitShort())
            .timestamp(System.currentTimeMillis())
            .build();
    }

    private TestResult executeDirectTest(TestRequest request, Path workDir, Logger testLogger) throws Exception {
        return directExecutor.execute(request, workDir, testLogger);
    }

    /** The Tester's reply for one run; a field the Builder needs must be copied here. */
    public static JSONObject convertToJSONObject(TestResult result) {
        JSONObject json = new JSONObject();
        json.put("test", result.getTestName());
        json.put("status", result.getStatus());
        if (result.isPassWithoutOk()) {
            json.put("passWithoutOk", true);
        }
        // A full-suite shard's memory peak: the builder sizes later suites by it
        if (result.getExecutionMetrics() != null && result.getExecutionMetrics().getMemMbPeak() > 0
                && "docker_sql_batch".equals(result.getExecutionMode())) {
            json.put("memMbPeak", Math.round(result.getExecutionMetrics().getMemMbPeak()));
        }
        
        if (result.getMessage() != null) {
            json.put("message", result.getMessage());
        }
        if (result.getCommit() != null) {
            json.put("commit", result.getCommit());
        }
        if (result.getCommitShort() != null) {
            json.put("commitShort", result.getCommitShort());
        }
        if (result.getExecutionMode() != null) {
            json.put("execution_mode", result.getExecutionMode());
        }
        if (result.getExecutionTime() != null) {
            json.put("execution_time", result.getExecutionTime());
        }
        if (result.getExitCode() != null) {
            json.put("exit_code", result.getExitCode());
        }
        if (result.getTimestamp() != null) {
            json.put("timestamp", result.getTimestamp());
        }
        if (result.getContainerName() != null) {
            json.put("containerName", result.getContainerName());
        }
        if (result.getExecCommand() != null) {
            json.put("execCommand", result.getExecCommand());
        }
        if (result.getWorkspace() != null) {
            json.put("workspace", result.getWorkspace());
        }
        if (result.getRegression() != null) {
            json.put("regression", result.getRegression());
            // What the case took: the Builder's profile learns from it (BuilderTask.learn)
            TestExecutionMetrics took = result.getExecutionMetrics();
            if (took != null) {
                JSONObject figures = new JSONObject().put("duration_ms", took.getDurationMs());
                figure(figures, "cpu_pct_mean", took.getCpuPctMean());
                figure(figures, "mem_mb_mean", took.getMemMbMean());
                figure(figures, "mem_mb_peak", took.getMemMbPeak());
                figure(figures, "bytes_read_mb", took.getBytesReadMb());
                figure(figures, "bytes_write_mb", took.getBytesWriteMb());
                json.put("executionMetrics", figures);
            }
        }
        
        // Add single log file path for backward compatibility
        if (!result.getAttemptLogFiles().isEmpty()) {
            Path firstLogFile = result.getAttemptLogFiles().get(0);
            json.put("logFilePath", firstLogFile.toString());
            json.put("logFileName", firstLogFile.getFileName().toString());
        }

        // Extra artifacts (SQL answer diffs, actual/expected output, case source, ...)
        if (!result.getArtifactFiles().isEmpty()) {
            JSONArray artifactMetadata = new JSONArray();
            for (TestResult.ArtifactFile artifact : result.getArtifactFiles()) {
                JSONObject meta = new JSONObject()
                    .put("attempt", artifact.attempt)
                    .put("logFileName", artifact.path.getFileName().toString())
                    .put("artifactType", artifact.artifactType);
                if (artifact.executionEnv != null) {
                    meta.put("executionEnv", artifact.executionEnv);
                }
                artifactMetadata.put(meta);
            }
            json.put("artifactMetadata", artifactMetadata);
        }

        return json;
    }

    /** JSON has no NaN: such a figure is left out, for it must not cost the answer. */
    private static void figure(JSONObject to, String name, double value) {
        if (!Double.isNaN(value) && !Double.isInfinite(value)) to.put(name, value);
    }

    private boolean isDockerAvailable() {
        try {
            if (dockerUtils != null) {
                return (Boolean) dockerUtils.getClass()
                    .getMethod("isDockerAvailable")
                    .invoke(dockerUtils);
            }
        } catch (Exception e) {
            // Fallback to simple check
        }
        return true; // Assume available if check fails
    }

    private void recordObservation(TestRequest request, TestResult result, Logger logger) {
        if (!config.isStatsEnabled()) {
            return;
        }
        if (observationWriter == null || request == null || result == null) {
            return;
        }
        // Only runs that executed the case to a verdict describe how long and how heavy it is.
        // Cancelled runs (killed early), environment/execution/install errors, keepAlive "started"
        // and runs without a duration pulled the duration EWMA toward their truncated or timeout
        // values (a 60s test's EWMA reached ~1.1M ms).
        String status = result.getStatus() == null ? "" : result.getStatus().toLowerCase(java.util.Locale.ROOT);
        TestExecutionMetrics measured = result.getExecutionMetrics();
        if (!("pass".equals(status) || "fail".equals(status)) || measured == null || measured.getDurationMs() <= 0) {
            logger.fine("Not recording stats for status '" + status + "' of " + request.getTestName());
            return;
        }
        try {
            TestExecutionMetrics metrics = measured;
            String testKey = firstNonEmpty(request.getTestPath(), request.getTestName());
            String series = request.getRegression() == null ? "" : RegressionOptions.statsSeries(request.getBuildType());
            TestObservation.Builder builder = TestObservation.builder()
                .testKey(series + (testKey != null ? testKey : request.getTestName()))
                .commit(firstNonEmpty(result.getCommit(), request.getCommit()))
                .baseline(firstNonEmpty(request.getBaselineShort(), request.getBaseline()))
                .executor(firstNonEmpty(result.getExecutionMode(), useDocker ? "docker" : "direct"))
                .status(result.getStatus())
                .attempts(Math.max(result.getAttempts(), request.getAttemptNumber()))
                .imageTag(metrics.getDockerImage())
                .buildPackage(firstNonEmpty(metrics.getBuildPackageName(), request.getBuildPackage()))
                .durationMs(metrics.getDurationMs())
                .cpuPctMean(metrics.getCpuPctMean())
                .cpuPctPeak(metrics.getCpuPctPeak())
                .memMbMean(metrics.getMemMbMean())
                .memMbPeak(metrics.getMemMbPeak())
                .ioMbPerSecMean(metrics.getIoMbPerSecMean())
                .iopsMean(metrics.getIopsMean())
                .netMbPerSecMean(metrics.getNetMbPerSecMean())
                .bytesReadMb(metrics.getBytesReadMb())
                .bytesWriteMb(metrics.getBytesWriteMb())
                .dockerImageCached(metrics.isDockerImageCached())
                .packageCached(metrics.isPackageCached())
                .metricsComplete(metrics.isMetricsComplete())
                .extra("attemptNumber", request.getAttemptNumber());

            long logSizeBytes = metrics.getLogSizeBytes();
            if (logSizeBytes >= 0) {
                long kb = Math.max(0L, (logSizeBytes + 1023) / 1024);
                builder.logSizeKb(kb);
            }
            if (result.getTimestamp() != null) {
                builder.timestamp(Instant.ofEpochMilli(result.getTimestamp()));
            }
            TestObservation obs = builder.build();

            // Write to old gzipped WAL for backward compatibility (if needed)
            observationWriter.recordObservation(obs);

            // Write to new segmented WAL via TestStatsStore (also updates in-memory stats)
            // Pass requestId from builder request for request journal tracking
            if (testStatsStore != null) {
                testStatsStore.recordObservation(obs, request.getRequestId());
            }
        } catch (Exception e) {
            logger.fine("Failed to record test observation: " + e.getMessage());
        }
    }

    public static class QueueToken implements Comparable<QueueToken> {
        final String testId;
        final String testKey;
        final boolean regression;
        /** A failed case of a regression run, once more: it needs a disk that is not slow. */
        final boolean alone;
        final long durationMs;
        final long timestamp;

        /**
         * A case of a suite that has waited this long goes first. The Builder takes a case without an answer for lost after
         * five hours and the case's own limit (RegressionOptions.readTimeoutMs).
         */
        public static final long LONG_WAIT_NANOS = java.util.concurrent.TimeUnit.HOURS.toNanos(2);

        public QueueToken(String testId, String testKey, boolean regression, boolean alone, long durationMs) {
            this(testId, testKey, regression, alone, durationMs, System.nanoTime());
        }

        /** @param since when it came, by System.nanoTime() */
        public QueueToken(String testId, String testKey, boolean regression, boolean alone, long durationMs, long since) {
            this.testId = testId;
            this.testKey = testKey;
            this.regression = regression;
            this.alone = alone;
            this.durationMs = durationMs;
            this.timestamp = since;
        }

        @Override
        public int compareTo(QueueToken other) {
            // A regression suite has hours; whoever sent one case waits for it. A suite with as many cases as the node
            // takes always has a long one waiting here, and by duration alone everything else came after that.
            long now = System.nanoTime();
            int turn = turn(now);
            int others = other.turn(now);
            if (turn != others) return Integer.compare(turn, others);
            if (turn == WAITED_LONG) return Long.compare(this.timestamp, other.timestamp);
            // Descending duration (Longest Processing Time First - LPT)
            // This prioritizes elephants over mice
            int cmp = Long.compare(other.durationMs, this.durationMs);
            if (cmp != 0) return cmp;
            // Ascending timestamp (FIFO for ties)
            return Long.compare(this.timestamp, other.timestamp);
        }

        /**
         * The lowest goes first. It changes while a case waits, and the queue does not sort again for that: {@link #head}
         * looks at all of them.
         */
        private int turn(long now) {
            if (!regression || alone) return NORMAL;   // one that runs alone lets nobody go first: its time is limited
            return now - timestamp > LONG_WAIT_NANOS ? WAITED_LONG : SUITE;
        }

        private static final int WAITED_LONG = 0;
        private static final int NORMAL = 1;
        private static final int SUITE = 2;
    }

    /**
     * The waiting test whose turn it is: the longest, but the cases of a regression suite after all others, and before
     * them once they have waited two hours. While a slow disk holds the regression cases back, or those of them that run
     * alone, the others do not wait behind them; null when nothing else waits then.
     */
    public static QueueToken head(java.util.Collection<QueueToken> waiting, java.util.function.Predicate<QueueToken> diskHolds) {
        QueueToken head = null;
        for (QueueToken t : waiting) {
            if (head == null || t.compareTo(head) < 0) head = t;
        }
        if (head == null || !head.regression || !diskHolds.test(head)) return head;
        List<QueueToken> rest = new ArrayList<>();
        for (QueueToken t : waiting) {
            // what holds a case of the suite holds one that runs alone too, but not the other way round
            if (!t.regression || head.alone && !t.alone) rest.add(t);
        }
        return head(rest, diskHolds);
    }

    /**
     * Blocks until resources and concurrency slots are available, then admits the test.
     * Uses a priority queue to ensure long tests (elephants) are prioritized over
     * short tests (mice) to reduce overall makespan and prevent starvation.
     * 
     * Returns false if timeout reached.
     *
     * @param placed the Builder has counted what this case needs beside those it sent before (regression_scheduling=fleet):
     *               while only such cases run here, its books decide, and this tester looks at what is really in use
     * @param heldBy gets what kept the test from starting, when it did not
     */
    private boolean waitForReservation(String testId, String testKey, boolean regressionCase, boolean aloneCase, PredictedDemand pd, boolean heavyTest, Logger logger, long timeoutMs, String requestId,
                                       boolean placed, String[] heldBy) {
        long start = System.currentTimeMillis();

        QueueToken token = new QueueToken(testId, testKey, regressionCase, aloneCase, pd.getDurationMs());
        waitQueue.add(token);
        queuedTestCount.incrementAndGet();
        
        try {
            synchronized (reservationLock) {
                while (true) {
                    if (CancelledRequests.isCancelled(requestId)) {
                        logger.warning("Request cancelled while waiting for resources: " + requestId);
                        return false;
                    }
                    // Priority check: Am I the highest priority waiter?
                    // We look at the head of the queue.
                    RegressionExecutor diskWatch = regressionExecutor;
                    QueueToken head = diskWatch == null ? waitQueue.peek()
                        : head(waitQueue, t -> diskWatch.holds(runningTestCount.get(), t.testKey, t.alone));
                    
                    // If I am the head (highest priority), I get exclusive right to try acquiring resources.
                    // This prevents small tests from jumping ahead of a large waiting test.
                    if (head != null && head.testId.equals(testId)) {
                        // An idle node is as good as this node gets: a demand that does not fit
                        // even then (or that the tester sizes more strictly than the Builder did)
                        // runs alone instead of blocking every later test until the wait times out.
                        int running = runningTestCount.get();
                        boolean idle = running == 0;
                        boolean ioHold = devicePressure != null && devicePressure.holds(running, testKey);
                        heldBy[0] = ioHold ? "the disk is busy" : null;
                        if (!ioHold && hostPressure != null && hostPressure.holds(running, testKey)) {
                            ioHold = true;
                            heldBy[0] = "the host is short of memory or disk space";
                        }
                        if (!ioHold && memoryEviction != null && memoryEviction.holdsAdmission(running, testKey)) {
                            ioHold = true;   // restart first: a stopped case goes before new cases
                            heldBy[0] = "the memory guard";
                        }
                        boolean room = idle || (placed && placedTests.size() >= running ? !circuitBreakerTripped(true) : hasLocalHeadroom(pd));
                        if (!ioHold && room && tryAcquireSlot(heavyTest)) {
                            if (idle && !hasLocalHeadroom(pd)) {
                                logger.warning("Admitting " + testKey + " on an idle node although its predicted demand exceeds the free capacity");
                            }
                            if (devicePressure != null) devicePressure.admitted(running);
                            // Success! Claim the resources.
                            runningTestTracker.admit(testId, testKey, pd);
                            runningTestTracker.startRunning(testId);
                            if (placed) placedTests.add(testId);
                            
                            // Remove myself from the queue and notify others 
                            // (so the next head can check if they also fit)
                            waitQueue.remove(token);
                            reservationLock.notifyAll();
                            return true;
                        }
                        if (!ioHold) heldBy[0] = room ? "all slots are taken" : "CPUs or memory in use";
                        // If I am head but don't fit, I wait.
                        // Everyone else waits too, because I am blocking the head of the queue.
                        // This is intentional to prioritize elephants.
                    } else {
                        heldBy[0] = head == null ? "the disk is slow" : "another test waits for room";
                    }

                    long elapsed = System.currentTimeMillis() - start;
                    if (elapsed >= timeoutMs) {
                        logger.warning("Timeout waiting for resources (" + timeoutMs + "ms) for test " + testKey);
                        return false;
                    }

                    try {
                        // Wait for resources to free up or queue position to change
                        reservationLock.wait(1000); 
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
        } finally {
            // Ensure token is removed if exception occurs or timeout returns false
            if (waitQueue.contains(token)) {
                waitQueue.remove(token);
            }
            queuedTestCount.decrementAndGet();
        }
    }

    /**
     * Checks if the tester has enough local capacity to admit the predicted demand.
     * Uses "Elastic Overcommit" logic with a "Circuit Breaker" based on real-time load.
     */
    private boolean hasLocalHeadroom(PredictedDemand pd) {
        if (config.isVmMode()) {
            // One case at a time on a dedicated VM: the single concurrency slot is the only gate.
            return true;
        }
        // 1. Circuit Breaker: Check Real-Time System Load
        // If the system is actually sweating (regardless of what our bookkeeping says), stop admitting.
        if (circuitBreakerTripped(true)) {
            return false;
        }
        // 2. Elastic Overcommit: Admission Control with Overprovisioning (AdmissionFit)
        return AdmissionFit.fits(freeRoom(), pd);
    }

    /**
     * How many more tests of this demand the tester's bookkeeping would admit now, one after another
     * (0..max): the same arithmetic as admission (AdmissionFit), against what is reserved now. Slots
     * and the host-pressure pause are not counted here; a tripped circuit breaker counts 0. The
     * builder's full-SQL-suite shard count reads it through /health?fitMemMb=...
     */
    public int admissibleCount(PredictedDemand pd, int max) {
        if (config.isVmMode()) return max;
        if (circuitBreakerTripped(false)) return 0;
        return AdmissionFit.count(freeRoom(), pd, max);
    }

    /**
     * The circuit breaker: actual (sampled) use over scheduling_circuit_breaker_* percent of the
     * EFFECTIVE capacity (with overcommit), so it trips when actual usage exceeds what we have
     * committed to allow.
     */
    private boolean circuitBreakerTripped(boolean log) {
        if (actualSampler == null) return false;
        double effectiveCpuCapCB = nodeCapacity.getCpuMillicores() * config.getSchedulingOvercommitCpu();
        double effectiveMemCapCB = nodeCapacity.getMemMb() * config.getSchedulingOvercommitMem();
        UtilizationSnapshot actual = actualSampler.getLatestSnapshot();
        // Note: actual.getTotalCpuMillicores() is already millicores.
        double actualCpuPct = (actual.getTotalCpuMillicores()) / effectiveCpuCapCB * 100.0;
        double actualMemPct = (actual.getTotalMemBytes() / (1024.0 * 1024.0)) / effectiveMemCapCB * 100.0;
        double maxCpu = config.getSchedulingCircuitBreakerCpu();
        double maxMem = config.getSchedulingCircuitBreakerMem();
        if (actualCpuPct > maxCpu || actualMemPct > maxMem) {
            if (log) {
                // not to System.err: that is a file on the tests' disk, and every admission waits for the lock held here
                Logger.getLogger(TestOrchestrator.class.getName()).warning(String.format(
                    "[CircuitBreaker] Tripped: CPU %.1f%% (max %.1f%%), MEM %.1f%% (max %.1f%%) of effective capacity",
                    actualCpuPct, maxCpu, actualMemPct, maxMem));
            }
            return true;
        }
        return false;
    }

    /**
     * Free capacity now: effective capacity (physical x scheduling_overcommit_*; I/O and network
     * are hard physical limits, not overcommitted) less the reservations of the running tests.
     */
    private AdmissionFit.Room freeRoom() {
        UtilizationSnapshot reserved = runningTestTracker.getCurrentUtilization();
        double effectiveCpuCap = nodeCapacity.getCpuMillicores() * config.getSchedulingOvercommitCpu();
        double effectiveMemCap = nodeCapacity.getMemMb() * config.getSchedulingOvercommitMem();
        double ioSafetyHeadroom = config.getIoSafetyHeadroomRatio(); // Default 0.15
        return new AdmissionFit.Room(
            effectiveCpuCap - reserved.getTotalCpuMillicores(),
            effectiveMemCap - (reserved.getTotalMemBytes() / (1024.0 * 1024.0)),
            nodeCapacity.getIoReadMbPerSec() - reserved.getTotalIoReadBytesPerSec() / (1024.0 * 1024.0),
            nodeCapacity.getIoWriteMbPerSec() - reserved.getTotalIoWriteBytesPerSec() / (1024.0 * 1024.0),
            nodeCapacity.getIops() - reserved.getTotalIops(),
            nodeCapacity.getNetMbPerSec() - reserved.getTotalNetBytesPerSec() / (1024.0 * 1024.0),
            nodeCapacity.getIoReadMbPerSec() * ioSafetyHeadroom,
            nodeCapacity.getIoWriteMbPerSec() * ioSafetyHeadroom);
    }

    private boolean isHeavyTest(PredictedDemand pd) {
        if (pd == null) {
            return false;
        }
        if (!pd.hasExplicitPrediction()) {
            return false;
        }
        long durationMs = pd.getDurationMs();
        if (durationMs < config.getSchedulingMiceThresholdMs()) {
            return false;
        }
        double totalIoMb = (Math.max(0, pd.getIoReadBytesPerSec()) + Math.max(0, pd.getIoWriteBytesPerSec()))
                / (1024.0 * 1024.0);
        return totalIoMb >= config.getSchedulingIoHeavyThreshold();
    }

    private String firstNonEmpty(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.trim().isEmpty() && !"unknown".equalsIgnoreCase(value.trim())) {
                return value;
            }
        }
        return null;
    }

    /**
     * How many runs of this test go at once: more than one only for fixed-runs in Docker, where no
     * run's outcome decides whether another is wanted. A request lowers it with attemptParallelism;
     * keep-alive runs (one container left up for debugging) and VM testers (one case at a time on
     * the VM's own CUBRID) stay sequential.
     */
    int attemptParallelism(JSONObject request, String runMode, int maxRuns, Long timeBudgetMs) {
        if (!"fixed-runs".equals(runMode) || maxRuns < 2 || timeBudgetMs != null) {
            return 1;
        }
        if (!useDocker || config.isVmMode() || request.optBoolean("keepAlive", false) || request.has("sqlBatch")) {
            return 1;
        }
        if (!"disk".equals(request.optString("shellStorage", "disk"))) {
            return 1;  // a RAM disk run and its disk confirmation are one sequence
        }
        int configured = config.getAttemptParallelism();
        int requested = request.optInt("attemptParallelism", configured);
        return Math.max(1, Math.min(maxRuns, Math.min(configured, requested)));
    }

    private static final class RunOutcome {
        final TestRequest testRequest;
        final TestResult result;
        final JSONObject response;

        RunOutcome(TestRequest testRequest, TestResult result, JSONObject response) {
            this.testRequest = testRequest;
            this.result = result;
            this.response = response;
        }
    }

    /**
     * Returns the current number of running tests.
     * Used by HealthHandler for concurrency reporting.
     */
    public int getRunningTestCount() {
        return runningTestCount.get();
    }

    /**
     * Attempts to acquire a concurrency slot. Returns false if the adaptive
     * limit would be exceeded (callers should respond with 409 so the builder
     * can retry on another node).
     */
    public boolean tryAcquireSlot(boolean heavyTest) {
        while (true) {
            int current = runningTestCount.get();
            int limit = determineActiveLimit(heavyTest);
            if (current >= limit) {
                return false;
            }
            if (runningTestCount.compareAndSet(current, current + 1)) {
                if (heavyTest) {
                    heavyInFlight.incrementAndGet();
                }
                return true;
            }
        }
    }

    public void releaseSlot(boolean heavyTest) {
        runningTestCount.decrementAndGet();
        if (heavyTest) {
            heavyInFlight.updateAndGet(val -> Math.max(0, val - 1));
        }
    }

    public int getHeavyInFlightCount() {
        return heavyInFlight.get();
    }

    public int getQueuedTestCount() {
        return queuedTestCount.get();
    }

    public int getActiveConcurrencyLimit() {
        return heavyInFlight.get() > 0 ? maxConcurrencyHeavy : maxConcurrencyPostHeavy;
    }

    private int determineActiveLimit(boolean incomingHeavy) {
        if (heavyInFlight.get() > 0 || incomingHeavy) {
            return maxConcurrencyHeavy;
        }
        return maxConcurrencyPostHeavy;
    }

    /**
     * Returns current utilization snapshot based on running test predictions.
     * Used by HealthHandler to report accurate resource utilization.
     *
     * @return utilization snapshot (never null)
     */
    public UtilizationSnapshot getCurrentUtilization() {
        return runningTestTracker.getCurrentUtilization();
    }

    /**
     * Snapshots reserved utilization into a NodeMetrics payload for optional pull-based scheduling.
     * This is purely observational and does not alter the existing push-based flow.
     */
    public NodeMetrics snapshotNodeMetrics() {
        UtilizationSnapshot reserved = runningTestTracker.getCurrentUtilization();
        return NodeMetrics.builder()
                .cpuUsedPct(reserved.getTotalCpuMillicores() / 10.0) // mCPU → %
                .memUsedMb(reserved.getTotalMemBytes() / BYTES_PER_MB)
                .ioReadUsedMbPerSec(reserved.getTotalIoReadBytesPerSec() / BYTES_PER_MB)
                .ioWriteUsedMbPerSec(reserved.getTotalIoWriteBytesPerSec() / BYTES_PER_MB)
                .iopsUsed(reserved.getTotalIops())
                .netUsedMbPerSec(reserved.getTotalNetBytesPerSec() / BYTES_PER_MB)
                .runningTests(runningTestCount.get())
                .queuedTests(queuedTestCount.get())
                .build();
    }

    /**
     * Generates a unique test ID for tracking.
     *
     * Format: {testKey}@{commit_short}@{timestamp}@{random}
     *
     * @param request the test request JSON
     * @return unique test ID
     */
    private String generateTestId(JSONObject request) {
        String testKey = request.optString("testKey", "unknown");
        String commit = request.optString("commit", "unknown");
        String commitShort = commit.length() > 7 ? commit.substring(0, 7) : commit;
        long timestamp = System.currentTimeMillis();
        // Wide enough that two requests starting the same case of the same commit in the same
        // millisecond do not share an id (the tracker would keep one's reservation forever)
        String random = Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong() & Long.MAX_VALUE);

        // Replace slashes in testKey to make it file-system friendly
        String sanitizedTestKey = testKey.replace("/", "_").replace("\\", "_");

        return String.format("%s@%s@%d@%s", sanitizedTestKey, commitShort, timestamp, random);
    }

    private JSONObject cancelledResponse(String requestId, String message) {
        JSONObject response = new JSONObject();
        response.put("status", "cancelled");
        response.put("message", message);
        if (requestId != null && !requestId.trim().isEmpty()) {
            response.put("requestId", requestId);
        }
        return response;
    }
}
