package com.navercorp.cubridqa.builder.exec;

import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.docker.DockerImageBuilder;
import com.navercorp.cubridqa.builder.docker.DockerLabels;
import com.navercorp.cubridqa.builder.git.ShellTcSync;
import com.navercorp.cubridqa.builder.regression.CaseCrashes;
import com.navercorp.cubridqa.builder.regression.CrashStore;
import com.navercorp.cubridqa.builder.regression.CubridConf;
import com.navercorp.cubridqa.builder.regression.DiskProbe;
import com.navercorp.cubridqa.builder.regression.RegressionAnswer;
import com.navercorp.cubridqa.builder.regression.RegressionConsole;
import com.navercorp.cubridqa.builder.regression.RegressionHealth;
import com.navercorp.cubridqa.builder.regression.RegressionScript;
import com.navercorp.cubridqa.builder.regression.RerunCase;
import com.navercorp.cubridqa.builder.regression.SharedCtp;
import com.navercorp.cubridqa.builder.tester.CancelledRequests;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import com.navercorp.cubridqa.builder.tester.TestResult;
import com.navercorp.cubridqa.builder.tester.TestStatus;
import com.navercorp.cubridqa.builder.tester.stats.TestExecutionMetrics;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * script go on with CTP's after-case check, so a timed-out case still reports its cores. A crash, found
 * in the case or after it, is archived on this host (CaseCrashes, CrashStore).
 */
public final class RegressionExecutor {
    /** Label naming the tester instance that started a container; a restarted tester removes its own. */
    public static final String INSTANCE_LABEL = "builder_tester.regression_tester";
    /** Label naming the process of that tester: the containers of a process that is gone are left behind. */
    static final String PROCESS_LABEL = "builder_tester.regression_process";
    /**
     * In a case's attempt directory, beside the directory with everything else: whose it is, for a tester that starts after it
     * was killed. It is there first and goes last, so that no moment to be killed leaves something nobody knows.
     */
    static final String OWNER_FILE = ".regression_owner";
    /** The orchestrator leaves an attempt directory with this file alone. */
    private static final String KEEP_FILE = "KEEP_WORKSPACE";
    static final int CONSOLE_MAX_BYTES = 4 * 1024 * 1024;
    private static final long HEALTH_INTERVAL_MS = 500L;
    private static final long SETUP_LIMIT_MS = TimeUnit.MINUTES.toMillis(20);
    /** A minute of the limits here; shorter in tests. */
    private static final long MINUTE_MS = Long.getLong("bt.regression.minute.ms", 60_000L);
    /** How long Docker may take to end a case whose time is over, and how often it is asked. */
    private static final int END_LIMIT_SECONDS = 150;
    /** How long a container may take to go when its script is done: it unmounts, and Docker deletes its files. */
    private static final int GONE_MINUTES = 5;
    private static final long SWEEP_INTERVAL_MS = TimeUnit.MINUTES.toMillis(10);
    /** As long as something of an earlier process is there: its containers may still run, beside the new cases. */
    private static final long LEFTOVERS_INTERVAL_MS = MINUTE_MS / 2;
    /** How often what an earlier process left behind is looked for at that interval: what is there still cannot be removed. */
    private static final int LEFTOVERS_TRIES = 20;
    private static final int REMOVE_LIMIT_SECONDS = 300;
    /** For the container that makes CUBRID's configuration files: seconds, but on a busy disk its start alone takes minutes. */
    private static final int CONF_LIMIT_SECONDS = 1200;
    private static final int OOM_SCORE_ADJ = 500;
    /**
     * What the CTP nodes have and a new container does not: 327,680 open files (Docker's 1,048,576 make cub_master, which
     * closes them all, start 0.7 s later), and 2,048 connections that may wait to be taken. The kernel begins each new
     * network with 128, and a case with hundreds of clients on a busy machine could see refused ones that no CTP node has.
     */
    private static final List<String> CTP_NODE_LIMITS = Arrays.asList("--ulimit", "nofile=327680:327680", "--sysctl", "net.core.somaxconn=2048");
    private static final long MB = 1024L * 1024L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile Path dockerRoot;

    private final Config config;
    private final BuildCache buildCache;
    private final ShellTcSync shellTcSync;
    private final CtpProvisioner ctpProvisioner;
    private final Object imageBuilder;
    private final String instance;
    private final String process = Long.toHexString(RANDOM.nextLong() | Long.MIN_VALUE);
    private final CrashStore crashes;
    /** null when cases take CTP from this machine's own installation, which can change at any time: then each has a copy. */
    private final SharedCtp sharedCtp;
    private final CubridConf cubridConf = new CubridConf();
    /** null with regression_disk_probe_seconds=0. */
    private final DiskProbe disk;
    /** The housekeeping looks it up, for a name server can be slow and /health must not wait for it. */
    private volatile Address address;
    /** The free space of the work directory and what the crash archives' store says of itself, as of the last {@link #lookAtDisk}. */
    private volatile long freeMb = -1;
    private volatile JSONObject crashState;
    /** What could not be removed of cases that are over. */
    private final Queue<Stuck> stuck = new ConcurrentLinkedQueue<>();

