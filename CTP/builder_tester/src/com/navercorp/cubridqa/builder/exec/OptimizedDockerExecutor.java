package com.navercorp.cubridqa.builder.exec;

import com.navercorp.cubridqa.builder.docker.DockerImageBuilder;
import com.navercorp.cubridqa.builder.docker.DockerLabels;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import com.navercorp.cubridqa.builder.tester.TestResult;
import com.navercorp.cubridqa.builder.tester.TestStatus;
import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.git.ShellTcSync;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.logging.RequestContext;
import com.navercorp.cubridqa.builder.logging.RequestIds;
import com.navercorp.cubridqa.builder.logging.RequestLogManager;
import com.navercorp.cubridqa.builder.tester.stats.TestExecutionMetrics;
import com.navercorp.cubridqa.builder.tester.CancelledRequests;
import com.navercorp.cubridqa.builder.tester.RequestEndHooks;
import com.navercorp.cubridqa.builder.tester.SafeIo;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

public class OptimizedDockerExecutor implements ExecutorStrategy {
    private static final String TESTCASE_MOUNT = EnvScriptFactory.TESTCASE_MOUNT;
    private final Config config;
    private final BuildCache buildCache;
    private final ShellTcSync shellTcSync;
    private final CtpProvisioner ctpProvisioner;
    private final Object imageBuilder; // DockerImageBuilder - using Object to avoid compile dependency
    // shell_container_prestart (off by default): the waiting containers; null when the switch is off
    private final ShellPrestart.Pool prestartPool;
    private static final Logger prestartLogger = Logger.getLogger(ShellPrestart.class.getName());
    private static final AtomicLong PRESTART_SEQ = new AtomicLong();
    private static final ExecutorService PRESTART_EXEC = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "shell-prestart");
        t.setDaemon(true);
        return t;
    });

    public OptimizedDockerExecutor(Config config, BuildCache buildCache, ShellTcSync shellTcSync, Object imageBuilder,
                                   CtpProvisioner ctpProvisioner) {
        this.config = config;
        this.buildCache = buildCache;
        this.shellTcSync = shellTcSync;
        this.imageBuilder = imageBuilder;
        this.ctpProvisioner = ctpProvisioner;
        EnvScriptFactory.warnIfCoreFilesHidden(Logger.getLogger(OptimizedDockerExecutor.class.getName()));
        if (config.isShellContainerPrestart()) {
            this.prestartPool = new ShellPrestart.Pool(config.getMaxConcurrentTests(), ShellPrestart.MAX_IDLE_MS);
            RequestEndHooks.register((requestId, cancelled) -> discardSpares(prestartPool.requestEnded(requestId), true));
        } else {
            this.prestartPool = null;
        }
    }

    @Override
    public TestResult execute(TestRequest request, Path workDir, Logger testLogger) throws Exception {
        testLogger.info("Running test in optimized Docker container with pre-built image...");
        
        long startNs = System.nanoTime();
        TestExecutionMetrics.Builder metricsBuilder = TestExecutionMetrics.builder()
            .buildPackageName(request.getBuildPackage())
            .metricsComplete(false);
        
        boolean keepAlive = request.isKeepAlive();
        String containerName = request.getContainerName();
        if (containerName == null || containerName.trim().isEmpty()) {
            // Extract commit hash from Docker image name for container naming
            String commitHash = "unknown";
            if (request.getCommitShort() != null && !request.getCommitShort().trim().isEmpty()) {
                commitHash = request.getCommitShort();
            }

            // Extract build type for container naming
            String buildType = request.getBuildType() != null ? request.getBuildType() : "release";

            // Generate unique container name with timestamp to avoid conflicts
            String uniqueId = String.valueOf(System.currentTimeMillis());
            containerName = "tester_" + buildType + "_" + commitHash + "_" + request.getTestName().replaceAll("[^a-zA-Z0-9_.-]", "_") + "_" + uniqueId;
        }
        if (request.getAttemptNumber() > 1) {
            // runs of one test may be in flight together: each needs its own container name
            containerName = containerName + "_a" + request.getAttemptNumber();
        }
        Path dockerWorkDir = Files.createTempDirectory(workDir, "docker_");
        testLogger.info("Docker work dir: " + dockerWorkDir.toString());

        Path ctpSourceRoot = EnvScriptFactory.shellCtpSource(config, ctpProvisioner, request, testLogger);
        Path ctpWorkRoot = dockerWorkDir.resolve("CTP");
        EnvScriptFactory.stageCtpResources(ctpSourceRoot, ctpWorkRoot, testLogger);
        String ctpHomeInContainer = "/workspace/CTP";

        // Check if Docker image already exists BEFORE downloading package
        // This optimization avoids unnecessary package downloads when image is cached
        String commitShort = request.getCommitShort() != null ? request.getCommitShort() : "unknown";
        String baselineShort = request.getBaselineShort() != null ? request.getBaselineShort() : "unknown";
        // Image key: commit + baseline + build type + the build the package came from
        // (DockerImageBuilder adds the id of the docker_test_image the image is built on)
        String imageVariant = DockerImageBuilder.imageVariant(baselineShort, request.getBuildType(), request.getBuildPackage());
        boolean imageExistsAlready = false;

        if (imageBuilder != null) {
            try {
                Object hasImageResult = imageBuilder.getClass()
                    .getMethod("hasImage", String.class, String.class)
                    .invoke(imageBuilder, commitShort, imageVariant);
                if (hasImageResult instanceof Boolean) {
                    imageExistsAlready = (Boolean) hasImageResult;
                    if (imageExistsAlready) {
                        testLogger.info("Docker image already exists for " + commitShort + "_" + imageVariant +
                                      " - skipping package download");
                    }
                }
            } catch (NoSuchMethodException e) {
                // hasImage method not available, fall through to always download
                testLogger.fine("DockerImageBuilder.hasImage not available, downloading package");
            } catch (Exception e) {
                testLogger.fine("Failed to check image existence: " + e.getMessage());
            }
        }

        // Download build package only if needed (image doesn't exist or check failed)
        Path localBuildPackage = null;
        if (!imageExistsAlready) {
            try {
                Path sharedCacheDir = Paths.get(config.getWorkDir(), "cache");
                Files.createDirectories(sharedCacheDir);
                localBuildPackage = buildCache.downloadIfNeeded(
                    request.getBuildPackage(),
                    commitShort,
                    baselineShort,
                    testLogger
                );
                metricsBuilder.packageCached(buildCache.wasLastFetchFromCache());
                if (localBuildPackage != null) {
                    metricsBuilder.buildPackageName(localBuildPackage.getFileName().toString());
                }
            } catch (Exception e) {
                return finalizeResult(
                    TestResult.builder()
                    .testName(request.getTestName())
                    .status(TestStatus.ENVIRONMENT_ERROR)
                    .message("Failed to download build package: " + e.getMessage()),
                    metricsBuilder, startNs, null, false, null);
            }
        } else {
            // Image exists, no package needed - mark as effectively cached
            metricsBuilder.packageCached(true);
            testLogger.info("Package download skipped - Docker image is cached");
        }

        // Build or get Docker image with CUBRID pre-installed
        String dockerImage = null;
        boolean dockerImageCached = false;
        try {
            if (imageBuilder != null) {
                // Use reflection to call getOrBuildImage method
                dockerImage = (String) imageBuilder.getClass()
                    .getMethod("getOrBuildImage", String.class, String.class, Path.class)
                    .invoke(imageBuilder, commitShort, imageVariant, localBuildPackage);
                testLogger.info("Using Docker image: " + dockerImage);
                try {
                    Object cacheResult = imageBuilder.getClass()
                        .getMethod("wasLastOperationCacheHit")
                        .invoke(imageBuilder);
                    if (cacheResult instanceof Boolean) {
                        dockerImageCached = (Boolean) cacheResult;
                    }
                } catch (NoSuchMethodException ignore) {
                    testLogger.fine("DockerImageBuilder.wasLastOperationCacheHit not available");
                } catch (Exception cacheEx) {
                    testLogger.fine("Failed to retrieve Docker image cache hint: " + cacheEx.getMessage());
                }
            } else {
                testLogger.info("Image builder not available, falling back to standard execution");
                throw new Exception("Image builder not available");
            }
        } catch (Exception e) {
            Throwable root = e instanceof InvocationTargetException ? ((InvocationTargetException) e).getTargetException() : e;
            String message = root != null && root.getMessage() != null ? root.getMessage() : e.toString();
            testLogger.log(Level.WARNING, "Failed to build optimized Docker image: " + message, root != null ? root : e);
            throw e;  // Let the calling method handle fallback
        }
        
        boolean customOnlyMode = "custom_script_test".equals(request.getTestPath());
        Path shellRepoRoot = Paths.get(config.getShellTcDir()).toAbsolutePath().normalize();
        boolean sharedCheckout = !customOnlyMode && config.isTcCheckoutShared();
        if (!customOnlyMode) {
            try {
                shellRepoRoot = sharedCheckout
                    ? shellTcSync.prepareSharedCheckout(
                        testLogger,
                        request.getRequestId(),
                        request.getShellTcBranch(),
                        request.getShellTcCommit())
                    : shellTcSync.prepareRequestWorkspace(
                    testLogger,
                    request.getRequestId(),
                    request.getShellTcBranch(),
                    request.getShellTcCommit()
                );
            } catch (Exception e) {
                return finalizeResult(
                    TestResult.builder()
                        .testName(request.getTestName())
                        .status(TestStatus.ENVIRONMENT_ERROR)
                        .message("Failed to prepare testcase workspace: " + e.getMessage()),
                    metricsBuilder, startNs, dockerImage, dockerImageCached, null);
            }
        }

        String relativeTestDir = "";
        if (!customOnlyMode) {
            // Resolve test case directory within the local shell testcases checkout
            Path sourceTestDir;
            try {
                sourceTestDir = TestDirectoryResolver.resolve(shellRepoRoot, request, testLogger);
            } catch (IllegalArgumentException e) {
                return finalizeResult(
                    TestResult.builder()
                        .testName(request.getTestName())
                        .status(TestStatus.ENVIRONMENT_ERROR)
                        .message(e.getMessage()),
                    metricsBuilder, startNs, dockerImage, dockerImageCached, null);
            }
            if (!Files.isReadable(sourceTestDir)) {
                return finalizeResult(
                    TestResult.builder()
                        .testName(request.getTestName())
                        .status(TestStatus.ENVIRONMENT_ERROR)
                        .message("Permission denied reading test directory: " + sourceTestDir),
                    metricsBuilder, startNs, dockerImage, dockerImageCached, null);
            }
            relativeTestDir = computeRelativeTestDir(shellRepoRoot, sourceTestDir, testLogger);
            testLogger.info("Using test directory: " + sourceTestDir + " (relative: " + (relativeTestDir.isEmpty() ? "." : relativeTestDir) + ")");
        } else {
            testLogger.info("Custom-only script mode: using /workspace/custom_test_execution/... inside container");
        }

        // Create simplified test script (no CUBRID extraction needed!)
        String dockerScript = EnvScriptFactory.createDockerOptimizedScript(
            request.getTestScript(),
            request.getTestName(),
            request.getExpectedBuildVersion(),
            relativeTestDir,
            ctpHomeInContainer,
            EnvScriptFactory.TESTCASE_MOUNT,
            request.getCustomShellScript(),
            request.getCustomAttachments(),
            customOnlyMode,
            request.getRequestId(),
            sharedCheckout
        );
        Path dockerScriptPath = dockerWorkDir.resolve("run_test.sh");
        Files.write(dockerScriptPath, dockerScript.getBytes());
        dockerScriptPath.toFile().setExecutable(true);
        
        // Save script for debugging
        try {
            String requestId = RequestContext.getRequestId();
            if (requestId != null && !CancelledRequests.isCancelled(requestId) && config.isRequestGroupingEnabled()) {
                String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                String safeTestName = request.getTestName().replaceAll("[^a-zA-Z0-9_.-]", "_");
                Path scriptLogPath = Paths.get(testsDir, 
                    String.format("docker_script_opt_%s_%s.sh", request.getCommitShort(), safeTestName));
                Files.write(scriptLogPath, dockerScript.getBytes("UTF-8"));
                testLogger.info("Saved optimized Docker test script to: " + scriptLogPath);
            }
        } catch (Exception ignore) {}
        
        // Test containers get no credentials: nothing in a case needs GitHub, and cases and
        // custom scripts are arbitrary code whose output is uploaded to the report server.
        {

            // Run Docker container with optimized flags
            List<String> dockerCommand = new ArrayList<>();
            dockerCommand.add("docker");
            dockerCommand.add("run");

        addRuntimeLimits(config, request, dockerCommand, testLogger);

        com.navercorp.cubridqa.builder.tester.demand.PredictedDemand pd = request.getPredictedDemand();

        // Limit container log growth to prevent host disk exhaustion
        dockerCommand.add("--log-driver");
        dockerCommand.add("json-file");
        dockerCommand.add("--log-opt");
        dockerCommand.add("max-size=50m");
        dockerCommand.add("--log-opt");
        dockerCommand.add("max-file=3");
        if (keepAlive) {
            dockerCommand.add("-d");
        } else {
            dockerCommand.add("--rm");
        }
        // Always name the container so we can manage it on timeout/failure
        dockerCommand.add("--name");
        dockerCommand.add(containerName);
        DockerLabels.addRequestLabel(dockerCommand, request.getRequestId());
        dockerCommand.add("--cap-add");
        dockerCommand.add("SYS_ADMIN");
        dockerCommand.add("--security-opt");
        dockerCommand.add("apparmor=unconfined");
        
        // Performance optimizations
        dockerCommand.add("--init");
        dockerCommand.add("--tmpfs");
        dockerCommand.add("/tmp:exec,size=2G");
        dockerCommand.add("--shm-size=2g");
        if (request.isRamDisk()) {
            dockerCommand.add("--tmpfs");
            dockerCommand.add("/workspace/runtime:rw,exec,nosuid,nodev,size=2g,mode=0755");
        }
        // shell_scratch_dir (off by default): the run's scratch layer on another host filesystem
        // shell_scratch_max_case_write_mb (off by default): a run predicted to write more stays on the work directory
        final boolean scratchWritesTooMuch = !config.getShellScratchDir().isEmpty() && pd != null
            && ShellScratch.writesTooMuch(ShellScratch.predictedWriteMb(pd.getIoWriteBytesPerSec(), pd.getDurationMs()),
                config.getShellScratchMaxCaseWriteMb(), testLogger);
        final Path scratchDir = request.isRamDisk() || keepAlive || scratchWritesTooMuch ? null
            : ShellScratch.create(config.getShellScratchDir(), dockerWorkDir.getFileName().toString(),
                config.getShellScratchMaxUsedPercent(), testLogger);
        if (scratchDir != null) {
            dockerCommand.add("-v");
            dockerCommand.add(scratchDir.toString() + ":/workspace/runtime");
            testLogger.info("Scratch layer on " + scratchDir);
        }
        // Either switch hides the run's writes from docker stats: keep the learned I/O rate as it is
        metricsBuilder.ioNotCounted(ShellScratch.hidesWrites(scratchDir, config.isShellOverlayVolatile()));
        
        // Volume mounts
        dockerCommand.add("-v");
        dockerCommand.add(dockerWorkDir.toString() + ":/workspace");
        EnvScriptFactory.addTestcaseVolumes(dockerCommand, shellRepoRoot, sharedCheckout);

        // Environment variables
        dockerCommand.add("-e");
        dockerCommand.add("CTP_HOME=" + ctpHomeInContainer);
        if (config.isShellOverlayVolatile()) {
            dockerCommand.add("-e");
            dockerCommand.add("BT_OVERLAY_VOLATILE=1");
        }
        dockerCommand.add("-e");
        dockerCommand.add("init_path=" + ctpHomeInContainer + "/shell/init_path");
        
        // Pass host UID/GID for workspace ownership fix (allows cleanup without sudo)
        dockerCommand.add("-e");
        dockerCommand.add("HOST_UID=" + getHostUid());
        dockerCommand.add("-e");
        dockerCommand.add("HOST_GID=" + getHostGid());


        // Working directory
        dockerCommand.add("-w");
        dockerCommand.add("/workspace");
        
        // Override entrypoint to use bash instead of the base image entrypoint
        dockerCommand.add("--entrypoint");
        dockerCommand.add("bash");
        
        // Use the pre-built image
        dockerCommand.add(dockerImage);
        
        // shell_container_prestart and shell_release_slot_at_script_end (both off by default)
        final boolean releaseAtScriptEnd = !keepAlive && !request.isRamDisk() && config.isShellReleaseSlotAtScriptEnd();
        final ShellPrestart.Template prestartTemplate = prestartPool != null && !keepAlive && !request.isRamDisk()
                && RequestIds.isValid(request.getRequestId()) && !CancelledRequests.isCancelled(request.getRequestId())
            ? ShellPrestart.Template.of(dockerCommand, containerName, dockerWorkDir, scratchDir, releaseAtScriptEnd) : null;
        final boolean markedOutput = releaseAtScriptEnd || prestartTemplate != null;

        // A waiting container started with the same arguments runs this case, when there is one
        ShellPrestart.Spare spare = null;
        Process process = null;
        ShellPrestart.Reader markedReader = null;
        if (prestartTemplate != null) {
            List<ShellPrestart.Spare> expired = new ArrayList<>();
            spare = prestartPool.take(prestartTemplate.signature(), System.currentTimeMillis(), expired);
            discardSpares(expired, false);
            if (spare != null) {
                Process attached = attachSpare(spare, prestartTemplate.limitArgs(), testLogger);
                if (attached == null) {
                    discardSpares(java.util.Collections.singletonList(spare), false);
                    spare = null;
                } else {
                    process = attached;
                    markedReader = new ShellPrestart.Reader(process.getInputStream());
                    markedReader.start();
                    boolean ready = false;
                    try {
                        Files.createFile(spare.workDir.resolve(ShellPrestart.HELLO_FILE));
                        ready = markedReader.awaitWaiting(10_000);
                    } catch (IOException e) {
                        testLogger.warning("Pre-started container " + spare.name + ": " + e.getMessage());
                    }
                    if (!ready) {
                        testLogger.warning("Pre-started container " + spare.name + " did not answer; starting a container for this run");
                        process.destroyForcibly();
                        discardSpares(java.util.Collections.singletonList(spare), false);
                        spare = null;
                        process = null;
                        markedReader = null;
                    }
                }
            }
        }
        // From here on: the container, work directory and scratch directory this run really uses
        final String runContainer = spare != null ? spare.name : containerName;
        final Path runWorkDir = spare != null ? spare.workDir : dockerWorkDir;
        final Path runScratchDir = spare != null ? spare.scratchDir : scratchDir;
        final Path spareWorkDir = spare != null ? spare.workDir : null;

        if (spare != null) {
            // The files staged for this run go into the waiting container's work directory
            // (same filesystem: renames), then the go file starts run_test.sh there
            ShellScratch.remove(scratchDir, null, testLogger);
            try {
                moveContents(dockerWorkDir, spare.workDir);
                Files.createFile(spare.workDir.resolve(ShellPrestart.GO_FILE));
            } catch (IOException e) {
                process.destroyForcibly();
                discardSpares(java.util.Collections.singletonList(spare), false);
                throw new IOException("Could not hand the run to pre-started container " + spare.name + ": " + e.getMessage(), e);
            }
            testLogger.info("Pre-started container " + spare.name + " runs this case (requested name " + containerName
                + ", waited " + (System.currentTimeMillis() - spare.startedMs) + " ms); work dir " + spare.workDir
                + (spare.scratchDir != null ? ", scratch layer on " + spare.scratchDir : ""));
        } else {
            // Command to execute
            if (keepAlive) {
                dockerCommand.add("-lc");
                dockerCommand.add("/workspace/run_test.sh; echo READY; tail -f /dev/null");
            } else {
                dockerCommand.addAll(ShellPrestart.startNowArgs(releaseAtScriptEnd));
            }

            testLogger.info("Executing optimized Docker command: " + String.join(" ", dockerCommand));

            ProcessBuilder pb = new ProcessBuilder(dockerCommand);
            pb.redirectErrorStream(true);
            process = pb.start();
        }
        if (prestartTemplate != null) {
            startSpareInBackground(prestartTemplate, request.getRequestId(), dockerImage);
        }
        DockerStatsCollector statsCollector = (keepAlive || !config.isStatsEnabled())
            ? null
            : new DockerStatsCollector(runContainer, testLogger, config.getDockerStatsIntervalMs());
        if (statsCollector != null) {
            statsCollector.start();
            if (!keepAlive) {
                // shell_evict_mem_avail_floor_mb: from here on this run may be stopped and run again later
                MemoryEviction.attach(runContainer, statsCollector::currentMemMb);
            }
        }

        if (keepAlive) {
            try { Files.createFile(workDir.resolve("KEEP_WORKSPACE")); } catch (Exception ignore) {}
            String execCmd = "docker exec -it " + containerName + " bash";
            
            // Return special "started" status for keep-alive containers
            DockerStatsCollector.StatsSummary summary = stopCollector(statsCollector);
            return finalizeResult(
                TestResult.builder()
                    .testName(request.getTestName())
                    .status(TestStatus.PASS) // Special handling needed for keep-alive
                    .message("started")
                    .containerName(containerName)
                    .execCommand(execCmd)
                    .workspace(dockerWorkDir.toString()),
                metricsBuilder, startNs, dockerImage, dockerImageCached, summary);
        }
        
        // Read output
        ProcessIO.StreamReader outputGobbler = null;
        if (markedOutput) {
            if (markedReader == null) {
                markedReader = new ShellPrestart.Reader(process.getInputStream());
                markedReader.start();
            }
        } else {
            outputGobbler = new ProcessIO.StreamReader(process.getInputStream(), "DOCKER");
            outputGobbler.start();
        }
        // shell_case_timeout_factor (off by default): the tester's per-case timeout, at most the configured one
        int timeoutMinutes = CaseTimeout.effectiveMinutes(request.getCaseTimeoutMinutes(), config.getTestReadTimeoutMinutes());
        if (request.getCaseTimeoutMinutes() > 0) {
            testLogger.info("Per-case timeout: " + timeoutMinutes + " min (shell_case_timeout_factor)");
        }
        // With the end marker the run is complete when the script has ended; the container may still be exiting
        boolean completed = markedOutput
            ? markedReader.awaitScriptEndOrClose(TimeUnit.MINUTES.toMillis(timeoutMinutes))
            : process.waitFor(timeoutMinutes, TimeUnit.MINUTES);
        if (!completed) {
            process.destroyForcibly();
            testLogger.severe("Docker test timeout");
            // Attempt to stop and remove the container if it's still running
            DockerCtl.safeKillAndRemove(runContainer, testLogger);
            ShellScratch.remove(runScratchDir, dockerImage, testLogger);
            DockerStatsCollector.StatsSummary summary = stopCollector(statsCollector);
            String partialOutput;
            if (markedOutput) {
                markedReader.join(2000);
                partialOutput = markedReader.getOutput();
            } else {
                outputGobbler.join(2000);
                partialOutput = outputGobbler.getOutput();
            }
            Path timeoutLog = EnvScriptFactory.saveTimedOutLog(
                generateDockerOptLogFileName(request.getCommitShort(), storageName(request), request.getAttemptNumber()),
                partialOutput, timeoutMinutes, testLogger);
            removeWorkDir(spareWorkDir, testLogger);
            TestResult.Builder timedOut = TestResult.builder()
                    .testName(request.getTestName())
                    .status(TestStatus.EXECUTION_ERROR)
                    .message("Docker test timeout after " + timeoutMinutes + " minutes");
            if (timeoutLog != null) {
                timedOut.addAttemptLogFile(timeoutLog);
            }
            return finalizeResult(timedOut, metricsBuilder, startNs, dockerImage, dockerImageCached, summary);
        }
        
        int exitCode;
        String dockerOutput;
        // Counted down when this method has read the run's result: a background teardown waits for it
        final java.util.concurrent.CountDownLatch resultRead = new java.util.concurrent.CountDownLatch(1);
        // True when the container's exit and the cleanup after it are left to a background teardown
        boolean teardownInBackground = false;
        if (!markedOutput) {
            exitCode = process.exitValue();
            outputGobbler.join(2000);
            dockerOutput = outputGobbler.getOutput();
        } else if (releaseAtScriptEnd && markedReader.scriptEnded() && markedReader.scriptExitCode() != null) {
            exitCode = markedReader.scriptExitCode();
            dockerOutput = markedReader.getOutput();
            final Process exiting = process;
            final Path handedOverWorkDir = spareWorkDir == null ? workDir : null;
            final String imageForCleanup = dockerImage;
            teardownInBackground = SlotRelease.inBackground(config.getMaxConcurrentTests(), handedOverWorkDir, () -> {
                awaitContainerExit(exiting, runContainer, prestartLogger);
                ShellScratch.remove(runScratchDir, imageForCleanup, prestartLogger);
                try {
                    resultRead.await(120, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                removeWorkDir(spareWorkDir != null ? spareWorkDir : handedOverWorkDir, prestartLogger);
            });
            if (!teardownInBackground) {
                awaitContainerExit(process, runContainer, testLogger);
            }
        } else {
            // No end marker (not asked for, or the container ended before printing it): the exit code is the container's
            awaitContainerExit(process, runContainer, testLogger);
            markedReader.join(2000);
            Integer scriptCode = markedReader.scriptExitCode();
            exitCode = scriptCode != null ? scriptCode : (process.isAlive() ? 137 : process.exitValue());
            dockerOutput = markedReader.getOutput();
        }
        testLogger.info("Docker test completed with exit code: " + exitCode
            + (teardownInBackground ? " (script ended; the container exits in the background)" : ""));
        if (!teardownInBackground) {
            ShellScratch.remove(runScratchDir, dockerImage, testLogger);   // the container is gone; its scratch layer goes with it
        }
        DockerStatsCollector.StatsSummary statsSummary = stopCollector(statsCollector);
        // A pre-started container's work directory is not under this test's: it is removed here, after the result is read
        final boolean removeSpareWorkDir = spareWorkDir != null && !teardownInBackground;
        try {

        String requestIdForLogs = RequestContext.getRequestId();
        if (CancelledRequests.isCancelled(requestIdForLogs)) {
            return finalizeResult(
                TestResult.builder()
                    .testName(request.getTestName())
                    .status("cancelled")
                    .message("Request cancelled")
                    .commit(request.getCommit() != null ? request.getCommit() : "unknown")
                    .commitShort(request.getCommitShort())
                    .timestamp(System.currentTimeMillis()),
                metricsBuilder, startNs, dockerImage, dockerImageCached, statsSummary);
        }
        
        // Save output log
        Path dockerOptLogFilePath = null;
        Path requestTestsDir = null;
        String dockerOptLogFileName = null;
        String safeTestName = request.getTestName().replaceAll("[^a-zA-Z0-9_.-]", "_");
        try {
            String requestId = RequestContext.getRequestId();
            if (requestId != null && !CancelledRequests.isCancelled(requestId) && config.isRequestGroupingEnabled()) {
                String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                requestTestsDir = Paths.get(testsDir);
                // Include attempt number in the log file name for uniqueness
                int attemptNumber = request.getAttemptNumber();
                dockerOptLogFileName = generateDockerOptLogFileName(request.getCommitShort(), storageName(request), attemptNumber);
                dockerOptLogFilePath = requestTestsDir.resolve(dockerOptLogFileName);
                Files.write(dockerOptLogFilePath, dockerOutput.getBytes("UTF-8"));
                testLogger.info("Saved optimized Docker test log to: " + dockerOptLogFilePath);
                try {
                    metricsBuilder.logSizeBytes(Files.size(dockerOptLogFilePath));
                } catch (Exception ignore) { }
            } else {
                testLogger.warning("Log not saved - requestId: " + requestId + ", groupingEnabled: " + config.isRequestGroupingEnabled());
            }
        } catch (Exception e) {
            testLogger.log(Level.SEVERE, "Failed to save test log: " + e.getMessage(), e);
        }
        
        // Check for result file
        String resultBase = request.getTestScript().endsWith(".sh") ? 
            request.getTestScript().substring(0, request.getTestScript().length() - 3) : request.getTestScript();
        Path namedResult = runWorkDir.resolve(resultBase + ".result");
        
        // Only the result this run wrote counts. The repo copy of <case>.result is often committed
        // to the testcase repo and would turn a run that never produced a result into its verdict.

        if (Files.exists(namedResult)) {
            String resultContent = new String(Files.readAllBytes(namedResult));
            testLogger.info("Test result file content: " + resultContent);
            
            if (requestTestsDir != null) {
                try {
                    int attemptNumber = request.getAttemptNumber();
                    String persistedName = (attemptNumber == 1)
                        ? String.format("result_%s_%s.result", request.getCommitShort(), safeTestName)
                        : String.format("result_%s_%s.%d.result", request.getCommitShort(), safeTestName, attemptNumber);
                    if (request.isRamDisk()) persistedName = "ram_" + persistedName;
                    Path persistedResult = requestTestsDir.resolve(persistedName);
                    Files.copy(namedResult, persistedResult, StandardCopyOption.REPLACE_EXISTING);
                    testLogger.info("Saved optimized result snapshot to: " + persistedResult);
                } catch (Exception copyError) {
                    testLogger.warning("Failed to persist optimized result file: " + copyError.getMessage());
                }
            }
            
            ShellVerdict verdict = ShellVerdict.of(resultContent);
            
            TestResult.Builder resultBuilder = TestResult.builder()
                .testName(request.getTestName())
                .commit(request.getCommit() != null ? request.getCommit() : "unknown")
                .commitShort(request.getCommitShort())
                .executionMode("docker_optimized")
                .timestamp(System.currentTimeMillis());
            
            if (dockerOptLogFilePath != null) {
                resultBuilder.addAttemptLogFile(dockerOptLogFilePath);
            }
            
            if (verdict == ShellVerdict.PASS) {
                resultBuilder.status(TestStatus.PASS);
            } else if (verdict == ShellVerdict.FAIL) {
                resultBuilder.status(TestStatus.FAIL);
            } else if (verdict == ShellVerdict.BLANK) {
                // CTP: a blank result is a failure
                resultBuilder.status(TestStatus.FAIL).message("Case produced a blank result");
            } else {
                resultBuilder.status(TestStatus.PASS).passWithoutOk(true);
            }
            return finalizeResult(resultBuilder, metricsBuilder, startNs, dockerImage, dockerImageCached, statsSummary);
        }
        
        // Check exit code
        TestResult.Builder resultBuilder = TestResult.builder()
            .testName(request.getTestName())
            .commit(request.getCommit() != null ? request.getCommit() : "unknown")
            .commitShort(request.getCommitShort())
            .executionMode("docker_optimized")
            .timestamp(System.currentTimeMillis());
            
        if (dockerOptLogFilePath != null) {
            resultBuilder.addAttemptLogFile(dockerOptLogFilePath);
        }
        
        // No result file. Like CTP, a case that ran to completion without writing a result is a
        // FAIL (blank result); a non-zero exit before that (docker run failure, cubrid_rel or setup
        // aborting under set -e) is an infrastructure error, not a verdict on the commit.
        if (exitCode == 0) {
            resultBuilder.status(TestStatus.FAIL).message("Case produced no result (blank result)");
        } else {
            resultBuilder.status(TestStatus.EXECUTION_ERROR).exitCode(exitCode)
                .message("Case produced no result; container exited with code " + exitCode);
        }

        return finalizeResult(resultBuilder, metricsBuilder, startNs, dockerImage, dockerImageCached, statsSummary);
        } finally {
            resultRead.countDown();
            if (removeSpareWorkDir) removeWorkDir(spareWorkDir, testLogger);
        }
        }
    }

    /**
     * The limits of a test container (process limit, CPU, memory, I/O) from the configuration and the
     * request's predicted demand, added to a docker run command. The regression executor uses them too.
     */
    static void addRuntimeLimits(Config config, TestRequest request, List<String> dockerCommand, Logger testLogger) {
        addRuntimeLimits(config, request, dockerCommand, testLogger, true);
    }

    /**
     * cpuAndMemory false: only the process and I/O limits. A regression case gets no CPU or memory
     * limit from predictions: CTP runs it without one, and a limit makes the product's own use fail.
     */
    static void addRuntimeLimits(Config config, TestRequest request, List<String> dockerCommand, Logger testLogger,
                                 boolean cpuAndMemory) {
        // shell_container_pids_limit (off by default): a process limit per container
        if (config.getShellContainerPidsLimit() > 0) {
            dockerCommand.add("--pids-limit=" + config.getShellContainerPidsLimit());
        }

        // Runtime limits from predicted demand or configured values (enforce admission control)
        com.navercorp.cubridqa.builder.tester.demand.PredictedDemand pd = request.getPredictedDemand();

        // CPU limits: only apply if explicitly enabled via config (default disabled to prioritize test success)
        boolean cpuLimitsApplied = false;
        double cpus = 0.0;
        if (cpuAndMemory && config.isDockerEnforceCpuLimits()) {
            // Priority: configured value > predicted demand > minimum
            Integer configuredMillicores = config.getDockerCpuLimitMillicores();
            if (configuredMillicores != null) {
                // Use configured value
                cpus = Math.max(0.1, configuredMillicores / 1000.0);
                dockerCommand.add("--cpus=" + String.format(java.util.Locale.ROOT, "%.3f", cpus));
                cpuLimitsApplied = true;
                testLogger.fine(String.format("Using configured CPU limit: %d millicores (%.3f cpus)", configuredMillicores, cpus));
            } else if (pd != null) {
                // Use predicted demand
                cpus = Math.max(0.1, pd.getCpuMillicores() / 1000.0);
                dockerCommand.add("--cpus=" + String.format(java.util.Locale.ROOT, "%.3f", cpus));
                cpuLimitsApplied = true;
                testLogger.fine(String.format("Using predicted CPU demand: %d millicores (%.3f cpus)", pd.getCpuMillicores(), cpus));
            }
        }

        // Memory limits: only apply if explicitly enabled via config (default disabled to prioritize test success)
        boolean memLimitsApplied = false;
        long memBytes = 0;
        if (cpuAndMemory && config.isDockerEnforceMemoryLimits() && config.isDockerMemoryLimitFromPeak()) {
            // Containment from the observed peak; without one, the configured limit or none
            memBytes = MemoryLimit.peakBytes(request.getObservedPeakMemMb(),
                config.getDockerMemoryLimitPeakFactor(), config.getDockerMemoryLimitFloorMb());
            Integer configuredMb = config.getDockerMemoryLimitMb();
            if (memBytes == 0 && configuredMb != null) memBytes = Math.max(256L * 1024 * 1024, configuredMb * 1024L * 1024);
            if (memBytes > 0) {
                dockerCommand.add("--memory=" + memBytes);
                dockerCommand.add("--memory-swap=" + memBytes);
                memLimitsApplied = true;
            }
            testLogger.info(String.format("Memory limit from observed peak %.1f MB: %s", request.getObservedPeakMemMb(),
                memBytes > 0 ? (memBytes >> 20) + " MB" : "none (no observed peak, no configured limit)"));
        } else if (cpuAndMemory && config.isDockerEnforceMemoryLimits()) {
            // Priority: configured value > predicted demand > minimum
            Integer configuredMb = config.getDockerMemoryLimitMb();
            if (configuredMb != null) {
                // Use configured value
                memBytes = Math.max(256L * 1024 * 1024, configuredMb * 1024L * 1024);
                dockerCommand.add("--memory=" + memBytes);
                dockerCommand.add("--memory-swap=" + memBytes); // Disable swap to prevent thrashing
                memLimitsApplied = true;
                testLogger.fine(String.format("Using configured memory limit: %d MB", configuredMb));
            } else if (pd != null) {
                // Use predicted demand
                memBytes = Math.max(256L * 1024 * 1024, pd.getMemBytes());
                dockerCommand.add("--memory=" + memBytes);
                dockerCommand.add("--memory-swap=" + memBytes); // Disable swap to prevent thrashing
                memLimitsApplied = true;
                testLogger.fine(String.format("Using predicted memory demand: %d bytes (%d MB)", pd.getMemBytes(), pd.getMemBytes() / (1024 * 1024)));
            }
        }

        if (cpuAndMemory && request.isRamDisk() && !memLimitsApplied) {
            memBytes = 4L << 30;
            dockerCommand.add("--memory=" + memBytes);
            dockerCommand.add("--memory-swap=" + memBytes);
            memLimitsApplied = true;
        }

        // I/O throughput limits: apply read/write limits if configured
        boolean ioLimitsApplied = false;
        long ioReadBps = 0;
        long ioWriteBps = 0;
        Integer configuredReadMbps = config.getDockerIoReadLimitMbps();
        Integer configuredWriteMbps = config.getDockerIoWriteLimitMbps();

        if (configuredReadMbps != null || configuredWriteMbps != null) {
            // Detect or get configured block device
            String devicePath = config.getDockerIoDevice();
            if (devicePath == null) {
                devicePath = DockerIoLimits.detectRootDevice(testLogger);
            }

            if (devicePath != null) {
                if (configuredReadMbps != null) {
                    ioReadBps = configuredReadMbps * 1024L * 1024; // Convert MB/s to bytes/s
                    dockerCommand.add("--device-read-bps");
                    dockerCommand.add(devicePath + ":" + ioReadBps);
                    testLogger.fine(String.format("Using I/O read limit: %d MB/s (%d bytes/s) on %s",
                        configuredReadMbps, ioReadBps, devicePath));
                }

                if (configuredWriteMbps != null) {
                    ioWriteBps = configuredWriteMbps * 1024L * 1024; // Convert MB/s to bytes/s
                    dockerCommand.add("--device-write-bps");
                    dockerCommand.add(devicePath + ":" + ioWriteBps);
                    testLogger.fine(String.format("Using I/O write limit: %d MB/s (%d bytes/s) on %s",
                        configuredWriteMbps, ioWriteBps, devicePath));
                }

                ioLimitsApplied = true;
            } else {
                testLogger.warning("I/O limits configured but device detection failed. Limits not applied.");
            }
        }

        // Log the limits configuration
        StringBuilder limitsMsg = new StringBuilder("Docker limits: ");
        limitsMsg.append(cpuLimitsApplied ? String.format("cpus=%.3f", cpus) : "cpus=unlimited");
        limitsMsg.append(", ");
        limitsMsg.append(memLimitsApplied ? String.format("memory=%dMB", memBytes / (1024 * 1024)) : "memory=unlimited");
        if (ioLimitsApplied) {
            limitsMsg.append(", I/O: ");
            if (configuredReadMbps != null) {
                limitsMsg.append(String.format("read=%dMB/s", configuredReadMbps));
            }
            if (configuredWriteMbps != null) {
                if (configuredReadMbps != null) limitsMsg.append(" ");
                limitsMsg.append(String.format("write=%dMB/s", configuredWriteMbps));
            }
        }
        testLogger.info(limitsMsg.toString());
    }

    /**
     * shell_container_prestart: sets this run's limits on a waiting container and attaches to its
     * output. Null when the container cannot be used (gone, or the limits were refused).
     */
    private Process attachSpare(ShellPrestart.Spare spare, List<String> limitArgs, Logger log) {
        try {
            List<String> update = ShellPrestart.Template.updateCommand(limitArgs, spare.id);
            if (update != null) {
                Process u = new ProcessBuilder(update).redirectErrorStream(true).start();
                ProcessIO.StreamReader out = new ProcessIO.StreamReader(u.getInputStream(), "DOCKER_UPDATE");
                out.start();
                if (!u.waitFor(30, TimeUnit.SECONDS) || u.exitValue() != 0) {
                    u.destroyForcibly();
                    out.join(1000);
                    log.warning("Pre-started container " + spare.name + ": docker update failed: " + out.getOutput().trim());
                    return null;
                }
            }
            return new ProcessBuilder("docker", "attach", "--no-stdin", "--sig-proxy=false", spare.id)
                .redirectErrorStream(true).start();
        } catch (IOException e) {
            log.warning("Pre-started container " + spare.name + ": " + e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Moves everything in {@code from} into {@code to} (same filesystem). */
    private static void moveContents(Path from, Path to) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(from)) {
            for (Path entry : entries) {
                Files.move(entry, to.resolve(entry.getFileName().toString()));
            }
        }
    }

    /** Waits for the container's client process to end; a container that does not exit is removed by force. */
    private static void awaitContainerExit(Process process, String container, Logger log) {
        try {
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                log.warning("Container " + container + " did not exit within 120 s of its script's end; removing it");
                process.destroyForcibly();
                DockerCtl.safeKillAndRemove(container, log);
                process.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Removes a work directory as the orchestrator removes a test's: plain delete, then the privileged one. */
    private static void removeWorkDir(Path dir, Logger log) {
        if (dir == null) return;
        try {
            SafeIo.deleteDirectory(dir.toFile());
            if (Files.exists(dir)) {
                SafeIo.deleteDirectoryWithPrivileges(dir.toFile(), log);
            }
        } catch (RuntimeException e) {
            log.fine("Could not remove " + dir + ": " + e.getMessage());
        }
    }

    /** Removes waiting containers with their directories; {@code wait}: return only when all are gone. */
    private void discardSpares(List<ShellPrestart.Spare> spares, boolean wait) {
        if (spares == null || spares.isEmpty()) return;
        List<java.util.concurrent.Future<?>> pending = new ArrayList<>();
        for (ShellPrestart.Spare s : spares) {
            pending.add(PRESTART_EXEC.submit(() -> {
                DockerCtl.safeKillAndRemove(s.id, prestartLogger);
                ShellScratch.remove(s.scratchDir, s.image, prestartLogger);
                removeWorkDir(s.workDir, prestartLogger);
            }));
        }
        if (!wait) return;
        for (java.util.concurrent.Future<?> f : pending) {
            try {
                f.get(120, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                prestartLogger.fine("Removing a pre-started container: " + e.getMessage());
            }
        }
    }

    /**
     * shell_container_prestart: starts, in the background, one waiting container for the
     * request's next run with these arguments, unless the tester already has one per slot or the
     * request has ended. A run that would not get a scratch directory now (the device guard)
     * gets no waiting container.
     */
    private void startSpareInBackground(ShellPrestart.Template template, String requestId, String image) {
        if (!prestartPool.reserve(requestId)) return;
        PRESTART_EXEC.execute(() -> {
            ShellPrestart.Spare spare = null;
            Path work = null;
            Path scratch = null;
            try {
                if (CancelledRequests.isCancelled(requestId)) return;
                work = Files.createTempDirectory(Paths.get(config.getWorkDir()), "prestart_");
                if (template.usesScratch()) {
                    scratch = ShellScratch.create(config.getShellScratchDir(), work.getFileName().toString(),
                        config.getShellScratchMaxUsedPercent(), prestartLogger);
                    if (scratch == null) return;
                }
                String name = "tester_prestart_" + requestId + "_" + PRESTART_SEQ.incrementAndGet() + "_" + System.currentTimeMillis();
                List<String> cmd = template.waitingCommand(name, work, scratch, ShellPrestart.MAX_WAIT_SECONDS);
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                ProcessIO.StreamReader out = new ProcessIO.StreamReader(p.getInputStream(), "DOCKER_PRESTART");
                out.start();
                boolean done = p.waitFor(120, TimeUnit.SECONDS);
                if (!done) p.destroyForcibly();
                out.join(2000);
                String id = out.getOutput().trim();
                if (!done || p.exitValue() != 0 || !id.matches("[0-9a-f]{12,64}")) {
                    prestartLogger.warning("Could not pre-start a container for " + requestId + ": " + id);
                    DockerCtl.safeKillAndRemove(name, prestartLogger);
                    return;
                }
                spare = new ShellPrestart.Spare(template.signature(), requestId, name, id, work, scratch, image,
                    System.currentTimeMillis());
            } catch (IOException | RuntimeException e) {
                prestartLogger.warning("Could not pre-start a container for " + requestId + ": " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                if (spare == null) {
                    prestartPool.startFailed();
                    ShellScratch.remove(scratch, null, prestartLogger);
                    removeWorkDir(work, prestartLogger);
                } else if (!prestartPool.started(spare)) {
                    // the request ended while the container was starting
                    discardSpares(java.util.Collections.singletonList(spare), false);
                } else if (CancelledRequests.isCancelled(requestId)) {
                    discardSpares(prestartPool.requestEnded(requestId), false);
                }
            }
        });
    }
    
    static String computeRelativeTestDir(Path repoRoot, Path testDir, Logger logger) {
        try {
            Path repoReal;
            Path testReal;
            try {
                repoReal = repoRoot.toRealPath();
            } catch (IOException e) {
                repoReal = repoRoot.toAbsolutePath().normalize();
            }
            try {
                testReal = testDir.toRealPath();
            } catch (IOException e) {
                testReal = testDir.toAbsolutePath().normalize();
            }

            if (testReal.startsWith(repoReal)) {
                String rel = repoReal.relativize(testReal).toString().replace('\\', '/');
                return rel.isEmpty() ? "" : rel;
            }
        } catch (Exception e) {
            logger.fine("Unable to compute relative path for test directory: " + e.getMessage());
        }
        logger.fine("Test directory " + testDir + " is outside repository root " + repoRoot + "; using repo root.");
        return "";
    }
    
    /**
     * Generate docker optimized log filename with attempt number for uniqueness
     */
    private String storageName(TestRequest request) {
        return request.getTestName() + (request.isRamDisk() ? ".ram" : "");
    }

    private String generateDockerOptLogFileName(String commitShort, String testName, int attemptNumber) {
        String safeTestName = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
        if (attemptNumber == 1) {
            return String.format("docker_opt_%s_%s.log", commitShort, safeTestName);
        } else {
            return String.format("docker_opt_%s_%s.%d.log", commitShort, safeTestName, attemptNumber);
        }
    }

    private TestResult finalizeResult(TestResult.Builder builder, TestExecutionMetrics.Builder metricsBuilder, long startNs,
                                      String dockerImage, boolean dockerImageCached,
                                      DockerStatsCollector.StatsSummary statsSummary) {
        long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
        metricsBuilder.durationMs(durationMs);
        metricsBuilder.dockerImage(dockerImage);
        metricsBuilder.dockerImageCached(dockerImageCached);
        if (statsSummary != null && statsSummary.hasSamples()) {
            statsSummary.applyTo(metricsBuilder, durationMs);
        }
        TestExecutionMetrics metrics = metricsBuilder.build();
        builder.executionMetrics(metrics);
        builder.executionMode("docker_optimized");
        return builder.build();
    }

    private DockerStatsCollector.StatsSummary stopCollector(DockerStatsCollector collector) {
        if (collector == null) {
            return null;
        }
        return collector.stopAndSummarize();
    }
    
    /**
     * Get the host user's UID for ownership fix inside container
     */
    static String getHostUid() {
        try {
            ProcessBuilder pb = new ProcessBuilder("id", "-u");
            Process p = pb.start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String uid = reader.readLine();
                p.waitFor();
                return uid != null ? uid.trim() : "1000";
            }
        } catch (Exception e) {
            return "1000"; // Default fallback
        }
    }
    
    /**
     * Get the host user's GID for ownership fix inside container
     */
    static String getHostGid() {
        try {
            ProcessBuilder pb = new ProcessBuilder("id", "-g");
            Process p = pb.start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String gid = reader.readLine();
                p.waitFor();
                return gid != null ? gid.trim() : "1000";
            }
        } catch (Exception e) {
            return "1000"; // Default fallback
        }
    }
}
