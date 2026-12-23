package com.navercorp.cubridqa.builder.exec;

import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.docker.DockerImageBuilder;
import com.navercorp.cubridqa.builder.docker.DockerLabels;
import com.navercorp.cubridqa.builder.git.ShellTcSync;
import com.navercorp.cubridqa.builder.regression.RegressionAnswer;
import com.navercorp.cubridqa.builder.regression.RegressionConsole;
import com.navercorp.cubridqa.builder.regression.RegressionHealth;
import com.navercorp.cubridqa.builder.regression.RegressionScript;
import com.navercorp.cubridqa.builder.tester.CancelledRequests;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import com.navercorp.cubridqa.builder.tester.TestResult;
import com.navercorp.cubridqa.builder.tester.TestStatus;
import com.navercorp.cubridqa.builder.tester.stats.TestExecutionMetrics;
import org.json.JSONObject;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs one case of a regression run (a request with a "regression" object) as CTP would run it, in
 * a container of its own (docs/QAHOME_REGRESSION.md, section 6). There is no fallback to another
 * executor: whatever goes wrong on the tester's side is a system fault in the answer
 * (RegressionAnswer), and the runner sends the case elsewhere.
 *
 * <p>The container runs the optimized executor's set-up and then RegressionScript. On a timeout the
 * tester ends the case's processes the way CTP does (RegressionScript.timeoutScript) and lets the
 * script go on with CTP's after-case check, so a timed-out case still reports its cores.
 */
public final class RegressionExecutor {
    /** Label naming the tester instance that started a container; a restarted tester removes its own. */
    public static final String INSTANCE_LABEL = "builder_tester.regression_tester";
    static final int CONSOLE_MAX_BYTES = 4 * 1024 * 1024;
    private static final long HEALTH_INTERVAL_MS = 2_000L;
    private static final long SETUP_LIMIT_MS = TimeUnit.MINUTES.toMillis(20);
    private static final long MB = 1024L * 1024L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile Path dockerRoot;

    private final Config config;
    private final BuildCache buildCache;
    private final ShellTcSync shellTcSync;
    private final CtpProvisioner ctpProvisioner;
    private final Object imageBuilder;
    private final String instance;

    public RegressionExecutor(Config config, BuildCache buildCache, ShellTcSync shellTcSync, Object imageBuilder,
                              CtpProvisioner ctpProvisioner) {
        this.config = config;
        this.buildCache = buildCache;
        this.shellTcSync = shellTcSync;
        this.imageBuilder = imageBuilder;
        this.ctpProvisioner = ctpProvisioner;
        this.instance = instanceId(config);
    }