    /** The host in QAHome's crash links, and why it may not lead there (or empty). */
    private static final class Address {
        private static final String SET = "; regression_ssh_host must be the address that QAHome reaches";

        final String host;
        final String problem;

        Address(String host, String problem) {
            this.host = host;
            this.problem = problem;
        }

        static Address of(Config config) {
            String host = config.getRegressionSshHost();
            if (host.isEmpty() && config.getTesterAdvertisedAddress() != null) {
                host = config.getTesterAdvertisedAddress().replaceFirst(":[0-9]+$", "");
            }
            try {
                InetAddress a = host.isEmpty() ? InetAddress.getLocalHost() : InetAddress.getByName(host);
                if (host.isEmpty()) host = a.getHostAddress();
                return new Address(host, a.isLoopbackAddress() ? host + " is a loopback address" + SET : "");
            } catch (IOException e) {
                return new Address(host.isEmpty() ? "127.0.0.1" : host, "cannot resolve " + e.getMessage() + SET);
            }
        }
    }

    private static final class Stuck {
        /** null: it is gone, only files are left. */
        final String container;
        final Path attempt;

        Stuck(String container, Path attempt) {
            this.container = container;
            this.attempt = attempt;
        }
    }

    public RegressionExecutor(Config config, BuildCache buildCache, ShellTcSync shellTcSync, Object imageBuilder,
                              CtpProvisioner ctpProvisioner) {
        this.config = config;
        this.buildCache = buildCache;
        this.shellTcSync = shellTcSync;
        this.imageBuilder = imageBuilder;
        this.ctpProvisioner = ctpProvisioner;
        this.instance = instanceId(config);
        this.address = Address.of(config);
        this.crashes = new CrashStore(Paths.get(config.getRegressionErrorBackupDir()), String.valueOf(config.getTesterPort()),
            config.getRegressionCrashKeepDays(), config.getRegressionCrashUnpackedKeepHours(), config.getRegressionCrashDiskFreeMinGb() * 1024 * MB,
            Logger.getLogger(CrashStore.class.getName()));
        this.sharedCtp = ctpProvisioner == null || !config.isShellCtpFromRepo() ? null
            : new SharedCtp(ctpProvisioner, Paths.get(config.getWorkDir()), config.getTesterPort(), process);
        this.disk = config.getRegressionDiskProbeSeconds() == 0 ? null
            : new DiskProbe(Paths.get(config.getWorkDir(), ".disk_probe_" + config.getTesterPort()), config.getRegressionDiskProbeSeconds() * 1000L,
                config.getRegressionDiskSlowMs(), config.getRegressionDiskStallMs(), config.getRegressionDiskSlowMinCases(),
                config.getRegressionDiskAloneSlowMs(), config.getRegressionDiskAloneWaitMinutes() * 60_000L);
        if (imageBuilder instanceof DockerImageBuilder) ((DockerImageBuilder) imageBuilder).setOwnerLabels(ownerLabels());
        lookAtDisk();
    }

    /** What {@link #removeLeftovers} knows a container of this tester by. */
    private List<String> ownerLabels() {
        return Arrays.asList("--label", INSTANCE_LABEL + "=" + instance, "--label", PROCESS_LABEL + "=" + process);
    }

    /** Gets what /health says of the free space and the crash archives. It can take minutes while the disk hangs, which {@link DiskProbe} says. */
    public void lookAtDisk() {
        long free = -1;
        try {
            free = Files.getFileStore(Paths.get(config.getWorkDir())).getUsableSpace() / MB;
        } catch (IOException | SecurityException ignore) {
            // unknown
        }
        freeMb = free;
        crashState = crashes.health();
    }

    /** Whether the disk hangs, by {@link DiskProbe}'s limit; asks only what is in memory. */
    public boolean diskHangs() {
        return disk != null && disk.hangs();
    }

    /** Whether the tester waits with its next regression case because its disk is slow; alone: DiskProbe.holds. */
    public boolean holds(int running, String testKey, boolean alone) {
        return disk != null && disk.holds(running, testKey, alone);
    }