    /** host:port of this tester, as the Builder knows it. */
    static String instanceId(Config config) {
        String advertised = config.getTesterAdvertisedAddress();
        if (advertised != null) {
            return advertised;
        }
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            host = "localhost";
        }
        return host + ":" + config.getTesterPort();
    }

    public String instance() {
        return instance;
    }

    /**
     * Removes containers this tester instance left behind (it was killed or restarted while cases
     * ran). Only its own: instances on one host share the Docker daemon.
     */
    public void removeLeftovers(Logger log) {
        String filter = "label=" + INSTANCE_LABEL + "=" + instance;
        try {
            Process p = new ProcessBuilder("docker", "ps", "-aq", "--filter", filter).redirectErrorStream(true).start();
            String ids = new String(readAll(p), StandardCharsets.UTF_8).trim();
            p.waitFor(60, TimeUnit.SECONDS);
            if (p.exitValue() != 0 || ids.isEmpty()) {
                return;
            }
            List<String> rm = new ArrayList<>(Arrays.asList("docker", "rm", "-f"));
            rm.addAll(Arrays.asList(ids.split("\\s+")));
            Process r = new ProcessBuilder(rm).redirectErrorStream(true).start();
            readAll(r);
            r.waitFor(120, TimeUnit.SECONDS);
            log.warning("Removed " + (rm.size() - 3) + " regression container(s) an earlier run of this tester left behind");
        } catch (Exception e) {
            log.warning("Could not look for regression containers left behind: " + e.getMessage());
        }
    }

    /**
     * What /health says of this tester for regression runs: the account QAHome's crash links name,
     * whether a crashing case leaves a core file where CTP's check finds it, and the free disk space.
     */
    public JSONObject health() {
        String pattern;
        try {
            pattern = new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/core_pattern")), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            pattern = null;
        }
        String coreProblem = coreSettingProblem(pattern);
        long freeMb = -1;
        try {
            freeMb = Files.getFileStore(Paths.get(config.getWorkDir())).getUsableSpace() / MB;
        } catch (IOException | SecurityException ignore) {
            // unknown
        }
        return new JSONObject()
            .put("tester", instance)
            .put("address", new JSONObject().put("host", sshHost(config)).put("port", config.getRegressionSshPort())
                .put("user", config.getRegressionSshUser()))
            .put("cores", new JSONObject().put("ok", coreProblem == null).put("pattern", pattern == null ? "" : pattern)
                .put("problem", coreProblem == null ? "" : coreProblem))
            .put("workDirFreeMb", freeMb)
            .put("diskFreeMinMb", config.getRegressionDiskFreeMinMb())
            .put("diskOk", freeMb < 0 || freeMb >= config.getRegressionDiskFreeMinMb());
    }

    /**
     * Why a crash under kernel.core_pattern leaves no core file that CTP's check finds (it looks for
     * "core*" files under $CUBRID, init_path and the case's directory), or null. Needs root to change:
     * kernel.core_pattern=core (docs/QAHOME_REGRESSION.md, section 8).
     */
    public static String coreSettingProblem(String pattern) {
        if (pattern == null) {
            return "kernel.core_pattern cannot be read";
        }
        if (pattern.startsWith("|")) {
            return EnvScriptFactory.coreFilesHiddenReason(pattern);
        }
        if (pattern.contains("/")) {
            return "kernel.core_pattern writes core files to " + pattern + ", where CTP's check does not look";
        }
        if (!pattern.startsWith("core")) {
            return "kernel.core_pattern names core files " + pattern + "; CTP's check looks for core*";
        }
        return null;
    }

    public TestResult execute(TestRequest request, Path workDir, Logger log) {
        long startNs = System.nanoTime();
        RegressionAnswer a = new RegressionAnswer();
        a.tester = instance;
        a.floorMb = config.getRegressionDiskFreeMinMb();
        a.sshPort = config.getRegressionSshPort();
        a.sshUser = config.getRegressionSshUser();
        a.sshHost = sshHost(config);
        TestExecutionMetrics.Builder metrics = TestExecutionMetrics.builder()
            .buildPackageName(request.getBuildPackage())
            .metricsComplete(false);
        String status;
        try {
            status = run(request, workDir, log, a, metrics);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            a.fault = "the tester was interrupted";
            status = TestStatus.EXECUTION_ERROR.getValue();
        } catch (Exception e) {
            log.log(Level.WARNING, "Regression case could not run", e);
            a.fault = "the tester could not run the case: " + (e.getMessage() != null ? e.getMessage() : e.toString());
            status = TestStatus.EXECUTION_ERROR.getValue();
        }
        String fault = a.fault();
        TestResult.Builder b = TestResult.builder()
            .testName(request.getTestName())
            .commit(request.getCommit() != null ? request.getCommit() : "unknown")
            .commitShort(request.getCommitShort())
            .timestamp(System.currentTimeMillis())
            .containerName(a.container)
            .executionMode("docker_regression")
            .regression(a.toJson());
        if (status == null) {
            if (fault != null) {
                b.status(TestStatus.EXECUTION_ERROR).message("System fault: " + fault);
            } else {
                ShellVerdict verdict = ShellVerdict.of(a.result);
                if (a.timedOut) {
                    b.status(TestStatus.FAIL).message("Case timed out");
                } else if (verdict == ShellVerdict.FAIL) {
                    b.status(TestStatus.FAIL);
                } else if (verdict == ShellVerdict.BLANK) {
                    b.status(TestStatus.FAIL).message("Case produced a blank result");
                } else {
                    b.status(TestStatus.PASS).passWithoutOk(verdict == ShellVerdict.PASS_WITHOUT_OK);
                }
            }
        } else {
            b.status(status).message(fault != null ? "System fault: " + fault : status);
        }
        metrics.durationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
        b.executionMetrics(metrics.build());
        log.info("Regression case " + request.getTestName() + ": " + (fault != null ? "fault: " + fault
            : "ran, timedOut=" + a.timedOut + ", " + a.elapseMs + " ms"));
        return b.build();
    }

    /** Returns null when the case ran (its verdict decides), else the status to answer. */
    private String run(TestRequest request, Path workDir, Logger log, RegressionAnswer a,
                       TestExecutionMetrics.Builder metrics) throws Exception {
        JSONObject opts = request.getRegression();
        String requestId = request.getRequestId();
        if (CancelledRequests.isCancelled(requestId)) {
            a.fault = "request cancelled";
            return "cancelled";
        }
        Path dockerWorkDir = Files.createTempDirectory(workDir, "regression_");
        Files.createDirectories(dockerWorkDir.resolve("regression"));

        // The image with the build installed
        String commitShort = request.getCommitShort() != null ? request.getCommitShort() : "unknown";
        String baselineShort = request.getBaselineShort() != null ? request.getBaselineShort() : "unknown";
        String variant = DockerImageBuilder.imageVariant(baselineShort, request.getBuildType(), request.getBuildPackage());
        String image;
        try {
            image = image(commitShort, baselineShort, variant, request, log, metrics);
        } catch (Exception e) {
            Throwable root = e instanceof InvocationTargetException ? ((InvocationTargetException) e).getTargetException() : e;
            a.fault = "no image of the build: " + (root != null && root.getMessage() != null ? root.getMessage() : String.valueOf(root));
            return TestStatus.ENVIRONMENT_ERROR.getValue();
        }
        metrics.dockerImage(image);

        // CTP and the case's checkout
        Path ctpSource = EnvScriptFactory.shellCtpSource(config, ctpProvisioner, request, log);
        EnvScriptFactory.stageCtpResources(ctpSource, dockerWorkDir.resolve("CTP"), log);
        boolean shared = config.isTcCheckoutShared();
        Path repo;
        String relativeDir;
        try {
            repo = shared
                ? shellTcSync.prepareSharedCheckout(log, requestId, request.getShellTcBranch(), request.getShellTcCommit())
                : shellTcSync.prepareRequestWorkspace(log, requestId, request.getShellTcBranch(), request.getShellTcCommit());
            Path testDir = TestDirectoryResolver.resolve(repo, request, log);
            if (!Files.isReadable(testDir)) {
                throw new IOException("cannot read the test directory " + testDir);
            }
            relativeDir = OptimizedDockerExecutor.computeRelativeTestDir(repo, testDir, log);
        } catch (Exception e) {
            a.fault = "testcase checkout failed: " + e.getMessage();
            return TestStatus.ENVIRONMENT_ERROR.getValue();
        }

        String token = Long.toHexString(RANDOM.nextLong() | Long.MIN_VALUE) + Long.toHexString(RANDOM.nextLong() | Long.MIN_VALUE);
        Map<String, String> caseEnv = new HashMap<>();
        JSONObject env = opts.optJSONObject("caseEnv");
        if (env != null) {
            for (String k : env.keySet()) caseEnv.put(k, String.valueOf(env.get(k)));
        }
        String script = EnvScriptFactory.optimizedSetup(request.getTestName(), request.getExpectedBuildVersion(), relativeDir,
                "/workspace/CTP", EnvScriptFactory.TESTCASE_MOUNT, false, requestId, shared)
            .append(RegressionScript.body(request.getTestScript(), token, caseEnv, a.sshHost, a.sshPort, a.sshUser))
            .toString();
        Path scriptPath = dockerWorkDir.resolve("run_test.sh");
        Files.write(scriptPath, script.getBytes(StandardCharsets.UTF_8));
        scriptPath.toFile().setExecutable(true);

        // The container
        String safeName = request.getTestName().replaceAll("[^a-zA-Z0-9_.-]", "_");
        if (safeName.length() > 80) safeName = safeName.substring(safeName.length() - 80);
        String container = config.getRegressionContainerPrefix() + "_" + safeName + "_" + Long.toString(System.nanoTime(), 36);
        a.container = container;
        boolean scratchOnTester = "tester".equals(opts.optString("scratch", "disk"));
        Path scratch = scratchOnTester
            ? ShellScratch.create(config.getShellScratchDir(), dockerWorkDir.getFileName().toString(),
                config.getShellScratchMaxUsedPercent(), log)
            : null;
        List<String> cmd = new ArrayList<>(Arrays.asList("docker", "run", "--rm"));
        OptimizedDockerExecutor.addRuntimeLimits(config, request, cmd, log, false);
        if (config.getRegressionMemoryLimitMb() > 0) {
            long mem = config.getRegressionMemoryLimitMb() * MB;
            cmd.addAll(Arrays.asList("--memory=" + mem, "--memory-swap=" + mem));
        }
        long coreBytes = config.getRegressionCoreLimitMb() * MB;
        cmd.add("--ulimit");
        cmd.add("core=" + coreBytes + ":" + coreBytes);
        cmd.addAll(Arrays.asList("--log-driver", "json-file", "--log-opt", "max-size=50m", "--log-opt", "max-file=3"));
        cmd.addAll(Arrays.asList("--name", container));
        DockerLabels.addRequestLabel(cmd, requestId);
        cmd.addAll(Arrays.asList("--label", INSTANCE_LABEL + "=" + instance));
        cmd.addAll(Arrays.asList("--cap-add", "SYS_ADMIN", "--security-opt", "apparmor=unconfined", "--init",
            "--tmpfs", "/tmp:exec,size=2G", "--shm-size=2g"));
        if (scratch != null) {
            cmd.addAll(Arrays.asList("-v", scratch + ":/workspace/runtime"));
        }
        cmd.addAll(Arrays.asList("-v", dockerWorkDir + ":/workspace"));
        EnvScriptFactory.addTestcaseVolumes(cmd, repo, shared);
        cmd.addAll(Arrays.asList("-e", "CTP_HOME=/workspace/CTP", "-e", "init_path=/workspace/CTP/shell/init_path",
            "-e", "HOST_UID=" + OptimizedDockerExecutor.getHostUid(), "-e", "HOST_GID=" + OptimizedDockerExecutor.getHostGid()));
        if (config.isShellOverlayVolatile()) {
            cmd.addAll(Arrays.asList("-e", "BT_OVERLAY_VOLATILE=1"));
        }
        cmd.addAll(Arrays.asList("-w", "/workspace", "--entrypoint", "bash", image, "-lc", "/workspace/run_test.sh"));
        log.info("Regression container: " + String.join(" ", cmd));

        List<Path> watched = new ArrayList<>(Arrays.asList(dockerWorkDir, scratch, dockerRoot()));
        RegressionHealth health = new RegressionHealth(watched, HEALTH_INTERVAL_MS, RegressionHealth::vmstatOomKills);
        RegressionConsole console = new RegressionConsole(token, CONSOLE_MAX_BYTES);
        a.console = console;
        int timeoutMinutes = opts.optInt("caseTimeoutMinutes", 90);
        long finishMs = TimeUnit.MINUTES.toMillis(config.getRegressionFinishMinutes());
        String status = null;
        health.start();
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        Thread reader = new Thread(() -> {
            try {
                console.readAll(process.getInputStream());
            } catch (IOException e) {
                log.fine("Regression console ended: " + e.getMessage());
            }
        }, "regression-console");
        reader.setDaemon(true);
        reader.start();
        try {
            long launched = System.nanoTime();
            long endedAt = 0;
            boolean removed = false;
            while (!console.closed()) {
                long now = System.nanoTime();
                if (CancelledRequests.isCancelled(requestId)) {
                    DockerCtl.safeKillAndRemove(container, log);
                    a.fault = "request cancelled";
                    status = "cancelled";
                    removed = true;
                    break;
                }
                if (!console.started()) {
                    if (now - launched > TimeUnit.MILLISECONDS.toNanos(SETUP_LIMIT_MS)) {
                        a.fault = "the container's set-up took over " + SETUP_LIMIT_MS / 60_000 + " minutes";
                        break;
                    }
                } else if (!console.ended()) {
                    if (!a.timedOut && now - console.startedNanos() > TimeUnit.MINUTES.toNanos(timeoutMinutes)) {
                        a.timedOut = true;
                        log.warning("Regression case " + request.getTestName() + " timed out after " + timeoutMinutes
                            + " min; ending it as CTP does");
                        endCase(container, log);
                        endedAt = now;
                    } else if (a.timedOut && now - endedAt > TimeUnit.MILLISECONDS.toNanos(finishMs)) {
                        break;   // the case does not end: fault
                    }
                } else if (now - console.endedNanos() > TimeUnit.MILLISECONDS.toNanos(finishMs) && !console.done()) {
                    break;       // the after-case check hangs: fault
                }
                if (console.done() && !process.isAlive()) {
                    break;
                }
                Thread.sleep(200);
            }
            // After the done marker the container only unmounts and exits; otherwise it hangs or was cancelled
            if (!removed && process.isAlive() && !(console.done() && process.waitFor(60, TimeUnit.SECONDS))) {
                DockerCtl.safeKillAndRemove(container, log);
                process.destroyForcibly();
            }
            reader.join(10_000);
        } finally {
            if (process.isAlive()) {
                DockerCtl.safeKillAndRemove(container, log);
                process.destroyForcibly();
            }
            health.stop();
            ShellScratch.remove(scratch, image, log);
        }

        if (console.started()) {
            long end = console.endedNanos() != 0 ? console.endedNanos() : System.nanoTime();
            a.elapseMs = TimeUnit.NANOSECONDS.toMillis(end - console.startedNanos());
        }
        Path out = dockerWorkDir.resolve("regression");
        a.result = readText(out.resolve(RegressionScript.RESULT_FILE), CONSOLE_MAX_BYTES);
        a.finalCheck = readText(out.resolve(RegressionScript.FINAL_CHECK_FILE), 64 * 1024);
        String fcExit = readText(out.resolve(RegressionScript.FINAL_CHECK_EXIT_FILE), 100);
        if (fcExit != null && fcExit.trim().matches("[0-9]{1,3}")) {
            a.finalCheckExit = Integer.valueOf(fcExit.trim());
        }
        long[] counters = RegressionHealth.containerCounters(readText(out.resolve(RegressionScript.COUNTERS_FILE), 4096));
        a.diskFreeMinMb = health.diskFreeMinMb();
        a.diskFreeMinPath = health.diskFreeMinPath();
        // The host's count includes kills in the container's memory cgroup
        a.oomKills = Math.max(health.hostOomKills(), counters[0]);
        a.pidsLimitHits = counters[1];
        if (a.result == null && console.done()) {
            a.result = "";   // the case removed its .result: blank, as CTP reads it
        }
        return status;
    }

    /** Ends a timed-out case inside its container, the way CTP does. */
    private static void endCase(String container, Logger log) {
        try {
            Process p = new ProcessBuilder("docker", "exec", container, "bash", "-c", RegressionScript.timeoutScript())
                .redirectErrorStream(true).start();
            Thread drain = new Thread(() -> {
                try {
                    readAll(p);
                } catch (IOException ignore) {
                    // gone
                }
            });
            drain.setDaemon(true);
            drain.start();
            if (!p.waitFor(150, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warning("Ending the timed-out case in " + container + " took over 150 s");
            }
        } catch (Exception e) {
            log.warning("Could not end the timed-out case in " + container + ": " + e.getMessage());
        }
    }

    private String image(String commitShort, String baselineShort, String variant, TestRequest request, Logger log,
                         TestExecutionMetrics.Builder metrics) throws Exception {
        if (imageBuilder == null) {
            throw new IllegalStateException("no image builder on this tester");
        }
        boolean exists = false;
        try {
            Object has = imageBuilder.getClass().getMethod("hasImage", String.class, String.class)
                .invoke(imageBuilder, commitShort, variant);
            exists = Boolean.TRUE.equals(has);
        } catch (NoSuchMethodException e) {
            // download below
        }
        Path pkg = null;
        if (!exists) {
            Files.createDirectories(Paths.get(config.getWorkDir(), "cache"));
            pkg = buildCache.downloadIfNeeded(request.getBuildPackage(), commitShort, baselineShort, log);
            metrics.packageCached(buildCache.wasLastFetchFromCache());
        } else {
            metrics.packageCached(true);
        }
        String image = (String) imageBuilder.getClass().getMethod("getOrBuildImage", String.class, String.class, Path.class)
            .invoke(imageBuilder, commitShort, variant, pkg);
        if (image == null || image.isEmpty()) {
            throw new IllegalStateException("the image builder gave no image");
        }
        return image;
    }

    static String sshHost(Config config) {
        String host = config.getRegressionSshHost();
        if (!host.isEmpty()) {
            return host;
        }
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (IOException e) {
            return "127.0.0.1";
        }
    }

    /** Docker's root directory (images, container layers), or null when docker does not say. */
    private static Path dockerRoot() {
        Path root = dockerRoot;
        if (root != null) {
            return root;
        }
        try {
            Process p = new ProcessBuilder("docker", "info", "--format", "{{.DockerRootDir}}").redirectErrorStream(true).start();
            String text = new String(readAll(p), StandardCharsets.UTF_8).trim();
            if (p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0 && text.startsWith("/")) {
                dockerRoot = root = Paths.get(text);
            }
        } catch (Exception ignore) {
            // unknown
        }
        return root;
    }

    private static String readText(Path file, int maxBytes) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            byte[] b = Files.readAllBytes(file);
            if (b.length > maxBytes) {
                b = Arrays.copyOf(b, maxBytes);
            }
            return new String(b, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readAll(Process p) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        java.io.InputStream in = p.getInputStream();
        while ((n = in.read(buf)) >= 0) {
            if (out.size() < 1 << 20) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