    /**
     * What the tester does beside its cases: what a killed tester left behind, once, what Docker did not remove of
     * its own cases, old crash archives, the host's address, the disk's speed.
     */
    public void startHousekeeping(Logger log) {
        if (disk != null) disk.start();
        Thread t = new Thread(() -> {
            boolean clean = false;
            for (int tries = 1; ; tries++) {
                try {
                    address = Address.of(config);
                    removeStuck(log);
                    clean = clean || removeLeftovers(log);
                    if (sharedCtp != null) sharedCtp.sweep(System.currentTimeMillis());
                    crashes.sweep();
                } catch (Throwable e) {   // an Error too, as "unable to create new native thread": this goes on
                    log.log(Level.WARNING, "Cleaning up crash archives failed", e);
                }
                try {
                    Thread.sleep(clean || tries > LEFTOVERS_TRIES ? SWEEP_INTERVAL_MS : LEFTOVERS_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "regression-housekeeping");
        t.setDaemon(true);
        t.start();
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
     * Removes what this tester instance left behind when it was killed while cases ran: their containers, and
     * their work directories, which can hold many GB. Only its own: instances on one host share the Docker
     * daemon and may share the work directory. A case this process started meanwhile is not touched.
     *
     * @return false when Docker did not answer or a directory could not be removed, so that it is tried again
     */
    public boolean removeLeftovers(Logger log) {
        try {
            String text = DockerCtl.output(60, Arrays.asList("docker", "ps", "-a", "--filter", "label=" + INSTANCE_LABEL + "=" + instance,
                "--format", "{{.ID}} {{.Label \"" + PROCESS_LABEL + "\"}}"));
            List<String> rm = new ArrayList<>(Arrays.asList("docker", "rm", "-f"));
            for (String line : text.split("\n")) {
                String[] w = line.trim().split("\\s+");
                if (!w[0].isEmpty() && !(w.length > 1 && process.equals(w[1]))) rm.add(w[0]);
            }
            if (rm.size() > 3) {
                try {
                    DockerCtl.output(120, rm);
                } catch (IOException e) {
                    // for one of them; it may have ended by itself in this moment
                    for (String container : rm.subList(3, rm.size())) {
                        if (!DockerCtl.remove(60, container, log)) throw e;
                    }
                }
                log.warning("Removed " + (rm.size() - 3) + " regression container(s) an earlier run of this tester left behind");
            }
        } catch (IOException e) {
            log.warning("Could not remove the regression containers left behind: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (sharedCtp != null) sharedCtp.removeLeftovers();
        List<String> cases = new ArrayList<>();
        boolean all = true;
        for (Path attempt : list(Paths.get(config.getWorkDir()), "test_*")) {
            JSONObject owner = owner(attempt);
            if (!instance.equals(owner.optString("tester")) || process.equals(owner.optString("process"))) {
                continue;
            }
            if (clear(attempt, log)) {
                SafeIo.deleteDirectory(attempt.toFile());
                cases.add(owner.optString("case", "?"));
            } else {
                all = false;
            }
        }
        if (!cases.isEmpty()) {
            // when the host went down, this is what ran then: its containers are gone, but not the directories
            log.warning("Removed the work directories of " + cases.size() + " case(s) an earlier run of this tester left behind: " + String.join(", ", cases));
        }
        return all;
    }

    /** Whether this attempt directory is a regression case's of the configured tester: {@link #removeLeftovers} takes it, however old. */
    public static boolean owns(Config config, Path attempt) {
        return instanceId(config).equals(owner(attempt).optString("tester"));
    }

    private void removeStuck(Logger log) {
        for (int i = stuck.size(); i > 0; i--) {
            Stuck s = stuck.poll();
            if (s.container != null && !DockerCtl.remove(REMOVE_LIMIT_SECONDS, s.container, log)) {
                stuck.add(s);
                return;   // a Docker that hangs does so for the others too; next time they come first
            }
            if (clear(s.attempt, log)) {
                SafeIo.deleteDirectory(s.attempt.toFile());
            } else {
                stuck.add(s);
            }
        }
    }

    /**
     * Removes what a case, whose container is gone, left on the disk, root's files too. The attempt directory stays, with the
     * file that says whose it is: that goes when nothing else is left.
     *
     * @return whether nothing else is left
     */
    private static boolean clear(Path attempt, Logger log) {
        JSONObject owner = owner(attempt);
        List<Path> dirs = list(attempt, "regression_*");
        if (!owner.optString("scratch").isEmpty()) dirs.add(Paths.get(owner.optString("scratch")));
        boolean gone = true;
        for (Path dir : dirs) {
            ShellScratch.remove(dir, owner.optString("image"), log);
            gone &= !Files.exists(dir);
        }
        return gone;
    }

    /** What the attempt directory's OWNER_FILE says; empty without one. The sweep of old attempts takes such a directory after a day. */
    private static JSONObject owner(Path attempt) {
        String text = readText(attempt.resolve(OWNER_FILE), 10_000);
        try {
            return new JSONObject(text == null ? "{}" : text);
        } catch (org.json.JSONException e) {
            return new JSONObject();
        }
    }

    private static List<Path> list(Path dir, String glob) {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, glob)) {
            for (Path p : s) {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) out.add(p);
            }
        } catch (IOException | DirectoryIteratorException e) {
            // no such directory, or not ours to read
        }
        return out;
    }

    /**
     * What /health says of this tester for regression runs: the account QAHome's crash links name and
     * whether they may lead there, whether a crashing case leaves a core file where CTP's check finds
     * it, whether crash archives can be kept, and the free disk space. Nothing here waits for the disk.
     */
    public JSONObject health() {
        String pattern;
        try {
            pattern = new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/core_pattern")), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            pattern = null;
        }
        String coreProblem = coreSettingProblem(pattern);
        long free = freeMb;
        JSONObject speed = disk == null ? null : disk.health();
        Address to = address;
        JSONObject health = new JSONObject()
            .put("tester", instance)
            .put("address", new JSONObject().put("host", to.host).put("port", config.getRegressionSshPort())
                .put("user", config.getRegressionSshUser()).put("problem", to.problem))
            .put("cores", new JSONObject().put("ok", coreProblem == null).put("pattern", pattern == null ? "" : pattern)
                .put("problem", coreProblem == null ? "" : coreProblem))
            .put("crashes", crashState)
            .put("workDirFreeMb", free)
            .put("diskFreeMinMb", config.getRegressionDiskFreeMinMb())
            .put("diskOk", (free < 0 || free >= config.getRegressionDiskFreeMinMb()) && (speed == null || speed.getBoolean("ok")));
        if (speed != null) health.put("disk", speed);
        return health;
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
        a.diskStallMs = disk == null ? 0 : config.getRegressionDiskStallMs();
        a.sshPort = config.getRegressionSshPort();
        a.sshUser = config.getRegressionSshUser();
        a.sshHost = address.host;
        TestExecutionMetrics.Builder metrics = TestExecutionMetrics.builder()
            .buildPackageName(request.getBuildPackage())
            .metricsComplete(false);
        String status;
        List<String> left = new ArrayList<>();
        try {
            status = run(request, workDir, log, a, metrics, left);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            a.fault = "the tester was interrupted";
            status = TestStatus.EXECUTION_ERROR.getValue();
        } catch (Exception | OutOfMemoryError e) {
            log.log(Level.WARNING, "Regression case could not run", e);
            a.fault = "the tester could not run the case: " + (e.getMessage() != null ? e.getMessage() : e.toString());
            status = TestStatus.EXECUTION_ERROR.getValue();
        }
        if (!left.isEmpty() || !clear(workDir, log)) {
            // the housekeeping goes on trying, or the next process of this tester
            try { Files.createFile(workDir.resolve(KEEP_FILE)); } catch (IOException ignore) { }
            stuck.add(new Stuck(left.isEmpty() ? null : left.get(0), workDir));
        }
        ShellVerdict verdict = ShellVerdict.of(a.result);
        a.passed = !a.timedOut && (verdict == ShellVerdict.PASS || verdict == ShellVerdict.PASS_WITHOUT_OK);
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
        log.info("Regression case " + request.getTestPath() + ": " + (fault != null ? "fault: " + fault
            : "ran, timedOut=" + a.timedOut + ", " + a.elapseMs + " ms" + aroundTheCase(startNs, a)));
        return b.build();
    }

    /** Where the time of an attempt went that is not the case's own; empty when a part of it is not known. */
    private static String aroundTheCase(long startNs, RegressionAnswer a) {
        RegressionConsole c = a.console;
        if (c == null || !c.done() || a.launchedNanos == 0 || a.goneNanos == 0) return "";
        return String.format("; around it, in ms: host %d, set-up %d, after-case check %d, container's end %d, clean-up %d",
            ms(startNs, a.launchedNanos), ms(a.launchedNanos, c.startedNanos()), ms(c.endedNanos(), c.doneNanos()),
            ms(c.doneNanos(), a.goneNanos), ms(a.goneNanos, System.nanoTime()));
    }

    private static long ms(long from, long to) {
        return TimeUnit.NANOSECONDS.toMillis(to - from);
    }

    /** Returns null when the case ran (its verdict decides), else the status to answer. left: its container, when Docker did not remove it. */
    private String run(TestRequest request, Path workDir, Logger log, RegressionAnswer a,
                       TestExecutionMetrics.Builder metrics, List<String> left) throws Exception {
        JSONObject opts = request.getRegression();
        String requestId = request.getRequestId();
        if (CancelledRequests.isCancelled(requestId)) {
            a.fault = "request cancelled";
            return "cancelled";
        }
        own(workDir, request.getTestPath(), "", null);
        Path dockerWorkDir = Files.createTempDirectory(workDir, "regression_");
        Path out = dockerWorkDir.resolve("regression");
        Files.createDirectories(out);
        String runId = opts.optString("run", "unknown");
        crashes.seen(runId);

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
        a.image = image;

        // CTP and the case's checkout. Another CTP than the run's could change the verdict: no fallback here
        Path ctp = dockerWorkDir.resolve("CTP");
        try {
            CaseCrashes.install(out, a.sshHost, a.sshPort, a.sshUser, crashes.home().toString(), opts.optString("coreExcludes", ""));
            Path ctpUtils = out.resolve(CaseCrashes.UTILS);
            if (sharedCtp == null) {
                EnvScriptFactory.stageCtpResources(EnvScriptFactory.shellCtpSource(config, null, request, log), ctp, log);
                CaseCrashes.redirect(ctp.resolve("shell/init_path"), ctpUtils, RegressionScript.OUT);
            } else {
                Files.createDirectory(ctp);   // where the container has it; Docker would make it root's
                SharedCtp.Dir dir = sharedCtp.of(request.getCtpSqlBaseSha(), log);
                Files.copy(dir.shellUtils, ctpUtils);
                ctp = dir.ctp;
            }
        } catch (IOException e) {
            a.fault = "no CTP for the case: " + (e.getMessage() != null ? e.getMessage() : e.toString());
            return TestStatus.ENVIRONMENT_ERROR.getValue();
        }
        JSONObject settings = opts.optJSONObject(CubridConf.FIELD);
        if (settings != null && settings.length() > 0) {
            Path ctpDir = ctp;
            try {
                cubridConf.install(settings, image + " " + request.getCtpSqlBaseSha(), out, text -> inImage(image, ctpDir, text, log));
            } catch (IOException e) {
                a.fault = "CUBRID's configuration files could not be made: " + e.getMessage();
                return TestStatus.ENVIRONMENT_ERROR.getValue();
            }
        }
        boolean shared = config.isTcCheckoutShared();
        if (opts.has("files") && !shared) {
            // Other cases of the request may work in the same checkout; in the shared mode a container writes over its own view
            a.fault = "files of a fix need tc_checkout_mode=shared on the tester";
            return TestStatus.ENVIRONMENT_ERROR.getValue();
        }
        RerunCase.install(opts, out);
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
        StringBuilder script = EnvScriptFactory.optimizedSetup(request.getTestName(), request.getExpectedBuildVersion(), relativeDir,
                "/workspace/CTP", RegressionScript.TESTCASE_MOUNT, false, requestId, shared)
            .append(sharedCtp == null ? "" : RegressionScript.ownCtp())
            .append(RegressionScript.body(request.getTestScript(), token, caseEnv));
        script.insert(script.indexOf("\n") + 1, RegressionScript.endsOnALine());   // behind #!
        Path scriptPath = dockerWorkDir.resolve("run_test.sh");
        Files.write(scriptPath, script.toString().getBytes(StandardCharsets.UTF_8));
        scriptPath.toFile().setExecutable(true);

        // The container
        String safeName = request.getTestName().replaceAll("[^a-zA-Z0-9_.-]", "_");
        if (safeName.length() > 80) safeName = safeName.substring(safeName.length() - 80);
        String container = config.getRegressionContainerPrefix() + "_" + safeName + "_" + Long.toString(System.nanoTime(), 36);
        a.container = container;
        Path scratchRoot = Paths.get(config.getShellScratchDir().trim());
        // By the device's name: at the end its filesystem may have shut down, full (F238)
        String scratchDevice = ShellScratch.deviceName(scratchRoot);
        long refusedBefore = ShellScratch.refusedWritesOfDevice(scratchDevice);
        boolean scratchOnTester = "tester".equals(opts.optString("scratch", "disk")) && ShellScratch.fitsRegression(scratchRoot,
            opts.optBoolean("alone"), request.getObservedWriteMb(), config.getShellScratchMaxCaseWriteMb(), log);
        Path scratch = scratchOnTester
            ? ShellScratch.create(config.getShellScratchDir(), dockerWorkDir.getFileName().toString(),
                config.getShellScratchMaxUsedPercent(), log)
            : null;
        a.scratch = scratch != null;
        own(workDir, request.getTestPath(), image, scratch);
        List<String> cmd = new ArrayList<>(Arrays.asList("docker", "run", "--rm", "-i"));   // -i: RegressionScript.endsOnALine
        OptimizedDockerExecutor.addRuntimeLimits(config, request, cmd, log, false);
        if (config.getRegressionMemoryLimitMb() > 0) {
            long mem = config.getRegressionMemoryLimitMb() * MB;
            cmd.addAll(Arrays.asList("--memory=" + mem, "--memory-swap=" + mem));
        }
        long coreBytes = config.getRegressionCoreLimitMb() * MB;
        cmd.add("--ulimit");
        cmd.add("core=" + coreBytes + ":" + coreBytes);
        cmd.addAll(CTP_NODE_LIMITS);
        cmd.addAll(Arrays.asList("--log-driver", "json-file", "--log-opt", "max-size=50m", "--log-opt", "max-file=3"));
        // If memory does run out, the kernel takes a process of a case (a system fault: it runs again), not Docker, the Builder or the tester
        cmd.add("--oom-score-adj=" + OOM_SCORE_ADJ);
        Path cid = workDir.resolve("container.id");
        cmd.addAll(Arrays.asList("--name", container, "--cidfile", cid.toString()));
        DockerLabels.addRequestLabel(cmd, requestId);
        cmd.addAll(ownerLabels());
        // /tmp stays on the disk, as on the CTP nodes: a RAM disk would be full at some size and take the testers' memory
        cmd.addAll(Arrays.asList("--cap-add", "SYS_ADMIN", "--security-opt", "apparmor=unconfined", "--init", "--shm-size=2g"));
        if (scratch != null) {
            cmd.addAll(Arrays.asList("-v", scratch + ":/workspace/runtime"));
        }
        cmd.addAll(Arrays.asList("-v", dockerWorkDir + ":/workspace"));
        if (sharedCtp != null) {
            cmd.addAll(Arrays.asList("-v", ctp + ":/workspace/CTP:ro"));
        }
        EnvScriptFactory.addTestcaseVolumes(cmd, repo, RegressionScript.TESTCASE_MOUNT, shared);
        cmd.addAll(Arrays.asList("-e", "CTP_HOME=/workspace/CTP", "-e", "init_path=/workspace/CTP/shell/init_path",
            "-e", "HOST_UID=" + OptimizedDockerExecutor.getHostUid(), "-e", "HOST_GID=" + OptimizedDockerExecutor.getHostGid()));
        if (config.isShellOverlayVolatile()) {
            cmd.addAll(Arrays.asList("-e", "BT_OVERLAY_VOLATILE=1"));
        }
        cmd.addAll(Arrays.asList("-w", "/workspace", "--entrypoint", "bash", image, "-lc", "/workspace/run_test.sh"));
        log.info("Regression container: " + String.join(" ", cmd));

        List<Path> watched = new ArrayList<>(Arrays.asList(dockerWorkDir, scratch, dockerRoot()));
        RegressionHealth health = new RegressionHealth(watched, HEALTH_INTERVAL_MS, RegressionHealth::vmstatOomKills, disk);
        RegressionConsole console = new RegressionConsole(token, CONSOLE_MAX_BYTES);
        a.console = console;
        int timeoutMinutes = opts.optInt("caseTimeoutMinutes", 60);
        long finishMs = config.getRegressionFinishMinutes() * MINUTE_MS;
        long crashMs = Math.max(finishMs, config.getRegressionCrashMinutes() * MINUTE_MS);
        CaseCrashes caseCrashes = new CaseCrashes(crashes, runId, opts.optInt("crashFullArchives", 3), request.getTestPath(), out, log);
        DockerStatsCollector stats = config.isStatsEnabled() ? new DockerStatsCollector(container, log, config.getDockerStatsIntervalMs()) : null;
        CgroupMemory memory = new CgroupMemory();
        AtomicBoolean saved = new AtomicBoolean();   // the case is over, or its check found a crash and saved it (crash_check.sh)
        String status = null;
        boolean removed = true;
        Process client = null;   // docker run, while there may be a container
        try {
            health.start();
            a.launchedNanos = System.nanoTime();
            Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            client = process;
            Thread reader = new Thread(() -> {
                try {
                    console.readAll(process.getInputStream());
                } catch (IOException e) {
                    log.fine("Regression console ended: " + e.getMessage());
                }
            }, "regression-console");
            reader.setDaemon(true);
            reader.start();
            if (stats != null) stats.start();
            // shell_evict_mem_avail_floor_mb: short of memory, the tester ends this run and starts the case again later. It asks
            // from its own thread, once a second for all cases: nothing here may wait for the disk or for Docker
            MemoryEviction.attach(container, () -> {
                // a crash that nobody has seen yet would go with the container
                if (a.timedOut || saved.get() || console.ended() || memory.dumping()) return -1;
                double held = memory.heldMb();
                return held >= 0 || stats == null ? held : stats.currentMemMb();
            }, memory::heldMb, () -> endAll(process));
            long launched = System.nanoTime();
            long endedAt = 0;     // a timed-out case has the finish limit from here on: its time was over, or Docker has ended it
            long endNext = 0;     // when Docker is asked to end it, while it has not done so
            long endPause = MINUTE_MS / 6;
            boolean asked = false;
            long countedAt = 0;   // when its cores were seen to be counted
            while (!console.done() && !console.closed()) {
                long now = System.nanoTime();
                if (CancelledRequests.isCancelled(requestId)) {
                    a.fault = "request cancelled";
                    status = "cancelled";
                    break;
                }
                if (!console.started()) {
                    if (now - launched > TimeUnit.MILLISECONDS.toNanos(SETUP_LIMIT_MS)) {
                        a.fault = "the container's set-up took over " + SETUP_LIMIT_MS / 60_000 + " minutes";
                        break;
                    }
                } else if (!console.ended()) {
                    if (!a.timedOut && now - console.startedNanos() > TimeUnit.MILLISECONDS.toNanos(timeoutMinutes * MINUTE_MS)) {
                        a.timedOut = true;
                        log.warning("Regression case " + request.getTestPath() + " timed out after " + timeoutMinutes
                            + " min; ending it as CTP does");
                        endedAt = endNext = now;
                    }
                    if (a.timedOut && now - endedAt > TimeUnit.MILLISECONDS.toNanos(finishMs)) {
                        break;   // the case does not end: a fault, unless a crash was found
                    }
                    if (a.timedOut && !asked && now - endNext >= 0) {
                        asked = endCase(container, log);
                        if (asked) {
                            endedAt = System.nanoTime();
                        } else {
                            endNext = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(endPause);
                            endPause = Math.min(2 * endPause, MINUTE_MS);
                        }
                    }
                } else {
                    int cores = coresFound(out);
                    if (cores >= 0 && countedAt == 0) countedAt = now;
                    // counting them can take long on a slow disk, and only then the check begins
                    boolean clean = cores == 0 && !caseCrashes.any();
                    if (now - console.endedNanos() > TimeUnit.MILLISECONDS.toNanos(crashMs)
                            || clean && now - countedAt > TimeUnit.MILLISECONDS.toNanos(finishMs)) {
                        break;   // the after-case check hangs: a fault, unless a crash was found
                    }
                }
                if (!memory.hasId()) memory.id(readText(cid, 100));
                if (!saved.get() && Files.exists(out.resolve(RegressionScript.RESULT_FILE))) saved.set(true);
                boolean afterCase = console.ended();
                if (caseCrashes.poll() && afterCase) {
                    health.stop();   // the case is over; what its archive does to the disk is not its own
                }
                Thread.sleep(200);
            }
            health.stop();   // what the end of its container does to the disk is not the case's own
            // After the done marker the container only unmounts and exits. Otherwise it hangs, was cancelled, or goes on without its client
            if (status != null || !console.done() || !process.waitFor(GONE_MINUTES * MINUTE_MS, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                removed = DockerCtl.remove(REMOVE_LIMIT_SECONDS, container, log);
                process.destroyForcibly();
            }
            client = null;
            a.goneNanos = System.nanoTime();
            reader.join(10_000);
        } finally {
            if (client != null) {
                removed = DockerCtl.remove(REMOVE_LIMIT_SECONDS, container, log);
                client.destroyForcibly();
            }
            if (!removed) left.add(container);
            health.stop();
            if (stats != null) {
                DockerStatsCollector.StatsSummary used = stats.stopAndSummarize();
                used.applyTo(metrics, console.started() ? TimeUnit.NANOSECONDS.toMillis(
                    (console.endedNanos() != 0 ? console.endedNanos() : System.nanoTime()) - console.startedNanos()) : 0);
                metrics.metricsComplete(used.hasSamples());
            }
            caseCrashes.close();
            a.crashes = caseCrashes.toJson();
        }

        if (console.started()) {
            long end = console.endedNanos() != 0 ? console.endedNanos() : System.nanoTime();
            a.elapseMs = TimeUnit.NANOSECONDS.toMillis(end - console.startedNanos());
        }
        try {
            a.result = caseCrashes.relink(RegressionAnswer.readResult(out.resolve(RegressionScript.RESULT_FILE)));
        } catch (IOException e) {
            if (a.fault == null) a.fault = "the case's result cannot be read: " + e;
        }
        a.coresFound = coresFound(out);
        a.capture = RerunCase.captured(out);
        a.finalCheck = readText(out.resolve(RegressionScript.FINAL_CHECK_FILE), 64 * 1024);
        String fcExit = readText(out.resolve(RegressionScript.FINAL_CHECK_EXIT_FILE), 100);
        if (fcExit != null && fcExit.trim().matches("[0-9]{1,3}")) {
            a.finalCheckExit = Integer.valueOf(fcExit.trim());
        }
        long[] counters = RegressionHealth.containerCounters(readText(out.resolve(RegressionScript.COUNTERS_FILE), 4096));
        a.diskFreeMinMb = health.diskFreeMinMb();
        a.diskFreeMinPath = health.diskFreeMinPath();
        a.diskSyncMaxMs = health.diskSyncMaxMs();
        a.diskSlowPercent = health.diskSlowPercent();
        a.diskAloneStallMs = opts.optBoolean("alone") ? config.getRegressionDiskAloneStallMs() : 0;
        long refusedAfter = scratch == null ? 0 : ShellScratch.refusedWritesOfDevice(scratchDevice);
        a.refusedWrites = scratch == null ? 0 : Math.max(0, refusedAfter - Math.max(0, refusedBefore));
        // A RAM device that was there at the start and cannot be read at the end: the case's files went with it
        a.scratchLost = scratch != null && refusedBefore >= 0 && refusedAfter < 0;
        // The host's count includes kills in the container's memory cgroup
        a.oomKills = Math.max(health.hostOomKills(), counters[0]);
        a.pidsLimitHits = counters[1];
        if (a.result == null && console.done()) {
            a.result = "";   // the case removed its .result: blank, as CTP reads it
        }
        return status;
    }

    /** What a script prints in a container of the image that has this CTP. */
    private String inImage(String image, Path ctp, String script, Logger log) throws IOException, InterruptedException {
        String container = config.getRegressionContainerPrefix() + "_conf_" + Long.toString(System.nanoTime(), 36);
        boolean ended = false;
        try {
            String text = DockerCtl.output(CONF_LIMIT_SECONDS, Arrays.asList("docker", "run", "--rm", "--name", container,
                "--label", INSTANCE_LABEL + "=" + instance, "--label", PROCESS_LABEL + "=" + process, "--network", "none",
                "-v", ctp + ":/workspace/CTP:ro", "--entrypoint", "bash", image, "-lc", script));
            ended = true;
            return text;
        } finally {
            if (!ended) DockerCtl.remove(REMOVE_LIMIT_SECONDS, container, log);
        }
    }

    /** Writes whose the attempt directory is. image: what can delete root's files in it, empty before a container ran there. */
    private void own(Path attempt, String test, String image, Path scratch) throws IOException {
        Path part = attempt.resolve(OWNER_FILE + ".part");
        Files.write(part, new JSONObject().put("tester", instance).put("process", process)
            .put("case", test).put("image", image).put("scratch", scratch == null ? "" : scratch.toString()).toString().getBytes(StandardCharsets.UTF_8));
        Files.move(part, attempt.resolve(OWNER_FILE), StandardCopyOption.ATOMIC_MOVE);
    }

    /** The core files the script counted at the case's end; -1 while it has not. */
    private static int coresFound(Path out) {
        String n = readText(out.resolve(RegressionScript.CORES_FILE), 100);
        return n != null && n.trim().matches("[0-9]{1,6}") ? Integer.parseInt(n.trim()) : -1;
    }

    /** Ends all processes of the container at once, without Docker's help and without the disk: {@link RegressionScript#endsOnALine}. */
    private static void endAll(Process client) {
        try {
            OutputStream input = client.getOutputStream();
            input.write('\n');
            input.flush();
        } catch (IOException e) {
            // the client has gone; docker kill comes next in any case
        }
    }

    /** Ends a timed-out case inside its container, the way CTP does; false when Docker failed, or was late on a busy disk: then it is asked again. */
    private static boolean endCase(String container, Logger log) throws InterruptedException {
        try {
            DockerCtl.output(END_LIMIT_SECONDS, Arrays.asList("docker", "exec", container, "bash", "-c", RegressionScript.timeoutScript()));
            return true;
        } catch (IOException e) {
            log.warning("Could not end the timed-out case in " + container + ": " + e.getMessage());
            return false;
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

    /** Docker's root directory (images, container layers), or null when docker does not say. */
    private static Path dockerRoot() {
        Path root = dockerRoot;
        if (root != null) {
            return root;
        }
        try {
            String text = DockerCtl.output(30, Arrays.asList("docker", "info", "--format", "{{.DockerRootDir}}"));
            if (text.startsWith("/")) {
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
}
