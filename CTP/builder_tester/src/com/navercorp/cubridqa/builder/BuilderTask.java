/**
 * Copyright (c) 2016, Search Solution Corporation. All rights reserved.
 */
package com.navercorp.cubridqa.builder;

import com.navercorp.cubridqa.builder.logging.RequestIds;
import com.navercorp.cubridqa.builder.consumer.ConsumerPool;
import com.navercorp.cubridqa.builder.exec.SqlBatch;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.*;
import java.util.stream.Collectors;
import org.json.JSONObject;
import org.json.JSONArray;
import com.navercorp.cubridqa.builder.logging.*;
import com.navercorp.cubridqa.builder.workload.*;
import com.navercorp.cubridqa.builder.scheduler.*;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetScheduler;
import com.navercorp.cubridqa.builder.tester.stats.*;
import com.navercorp.cubridqa.builder.transfer.SftpUploader;
import com.navercorp.cubridqa.builder.concurrency.BuildGate;
import com.navercorp.cubridqa.builder.concurrency.RepoLocks;
import com.navercorp.cubridqa.builder.git.TcPinTable;
import com.navercorp.cubridqa.builder.git.TcSelection;
import com.navercorp.cubridqa.builder.regression.CaseProfile;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.TesterWatch;
import com.navercorp.cubridqa.builder.tester.AnswerBeat;

/**
 * BuilderTask - Builds CUBRID at multiple commits and runs tests
 */
public class BuilderTask {
    private static final Logger logger = Logger.getLogger(BuilderTask.class.getName());
    /** Worker name of "executionMode": "consumer" requests: their cases go to ConsumerPool. */
    public static final String CONSUMER_WORKER = "qa-consumers";
    
    private final String taskId;
    private final JSONObject request;
    private final BuilderConfig config;
    private final DockerBuildManager dockerManager;
    private final List<JSONObject> results;
    private final Map<String, Integer> progress;
    private Logger taskLogger;
    private String baselineCommit;
    private String baselineKey;
    private String commitBuildMode;
    /** Resolved per-request answer to "may this build reuse the previous workspace?". */
    private boolean reuseWorkspace;
    private List<String> commitOrder = Collections.emptyList();
    private Map<String, Long> commitTimestamps = Collections.emptyMap();
    private WorkloadDistributor workloadDistributor;
    private JSONObject ctpProvenance; // CTP payload provenance for SQL requests (base + PR SHAs)
    /** Official builds of the request (officialBuilds), oldest first; null when it builds commits. */
    private List<String> officialVersions;
    /** commit -> official build version, for results and reports (empty unless officialBuilds). */
    private final JSONObject buildVersions = new JSONObject();
    /** ciBuilds as it applies to this request: auto, only or off (CiBuilds). */
    private String ciBuildsMode = CiBuilds.OFF;
    /** commit -> where its package came from: a CI package or a Builder build (callback buildSources). */
    private final JSONObject buildSources = new JSONObject();
    /** commit|case of the cases a full-suite shard failed, while they run again alone (runFullSuiteInBatches). */
    private final Set<String> batchRerunCases = ConcurrentHashMap.newKeySet();
    /** The full SQL suite's shards by label, while it runs in CTP batches (runFullSuiteInBatches). */
    private final Map<String, SqlFullSuite.Shard> batchShards = new ConcurrentHashMap<>();
    /** What this build's SQL shards declare to the tester's admission (SqlShardCount.shardDemand). */
    private volatile SqlShardCount.ShardDemand sqlShardDemand;
    /** The memory peaks of this run's full-suite shards (MiB), for the typical shard peak. */
    private final java.util.Queue<Long> shardPeaksOfRun = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** What the batch phase did, for the callback: shards, cases re-run one by one. */
    private JSONObject sqlBatchSummary;
    // Live batch progress for /status: shards a build, shard runs to do and done, cases re-run alone
    private volatile int batchShardsPerBuild;
    private volatile int batchShardRunsTotal;
    private final AtomicInteger batchShardRunsDone = new AtomicInteger();
    private volatile int batchRerunTotal = -1;

    private static final String COMMIT_BUILD_MODE_BASELINE_CHERRYPICK = "baseline_cherrypick";
    private static final String COMMIT_BUILD_MODE_CHECKOUT = "checkout";
    private static final String CHECKOUT_BASELINE_KEY = "history";
    private static final String DEFAULT_CUBRID_BRANCH = "develop";
    // How long a test waits for a tester that refuses connections (restarting) before it is an error
    private static final long TESTER_CONNECT_RETRY_MS = 5 * 60_000L;
    private static final long TESTER_CONNECT_RETRY_INTERVAL_MS = 10_000L;
    /** regression_scheduling=fleet: a tester that cannot start a case within this time says so, and another one gets it. */
    private static final long REGRESSION_START_WITHIN_MS = 2_000L;

    private static boolean isValidCommitBuildMode(String value) {
        return COMMIT_BUILD_MODE_BASELINE_CHERRYPICK.equals(value) || COMMIT_BUILD_MODE_CHECKOUT.equals(value);
    }

    private static String normalizeCommitBuildMode(Object raw) {
        if (raw == null) return null;
        String value = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return isValidCommitBuildMode(value) ? value : null;
    }

    private String getCubridBranch() {
        String cubridBranch = request.optString("cubridBranch", DEFAULT_CUBRID_BRANCH).trim();
        return cubridBranch.isEmpty() ? DEFAULT_CUBRID_BRANCH : cubridBranch;
    }

    private String getShellTcBranch() {
        String configuredDefault = config.getShellTcBranch();
        if (configuredDefault == null || configuredDefault.trim().isEmpty()) {
            configuredDefault = "develop";
        }
        String shellTcBranch = request.optString("shellTcBranch", configuredDefault).trim();
        return shellTcBranch.isEmpty() ? configuredDefault : shellTcBranch;
    }

    // Progress tracking for dashboard
    private final AtomicInteger buildsCompleted = new AtomicInteger(0);
    private final AtomicInteger testsCompleted = new AtomicInteger(0);
    private final AtomicInteger containerSequence = new AtomicInteger(0);
    private volatile int buildsTotal = 0;
    private volatile int testsTotal = 0;
    private volatile String currentPhase = "initializing";
    private volatile String currentCommit = "";
    private volatile String currentTest = "";

    // Thread-safe build cache shared across all tasks
    private static final ConcurrentHashMap<String, String> buildCache = new ConcurrentHashMap<>();
    // One CI package download per commit and mode at a time, across requests
    private static final ConcurrentHashMap<String, Object> CI_PACKAGE_LOCKS = new ConcurrentHashMap<>();
    /** Disk a CI package download must leave free in work_dir. */
    private static final long CI_PACKAGE_DISK_RESERVE = 4L * 1024 * 1024 * 1024;

    // Shell case file names that repeat across directories in this request (see buildShellTestName)
    private volatile Set<String> duplicateShellBasenames = Collections.emptySet();
    // Packages this request tests with; build-directory rotation keeps them while it runs
    private final Set<String> packagesInUse = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final AtomicBoolean deleteLogsOnCancel = new AtomicBoolean(false);
    private final Set<HttpURLConnection> inflightConnections = ConcurrentHashMap.newKeySet();
    /** For a regression request while its cases are at testers. */
    private volatile TesterWatch testerWatch;
    // What this request shares with the others the Builder runs: the tester slot ledger and its
    // fair turns, the tester directory (ClusterScheduler); compiles take turns at BuildGate.
    private volatile ClusterScheduler cluster;
    private volatile String requestKey;
    // Set for a request of a regression run: its results go into a journal its runner reads
    private volatile RegressionRequest regression;
    private volatile String failure;
    // Counted down once the testers were told to stop this request's tests after a cancel
    private final CountDownLatch cancelSettled = new CountDownLatch(1);

    private static final class CancelledException extends RuntimeException {
        private CancelledException(String message) {
            super(message);
        }
    }

    public BuilderTask(String taskId, JSONObject request, BuilderConfig config,
                       DockerBuildManager dockerManager) {
        this.taskId = taskId;
        this.request = request;
        this.config = config;
        this.dockerManager = dockerManager;
        this.results = Collections.synchronizedList(new ArrayList<>());
        this.progress = new ConcurrentHashMap<>();
        this.workloadDistributor = null; // Will be initialized in run()
    }
    
    void setRegression(RegressionRequest regression) {
        this.regression = regression;
    }

    /** Why the request failed as a whole, or null. */
    String getFailure() {
        return failure;
    }

    /** Tells the request's testers to stop its cases, and waits until they were told. */
    void cancelAtTesters() {
        sendCancelRequests(request.optString("requestId", taskId), resolveWorkerIpsForCancel(), false);
    }

    public void run() {
        // Set request context for this thread
        String requestId = request.optString("requestId", taskId);
        RequestContext.setRequestId(requestId);
        this.requestKey = requestId;
        
        try {
            // Get request-scoped logger
            taskLogger = RequestLogManager.getInstance().getRequestLogger(requestId, "builder");
            taskLogger.info("Starting builder task: " + taskId);
            
            // Ensure tests subdirectory exists up front (even before tests run)
            if (RequestLogManager.getInstance().isRequestGroupingEnabled()) {
                RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
            }
        } catch (IOException | RuntimeException e) {
            // taskLogger is still null here when getRequestLogger failed
            taskLogger = logger;
            taskLogger.warning("Failed to create request logger, using system logger: " + e.getMessage());
        }
        
        long startTime = System.currentTimeMillis();
        // Taking part in the fair share of tester slots from the start: an older request goes
        // first when two hold the same number of slots
        clusterScheduler().arbiter().register(requestKey(), 1.0);
        
        try {
            checkCancelled("startup");
            // Extract request parameters
            JSONArray commits = request.has("commits") ? request.getJSONArray("commits") : new JSONArray();
            boolean buildOnly = request.optBoolean("buildOnly", false);
            JSONArray tests = buildOnly ? new JSONArray() : request.getJSONArray("tests");
            duplicateShellBasenames = findDuplicateShellBasenames(tests);
            String buildType = request.optString("buildType", "release");
            boolean hasCustomShellScript = !request.optString("customShellScript", "").trim().isEmpty()
                || !request.optString("customShellScriptBase64", "").trim().isEmpty();
            if (request.has(OfficialBuilds.REQUEST_FIELD)) {
                officialVersions = OfficialBuilds.parse(request.get(OfficialBuilds.REQUEST_FIELD));
                officialVersions.sort(OfficialBuilds.OLDEST_FIRST);
                for (String version : officialVersions) {
                    buildVersions.put(OfficialBuilds.commitOf(version), version);
                }
                request.put("buildVersions", buildVersions);
            }
            boolean sqlFullSuite = request.optBoolean(SqlFullSuite.REQUEST_FIELD, false);

            // Initialize progress totals
            this.buildsTotal = officialVersions != null ? officialVersions.size()
                : request.has("prNumber") ? 1 : commits.length();
            this.testsTotal = buildOnly ? 0 : this.buildsTotal * tests.length();
            this.currentPhase = "setup";

            Integer prNumber = null;
            if (request.has("prNumber")) {
                try {
                    prNumber = request.get("prNumber") instanceof Number ? ((Number) request.get("prNumber")).intValue() : Integer.parseInt(request.get("prNumber").toString());
                } catch (Exception e) {
                    throw new IllegalArgumentException("Invalid prNumber value");
                }
                if (prNumber == null || prNumber <= 0) {
                    throw new IllegalArgumentException("prNumber must be a positive integer");
                }
            }
            
            // Extract worker IPs (supporting both singular and plural forms)
            List<String> workerIps = new ArrayList<>();
            if (buildOnly) {
                workerIps.add("localhost");
            } else if (request.has("workerIps")) {
                JSONArray ips = request.getJSONArray("workerIps");
                for (int i = 0; i < ips.length(); i++) {
                    workerIps.add(ips.getString(i));
                }
            } else {
                // Backward compatibility
                workerIps.add(request.optString("workerIp", "localhost"));
            }

            // The runner of a regression run reads the journal and needs no callback
            String callbackUrl = regression != null ? request.optString("callbackUrl", "") : request.getString("callbackUrl");
            String cubridBranch = getCubridBranch();
            taskLogger.info("Using CUBRID branch: " + cubridBranch);
            boolean sqlMode = "sql".equals(request.optString("testType", "shell"));
            // The testcase branch head, read once for the whole request. It is the testcase commit
            // of every build unless the request takes pins or a commit (TcSelection, resolved
            // below once the engine commits are known).
            TcSelection.Spec tcSpec = null;
            ShellTcResolution tcHead = null;
            if (!buildOnly) {
                tcSpec = TcSelection.Spec.of(request);
                tcHead = sqlMode ? resolveSqlTcReference() : resolveShellTcReference();
                taskLogger.info(String.format("Using %s testcase branch %s at commit %s via remote %s",
                    sqlMode ? "SQL" : "shell", tcHead.branch,
                    tcHead.commit.substring(0, Math.min(12, tcHead.commit.length())), tcHead.remote));
            }
            if (!buildOnly) {
                // SQL cases and Docker shell cases run with this CTP (testers provision it)
                resolveCtpSqlProvenance();
            }

            // Builds run on this Builder only. workerIps are testers (port 8090), not builders:
            // distributing commits to them sent every other commit of a request whose worker had a
            // hostname or public address to <worker>/build-single, which a tester does not serve
            // (and a remote build's package path is never copied back), so those commits failed.
            List<String> nodeIds = new ArrayList<>();
            nodeIds.add("localhost:8089");

            this.workloadDistributor = new WorkloadDistributor(nodeIds);
            taskLogger.info("Initialized WorkloadDistributor with nodes: " + nodeIds);
            
            if (buildOnly) {
                if (prNumber != null) {
                    taskLogger.info(String.format("Build-only mode: PR #%d (CI package or local build, then upload)", prNumber));
                } else {
                    taskLogger.info(String.format("Build-only mode: %d commit(s) (CI package or local build, then upload)", commits.length()));
                }
            } else if (officialVersions != null) {
                taskLogger.info(String.format("Testing %d official build(s) with %d tests across %d tester node(s)",
                    officialVersions.size(), tests.length(), workerIps.size()));
            } else if (prNumber != null) {
                taskLogger.info(String.format("Building PR #%d for %d tests across %d tester node(s)",
                    prNumber, tests.length(), workerIps.size()));
            } else {
                taskLogger.info(String.format("Building %d commits for %d tests across %d tester node(s)",
                    commits.length(), tests.length(), workerIps.size()));
            }
            
            // Ensure CUBRID source repository is set up (official builds are not built)
            if (officialVersions == null) {
                setupCubridRepository(cubridBranch);
            }

            // Custom-script requests were the only mode still persisting branch
            // names like "develop" into reports and log metadata.
            if (hasCustomShellScript && prNumber == null && commits != null && commits.length() > 0) {
                commits = normalizeCommitReferences(commits);
                request.put("commits", commits);
            }

            // A PR is resolved before its testcases: a pin reads the row of its merge-base
            PRResolution prResolution = null;
            if (officialVersions == null && prNumber != null) {
                prResolution = resolvePullRequest(prNumber, cubridBranch);
            }

            if (!buildOnly) {
                tests = selectTestcases(tcSpec, tcHead, sqlMode, sqlFullSuite, tests, commits, prResolution);
                persistRequestMetadataSnapshot(requestId);
            }

            // Advanced option "Re-use Artifacts". Absent means use the builder's
            // configured default, which is off; true opts this request into reuse, and
            // false forces a clean build even where reuse is enabled globally.
            this.reuseWorkspace = config.isBuildWorkspaceReuseEnabled();
            if (request.has("reuseArtifacts")) {
                this.reuseWorkspace = request.optBoolean("reuseArtifacts", this.reuseWorkspace);
                taskLogger.info("Request override: reuseArtifacts=" + this.reuseWorkspace
                    + (this.reuseWorkspace ? " (may reuse the previous workspace)" : " (clean build)"));
            }
            // Branch gate, applied last so it overrides the request too: only the
            // configured branches may reuse a workspace. A maintenance branch shares a
            // workspace with whatever was built before it, where a whole release line
            // can differ rather than a commit or two.
            if (this.reuseWorkspace && !config.getBuildWorkspaceReuseBranches().contains(cubridBranch)) {
                this.reuseWorkspace = false;
                taskLogger.info("Workspace reuse not allowed on branch '" + cubridBranch
                    + "' (build_workspace_reuse_branches="
                    + String.join(",", config.getBuildWorkspaceReuseBranches()) + "); building clean");
            }

            // Request override: prefer commitBuildMode (string) everywhere. Keep use_baseline_cherrypick as a backward-compatible alias.
            this.commitBuildMode = config.getCommitBuildMode();
            if (request.has("commitBuildMode")) {
                String override = normalizeCommitBuildMode(request.opt("commitBuildMode"));
                if (override != null) {
                    this.commitBuildMode = override;
                    taskLogger.info("Request override: commitBuildMode=" + override);
                } else {
                    taskLogger.warning("Ignoring invalid request override commitBuildMode=" + request.opt("commitBuildMode"));
                }
            } else if (request.has("use_baseline_cherrypick")) {
                Object rawMode = request.get("use_baseline_cherrypick");
                boolean useBaseline = false;
                if (rawMode instanceof Boolean) {
                    useBaseline = (Boolean) rawMode;
                } else {
                    useBaseline = Boolean.parseBoolean(String.valueOf(rawMode));
                }
                if (useBaseline) {
                    this.commitBuildMode = COMMIT_BUILD_MODE_BASELINE_CHERRYPICK;
                    taskLogger.info("Request override (deprecated): use_baseline_cherrypick=true");
                }
            }

            CommitOrderInfo orderInfo = null;
            if (commits != null && commits.length() > 0) {
                orderInfo = computeCommitOrderInfo(commits);
                this.commitOrder = orderInfo.commitOrder;
                this.commitTimestamps = orderInfo.commitTimestamps;
            }

            this.ciBuildsMode = resolveCiBuildsMode(prNumber != null);

            this.currentPhase = "building";
            Map<String, String> builtPackages;
            if (officialVersions != null) {
                // Published packages: nothing to build, cherry-pick or reuse
                this.commitBuildMode = COMMIT_BUILD_MODE_CHECKOUT;
                this.baselineCommit = null;
                this.baselineKey = OfficialBuilds.BASELINE_KEY;
                builtPackages = resolveOfficialBuilds(officialVersions, buildType);
            } else if (prNumber != null) {
                // PR head and baseline (merge-base against selected CUBRID branch), resolved above
                PRResolution pr = prResolution;
                this.baselineCommit = pr.baselineSha;
                this.baselineKey = pr.baselineSha;
                taskLogger.info(String.format("Resolved PR #%d against branch %s → head=%s, baseline=%s", prNumber,
                    cubridBranch,
                    pr.headSha.substring(0, Math.min(7, pr.headSha.length())),
                    pr.baselineSha.substring(0, Math.min(7, pr.baselineSha.length()))));

                // Build PR snapshot (no cherry-pick)
                checkCancelled("before_pr_build");
                builtPackages = buildPullRequest(pr, buildType);
            } else {
                if (COMMIT_BUILD_MODE_CHECKOUT.equals(this.commitBuildMode)) {
                    this.baselineCommit = null;
                    this.baselineKey = CHECKOUT_BASELINE_KEY;
                    taskLogger.info("Using commit build mode checkout (no baseline/cherry-pick isolation)");
                } else {
                    // Determine common baseline = parent of earliest commit in the list
                    this.baselineCommit = determineBaselineCommit(orderInfo);
                    this.baselineKey = this.baselineCommit;
                    taskLogger.info("Using baseline (parent of earliest commit): " + this.baselineCommit);
                }

                // Build all commits SEQUENTIALLY using WorkloadDistributor
                checkCancelled("before_commit_builds");
                builtPackages = buildCommitsSequentially(commits, buildType, this.baselineCommit, this.baselineKey, this.commitBuildMode);
            }

            if (buildOnly) {
                checkCancelled("before_build_only_upload");
                this.currentPhase = "uploading";
                uploadBuildOnlyPackages(builtPackages, request.getJSONObject("buildUpload"));

                long duration = System.currentTimeMillis() - startTime;
                this.currentPhase = "callback";
                checkCancelled("before_build_only_callback");
                sendCallback(callbackUrl, duration);
                this.currentPhase = "done";
                return;
            }
            
            checkCancelled("before_test_distribution");
            // Distribute tests across multiple tester nodes
            Map<String, Integer> workerCapacities = new LinkedHashMap<>(); // current caps (start heavy)
            Map<String, Integer> workerPeakCaps = new LinkedHashMap<>();
            Map<String, AtomicInteger> dispatchCounts = new ConcurrentHashMap<>();
            boolean consumerMode = workerIps.contains(CONSUMER_WORKER);
            ConsumerPool consumerPool = consumerMode ? ConsumerPool.get() : null;
            if (consumerMode && consumerPool == null) {
                throw new IllegalStateException("Consumer execution requested, but this Builder has no consumer queue");
            }
            // A tester that takes the connection and does not answer in time is there, but slow (its disk, say): all of them
            // together are asked again for up to two minutes
            final long askLimitsUntil = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            for (String worker : workerIps) {
                // A consumer request runs one case per VM on up to consumer_max_parallel VMs
                TesterCaps caps = CONSUMER_WORKER.equals(worker)
                    ? new TesterCaps(consumerPool.getMaxParallel(), consumerPool.getMaxParallel())
                    : fetchTesterCaps(worker, 10_000, askLimitsUntil);
                TesterLimits limits = clusterScheduler().limits();
                // The consumer VMs are one queue of many VMs: no request is kept on them
                limits.recordCaps(slotKey(worker), caps == null ? null : new TesterLimits.Caps(caps.heavyCap, caps.peakCap),
                    !CONSUMER_WORKER.equals(worker));
                if (caps != null) {
                    taskLogger.info(String.format("Tester %s reports max_concurrent_tests=%d (peak=%d)", worker, caps.heavyCap, caps.peakCap));
                } else {
                    // What it named last holds. A regression request keeps its threads for hours, so their number is not
                    // the one that is taken for a tester that never named any: the slots are counted by TesterLimits
                    TesterLimits.Caps last = limits.caps(slotKey(worker));
                    caps = new TesterCaps(last.heavy, regression == null ? last.peak : Math.max(last.peak, regression.options.maxPerTester));
                    taskLogger.warning(String.format("Tester %s names no limit now; going by max_concurrent_tests=%d (peak=%d)", worker, last.heavy, last.peak));
                }
                workerCapacities.put(worker, caps.heavyCap);
                workerPeakCaps.put(worker, caps.peakCap);
                dispatchCounts.put(worker, new AtomicInteger(0));
            }
            // Calculate total number of test executions
            for (String pkg : builtPackages.values()) {
                usePackage(pkg);
            }
            int totalTestExecutions = builtPackages.size() * tests.length();
            taskLogger.info(String.format("Distributing %d test executions (%d commits × %d tests) across %d workers",
                totalTestExecutions, builtPackages.size(), tests.length(), workerIps.size()));

            final String finalBuildType = buildType;
            final String testRequestId = RequestContext.getRequestId();

            // Track which testers received tests for this requestId
            Set<String> testersUsed = ConcurrentHashMap.newKeySet();

            this.currentPhase = "testing";
            if (config.isPullSchedulingEnabled()) {
                taskLogger.info("Pull-based scheduling flag enabled - builder will respond to tester pull when wired; legacy push flow remains active.");
            }

            // Choose distribution strategy
            if (consumerMode) {
                // VMs come and go with the regression queue, so there are no tester snapshots to
                // schedule on: cases wait in ConsumerPool for whichever VM asks first.
                String consumerRequestId = testRequestId != null ? testRequestId : taskId;
                taskLogger.info(String.format("Using QA consumer VMs (queue %s, up to %d VMs)",
                    config.getConsumerQueue(), consumerPool.getMaxParallel()));
                consumerPool.open(consumerRequestId, "bt_" + consumerRequestId);
                try {
                    if (sqlFullSuite && config.isSqlFullSuiteBatch()) {
                        runFullSuiteInBatches(builtPackages, tests, workerIps, workerCapacities, workerPeakCaps,
                            dispatchCounts, finalBuildType, testRequestId, testersUsed, true);
                    } else {
                        distributeTestsLegacy(builtPackages, tests, workerCapacities, dispatchCounts, finalBuildType,
                            testRequestId, totalTestExecutions, testersUsed);
                    }
                } finally {
                    consumerPool.close(consumerRequestId);
                }
                // Each runner finalizes the request on its own VM before it exits
                testersUsed.remove(CONSUMER_WORKER);
            } else if (sqlFullSuite && config.isSqlFullSuiteBatch()) {
                runFullSuiteInBatches(builtPackages, tests, workerIps, workerCapacities, workerPeakCaps,
                    dispatchCounts, finalBuildType, testRequestId, testersUsed, false);
            } else if (config.isSmartSchedulingEnabled() || regression != null) {
                taskLogger.info("Using SMART SCHEDULING for test distribution");
                if (regression != null) {
                    testerWatch = new TesterWatch(node -> TesterWatch.startedAt(node, 5_000, 10_000),
                        TimeUnit.SECONDS.toMillis(config.getRegressionTesterLostSeconds()),
                        TimeUnit.SECONDS.toMillis(config.getRegressionTesterSilentSeconds())).start(requestKey());
                }
                try {
                    distributeTestsWithSmartScheduling(
                        builtPackages,
                        tests,
                        workerIps,
                        finalBuildType,
                        testRequestId,
                        workerCapacities,
                        workerPeakCaps,
                        testersUsed
                    );
                } finally {
                    if (testerWatch != null) {
                        testerWatch.close();
                    }
                }
            } else {
                taskLogger.info("Using LEGACY work-queue distribution");
                distributeTestsLegacy(builtPackages, tests, workerCapacities, dispatchCounts, finalBuildType, testRequestId, totalTestExecutions, testersUsed);
            }
            
            // Failed shell cases once more, alone (off unless shell_rerun_failed_alone_max > 0)
            // A regression run's runner decides itself what runs again
            if (!consumerMode && regression == null && !(sqlFullSuite && config.isSqlFullSuiteBatch())) {
                rerunFailedShellCasesAlone(builtPackages, workerIps, finalBuildType, testRequestId, testersUsed);
            }

            // Send finalize requests to all testers that received tests for this requestId
            if (testRequestId != null && !testRequestId.isEmpty() && !testersUsed.isEmpty()) {
                checkCancelled("before_finalize_requests");
                sendFinalizeRequests(testRequestId, testersUsed);
            }
            
            // Calculate execution time and send callback with results
            long duration = System.currentTimeMillis() - startTime;
            this.currentPhase = "callback";
            checkCancelled("before_callback");
            if (!callbackUrl.isEmpty()) {
                sendCallback(callbackUrl, duration);
            }
            this.currentPhase = "done";
            
        } catch (CancelledException e) {
            this.currentPhase = "cancelled";
            taskLogger.warning("Builder task cancelled: " + e.getMessage());
        } catch (Exception e) {
            taskLogger.log(Level.SEVERE, "Builder task failed: " + taskId, e);
            this.failure = e.getMessage() != null ? e.getMessage() : e.toString();
            try {
                if (regression == null || !request.optString("callbackUrl", "").isEmpty()) {
                    sendErrorCallback(request.getString("callbackUrl"), e.getMessage());
                }
            } catch (Exception ex) {
                taskLogger.log(Level.SEVERE, "Failed to send error callback", ex);
            }
        } finally {
            // No slot may outlive the request (a test cancelled before it started never releases its own)
            if (isCancelRequested()) {
                awaitCancelSettled();
            }
            int leftOver = clusterScheduler().arbiter().releaseAll(requestKey());
            if (leftOver > 0) {
                taskLogger.warning("Released " + leftOver + " tester slot(s) the request still held when it ended");
            }
            clusterScheduler().arbiter().unregister(requestKey());
        }
        
        long duration = System.currentTimeMillis() - startTime;
        taskLogger.info(String.format("Builder task %s completed in %d seconds", 
            taskId, duration / 1000));
        // Release the request log's file handle (each finished request kept one open)
        try {
            RequestLogManager.getInstance().closeRequestLoggers(requestId);
        } catch (RuntimeException ignore) {
        }
    }

    public void requestCancel(boolean deleteLogs) {
        cancelRequested.set(true);
        if (deleteLogs) {
            deleteLogsOnCancel.set(true);
        }
        closeInFlightConnections();
        String requestId = request.optString("requestId", taskId);
        CompletableFuture.runAsync(() -> {
            try {
                // A build in progress would otherwise run (and retry) to completion
                if (dockerManager != null) {
                    dockerManager.cancelBuilds(requestId);
                }
            } catch (Exception e) {
                if (taskLogger != null) {
                    taskLogger.warning("Stopping build containers failed: " + e.getMessage());
                }
            }
            try {
                List<String> workerIps = resolveWorkerIpsForCancel();
                if (!workerIps.isEmpty()) {
                    // Only this request's containers: other requests may be testing on the same nodes.
                    sendCancelRequests(requestId, workerIps, false);
                }
            } catch (Exception e) {
                if (taskLogger != null) {
                    taskLogger.warning("Cancel request dispatch failed: " + e.getMessage());
                }
            } finally {
                cancelSettled.countDown();
            }
        });
    }

    public boolean isCancelRequested() {
        return cancelRequested.get();
    }

    public boolean shouldDeleteLogsOnCancel() {
        return deleteLogsOnCancel.get();
    }

    private void checkCancelled(String stage) {
        if (cancelRequested.get()) {
            this.currentPhase = "cancelled";
            throw new CancelledException(stage);
        }
    }

    private void closeInFlightConnections() {
        for (HttpURLConnection conn : inflightConnections) {
            TesterWatch.disconnect(conn.getURL().getAuthority(), () -> TesterWatch.close(conn));
        }
    }

    private List<String> resolveWorkerIpsForCancel() {
        boolean buildOnly = request.optBoolean("buildOnly", false);
        if (buildOnly) {
            return Collections.emptyList();
        }
        List<String> workerIps = new ArrayList<>();
        if (request.has("workerIps")) {
            try {
                JSONArray ips = request.getJSONArray("workerIps");
                for (int i = 0; i < ips.length(); i++) {
                    String ip = String.valueOf(ips.get(i)).trim();
                    if (!ip.isEmpty()) {
                        workerIps.add(ip);
                    }
                }
            } catch (Exception ignore) {
                // fall back below
            }
        }
        if (workerIps.contains(CONSUMER_WORKER)) {
            // Consumer runners learn of the cancel from their heartbeat (ConsumerPool)
            return Collections.emptyList();
        }
        if (workerIps.isEmpty()) {
            String workerIp = request.optString("workerIp", "localhost").trim();
            if (!workerIp.isEmpty()) {
                workerIps.add(workerIp);
            }
        }
        return workerIps;
    }

    private static class PRResolution {
        final int prNumber;
        final String prBranch;
        final String headSha;
        final String baselineSha;
        PRResolution(int prNumber, String prBranch, String headSha, String baselineSha) {
            this.prNumber = prNumber;
            this.prBranch = prBranch;
            this.headSha = headSha;
            this.baselineSha = baselineSha;
        }
    }

    private static class ShellTcResolution {
        final String branch;
        final String commit;
        final String remote;

        ShellTcResolution(String branch, String commit, String remote) {
            this.branch = branch;
            this.commit = commit;
            this.remote = remote;
        }
    }

    private ShellTcResolution resolveShellTcReference() {
        try {
            File repoRoot = new File(config.getShellTcDir());
            if (!repoRoot.exists() || !repoRoot.isDirectory()) {
                throw new RuntimeException("shell_tc_dir does not exist: " + repoRoot.getAbsolutePath());
            }

            ProcessBuilder pb = new ProcessBuilder();
            pb.directory(repoRoot);

            String branch = getShellTcBranch();
            String insideWorkTree = executeCommandAndGetOutput(pb, "git", "rev-parse", "--is-inside-work-tree").trim();
            if (!"true".equalsIgnoreCase(insideWorkTree)) {
                throw new RuntimeException("shell_tc_dir is not a git repository: " + repoRoot.getAbsolutePath());
            }

            String remote = selectShellTcRemote(pb, branch);
            taskLogger.info(String.format("Resolving shell testcase branch '%s' via remote '%s'", branch, remote));
            String commit = fetchBranchHead(pb, repoRoot, remote, branch);
            if (commit.isEmpty()) {
                throw new RuntimeException("Failed to resolve testcase commit for branch " + branch);
            }
            executeCommand(pb, "git", "cat-file", "-e", commit + "^{commit}");

            request.put("shellTcBranch", branch);
            request.put("shellTcCommit", commit);
            return new ShellTcResolution(branch, commit, remote);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("Failed to resolve testcase branch reference: " + e.getMessage(), e);
        }
    }

    private String getSqlTcBranch() {
        String configuredDefault = config.getSqlTcBranch();
        if (configuredDefault == null || configuredDefault.trim().isEmpty()) {
            configuredDefault = "develop";
        }
        String sqlTcBranch = request.optString("sqlTcBranch", configuredDefault).trim();
        return sqlTcBranch.isEmpty() ? configuredDefault : sqlTcBranch;
    }

    private ShellTcResolution resolveSqlTcReference() {
        try {
            File repoRoot = new File(config.getSqlTcDir());
            if (!repoRoot.exists() || !repoRoot.isDirectory()) {
                throw new RuntimeException("sql_tc_dir does not exist: " + repoRoot.getAbsolutePath());
            }

            ProcessBuilder pb = new ProcessBuilder();
            pb.directory(repoRoot);

            String branch = getSqlTcBranch();
            String insideWorkTree = executeCommandAndGetOutput(pb, "git", "rev-parse", "--is-inside-work-tree").trim();
            if (!"true".equalsIgnoreCase(insideWorkTree)) {
                throw new RuntimeException("sql_tc_dir is not a git repository: " + repoRoot.getAbsolutePath());
            }

            String remote = selectTcRemote(pb, branch, config.getSqlTcPreferredRemote());
            taskLogger.info(String.format("Resolving SQL testcase branch '%s' via remote '%s'", branch, remote));
            String commit = fetchBranchHead(pb, repoRoot, remote, branch);
            if (commit.isEmpty()) {
                throw new RuntimeException("Failed to resolve SQL testcase commit for branch " + branch);
            }
            executeCommand(pb, "git", "cat-file", "-e", commit + "^{commit}");

            request.put("sqlTcBranch", branch);
            request.put("sqlTcCommit", commit);
            return new ShellTcResolution(branch, commit, remote);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("Failed to resolve SQL testcase branch reference: " + e.getMessage(), e);
        }
    }

    /** The testcase commit of each build (TcSelection), as request field tcSelection; null before it is resolved. */
    private volatile JSONObject tcSelection;

    /**
     * Decides the testcase commit of every build of the request (TcSelection: the branch head by
     * default, else each build's TC pin row or one given commit), records it in the request
     * (tcSelection, and shellTcCommit/sqlTcCommit when every build has the same one) and logs a
     * [checkout] line per build as CTP's prepare_tc does. A full SQL suite is listed at the
     * chosen commit here, so the cases are the ones every tester checks out.
     *
     * @return the request's tests (for a full SQL suite, the listed cases)
     * @throws IllegalArgumentException when a build cannot get its testcase commit; the request
     *         stops before anything is built
     */
    private JSONArray selectTestcases(TcSelection.Spec spec, ShellTcResolution head, boolean sqlMode, boolean sqlFullSuite,
                                      JSONArray tests, JSONArray commits, PRResolution pr) throws Exception {
        File repoRoot = new File(sqlMode ? config.getSqlTcDir() : config.getShellTcDir());
        String repo = testcaseRepoName(repoRoot, head.remote, sqlMode);

        List<TcSelection.Build> builds = new ArrayList<>();
        if (officialVersions != null) {
            for (String version : officialVersions) {
                String commit = OfficialBuilds.commitOf(version);
                builds.add(new TcSelection.Build(commit, commit, version));
            }
        } else if (pr != null) {
            builds.add(new TcSelection.Build(pr.headSha, pr.baselineSha, "PR #" + pr.prNumber + " (merge-base "
                + pr.baselineSha.substring(0, Math.min(10, pr.baselineSha.length())) + ")"));
        } else if (commits != null) {
            for (int i = 0; i < commits.length(); i++) {
                String given = commits.getString(i);
                String full = resolveFullCommitHashSafe(given);
                builds.add(new TcSelection.Build(given, full.matches("[0-9a-f]{40}") ? full : given,
                    given.substring(0, Math.min(10, given.length()))));
            }
        }

        TcPinTable table = null;
        if (TcSelection.needsPins(spec, builds)) {
            // Read afresh: a commit merged a minute ago gets its row then
            table = TcPinTable.load(new File(config.getTcPinCacheDir()), config.getTcPinRepoUrl(), 0L, taskLogger);
            taskLogger.info("Read the TC pin table at tc-pin " + table.tableCommit().substring(0, Math.min(12, table.tableCommit().length()))
                + " (" + table.rows().size() + " rows)");
        }
        String explicit = null;
        if (spec.source == TcSelection.Source.COMMIT) {
            explicit = ensureTestcaseCommit(repoRoot, head.remote, spec.commit);
        }

        List<TcSelection.Entry> entries = TcSelection.resolve(builds, spec, head.branch, repo, head.commit, explicit, table);
        JSONObject selection = TcSelection.toJSON(repo, head.branch, head.commit, spec, table, entries);
        Set<String> distinct = TcSelection.distinctCommits(entries);
        for (TcSelection.Entry e : entries) {
            taskLogger.info(e.checkoutLine(repo, head.branch));
        }
        if (distinct.size() > 1) {
            taskLogger.info(String.format("%d builds are tested with %d testcase commits", entries.size(), distinct.size()));
        }

        String singleKey = sqlMode ? "sqlTcCommit" : "shellTcCommit";
        request.put(TcSelection.REQUEST_RESULT, selection);
        if (distinct.size() == 1) {
            request.put(singleKey, distinct.iterator().next());
        } else {
            // Each build's commit is in tcSelection; one request-wide commit would be wrong for some
            request.remove(singleKey);
        }
        this.tcSelection = selection;

        if (sqlMode && sqlFullSuite) {
            if (distinct.size() > 1) {
                throw new IllegalArgumentException("The full SQL suite lists its cases at one testcase commit for every build; "
                    + "these builds take " + distinct.size() + " different ones. Take the branch head, one commit, "
                    + "or pins of builds that share a row.");
            }
            String at = distinct.isEmpty() ? head.commit : distinct.iterator().next();
            if (!at.equals(head.commit)) {
                ensureTestcaseCommit(repoRoot, head.remote, at);
            }
            List<String> cases = SqlFullSuite.listCases(repoRoot, at);
            JSONArray scope = request.optJSONArray(SqlFullSuite.DIRS_FIELD);
            if (scope != null && scope.length() > 0) {
                Set<String> dirs = new LinkedHashSet<>();
                for (int i = 0; i < scope.length(); i++) {
                    dirs.add(scope.getString(i));
                }
                cases = SqlFullSuite.limitTo(cases, dirs);
                if (cases.isEmpty()) {
                    throw new IllegalArgumentException("No SQL cases in " + dirs + " at " + at.substring(0, 12));
                }
                taskLogger.info("Full SQL suite limited to " + dirs);
            }
            tests = new JSONArray(cases);
            request.put("tests", tests);
            this.testsTotal = this.buildsTotal * tests.length();
            taskLogger.info(String.format("Full SQL suite: %d cases of %s at %s", tests.length(), head.branch, at.substring(0, 12)));
        }
        return tests;
    }

    /** The testcase repository's name on GitHub (the TC pin table's column), from its remote's URL. */
    private String testcaseRepoName(File repoRoot, String remote, boolean sqlMode) {
        return com.navercorp.cubridqa.builder.git.TcPinLookup.repoName(repoRoot, Collections.singletonList(remote),
            sqlMode ? "cubrid-testcases" : "cubrid-testcases-private-ex");
    }

    /**
     * A testcase commit given by hash (7 to 40 hex), present in the Builder's clone (fetched by
     * hash when missing, which takes a whole 40-hex commit), as 40 hex.
     */
    private String ensureTestcaseCommit(File repoRoot, String remote, String commit) throws Exception {
        ProcessBuilder pb = new ProcessBuilder();
        pb.directory(repoRoot);
        return RepoLocks.with(repoRoot, () -> {
            String[] out = new String[1];
            if (runGit(pb, out, "git", "rev-parse", "--verify", "--quiet", commit + "^{commit}") != 0) {
                if (!commit.matches("[0-9a-f]{40}")) {
                    throw new IllegalArgumentException("Testcase commit " + commit + " is not in " + repoRoot.getName()
                        + "; give all 40 hex digits so it can be fetched");
                }
                if (runGit(pb, out, "git", "fetch", "--no-write-fetch-head", remote, commit) != 0
                        && runGit(pb, out, "git", "fetch", remote, commit) != 0) {
                    throw new IllegalArgumentException("Testcase commit " + commit + " is not in " + remote + " of "
                        + repoRoot.getName() + ": " + out[0].trim());
                }
                if (runGit(pb, out, "git", "rev-parse", "--verify", "--quiet", commit + "^{commit}") != 0) {
                    throw new IllegalArgumentException("Testcase commit " + commit + " could not be fetched");
                }
            }
            return out[0].trim();
        });
    }

    /**
     * Resolves the exact CTP base SHA via `git ls-remote`, so all testers
     * provision the exact same CTP for this request. Single-case execution uses
     * builder-tester's own runner (no upstream PR is layered on), so only the
     * base ref is resolved. Best-effort: on failure, testers resolve the latest
     * ref themselves (logged as a warning). A regression run may name the commit;
     * its cases never run with one that each tester chooses.
     */
    private void resolveCtpSqlProvenance() {
        String given = regression == null ? "" : regression.options.ctpCommit;
        JSONObject provenance = com.navercorp.cubridqa.builder.ctp.CtpProvisioner.resolveRemoteProvenance(
            config.getCtpSqlRepo(), config.getCtpSqlRef(), given.isEmpty() ? config.getCtpSqlPin() : given, taskLogger);
        if (provenance == null) {
            if (regression != null) {
                throw new RuntimeException("The CTP commit cannot be resolved: " + config.getCtpSqlRef() + " of " + config.getCtpSqlRepo());
            }
            taskLogger.warning("Could not pre-resolve CTP provenance; testers will resolve latest ref themselves");
            return;
        }
        String baseSha = provenance.optString("baseSha", "");
        request.put("ctpSqlBaseSha", baseSha);
        this.ctpProvenance = provenance;
        taskLogger.info("Resolved CTP provenance: base " + baseSha.substring(0, Math.min(7, baseSha.length())));
    }

    private String selectShellTcRemote(ProcessBuilder pb, String branch) {
        return selectTcRemote(pb, branch, config.getShellTcPreferredRemote());
    }

    private String selectTcRemote(ProcessBuilder pb, String branch, String preferredRemote) {
        String preferred = preferredRemote;
        if (preferred == null || preferred.trim().isEmpty()) {
            preferred = "upstream";
        }

        if (shellTcRemoteExists(pb, preferred) && shellTcRemoteBranchExists(pb, preferred, branch)) {
            return preferred;
        }
        if (!"origin".equals(preferred) && shellTcRemoteExists(pb, "origin") && shellTcRemoteBranchExists(pb, "origin", branch)) {
            return "origin";
        }
        if (!"upstream".equals(preferred) && shellTcRemoteExists(pb, "upstream") && shellTcRemoteBranchExists(pb, "upstream", branch)) {
            return "upstream";
        }
        throw new RuntimeException("Testcase branch '" + branch + "' not found on configured remotes");
    }

    private boolean shellTcRemoteExists(ProcessBuilder pb, String remote) {
        try {
            executeCommand(pb, "git", "remote", "get-url", remote);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean shellTcRemoteBranchExists(ProcessBuilder pb, String remote, String branch) {
        try {
            String out = executeCommandAndGetOutput(pb, "git", "ls-remote", "--heads", remote, branch);
            return out != null && !out.trim().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private PRResolution resolvePullRequest(int prNumber, String cubridBranch) {
        java.util.concurrent.locks.ReentrantLock repoLock = RepoLocks.of(new File(config.getCubridSrcDir()));
        repoLock.lock();
        try {
            return resolvePullRequestLocked(prNumber, cubridBranch);
        } finally {
            repoLock.unlock();
        }
    }

    private PRResolution resolvePullRequestLocked(int prNumber, String cubridBranch) {
        try {
            File repoRoot = new File(config.getCubridSrcDir());
            ProcessBuilder pb = new ProcessBuilder();
            pb.directory(repoRoot);

            // Ensure repository is up-to-date
            try { executeCommand(pb, "git", "fetch", "--all", "--prune", "--recurse-submodules=on-demand"); } catch (Exception ignore) {}

            String prBranch = "pr_" + prNumber + "_br";
            // "+": the PR head moves when its author rebases or force-pushes, and pr_N_br is kept
            // from the previous run; without it the fetch is rejected as non-fast-forward.

            boolean fetched = false;
            Exception lastEx = null;
            // Try origin first
            try {
                executeCommand(pb, "git", "fetch", "origin", "+pull/" + prNumber + "/head:" + prBranch);
                fetched = true;
            } catch (Exception e1) {
                lastEx = e1;
                // Fallback to upstream if configured
                try {
                    executeCommand(pb, "git", "fetch", "upstream", "+pull/" + prNumber + "/head:" + prBranch);
                    fetched = true;
                } catch (Exception e2) {
                    lastEx = e2;
                }
            }

            if (!fetched) {
                throw new RuntimeException("Failed to fetch PR #" + prNumber + " from origin/upstream: " + (lastEx != null ? lastEx.getMessage() : "unknown error"));
            }

            // Resolve head SHA
            String headSha = executeCommandAndGetOutput(pb, "git", "rev-parse", prBranch).trim();
            if (headSha.isEmpty()) {
                throw new RuntimeException("Failed to resolve head SHA for PR branch: " + prBranch);
            }

            // Compute baseline as merge-base with the selected CUBRID branch; fallback to parent
            String baseline;
            try {
                baseline = executeCommandAndGetOutput(pb, "git", "merge-base", headSha, cubridBranch).trim();
                if (baseline.isEmpty()) throw new RuntimeException("empty");
            } catch (Exception e) {
                try {
                    baseline = executeCommandAndGetOutput(pb, "git", "rev-parse", headSha + "^").trim();
                } catch (Exception e2) {
                    throw new RuntimeException("Failed to determine baseline for PR #" + prNumber + ": " + e2.getMessage());
                }
            }

            return new PRResolution(prNumber, prBranch, headSha, baseline);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("PR resolution failed for #" + prNumber + ": " + e.getMessage(), e);
        }
    }

    private Map<String, String> buildPullRequest(PRResolution pr, String buildType) throws Exception {
        Map<String, String> builtPackages = new ConcurrentHashMap<>();

        String normalizedCommit = pr.headSha;
        String normalizedShort = normalizedCommit.substring(0, Math.min(7, normalizedCommit.length()));

        // A package CI built of the PR head (its pr namespace), when there is one, instead of building it
        CiOutcome ci = useCiPackage(normalizedCommit, normalizedCommit, buildType);
        if (ci.pkg != null) {
            builtPackages.put(normalizedCommit, ci.pkg);
            usePackage(ci.pkg);
            progress.put(normalizedCommit, 100);
            buildsCompleted.incrementAndGet();
            return builtPackages;
        }
        if (CiBuilds.ONLY.equals(ciBuildsMode)) {
            builtPackages.put(normalizedCommit, "");
            progress.put(normalizedCommit, -1);
            return builtPackages;
        }
        JSONObject source = recordBuilt(normalizedCommit, ci.reason);

        // Check in-memory cache (include baseline in key to avoid incorrect reuse)
        String baselineShort = pr.baselineSha.substring(0, Math.min(7, pr.baselineSha.length()));
        String cacheKey = normalizedCommit + "_" + buildType + "_" + baselineShort;
        String cachedPackage = buildCache.get(cacheKey);
        if (cachedPackage != null && new File(cachedPackage).exists()) {
            // Validate baseline matches before reusing
            if (validateCachedBaseline(cachedPackage, normalizedCommit, pr.baselineSha)) {
                taskLogger.info("Using cached build for PR head " + normalizedCommit + " (baseline: " + baselineShort + ")");
                source.put("cached", true);
                builtPackages.put(normalizedCommit, cachedPackage);
                usePackage(cachedPackage);
                progress.put(normalizedCommit, 100);
                buildsCompleted.incrementAndGet();
                createCachedBuildLog(normalizedCommit, cachedPackage, "memory cache");
                try { ensureBuildMetadata(cachedPackage, normalizedCommit, buildType, pr.baselineSha); } catch (Exception ignore) {}
                return builtPackages;
            } else {
                taskLogger.warning("Cached build validation failed for PR head " + normalizedCommit + ", will rebuild");
                buildCache.remove(cacheKey);
            }
        }

        // Check disk cache
        String diskPackage = findExistingBuildPackageOnDisk(normalizedShort, buildType, pr.baselineSha, normalizedCommit);
        if (diskPackage != null) {
            taskLogger.info("Using cached build from disk for PR head " + normalizedCommit);
            source.put("cached", true);
            builtPackages.put(normalizedCommit, diskPackage);
            usePackage(diskPackage);
            buildCache.put(cacheKey, diskPackage);
            progress.put(normalizedCommit, 100);
            buildsCompleted.incrementAndGet();
            createCachedBuildLog(normalizedCommit, diskPackage, "disk cache");
            try { ensureBuildMetadata(diskPackage, normalizedCommit, buildType, pr.baselineSha); } catch (Exception ignore) {}
            return builtPackages;
        }

        progress.put(normalizedCommit, 20);

        // One compile at a time on this Builder (BuildGate); look again once it is our turn
        BuildGate.Permit buildSlot = acquireBuildSlot("PR #" + pr.prNumber + " " + normalizedShort);
        if (buildSlot == null) {
            builtPackages.put(normalizedCommit, "");
            progress.put(normalizedCommit, -1);
            return builtPackages;
        }
        try {
            String meanwhile = findBuiltMeanwhile(cacheKey, normalizedShort, buildType, pr.baselineSha, normalizedCommit);
            if (meanwhile != null) {
                taskLogger.info("PR head " + normalizedShort + " was built while this request waited for the build slot; using that package");
                source.put("cached", true);
                builtPackages.put(normalizedCommit, meanwhile);
                usePackage(meanwhile);
                buildCache.put(cacheKey, meanwhile);
                progress.put(normalizedCommit, 100);
                buildsCompleted.incrementAndGet();
                createCachedBuildLog(normalizedCommit, meanwhile, "built by another request");
                return builtPackages;
            }

            // Create work directory
            Path workDir = Files.createTempDirectory(Paths.get(config.getWorkDir()), "build_pr_" + normalizedShort + "_");

            String buildPackage = null;
            try {
                if (config.useDocker() && dockerManager != null && dockerManager.isReady()) {
                    buildPackage = dockerManager.buildPullRequest(pr.prBranch, normalizedCommit, workDir.toFile(), buildType, pr.baselineSha,
                                                                  this.reuseWorkspace, getCubridBranch());
                } else {
                    // Direct PR build: checkout head SHA and build as-is (no cherry-pick)
                    final File prWorkDir = workDir.toFile();
                    buildPackage = RepoLocks.with(new File(config.getCubridSrcDir()),
                        () -> buildFromHeadDirect(normalizedCommit, buildType, prWorkDir));
                }

                if (buildPackage != null) {
                    builtPackages.put(normalizedCommit, buildPackage);
                    usePackage(buildPackage);
                    buildCache.put(cacheKey, buildPackage);
                    writeBuildMetadata(buildPackage, normalizedCommit, buildType, pr.baselineSha);
                    cleanBuildCache(config.getBuildCacheSize());
                }
                progress.put(normalizedCommit, 100);
                buildsCompleted.incrementAndGet();
            } catch (Exception e) {
                taskLogger.log(Level.SEVERE, "Failed to build PR #" + pr.prNumber + " (head " + normalizedCommit + ")", e);
                builtPackages.put(normalizedCommit, "");
                progress.put(normalizedCommit, -1);
            }
        } finally {
            buildSlot.close();
        }

        return builtPackages;
    }

    private String buildFromHeadDirect(String headSha, String buildType, File workDir) throws Exception {
        File repoRoot = new File(config.getCubridSrcDir());
        ProcessBuilder repoPb = new ProcessBuilder();
        repoPb.directory(repoRoot);
        try { executeCommand(repoPb, "git", "fetch", "--all", "--recurse-submodules=on-demand"); } catch (Exception ignore) { }

        String shortCommit = headSha.substring(0, Math.min(headSha.length(), 7));
        String tempBranch = "isolate_pr_" + shortCommit + "_tmp";
        File wtDir = new File(workDir, "wt_pr_" + shortCommit);
        try {
            executeCommand(repoPb, "git", "worktree", "add", "-b", tempBranch, wtDir.getAbsolutePath(), headSha);
        } catch (Exception e) {
            taskLogger.warning("git worktree add -b failed (" + e.getMessage() + "), falling back to manual branch creation");
            executeCommand(repoPb, "git", "branch", "-f", tempBranch, headSha);
            executeCommand(repoPb, "git", "worktree", "add", wtDir.getAbsolutePath(), tempBranch);
        }

        boolean success = false;
        try {
            ProcessBuilder wtPb = new ProcessBuilder();
            wtPb.directory(wtDir);

            executeCommand(wtPb, "git", "submodule", "sync", "--recursive");
            executeCommand(wtPb, "git", "submodule", "update", "--init", "--recursive", "--checkout", "--force");
            executeCommand(wtPb, "git", "clean", "-xdf");
            executeCommand(wtPb, "rm", "-rf", config.getBuildDir(buildType));
            executeCommand(wtPb, "rm", "-rf", "cubridmanager");

            // ccache setup similar to buildCommit
            if (config.isCcacheEnabled()) {
                try {
                    File logsDir = new File(config.getCcacheDir(), "logs");
                    if (!logsDir.exists()) logsDir.mkdirs();
                    File tmpDir = new File(config.getCcacheDir(), "tmp");
                    if (!tmpDir.exists()) tmpDir.mkdirs();
                } catch (Exception ignore) {}
                wtPb.environment().put("CC", "ccache gcc");
                wtPb.environment().put("CXX", "ccache g++");
                wtPb.environment().put("CCACHE_DIR", config.getCcacheDir());
                // Compile the source, not the comment-less preprocessed output (see DockerBuildManager)
                wtPb.environment().put("CCACHE_CPP2", "1");
                wtPb.environment().put("CCACHE_COMPILERCHECK", config.getCcacheCompilerCheck());
                wtPb.environment().put("CCACHE_HARDLINK", config.getCcacheHardlink() ? "1" : "0");
                wtPb.environment().put("CCACHE_MAXSIZE", config.getCcacheMaxSize());
                wtPb.environment().put("CCACHE_BASEDIR", new File(config.getWorkDir()).getAbsolutePath());
                wtPb.environment().put("CCACHE_NOHASHDIR", "1");
                wtPb.environment().put("CCACHE_LOGFILE", new File(config.getCcacheDir(), "logs/ccache_" + shortCommit + ".log").getAbsolutePath());
                if (config.getCcacheReadonlyDirect()) wtPb.environment().put("CCACHE_READONLY_DIRECT", "1");
                wtPb.environment().put("CCACHE_STATS", config.getCcacheStatsEnabled() ? "true" : "false");
                if (!config.getCcacheNamespace().isEmpty()) wtPb.environment().put("CCACHE_NAMESPACE", config.getCcacheNamespace());
                if (!config.getCcacheSloppiness().isEmpty()) wtPb.environment().put("CCACHE_SLOPPINESS", config.getCcacheSloppiness());
                try { executeCommand(wtPb, "ccache", "-M", config.getCcacheMaxSize()); } catch (Exception ignore) {}
            }

            wtPb.environment().put("MAKEFLAGS", "-j" + config.getParallelJobs());
            List<String> buildCmd = new ArrayList<>();
            buildCmd.add("./build.sh");
            for (String token : DockerBuildManager.resolveBuildArgsForScript(wtDir, config.getBuildArg(), buildType)) {
                buildCmd.add(token);
            }
            executeCommand(wtPb, buildCmd.toArray(new String[0]));

            String packageName = "cubrid_" + shortCommit + ".tar.gz";
            File packageFile = new File(workDir, packageName);
            ProcessBuilder tarPb = new ProcessBuilder();
            tarPb.directory(new File(wtDir, config.getBuildDir(buildType)));
            executeCommand(tarPb, "tar", "czf", packageFile.getAbsolutePath(), ".");
            success = true;
            return packageFile.getAbsolutePath();
        } finally {
            try { executeCommand(repoPb, "git", "worktree", "remove", "--force", wtDir.getAbsolutePath()); } catch (Exception e) { taskLogger.warning("Failed to remove worktree " + wtDir.getAbsolutePath() + ": " + e.getMessage()); }
            try { executeCommand(repoPb, "git", "branch", "-D", tempBranch); } catch (Exception ignore) {}
            if (!success) { try { deleteRecursively(wtDir); } catch (Exception ignore) {} }
        }
    }
    

    /**
     * commit -> package URL of each official build, oldest first. Testers download the package from
     * the build store as they download a Builder package; the Builder validated that each exists.
     */
    private Map<String, String> resolveOfficialBuilds(List<String> versions, String buildType) {
        String store = config.getOfficialBuildStoreUrl();
        Map<String, String> packages = new LinkedHashMap<>();
        List<String> order = new ArrayList<>();
        for (String version : versions) {
            String commit = OfficialBuilds.commitOf(version);
            String url = regression != null ? regression.options.packageUrl
                : OfficialBuilds.packageUrl(store, version, buildType);
            packages.put(commit, url);
            order.add(commit);
            progress.put(commit, 100);
            buildsCompleted.incrementAndGet();
            writeOfficialBuildLog(commit, version, url);
            taskLogger.info("Official build " + version + " (commit " + commit + "): " + url);
        }
        this.commitOrder = order;
        return packages;
    }

    /** The build log an official build gets in place of a compiler's, so every commit has one. */
    private void writeOfficialBuildLog(String commit, String version, String url) {
        writeBuildLog(commit, "Official build " + version + " (not built by the Builder)\n"
            + "Commit: " + commit + "\n"
            + "Package: " + url + "\n"
            + "Timestamp: " + new java.util.Date() + "\n");
    }

    /**
     * Build commits SEQUENTIALLY using WorkloadDistributor
     * This ensures only one build runs at a time, maximizing ccache hit ratio
     * and avoiding concurrency issues with shared directories.
     */
    private Map<String, String> buildCommitsSequentially(JSONArray commits, String buildType, String baselineCommit,
                                                         String baselineKey, String commitBuildMode)
            throws Exception {
        Map<String, String> builtPackages = new ConcurrentHashMap<>();
        final String baselineToken = (baselineKey == null || baselineKey.trim().isEmpty()) ? "unknown" : baselineKey;

        // Capture the current request ID
        final String requestId = RequestContext.getRequestId();

        taskLogger.info(String.format("Building %d commits SEQUENTIALLY (one at a time)", commits.length()));

        // Build each commit one by one
        for (int i = 0; i < commits.length(); i++) {
            final String commit = commits.getString(i);
            if (isCancelRequested()) {
                taskLogger.warning("Cancellation requested; stopping build loop");
                break;
            }

            try {
                // Set the request context
                if (requestId != null) {
                    RequestContext.setRequestId(requestId);
                }

                // Normalize commit to full SHA
                if (isCancelRequested()) {
                    break;
                }
                String normalizedCommit = resolveFullCommitHashSafe(commit);

                // Skip the baseline commit itself (baseline mode only)
                if (baselineCommit != null && normalizedCommit.equals(baselineCommit)) {
                    taskLogger.info("Skipping baseline commit " + commit + " - it should not be a build target");
                    continue;
                }

                progress.put(commit, 0); // Starting
                String normalizedShort = normalizedCommit.substring(0, Math.min(7, normalizedCommit.length()));

                // A package CI built of this commit, when there is one, instead of building it
                CiOutcome ci = useCiPackage(commit, normalizedCommit, buildType);
                if (ci.pkg != null) {
                    builtPackages.put(commit, ci.pkg);
                    usePackage(ci.pkg);
                    progress.put(commit, 100);
                    buildsCompleted.incrementAndGet();
                    continue;
                }
                if (CiBuilds.ONLY.equals(ciBuildsMode)) {
                    builtPackages.put(commit, "");
                    progress.put(commit, -1);
                    continue;
                }
                JSONObject source = recordBuilt(commit, ci.reason);

                // Check build cache first
                String baselineShort = baselineToken.substring(0, Math.min(7, baselineToken.length()));
                String cacheKey = normalizedCommit + "_" + buildType + "_" + baselineShort;
                String cachedPackage = buildCache.get(cacheKey);

                if (cachedPackage != null && new File(cachedPackage).exists()) {
                    // Validate baseline matches before reusing
                    if (validateCachedBaseline(cachedPackage, normalizedCommit, baselineToken)) {
                        taskLogger.info("Using cached build for commit " + normalizedCommit + " (baseline: " + baselineShort + ")");
                        source.put("cached", true);
                        builtPackages.put(commit, cachedPackage);
                        usePackage(cachedPackage);
                        progress.put(commit, 100);
                        buildsCompleted.incrementAndGet();

                        // Since it's cached, we assume localhost has it
                        workloadDistributor.completeBuild("localhost:8089", normalizedCommit, cachedPackage);

                        createCachedBuildLog(commit, cachedPackage, "memory cache");
                        try { ensureBuildMetadata(cachedPackage, normalizedCommit, buildType, baselineToken); } catch (Exception ignore) {}
                        continue;
                    } else {
                        taskLogger.warning("Cached build validation failed for commit " + normalizedCommit + ", will rebuild");
                        buildCache.remove(cacheKey);
                    }
                }

                // Check disk cache
                String diskPackage = findExistingBuildPackageOnDisk(normalizedShort, buildType, baselineToken, normalizedCommit);
                if (diskPackage != null) {
                    taskLogger.info("Using cached build from disk for commit " + normalizedCommit);
                    source.put("cached", true);
                    builtPackages.put(commit, diskPackage);
                    usePackage(diskPackage);
                    buildCache.put(cacheKey, diskPackage);
                    progress.put(commit, 100);
                    buildsCompleted.incrementAndGet();

                    // Assume localhost has it
                    workloadDistributor.completeBuild("localhost:8089", normalizedCommit, diskPackage);

                    createCachedBuildLog(commit, diskPackage, "disk cache");
                    try { ensureBuildMetadata(diskPackage, normalizedCommit, buildType, baselineToken); } catch (Exception ignore) {}
                    continue;
                }

                if (isCancelRequested()) {
                    break;
                }
                progress.put(commit, 20); // Building

                // One compile at a time on this Builder (BuildGate): wait for the build slot, then
                // look again, since another request may have built this commit while we waited
                BuildGate.Permit buildSlot = acquireBuildSlot(normalizedShort);
                if (buildSlot == null) {
                    break;  // cancelled while waiting
                }
                try {
                    String meanwhile = findBuiltMeanwhile(cacheKey, normalizedShort, buildType, baselineToken, normalizedCommit);
                    if (meanwhile != null) {
                        taskLogger.info("Commit " + normalizedShort + " was built while this request waited for the build slot; using that package");
                        source.put("cached", true);
                        builtPackages.put(commit, meanwhile);
                        usePackage(meanwhile);
                        buildCache.put(cacheKey, meanwhile);
                        progress.put(commit, 100);
                        buildsCompleted.incrementAndGet();
                        workloadDistributor.completeBuild("localhost:8089", normalizedCommit, meanwhile);
                        createCachedBuildLog(commit, meanwhile, "built by another request");
                        continue;
                    }

                    // Assign build to a node using WorkloadDistributor
                    if (isCancelRequested()) {
                        break;
                    }
                    String assignedNode = workloadDistributor.assignBuild(normalizedCommit, buildType, baselineToken);
                    taskLogger.info(String.format("Build %d/%d: commit %s assigned to node %s",
                        i + 1, commits.length(), normalizedShort, assignedNode));

                    String buildPackage = null;
                    try {
                        // Check if assigned node is localhost
                        if (isCancelRequested()) {
                            break;
                        }
                        if (workloadDistributor.isNodeLocal(assignedNode)) {
                            // Build locally
                            taskLogger.info("Building locally on " + assignedNode);
                            Path workDir = Files.createTempDirectory(
                                Paths.get(config.getWorkDir()), "build_" + normalizedShort + "_");
                            buildPackage = buildCommit(normalizedCommit, buildType, workDir.toFile(), baselineCommit, commitBuildMode);
                        } else {
                            // Build remotely
                            taskLogger.info("Triggering remote build on " + assignedNode);
                            try {
                                JSONObject result = RemoteBuildClient.triggerRemoteBuild(
                                    assignedNode, normalizedCommit, buildType, baselineCommit, commitBuildMode);

                                if ("success".equals(result.optString("status"))) {
                                    buildPackage = result.optString("packagePath");
                                    taskLogger.info("Remote build succeeded: " + buildPackage);
                                } else {
                                    taskLogger.warning("Remote build failed: " + result.optString("message"));
                                }
                            } catch (IOException e) {
                                taskLogger.log(Level.SEVERE, "Remote build request failed", e);
                            }
                        }
                    } finally {
                        // Mark build complete in WorkloadDistributor, also when buildCommit throws: a node left
                        // BUILDING makes every later commit wait 5 minutes and fail without building
                        workloadDistributor.completeBuild(assignedNode, normalizedCommit, buildPackage);
                    }

                    if (buildPackage != null && !buildPackage.isEmpty()) {
                        builtPackages.put(commit, buildPackage);
                        usePackage(buildPackage);
                        buildCache.put(cacheKey, buildPackage);
                        writeBuildMetadata(buildPackage, normalizedCommit, buildType, baselineToken);
                        cleanBuildCache(config.getBuildCacheSize());
                        progress.put(commit, 100);
                        buildsCompleted.incrementAndGet();
                    } else {
                        taskLogger.severe("Build failed for commit " + normalizedCommit);
                        builtPackages.put(commit, "");
                        progress.put(commit, -1);
                    }
                } finally {
                    buildSlot.close();
                }

            } catch (Exception e) {
                taskLogger.log(Level.SEVERE, "Failed to build commit " + commit, e);
                builtPackages.put(commit, "");
                progress.put(commit, -1);
            } finally {
                // In use from here on: a package found in the cache is otherwise unprotected from
                // the clean-up every new request triggers until this request's tests start
                String ready = builtPackages.get(commit);
                if (ready != null && !ready.isEmpty()) {
                    packagesInUse.add(ready);
                }
                RequestContext.clear();
            }
        }

        if (requestId != null) {
            RequestContext.setRequestId(requestId);
        }

        taskLogger.info("Sequential build completed. Successfully built: " +
            builtPackages.entrySet().stream().filter(e -> !e.getValue().isEmpty()).count() +
            "/" + commits.length());

        return builtPackages;
    }

    /**
     * Resolve the given commit identifier to a full 40-character SHA using the
     * configured repository. If resolution fails, returns the original string.
     */
    private String resolveFullCommitHashSafe(String commit) {
        try {
            File repoRoot = new File(config.getCubridSrcDir());
            ProcessBuilder pb = new ProcessBuilder();
            pb.directory(repoRoot);
            String out = executeCommandAndGetOutput(pb, "git", "rev-parse", commit).trim();
            if (out != null && !out.isEmpty()) {
                return out;
            }
        } catch (Exception ignore) { }
        return commit;
    }

    private JSONArray normalizeCommitReferences(JSONArray commits) {
        JSONArray normalized = new JSONArray();
        if (commits == null) {
            return normalized;
        }

        for (int i = 0; i < commits.length(); i++) {
            String original = String.valueOf(commits.get(i));
            String resolved = resolveFullCommitHashSafe(original);
            if (!Objects.equals(original, resolved)) {
                taskLogger.info(String.format("Normalized commit ref %s -> %s",
                    original,
                    resolved.substring(0, Math.min(12, resolved.length()))));
            }
            normalized.put(resolved);
        }

        return normalized;
    }



    private static final class TesterCaps {
        final int heavyCap;
        final int peakCap;
        TesterCaps(int heavyCap, int peakCap) {
            this.heavyCap = heavyCap;
            this.peakCap = peakCap;
        }
    }

    /**
     * The tester's free slots and free memory now, for the full SQL suite's shard count
     * (SqlShardCount): slots = slotLimit less /health's running; memory = /health's
     * host.memAvailMb (or hostPressure's), -1 when it reports neither; admission = how many shards of
     * this demand its admission bookkeeping takes now (/health?fitMemMb=...: admission.fits), -1 when
     * it does not answer that (older tester). An unreachable tester counts with all its slots free
     * and unknown memory and admission.
     */
    private SqlShardCount.Tester fetchTesterLoad(String workerIp, int slotLimit, SqlShardCount.ShardDemand demand) {
        int running = 0;
        long memAvail = -1;
        int admitFits = -1;
        try {
            String host = workerIp;
            int port = config.getTesterPort();
            if (workerIp.contains(":")) {
                String[] parts = workerIp.split(":");
                host = parts[0];
                try { port = Integer.parseInt(parts[1]); } catch (NumberFormatException ignore) { port = config.getTesterPort(); }
            }
            String query = demand != null ? "?" + demand.fitQuery(Math.max(1, slotLimit)) : "";
            HttpURLConnection conn = (HttpURLConnection) new URL("http://" + host + ":" + port + "/health" + query).openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            if (conn.getResponseCode() / 100 == 2) {
                StringBuilder body = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) body.append(line);
                }
                JSONObject json = new JSONObject(body.toString());
                JSONObject admission = json.optJSONObject("admission");
                if (admission != null) {
                    admitFits = admission.optInt("fits", -1);
                }
                JSONObject conc = json.optJSONObject("concurrency");
                if (conc != null) {
                    running = conc.optInt("running", 0);
                    JSONObject hp = conc.optJSONObject("hostPressure");
                    if (hp != null) memAvail = hp.optLong("memAvailMb", -1);
                }
                JSONObject hostInfo = json.optJSONObject("host");
                if (hostInfo != null && hostInfo.optLong("memAvailMb", -1) >= 0) {
                    memAvail = hostInfo.optLong("memAvailMb", -1);
                }
            }
        } catch (Exception e) {
            taskLogger.warning("Tester " + workerIp + " /health not read for the SQL shard count: " + e.getMessage());
        }
        return new SqlShardCount.Tester(workerIp, slotLimit, running, memAvail, admitFits);
    }

    /**
     * A tester's limits as its /health names them, or null without an answer. One that takes the connection and does not
     * answer in time is asked again until askUntil (System.nanoTime).
     */
    private TesterCaps fetchTesterCaps(String workerIp, int answerMs, long askUntil) {
        boolean connected = false;
        try {
            String host = workerIp;
            int port = config.getTesterPort();
            if (workerIp.contains(":")) {
                String[] parts = workerIp.split(":");
                host = parts[0];
                try { port = Integer.parseInt(parts[1]); } catch (NumberFormatException ignore) { port = config.getTesterPort(); }
            }
            URL url = new URL("http://" + host + ":" + port + "/health");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(answerMs);
            conn.connect();
            connected = true;

            int status = conn.getResponseCode();
            if (status >= 200 && status < 300) {
                StringBuilder response = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        response.append(line);
                    }
                }
                JSONObject json = new JSONObject(response.toString());
                warnIfOtherCode(workerIp, json.optJSONObject("code"));
                if (json.has("concurrency")) {
                    JSONObject concurrency = json.getJSONObject("concurrency");

                    int heavyLimit = concurrency.optInt("maxWhileHeavy",
                            concurrency.optInt("max", 0));
                    if (heavyLimit > 0) {
                        int peak = concurrency.optInt("maxAfterHeavy",
                                concurrency.optInt("maxPeak",
                                        concurrency.optInt("max", heavyLimit)));
                        return new TesterCaps(Math.max(1, heavyLimit), Math.max(heavyLimit, peak));
                    }

                    // Fall back to currently active limit if heavy cap missing
                    int activeLimit = concurrency.optInt("activeLimit", 0);
                    if (activeLimit > 0) {
                        int peak = concurrency.optInt("maxAfterHeavy",
                                concurrency.optInt("maxPeak", activeLimit));
                        return new TesterCaps(Math.max(1, activeLimit), Math.max(activeLimit, peak));
                    }

                    // Legacy fallback
                    if (concurrency.has("max")) {
                        int max = concurrency.optInt("max", 4);
                        return new TesterCaps(Math.max(1, max), Math.max(1, max));
                    }
                }
                if (json.has("maxConcurrentTests")) {
                    int max = json.getInt("maxConcurrentTests");
                    return new TesterCaps(Math.max(1, max), Math.max(1, max));
                }
            } else {
                taskLogger.warning("Health check responded with status: " + status + " from " + host + ":" + port);
            }
        } catch (Exception e) {
            if (connected && e instanceof java.net.SocketTimeoutException && System.nanoTime() - askUntil < 0 && !isCancelRequested()) {
                return fetchTesterCaps(workerIp, answerMs, askUntil);
            }
            taskLogger.log(Level.WARNING, "Failed to fetch tester concurrency from health endpoint", e);
        }
        return null;
    }

    /** A tester left on older code (not redeployed after bin/compile.sh) runs cases without the fixes the Builder has. */
    private void warnIfOtherCode(String workerIp, JSONObject testerCode) {
        String own = BuildStamp.fingerprint();
        if (BuildStamp.UNKNOWN.equals(own)) {
            return;
        }
        if (testerCode == null) {
            taskLogger.warning("Tester " + workerIp + " runs Builder-Tester code older than this Builder's " + BuildStamp.describe()
                + " (its /health reports no code fingerprint): redeploy it (the VM tester: vm_sim/refresh_tester.sh)");
        } else if (!own.equals(testerCode.optString("fingerprint", BuildStamp.UNKNOWN))) {
            taskLogger.warning("Tester " + workerIp + " runs other Builder-Tester code than this Builder: tester "
                + testerCode.optString("fingerprint", BuildStamp.UNKNOWN) + " (built " + testerCode.optString("built", BuildStamp.UNKNOWN)
                + ", started " + testerCode.optString("startedAt", BuildStamp.UNKNOWN) + "), Builder " + BuildStamp.describe()
                + ": redeploy the one that is behind (the VM tester: vm_sim/refresh_tester.sh)");
        }
    }
    
    private String buildCommit(String commit, String buildType, File workDir, String baselineCommit, String commitBuildMode) 
            throws Exception {
        taskLogger.info("Building commit " + commit);
        
        // Use Docker if available
        if (config.useDocker() && dockerManager != null && dockerManager.isReady()) {
            return dockerManager.buildCubrid(commit, workDir, buildType, baselineCommit, commitBuildMode, this.reuseWorkspace, getCubridBranch());
        }
        // A direct build makes worktrees and branches in cubrid_src_dir, which other requests fetch
        // into and check out in: hold that checkout's lock (BuildGate keeps it the only compile)
        return RepoLocks.with(new File(config.getCubridSrcDir()),
            () -> buildCommitDirect(commit, buildType, workDir, baselineCommit, commitBuildMode));
    }

    private String buildCommitDirect(String commit, String buildType, File workDir, String baselineCommit,
                                     String commitBuildMode) throws Exception {
        if (COMMIT_BUILD_MODE_CHECKOUT.equals(commitBuildMode)) {
            return buildFromHeadDirect(commit, buildType, workDir);
        }
        
        // Direct build fallback using isolated worktree + cherry-pick
        File repoRoot = new File(config.getCubridSrcDir());
        ProcessBuilder repoPb = new ProcessBuilder();
        repoPb.directory(repoRoot);

        // Optional: ensure everything is available locally (non-fatal if it fails)
        try {
            executeCommand(repoPb, "git", "fetch", "--all", "--recurse-submodules=on-demand");
        } catch (Exception ignore) { }

        // 1) Create worktree at the baseline using a temporary branch (avoid --detach for older Git)
        String shortCommit = commit.substring(0, Math.min(commit.length(), 7));
        String tempBranch = "isolate_" + shortCommit + "_tmp";
        File wtDir = new File(workDir, "wt_" + shortCommit);
        try {
            executeCommand(repoPb, "git", "worktree", "add", "-b", tempBranch, wtDir.getAbsolutePath(), baselineCommit);
        } catch (Exception e) {
            taskLogger.warning("git worktree add -b failed (" + e.getMessage() + "), falling back to manual branch creation");
            // Fallback for older git: create branch first, then add worktree
            executeCommand(repoPb, "git", "branch", "-f", tempBranch, baselineCommit);
            executeCommand(repoPb, "git", "worktree", "add", wtDir.getAbsolutePath(), tempBranch);
        }

        boolean success = false;
        try {
            // 2) Ensure clean baseline state and cherry-pick the target commit
            ProcessBuilder wtPb = new ProcessBuilder();
            wtPb.directory(wtDir);
            
            // Always start from a clean baseline state to ensure consistent version numbering
            taskLogger.info("Resetting to baseline before cherry-picking " + commit);
            executeCommand(wtPb, "git", "checkout", "-f", baselineCommit);
            executeCommand(wtPb, "git", "reset", "--hard", baselineCommit);
            executeCommand(wtPb, "git", "clean", "-fdx");
            
            // Now cherry-pick the target commit onto the clean baseline
            boolean isMerge = isMergeCommit(commit, repoRoot);
            boolean cherryPickSucceeded = false;
            Exception cherryPickException = null;
            
            // First attempt: try cherry-pick
            if (isMerge) {
                try {
                    executeCommand(wtPb, "git", "cherry-pick", "-m", "1", "-x", commit);
                    cherryPickSucceeded = true;
                } catch (Exception e) {
                    cherryPickException = e;
                    try { executeCommand(wtPb, "git", "cherry-pick", "--abort"); } catch (Exception ignore) {}
                }
            } else {
                try {
                    executeCommand(wtPb, "git", "cherry-pick", "-x", commit);
                    cherryPickSucceeded = true;
                } catch (Exception e) {
                    cherryPickException = e;
                    try { executeCommand(wtPb, "git", "cherry-pick", "--abort"); } catch (Exception ignore) {}
                }
            }
            
            // Fallback: try format-patch and apply if cherry-pick failed
            if (!cherryPickSucceeded) {
                taskLogger.warning("Cherry-pick failed for " + commit + ", attempting format-patch fallback");
                try {
                    // Create a patch file from the commit
                    File patchFile = new File(workDir, commit + ".patch");
                    ProcessBuilder patchPb = new ProcessBuilder();
                    patchPb.directory(repoRoot);
                    
                    if (isMerge) {
                        // For merge commits, create a diff against first parent
                        executeCommand(patchPb, "git", "format-patch", "-1", "--stdout", "-m", "--first-parent", commit);
                    } else {
                        executeCommand(patchPb, "git", "format-patch", "-1", "--stdout", commit);
                    }
                    
                    // Redirect output to patch file
                    patchPb.redirectOutput(patchFile);
                    Process patchProcess = patchPb.start();
                    patchProcess.waitFor();
                    
                    if (patchFile.exists() && patchFile.length() > 0) {
                        // Apply the patch
                        executeCommand(wtPb, "git", "apply", "--3way", patchFile.getAbsolutePath());
                        
                        // Commit the changes
                        executeCommand(wtPb, "git", "add", "-A");
                        String commitMessage = executeCommandAndGetOutput(repoPb, "git", "log", "--format=%B", "-n", "1", commit).trim();
                        executeCommand(wtPb, "git", "commit", "-m", commitMessage);
                        
                        taskLogger.info("Successfully applied commit " + commit + " using format-patch fallback");
                    } else {
                        throw new RuntimeException("Failed to create patch for " + commit);
                    }
                } catch (Exception fallbackException) {
                    // Both methods failed, report build failure
                    taskLogger.severe("Both cherry-pick and format-patch failed for " + commit);
                    taskLogger.severe("Cherry-pick error: " + cherryPickException.getMessage());
                    taskLogger.severe("Format-patch error: " + fallbackException.getMessage());
                    throw new RuntimeException("Failed to apply commit " + commit + " using both cherry-pick and format-patch methods", fallbackException);
                }
            }

            // 3) Make submodules match the gitlinks from this isolated tree
            executeCommand(wtPb, "git", "submodule", "sync", "--recursive");
            executeCommand(wtPb, "git", "submodule", "update", "--init", "--recursive", "--checkout", "--force");

            // 4) Clean & build
            executeCommand(wtPb, "git", "clean", "-xdf");
            executeCommand(wtPb, "rm", "-rf", config.getBuildDir(buildType));
            executeCommand(wtPb, "rm", "-rf", "cubridmanager"); // temporary fix parity

            // Set up ccache environment if enabled
            if (config.isCcacheEnabled()) {
                try {
                    File logsDir = new File(config.getCcacheDir(), "logs");
                    if (!logsDir.exists()) logsDir.mkdirs();
                    File tmpDir = new File(config.getCcacheDir(), "tmp");
                    if (!tmpDir.exists()) tmpDir.mkdirs();
                } catch (Exception ignore) {}
                wtPb.environment().put("CC", "ccache gcc");
                wtPb.environment().put("CXX", "ccache g++");
                wtPb.environment().put("CCACHE_DIR", config.getCcacheDir());
                // Compile the source, not the comment-less preprocessed output (see DockerBuildManager)
                wtPb.environment().put("CCACHE_CPP2", "1");
                wtPb.environment().put("CCACHE_COMPILERCHECK", config.getCcacheCompilerCheck());
                wtPb.environment().put("CCACHE_HARDLINK", config.getCcacheHardlink() ? "1" : "0");
                wtPb.environment().put("CCACHE_MAXSIZE", config.getCcacheMaxSize());
                wtPb.environment().put("CCACHE_BASEDIR", new File(config.getWorkDir()).getAbsolutePath());
                wtPb.environment().put("CCACHE_NOHASHDIR", "1");
                wtPb.environment().put("CCACHE_LOGFILE", new File(config.getCcacheDir(), "logs/ccache_" + shortCommit + ".log").getAbsolutePath());
                if (config.getCcacheReadonlyDirect()) wtPb.environment().put("CCACHE_READONLY_DIRECT", "1");
                wtPb.environment().put("CCACHE_STATS", config.getCcacheStatsEnabled() ? "true" : "false");
                if (!config.getCcacheNamespace().isEmpty()) wtPb.environment().put("CCACHE_NAMESPACE", config.getCcacheNamespace());
                if (!config.getCcacheSloppiness().isEmpty()) wtPb.environment().put("CCACHE_SLOPPINESS", config.getCcacheSloppiness());
                try { executeCommand(wtPb, "ccache", "-M", config.getCcacheMaxSize()); } catch (Exception ignore) {}
            }

            // Build command with output capture for logging
            List<String> buildCmd = new ArrayList<>();
            buildCmd.add("./build.sh");
            for (String token : DockerBuildManager.resolveBuildArgsForScript(wtDir, config.getBuildArg(), buildType)) {
                buildCmd.add(token);
            }
            
            // Capture build output
            String buildOutput = executeCommandAndGetOutput(wtPb, buildCmd.toArray(new String[0]));
            
            // Save build log
            try {
                String requestId = RequestContext.getRequestId();
                if (requestId != null && config.isRequestGroupingEnabled()) {
                    String buildsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "builds");
                    String buildLogFile = String.format("build_%s.log", shortSha(commit));
                    Path logFile = Paths.get(buildsDir, buildLogFile);
                    Files.write(logFile, buildOutput.getBytes("UTF-8"));
                    taskLogger.info("Saved build log to: " + logFile.toString());
                }
            } catch (Exception e) {
                taskLogger.warning("Failed to save build log: " + e.getMessage());
            }

            // 5) Create package from the isolated worktree build output
            String packageName = "cubrid_" + shortSha(commit) + ".tar.gz";
            File packageFile = new File(workDir, packageName);

            ProcessBuilder tarPb = new ProcessBuilder();
            tarPb.directory(new File(wtDir, config.getBuildDir(buildType)));
            executeCommand(tarPb, "tar", "czf", packageFile.getAbsolutePath(), ".");

            success = true;
            return packageFile.getAbsolutePath();
        } finally {
            // 6) Tear down worktree
            try { executeCommand(repoPb, "git", "worktree", "remove", "--force", wtDir.getAbsolutePath()); } catch (Exception e) { taskLogger.warning("Failed to remove worktree " + wtDir.getAbsolutePath() + ": " + e.getMessage()); }
            // delete temporary branch if exists
            try { executeCommand(repoPb, "git", "branch", "-D", tempBranch); } catch (Exception ignore) {}
            // If build failed, ensure worktree dir is wiped
            if (!success) {
                try {
                    deleteRecursively(wtDir);
                } catch (Exception ignore) {}
            }
        }
    }

    /**
     * Write a small metadata JSON alongside the built package to allow safe reuse
     * across requests and validate buildType/baseline consistency quickly.
     */
    private void writeBuildMetadata(String packagePath, String fullCommit, String buildType, String baselineKey) {
        try {
            File pkg = new File(packagePath);
            File meta = new File(pkg.getParentFile(), pkg.getName() + ".meta.json");
            JSONObject j = new JSONObject();
            j.put("commit", fullCommit);
            j.put("commitShort", fullCommit.substring(0, Math.min(7, fullCommit.length())));
            j.put("buildType", buildType);
            j.put("baseline", baselineKey);
            j.put("createdAt", System.currentTimeMillis());
            try (FileWriter w = new FileWriter(meta)) {
                w.write(j.toString());
            }
        } catch (Exception ignore) { }
    }

    /**
     * Ensure a .meta.json exists for a given package; if missing or empty, (re)write it.
     */
    private void ensureBuildMetadata(String packagePath, String fullCommit, String buildType, String baselineKey) {
        try {
            File pkg = new File(packagePath);
            File meta = new File(pkg.getParentFile(), pkg.getName() + ".meta.json");
            boolean needsWrite = true;
            if (meta.exists() && meta.isFile()) {
                try (BufferedReader br = new BufferedReader(new FileReader(meta))) {
                    String content = br.readLine();
                    if (content != null && content.trim().length() > 1) {
                        needsWrite = false; // metadata exists and is non-empty
                    }
                } catch (Exception ignore) {
                    needsWrite = true;
                }
            }
            if (needsWrite) {
                writeBuildMetadata(packagePath, fullCommit, buildType, baselineKey);
            }
        } catch (Exception ignore) { }
    }

    /**
     * Validate that a cached build package matches the expected baseline.
     * Returns true if baseline matches or if metadata cannot be read (fail-open for backward compatibility).
     */
    private boolean validateCachedBaseline(String packagePath, String expectedCommit, String expectedBaseline) {
        try {
            File pkg = new File(packagePath);
            File meta = new File(pkg.getParentFile(), pkg.getName() + ".meta.json");
            
            if (!meta.exists()) {
                taskLogger.warning("No metadata found for cached build, cannot validate baseline: " + packagePath);
                return false; // Fail-closed: reject cache entries without metadata
            }
            
            // Read and parse metadata
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new FileReader(meta))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
            }
            JSONObject metadata = new JSONObject(sb.toString());
            
            // Validate commit matches
            String metaCommit = metadata.optString("commit", "");
            String metaCommitShort = metaCommit.length() > 7 ? metaCommit.substring(0, 7) : metaCommit;
            String expectedCommitShort = expectedCommit.length() > 7 ? expectedCommit.substring(0, 7) : expectedCommit;
            
            if (!metaCommitShort.equals(expectedCommitShort)) {
                taskLogger.warning(String.format("Cached build rejected: commit mismatch (cached: %s, expected: %s)", 
                    metaCommitShort, expectedCommitShort));
                return false;
            }
            
            // Validate baseline matches
            String metaBaseline = metadata.optString("baseline", "");
            String metaBaselineShort = metaBaseline.length() > 7 ? metaBaseline.substring(0, 7) : metaBaseline;
            String expectedBaselineShort = expectedBaseline != null && expectedBaseline.length() > 7 ? 
                                          expectedBaseline.substring(0, 7) : expectedBaseline;
            
            if (expectedBaselineShort != null && !metaBaselineShort.equals(expectedBaselineShort)) {
                taskLogger.warning(String.format("Cached build rejected: baseline mismatch (cached: %s, expected: %s)", 
                    metaBaselineShort, expectedBaselineShort));
                return false;
            }
            
            taskLogger.info(String.format("Cached build validation passed: commit=%s, baseline=%s", 
                metaCommitShort, metaBaselineShort));
            return true;
            
        } catch (Exception e) {
            taskLogger.warning("Failed to validate cached build metadata: " + e.getMessage());
            return false; // Fail-closed on errors
        }
    }

    /**
     * Try to find an existing package on disk and verify it matches the expected
     * buildType and baseline (when metadata is present). Returns null if not found
     * or if validation fails.
     */
    private String findExistingBuildPackageOnDisk(String commitShort, String buildType, String baselineKey, String fullCommit) {
        try {
            File workDirRoot = new File(config.getWorkDir());
            if (!workDirRoot.exists() || !workDirRoot.isDirectory()) {
                return null;
            }
            File[] buildDirs = workDirRoot.listFiles(f -> f.isDirectory() && f.getName().startsWith("build_"));
            if (buildDirs == null || buildDirs.length == 0) {
                return null;
            }
            
            String targetName = "cubrid_" + commitShort + ".tar.gz";
            File bestCandidate = null;
            long bestMtime = Long.MIN_VALUE;
            
            // Search through all build directories to find the best matching package
            for (File dir : buildDirs) {
                File candidate = new File(dir, targetName);
                if (!candidate.exists() || !candidate.isFile()) {
                    continue;
                }
                
                // Check if this candidate has the correct metadata
                File meta = new File(candidate.getParentFile(), candidate.getName() + ".meta.json");
                if (!meta.exists()) {
                    taskLogger.warning("No metadata found for cached build " + commitShort + " in " + dir.getName() + ", skipping to ensure baseline consistency");
                    continue; // no metadata, skip to be safe
                }
                
                // Validate metadata
                try {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new FileReader(meta))) {
                        String line; while ((line = br.readLine()) != null) sb.append(line);
                    }
                    JSONObject j = new JSONObject(sb.toString());

                    // A CI package is not a Builder build: only useCiPackage reuses it
                    if (CI_SOURCE.equals(j.optString("source"))) {
                        continue;
                    }
                    
                    // Validate commit matches
                    String metaCommit = j.optString("commitShort", j.optString("commit", ""));
                    if (metaCommit.length() > 7) metaCommit = metaCommit.substring(0, 7);
                    if (!metaCommit.equals(commitShort)) {
                        taskLogger.warning(String.format("Cached build in %s rejected for %s: commit mismatch (cached: %s, requested: %s)", 
                            dir.getName(), commitShort, metaCommit, commitShort));
                        continue;
                    }
                    
                    // Validate build type matches  
                    String metaBuildType = j.optString("buildType", buildType);
                    if (!buildType.equals(metaBuildType)) {
                        taskLogger.warning(String.format("Cached build in %s rejected for %s: buildType mismatch (cached: %s, requested: %s)", 
                            dir.getName(), commitShort, metaBuildType, buildType));
                        continue;
                    }
                    
                    // Validate baseline matches - this is the critical fix
                    String metaBaseline = j.optString("baseline", null);
                    if (metaBaseline != null && baselineKey != null && !metaBaseline.equals(baselineKey)) {
                        taskLogger.warning(String.format("Cached build in %s rejected for %s: baseline mismatch (cached baseline: %s, current baseline: %s)", 
                            dir.getName(), commitShort, metaBaseline.substring(0, Math.min(7, metaBaseline.length())), 
                            baselineKey.substring(0, Math.min(7, baselineKey.length()))));
                        continue;
                    }
                    
                    // This candidate passes all validation checks
                    long mtime = candidate.lastModified();
                    if (mtime > bestMtime) {
                        bestCandidate = candidate;
                        bestMtime = mtime;
                    }
                    
                } catch (Exception e) {
                    taskLogger.warning("Error validating cached build metadata for " + commitShort + " in " + dir.getName() + ": " + e.getMessage());
                    continue;
                }
            }
            
            if (bestCandidate != null) {
                taskLogger.info(String.format("Cached build validation passed for %s (buildType: %s, baseline: %s) from %s", 
                    commitShort, buildType, 
                    baselineKey != null ? baselineKey.substring(0, Math.min(7, baselineKey.length())) : "null",
                    bestCandidate.getParentFile().getName()));
                return bestCandidate.getAbsolutePath();
            }
            
            return null;
        } catch (Exception e) {
            taskLogger.warning("Error searching for cached build for " + commitShort + ": " + e.getMessage());
            return null;
        }
    }

    private static class CommitOrderInfo {
        final List<String> commitOrder;
        final Map<String, Long> commitTimestamps;

        CommitOrderInfo(List<String> commitOrder, Map<String, Long> commitTimestamps) {
            this.commitOrder = commitOrder;
            this.commitTimestamps = commitTimestamps;
        }
    }

    private CommitOrderInfo computeCommitOrderInfo(JSONArray commits) throws Exception {
        if (commits == null || commits.length() == 0) {
            return new CommitOrderInfo(Collections.emptyList(), Collections.emptyMap());
        }

        File repoRoot = new File(config.getCubridSrcDir());
        ProcessBuilder pb = new ProcessBuilder();
        pb.directory(repoRoot);

        Map<String, Long> timestamps = new LinkedHashMap<>();
        taskLogger.info("Computing commit order for " + commits.length() + " commits by commit date...");

        for (int i = 0; i < commits.length(); i++) {
            String commit = commits.getString(i);
            if (timestamps.containsKey(commit)) {
                continue;
            }

            long timestamp = 0;
            try {
                String timestampStr = executeCommandAndGetOutput(pb, "git", "log", "-1", "--format=%ct", commit).trim();
                if (!timestampStr.isEmpty()) {
                    timestamp = Long.parseLong(timestampStr);
                }
                taskLogger.info(String.format("Commit %s has timestamp %d",
                    commit.substring(0, Math.min(7, commit.length())), timestamp));
            } catch (Exception e) {
                taskLogger.warning("Failed to get timestamp for commit " + commit + ": " + e.getMessage());
                // Treat unknown timestamps as very old to keep ordering deterministic
                timestamp = 0;
            }

            timestamps.put(commit, timestamp);
        }

        List<String> ordered = new ArrayList<>(timestamps.keySet());
        ordered.sort((a, b) -> {
            long ta = timestamps.getOrDefault(a, 0L);
            long tb = timestamps.getOrDefault(b, 0L);
            if (ta != tb) {
                return Long.compare(ta, tb);
            }
            return a.compareTo(b);
        });

        return new CommitOrderInfo(ordered, timestamps);
    }

    private String determineBaselineCommit(CommitOrderInfo orderInfo) throws Exception {
        if (orderInfo == null || orderInfo.commitOrder.isEmpty()) {
            throw new IllegalArgumentException("No commits provided");
        }

        String earliestCommit = orderInfo.commitOrder.get(0);
        Long earliestTimestamp = orderInfo.commitTimestamps.get(earliestCommit);
        if (earliestTimestamp == null) {
            earliestTimestamp = 0L;
        }

        taskLogger.info(String.format("Earliest commit determined: %s (timestamp: %d)",
            earliestCommit.substring(0, Math.min(7, earliestCommit.length())), earliestTimestamp));

        File repoRoot = new File(config.getCubridSrcDir());
        ProcessBuilder pb = new ProcessBuilder();
        pb.directory(repoRoot);

        String base = executeCommandAndGetOutput(pb, "git", "rev-parse", earliestCommit + "^").trim();
        if (base.isEmpty()) {
            throw new RuntimeException("Failed to determine baseline for earliest commit " + earliestCommit);
        }

        return base;
    }

    private void uploadBuildOnlyPackages(Map<String, String> builtPackages, JSONObject buildUpload) {
        if (builtPackages == null || builtPackages.isEmpty()) {
            taskLogger.warning("No build artifacts found to upload");
            return;
        }

        String host = buildUpload.optString("host", "");
        int port = buildUpload.optInt("port", 22);
        String username = buildUpload.optString("username", "");
        String password = buildUpload.optString("password", "");
        String remoteDir = buildUpload.optString("remoteDir", "");

        String knownHostsPath = config.getSftpKnownHostsPath();
        boolean strictConfigured = config.isSftpStrictHostKeyChecking();
        boolean strictEffective = strictConfigured && knownHostsPath != null && !knownHostsPath.trim().isEmpty();
        if (strictConfigured && !strictEffective) {
            taskLogger.warning("SFTP strict host key checking enabled but no known_hosts path configured; falling back to non-strict");
        }

        SftpUploader.Options options = new SftpUploader.Options(
            knownHostsPath,
            strictEffective,
            config.getSftpConnectTimeoutMs()
        );

        for (Map.Entry<String, String> entry : builtPackages.entrySet()) {
            String commit = entry.getKey();
            String packagePath = entry.getValue();
            this.currentCommit = commit;
            this.currentTest = "build_only";

            if (packagePath == null || packagePath.isEmpty()) {
                results.add(new JSONObject()
                    .put("commit", commit)
                    .put("test", "build_only")
                    .put("status", "build_failed")
                    .put("message", "Build failed for commit " + commit));
                continue;
            }

            results.add(new JSONObject()
                .put("commit", commit)
                .put("test", "build_only")
                .put("status", "build_success")
                .put("message", "Build completed"));

            File packageFile = new File(packagePath);
            if (!packageFile.exists() || !packageFile.isFile()) {
                results.add(new JSONObject()
                    .put("commit", commit)
                    .put("test", "build_only")
                    .put("status", "upload_failed")
                    .put("message", "Build package not found: " + packagePath));
                continue;
            }

            try {
                taskLogger.info(String.format("Uploading %s to %s:%d%s",
                    packageFile.getName(), host, port, remoteDir));
                SftpUploader.UploadResult uploadResult = SftpUploader.upload(
                    host,
                    port,
                    username,
                    password,
                    remoteDir,
                    packageFile,
                    options
                );
                results.add(new JSONObject()
                    .put("commit", commit)
                    .put("test", "build_only")
                    .put("status", "upload_success")
                    .put("message", "Uploaded to " + uploadResult.getRemotePath())
                    .put("remotePath", uploadResult.getRemotePath()));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : "Upload failed";
                results.add(new JSONObject()
                    .put("commit", commit)
                    .put("test", "build_only")
                    .put("status", "upload_failed")
                    .put("message", msg));
                taskLogger.warning("Upload failed for " + commit + ": " + msg);
            }
        }
    }

    private boolean isMergeCommit(String commit, File repoRoot) throws Exception {
        ProcessBuilder pb = new ProcessBuilder();
        pb.directory(repoRoot);
        String out = executeCommandAndGetOutput(pb, "git", "rev-list", "--parents", "-n1", commit).trim();
        if (out.isEmpty()) return false;
        String[] parts = out.split("\\s+");
        return parts.length > 2;
    }
    
    private JSONObject runTest(String commit, String buildPackage, String testPath,
                               String workerIp, String baselineKey, String buildType) {
        return runTest(commit, buildPackage, testPath, workerIp, baselineKey, buildType, null);
    }

    /**
     * Derives a unique, filesystem/container-safe test name from an SQL case path.
     * "sql/_01_object/_01_type/_004_integer/cases/1014.sql" → "_01_object._01_type._004_integer.1014"
     * (case basenames like "1014.sql" repeat across suites, so path context is required).
     */
    /** Shell case file names (without .sh) that occur under more than one directory in {@code tests}. */
    static Set<String> findDuplicateShellBasenames(JSONArray tests) {
        Set<String> seen = new HashSet<>();
        Set<String> duplicates = new HashSet<>();
        for (int i = 0; i < tests.length(); i++) {
            String path = tests.optString(i, "");
            if (!path.endsWith(".sh")) {
                continue;
            }
            String base = path.substring(path.lastIndexOf('/') + 1, path.length() - 3);
            if (!seen.add(base)) {
                duplicates.add(base);
            }
        }
        return duplicates;
    }

    /**
     * Test name for a shell case: its file name without .sh, which names its logs, results and
     * containers. When the request has another case with the same file name in a different
     * directory (itrack_10001.sh exists 30 times), the name is derived from the path instead so
     * the two cases' logs and results do not overwrite each other. The report template applies
     * the same rule (getSafeTestNameForLogs).
     */
    public static String buildShellTestName(String testPath, Set<String> duplicateBasenames) {
        String script = testPath.substring(testPath.lastIndexOf('/') + 1);
        String base = script.endsWith(".sh") ? script.substring(0, script.length() - 3) : script;
        if (duplicateBasenames == null || !duplicateBasenames.contains(base)) {
            return base;
        }
        String p = testPath.endsWith(".sh") ? testPath.substring(0, testPath.length() - 3) : testPath;
        StringBuilder name = new StringBuilder();
        String[] segments = p.split("/");
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if ((i == 0 && "shell".equals(seg)) || "cases".equals(seg) || seg.isEmpty()) continue;
            if (name.length() > 0) {
                name.append('.');
            }
            name.append(seg.replaceAll("[^a-zA-Z0-9_.-]", "_"));
        }
        return name.length() > 0 ? name.toString() : base;
    }

    /** First 7 characters of a commit reference, or all of it when shorter (substring threw). */
    static String shortSha(String commit) {
        return commit == null ? "" : commit.substring(0, Math.min(7, commit.length()));
    }

    public static String buildSqlTestName(String testPath) {
        String p = testPath;
        if (p.endsWith(".sql")) {
            p = p.substring(0, p.length() - 4);
        }
        String[] segments = p.split("/");
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (i == 0 && "sql".equals(seg)) continue;
            if ("cases".equals(seg)) continue;
            if (seg.isEmpty()) continue;
            if (name.length() > 0) {
                name.append('.');
            }
            name.append(seg.replaceAll("[^a-zA-Z0-9_.-]", "_"));
        }
        return name.length() > 0 ? name.toString() : p.replaceAll("[^a-zA-Z0-9_.-]", "_");
    }

    /** Internal marker on an error result: the tester never answered, so its slot state is unknown. */
    private static final String RESPONSE_UNCERTAIN = "_responseUncertain";

    private JSONObject runTest(String commit, String buildPackage, String testPath,
                               String workerIp, String baselineKey, String buildType, TestInstance testInstance) {
        HttpURLConnection conn = null;
        // True once the tester's answer began: it releases the slot before responding.
        boolean responded = false;
        TesterWatch.Sent watched = null;
        try {
            checkCancelled("before_run_test");
            String baselineToken = (baselineKey == null || baselineKey.trim().isEmpty()) ? "unknown" : baselineKey;
            // Parse host and port from workerIp (supports "host:port" format)
            String host = workerIp;
            int port = config.getTesterPort();
            
            if (workerIp.contains(":")) {
                String[] parts = workerIp.split(":");
                host = parts[0];
                try {
                    port = Integer.parseInt(parts[1]);
                } catch (NumberFormatException e) {
                    taskLogger.warning("Invalid port in workerIp: " + workerIp);
                }
            }
            
            // Extract custom script from build request if present
            String customShellScript = request.optString("customShellScript", null);
            // The same script as exact bytes (validated by the Builder; never sent with customShellScript)
            String customShellScriptBase64 = request.optString("customShellScriptBase64", "").trim();
            boolean hasCustomShellScript = (customShellScript != null && !customShellScript.isEmpty())
                || !customShellScriptBase64.isEmpty();
            String customScriptTestPath = request.optString("customScriptTestPath", null);
            String shellTcBranch = request.optString("shellTcBranch", null);
            // This build's testcase commit (builds of one request may take different ones)
            String buildTcCommit = TcSelection.commitFor(tcSelection, commit);
            String shellTcCommit = buildTcCommit != null && !"sql".equals(request.optString("testType", "shell")) ? buildTcCommit : request.optString("shellTcCommit", null);
            JSONArray customAttachments = null;
            if (request.has("customAttachments")) {
                try {
                    customAttachments = request.getJSONArray("customAttachments");
                } catch (Exception ignore) {
                    customAttachments = null;
                }
            }

            // Prepare test request
            String testDir, testScript, testName;
            boolean sqlTest = "sql".equals(request.optString("testType", "shell"));

            // A full-suite shard ("sqlbatch:03of10"): its directories run as one CTP SQL run
            SqlFullSuite.Shard batchShard = null;
            if (sqlTest && testPath.startsWith(SqlFullSuite.BATCH_TEST_PREFIX)) {
                batchShard = batchShards.get(testPath.substring(SqlFullSuite.BATCH_TEST_PREFIX.length()));
                if (batchShard == null) {
                    throw new IllegalStateException("No full-suite shard " + testPath);
                }
            }

            // Check if this is a custom script placeholder
            if (batchShard != null) {
                testName = "sql_batch_" + batchShard.label();
                testDir = "";
                testScript = "";
            } else if (sqlTest) {
                if (testPath.equals("custom_script_test")) {
                    // Ad-hoc SQL case (custom SQL mode): the tester materializes the
                    // provided script/answer into a synthetic cases/answers structure.
                    testName = "custom_sql_case";
                    testDir = "";
                    testScript = "custom_sql_case.sql";
                } else {
                    // SQL mode - testPath is sql/**/cases/<name>.sql inside the SQL testcases repo
                    testDir = config.getSqlTcDir() + "/" +
                             testPath.substring(0, testPath.lastIndexOf("/"));
                    testScript = testPath.substring(testPath.lastIndexOf("/") + 1);
                    // Case basenames (e.g. "1014.sql") repeat across suites, so derive a
                    // unique test name from the full relative path (drop sql/ prefix,
                    // /cases/ component and .sql suffix; '/' → '.').
                    testName = buildSqlTestName(testPath);
                }
            } else if (testPath.equals("custom_script_test")) {
                // Custom script without test path - use temporary directory
                String reqId = RequestContext.getRequestId();
                if (reqId == null || reqId.trim().isEmpty()) {
                    reqId = request.optString("requestId", "unknown");
                }
                String safeReqId = reqId.replaceAll("[^a-zA-Z0-9_.-]", "_");
                testName = "custom_script_" + System.currentTimeMillis();
                String safeTestName = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
                testDir = "/tmp/custom_test_execution/" + safeReqId + "/" + safeTestName;
                testScript = "custom_script.sh";
            } else if (hasCustomShellScript && customScriptTestPath != null && !customScriptTestPath.isEmpty()) {
                // Custom script with test path provided - use that for environment setup
                testDir = config.getShellTcDir() + "/" +
                         customScriptTestPath.substring(0, customScriptTestPath.lastIndexOf("/"));
                testScript = customScriptTestPath.substring(customScriptTestPath.lastIndexOf("/") + 1);
                testName = buildShellTestName(customScriptTestPath, duplicateShellBasenames);
            } else {
                // Standard mode - extract from testPath
                testDir = config.getShellTcDir() + "/" +
                         testPath.substring(0, testPath.lastIndexOf("/"));
                testScript = testPath.substring(testPath.lastIndexOf("/") + 1);
                testName = buildShellTestName(testPath, duplicateShellBasenames);
            }
            
            // Determine if this is a local or remote tester
            String buildPackageRef;
            boolean consumerWorker = CONSUMER_WORKER.equals(workerIp);
            if (buildPackage.startsWith("http://") || buildPackage.startsWith("https://")) {
                // An official build: every tester downloads it from the build store
                buildPackageRef = buildPackage;
                taskLogger.info("Sending package URL to tester " + workerIp + ": " + buildPackageRef);
            } else if (consumerWorker) {
                // QA consumer VM: download from this Builder at the address the VMs reach it on
                File packageFile = new File(buildPackage);
                buildPackageRef = ConsumerPool.get().getBuilderUrl() + "/download/build/"
                    + packageFile.getParentFile().getName() + "/" + packageFile.getName();
                taskLogger.info("Package URL for QA consumer VMs: " + buildPackageRef);
            } else if (isLocalTester(host, port)) {
                // Local tester - use direct file path (tester will skip if Docker image is cached)
                buildPackageRef = buildPackage;
                taskLogger.info("Sending package reference to local tester " + workerIp + ": " + buildPackage);
            } else {
                // Remote tester - provide HTTP URL for download (tester will skip if Docker image is cached)
                File packageFile = new File(buildPackage);
                String builderHost = InetAddress.getLocalHost().getHostAddress();
                // Name the build directory: the file name (cubrid_<sha7>.tar.gz) is the same for
                // every build of a commit, e.g. release and debug.
                buildPackageRef = String.format("http://%s:%d/download/build/%s/%s",
                    builderHost, config.getListenPort(), packageFile.getParentFile().getName(), packageFile.getName());
                taskLogger.info("Sending package URL to remote tester " + workerIp + ": " + buildPackageRef);
            }
            
            // Resolve run parameters with normalized request values (guaranteed valid by Builder validation)
            String runModeOverride = request.getString("runMode");
            int minRunsOverride = request.getInt("minRuns");
            int maxRunsOverride = request.getInt("maxRuns");
            Long timeBudgetOverride = request.has("timeBudgetMs") ? request.getLong("timeBudgetMs") : null;

            JSONObject testRequest = new JSONObject()
                .put("buildPackage", buildPackageRef)
                .put("testPath", testPath)
                .put("testDir", testDir)
                .put("testScript", testScript)
                .put("testName", testName)
                .put("testKey", testPath)  // Add testKey for test tracking
                .put("commit", commit)  // Add full commit hash
                .put("commitShort", commit.substring(0, Math.min(commit.length(), 7)))  // Add short commit
                .put("baseline", baselineToken)  // Add baseline key for Docker image differentiation
                .put("baselineShort", baselineToken.substring(0, Math.min(baselineToken.length(), 7)))  // Add short baseline
                .put("expectedBuildVersion", shortSha(commit))
                .put("buildType", buildType != null ? buildType : "release")  // Add build type for container naming
                .put("keepAlive", false)
                .put("shellStorage", request.optString("shellStorage", "disk"))
                .put("runMode", runModeOverride)
                .put("minRuns", minRunsOverride)
                .put("maxRuns", maxRunsOverride);
            // The tester reads this from each test it is sent, not from the user's request
            if (request.has("attemptParallelism")) {
                testRequest.put("attemptParallelism", request.optInt("attemptParallelism", 1));
            }

            // Optional time budget
            if (timeBudgetOverride != null) {
                testRequest.put("timeBudgetMs", timeBudgetOverride);
            }

            // Add predicted demands if available (smart scheduling)
            // Also send a memory estimate above the tester's 512MB default when it comes from the
            // test's profile rather than a confident prediction (confidence 0 makes the tester
            // add its full safety margin).
            if (testInstance != null && (testInstance.getConfidence() > 0.0 || testInstance.getPredictedMemMb() > 512.0)) {
                JSONObject predicted = new JSONObject()
                    .put("durationMs", testInstance.getPredictedDurationMs())
                    .put("cpuPct", testInstance.getPredictedCpuPct())
                    .put("memMb", testInstance.getPredictedMemMb())
                    .put("ioMbPerSec", testInstance.getPredictedIoMbPerSec())
                    .put("ioReadBytesPerSec", (long) (testInstance.getPredictedIoReadMbPerSec() * 1024 * 1024))
                    .put("ioWriteBytesPerSec", (long) (testInstance.getPredictedIoWriteMbPerSec() * 1024 * 1024))
                    .put("iops", testInstance.getPredictedIops())
                    .put("netMbPerSec", testInstance.getPredictedNetMbPerSec())
                    .put("confidence", testInstance.getConfidence());
                testRequest.put("predicted", predicted);
                taskLogger.fine(String.format("Sending test with predictions: CPU=%.1f%%, mem=%.0fMB, IO_R=%.1fMB/s, IO_W=%.1fMB/s, conf=%.2f",
                    testInstance.getPredictedCpuPct(), testInstance.getPredictedMemMb(),
                    testInstance.getPredictedIoReadMbPerSec(), testInstance.getPredictedIoWriteMbPerSec(),
                    testInstance.getConfidence()));
            }

            // Add request ID if available
            String requestId = RequestContext.getRequestId();
            if (requestId != null) {
                testRequest.put("requestId", requestId);
            }
            String safeRequestId = requestId != null ? requestId.replaceAll("[^a-zA-Z0-9_.-]", "_") : "unknown";
            String safeCommit = (commit != null && !commit.trim().isEmpty())
                ? commit.substring(0, Math.min(commit.length(), 7)).replaceAll("[^a-zA-Z0-9_.-]", "_")
                : "unknown";
            String safeTestNameForContainer = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
            String safeBuildType = (buildType != null && !buildType.trim().isEmpty()) ? buildType : "debug";
            long uniqueSeq = containerSequence.incrementAndGet();
            String containerName = "tester_" + safeBuildType + "_" + safeRequestId + "_" + safeCommit + "_" + safeTestNameForContainer + "_" + uniqueSeq + "_" + System.currentTimeMillis();
            testRequest.put("containerName", containerName);

            // Add custom shell script if provided
            if (!customShellScriptBase64.isEmpty()) {
                testRequest.put("customShellScriptBase64", customShellScriptBase64);
            } else if (customShellScript != null && !customShellScript.isEmpty()) {
                testRequest.put("customShellScript", customShellScript);
            }
            // Add custom attachments (base64 payloads) if provided
            if (customAttachments != null && customAttachments.length() > 0) {
                testRequest.put("customAttachments", customAttachments);
            }
            if (shellTcBranch != null && !shellTcBranch.trim().isEmpty()) {
                testRequest.put("shellTcBranch", shellTcBranch);
            }
            if (shellTcCommit != null && !shellTcCommit.trim().isEmpty()) {
                testRequest.put("shellTcCommit", shellTcCommit);
            }
            testRequest.put("testType", sqlTest ? "sql" : "shell");
            // The CTP the case runs with: SQL cases, and shell cases in Docker (shell_ctp_from_repo)
            String ctpBase = request.optString("ctpSqlBaseSha", null);
            if (ctpBase != null && !ctpBase.trim().isEmpty()) {
                testRequest.put("ctpSqlBaseSha", ctpBase);
            }
            if (sqlTest) {
                String sqlTcBranch = request.optString("sqlTcBranch", null);
                String sqlTcCommit = buildTcCommit != null ? buildTcCommit : request.optString("sqlTcCommit", null);
                if (sqlTcBranch != null && !sqlTcBranch.trim().isEmpty()) {
                    testRequest.put("sqlTcBranch", sqlTcBranch);
                }
                if (sqlTcCommit != null && !sqlTcCommit.trim().isEmpty()) {
                    testRequest.put("sqlTcCommit", sqlTcCommit);
                }
                // Ad-hoc SQL case (custom SQL mode)
                String customSqlScript = request.optString("customSqlScript", null);
                if (customSqlScript != null && !customSqlScript.isEmpty()) {
                    testRequest.put("customSqlScript", customSqlScript);
                    testRequest.put("customSqlAnswer", request.optString("customSqlAnswer", ""));
                }
            }

            if (sqlTest && batchShard == null && batchRerunCases.contains(commit + "|" + testPath)) {
                // Its shard's run was the first: sql_batch_rerun_runs more, alone, in fresh containers
                int runs = config.getSqlBatchRerunRuns();
                testRequest.put("runMode", runs == 1 ? "fixed-runs" : "until-pass").put("minRuns", 1).put("maxRuns", runs)
                    .put("sqlFreshContainer", true);
                testRequest.remove("timeBudgetMs");
            }

            // Persist test request for diagnostics
            try {
                if (requestId != null && config.isRequestGroupingEnabled()) {
                    String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                    String safeTest = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
                    String safeCommitForFile = commit.substring(0, Math.min(commit.length(), 7));
                    java.nio.file.Path reqFile = Paths.get(testsDir, String.format("test_%s_%s.json", safeCommitForFile, safeTest));
                    java.nio.file.Files.write(reqFile, testRequest.toString(2).getBytes("UTF-8"));
                }
            } catch (Exception ignore) { }

            if (regression != null) {
                JSONObject options = regression.options.forTester(testPath);
                if (config.isRegressionFleet() && testInstance != null) options.put(RegressionOptions.START_WITHIN, REGRESSION_START_WITHIN_MS);
                testRequest.put(RegressionOptions.FIELD, options);
                testRequest.put(AnswerBeat.FIELD, config.getRegressionBeatSeconds());
            }

            checkCancelled("before_test_request_send");
            // Read timeout must cover the FULL /test request duration.
            // With retry modes (until-pass/until-fail) the tester may run up to max_runs attempts,
            // so a per-attempt timeout must be expanded to a worst-case total.
            //
            // Note: getTestReadTimeoutMinutes() is used by tester-side executors as a per-attempt wall clock
            // cap (e.g., Docker process wait), so for the Builder -> Tester HTTP call we multiply by max_runs.
            // The tester runs up to the request's maxRuns (validated without an upper bound), not
            // builder.conf's max_runs; one extra attempt's worth covers admission queueing and
            // package download/install before the first attempt.
            int perAttemptTimeoutMin = config.getTestReadTimeoutMinutes();
            int maxRuns = Math.max(1, Math.max(maxRunsOverride, config.getMaxRuns()));
            long readTimeoutMsLong = (long) perAttemptTimeoutMin * 60_000L * (long) (maxRuns + 1);
            if (batchShard != null) {
                // One CTP run over the shard, after the package and image (and a wait for a slot)
                testRequest.put("sqlBatch", new JSONObject()
                    .put("shard", batchShard.label())
                    .put("of", batchShard.of)
                    .put("dirs", new JSONArray(batchShard.dirs))
                    .put("cases", batchShard.cases.size())
                    .put("timeoutMinutes", config.getSqlBatchTimeoutMinutes())
                    .put("memoryLimitMb", config.getSqlBatchShardMemMb()));
                testRequest.put("runMode", "fixed-runs").put("minRuns", 1).put("maxRuns", 1);
                testRequest.remove("timeBudgetMs");
                if (!consumerWorker) {
                    // as the shard count asked the testers (SqlShardCount.shardDemand)
                    SqlShardCount.ShardDemand sd = sqlShardDemand != null ? sqlShardDemand
                        : SqlShardCount.shardDemand(-1, config.getSqlBatchShardMemMb(), false);
                    JSONObject predicted = new JSONObject()
                        .put("memMb", sd.memMb)
                        .put("cpuPct", sd.cpuPct)
                        .put("confidence", sd.confidence);
                    if (batchShard.predictedMs > 0) {
                        // the tester's queue takes the longest waiting test first
                        predicted.put("durationMs", batchShard.predictedMs);
                    }
                    testRequest.put("predicted", predicted);
                }
                readTimeoutMsLong = (config.getSqlBatchTimeoutMinutes() + 60L) * 60_000L;
            }
            if (regression != null) {
                readTimeoutMsLong = Math.max(readTimeoutMsLong, regression.options.readTimeoutMs());
            }
            int readTimeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, readTimeoutMsLong));

            int httpStatus;
            String contentType;
            byte[] responseBody;
            if (consumerWorker) {
                // A runner on a QA consumer VM runs the case and relays the VM tester's response,
                // with the attempt logs attached as multipart files.
                taskLogger.info("Queueing test '" + testName + "' (commit " + commit.substring(0, Math.min(7, commit.length()))
                    + ") for a QA consumer VM");
                ConsumerPool.Relay relay = ConsumerPool.get().run(requestId != null ? requestId : taskId, testRequest,
                    readTimeoutMsLong, this::isCancelRequested, taskLogger);
                httpStatus = relay.status;
                contentType = relay.contentType;
                responseBody = relay.body;
            } else {
                // Send HTTP request to tester
                URL url = new URL("http://" + host + ":" + port + "/test");
                taskLogger.info("Sending test '" + testName + "' (commit " + commit.substring(0, Math.min(7, commit.length())) + ") to tester " + host + ":" + port);
                // A connection that cannot even be opened means the test never reached the tester:
                // it is restarting (a deploy) or briefly down. Wait for it rather than report every
                // test sent meanwhile as an error (a restart once cost a request 29 of them).
                byte[] requestBody = testRequest.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                long connectRetryMs = regression == null ? TESTER_CONNECT_RETRY_MS
                    : Math.min(TESTER_CONNECT_RETRY_MS, TimeUnit.SECONDS.toMillis(config.getRegressionTesterLostSeconds()));
                long connectDeadline = System.currentTimeMillis() + connectRetryMs;
                while (true) {
                    conn = (HttpURLConnection) url.openConnection();
                    inflightConnections.add(conn);
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(readTimeoutMs);
                    if (regression != null) {
                        // Java sends a POST a second time by itself when the connection breaks before the
                        // answer: the tester would run the case twice. Not in this mode; the runner repeats it.
                        conn.setFixedLengthStreamingMode(requestBody.length);
                    }
                    try {
                        conn.connect();
                        break;
                    } catch (java.net.ConnectException | java.net.SocketTimeoutException notConnected) {
                        inflightConnections.remove(conn);
                        conn.disconnect();
                        if (isCancelRequested()) {
                            throw new CancelledException("cancelled");
                        }
                        if (System.currentTimeMillis() + TESTER_CONNECT_RETRY_INTERVAL_MS > connectDeadline) {
                            throw notConnected;
                        }
                        taskLogger.warning("Tester " + host + ":" + port + " is not accepting connections ("
                            + notConnected.getMessage() + "); retrying '" + testName + "' in "
                            + TESTER_CONNECT_RETRY_INTERVAL_MS / 1000 + "s");
                        Thread.sleep(TESTER_CONNECT_RETRY_INTERVAL_MS);
                    }
                }

                if (testerWatch != null) {
                    HttpURLConnection sentOn = conn;
                    watched = testerWatch.sent(host + ":" + port, () -> TesterWatch.close(sentOn));
                }
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(requestBody);
                }

                httpStatus = conn.getResponseCode();
                // While the case runs, a tester may send blanks: signs of life, not the answer yet (AnswerBeat)
                int beatSeconds = conn.getHeaderFieldInt(AnswerBeat.HEADER, 0);
                responded = beatSeconds <= 0;
                if (beatSeconds > 0 && watched != null) watched.beats(beatSeconds * 1000L);
                contentType = conn.getHeaderField("Content-Type");
                ByteArrayOutputStream bodyBuffer = new ByteArrayOutputStream();
                try (InputStream is = (httpStatus >= 200 && httpStatus < 300) ? conn.getInputStream() : conn.getErrorStream()) {
                    if (is != null) {
                        byte[] buffer = new byte[8192];
                        int bytesRead;
                        while ((bytesRead = is.read(buffer)) != -1) {
                            if (!responded) {
                                if (watched != null) watched.heard();
                                int blanks = 0;
                                while (blanks < bytesRead && buffer[blanks] == ' ') blanks++;
                                if (blanks == bytesRead) continue;
                                responded = true;
                                bodyBuffer.write(buffer, blanks, bytesRead - blanks);
                                continue;
                            }
                            if (watched != null) watched.heard();
                            bodyBuffer.write(buffer, 0, bytesRead);
                        }
                    }
                }
                responseBody = bodyBuffer.toByteArray();
            }
            // Read response - check if it's multipart or JSON
            taskLogger.info("Tester response HTTP " + httpStatus + " for '" + testName + "' on " + workerIp + " (Content-Type: " + contentType + ")");

            JSONObject responseJson = null;
            Map<String, byte[]> logFiles = new HashMap<>();
            
            if (contentType != null && contentType.startsWith("multipart/form-data")) {
                // Parse multipart response
                String boundary = null;
                String[] parts = contentType.split(";");
                for (String part : parts) {
                    part = part.trim();
                    if (part.startsWith("boundary=")) {
                        boundary = part.substring(9);
                        if (boundary.startsWith("\"") && boundary.endsWith("\"")) {
                            boundary = boundary.substring(1, boundary.length() - 1);
                        }
                        break;
                    }
                }
                
                if (boundary != null) {
                    // Parse multipart data
                    MultipartHelper.MultipartRequest multipartData = parseMultipartResponse(responseBody, boundary);
                    
                    // Extract JSON response (fields are parsed as ISO-8859-1 bytes; the JSON is UTF-8)
                    String jsonResponse = multipartData.getField("response");
                    if (jsonResponse != null) {
                        responseJson = new JSONObject(new String(jsonResponse.getBytes("ISO-8859-1"), java.nio.charset.StandardCharsets.UTF_8));
                    }
                    
                    // Extract log files. The names become paths under the request's tests/
                    // directory, so a name with a directory part is refused.
                    for (Map.Entry<String, MultipartHelper.MultipartRequest.FileData> entry : multipartData.getFiles().entrySet()) {
                        MultipartHelper.MultipartRequest.FileData fileData = entry.getValue();
                        String name = fileData.fileName;
                        if (!isSafeLogFileName(name)) {
                            taskLogger.warning("Ignoring multipart log file with an unsafe name: " + name);
                            continue;
                        }
                        logFiles.put(name, fileData.content);
                    }
                    
                    taskLogger.info("Received multipart response with " + logFiles.size() + " log files");
                }
            } else {
                // Parse regular JSON response (backward compatibility)
                String response = new String(responseBody, java.nio.charset.StandardCharsets.UTF_8);
                
                // Log tester response payload for visibility
                try {
                    String payload = response.length() == 0 ? "{}" : response.toString();
                    if (regression != null && payload.length() > 2000) {
                        // the case's console is in it, and the journal has it
                        payload = payload.substring(0, 2000) + "... (" + payload.length() + " characters)";
                    }
                    taskLogger.info("Tester response payload for '" + testName + "' on " + host + ":" + port + ": " + payload);
                } catch (Exception ignore) { }
                
                try {
                    responseJson = new JSONObject(response.length() == 0 ? "{}" : response.toString());
                } catch (Exception parseEx) {
                    responseJson = new JSONObject().put("status", httpStatus >= 200 && httpStatus < 300 ? "unknown" : "execution_error")
                                                  .put("message", "Tester returned HTTP " + httpStatus);
                }
                httpStatus = responseJson.optInt(AnswerBeat.STATUS, httpStatus);
            }
            // If tester returned non-2xx, mark as execution_error unless a status is provided
            if (httpStatus < 200 || httpStatus >= 300) {
                String status = responseJson.optString("status", "execution_error");
                String message = responseJson.optString("message", "Tester HTTP status: " + httpStatus);
                return new JSONObject()
                    .put("commit", commit)
                    .put("test", testPath)
                    .put("status", status)
                    .putOpt(RegressionOptions.NO_ROOM, responseJson.opt(RegressionOptions.NO_ROOM))
                    .put("message", message);
            }
            
            // Normal success path
            JSONObject result = new JSONObject()
                .put("commit", commit)
                .put("test", testPath)
                .put("testType", sqlTest ? "sql" : "shell")
                .put("status", responseJson.optString("status", "unknown"))
                .put("message", responseJson.optString("message", ""));

            if (regression != null && responseJson.has(RegressionOptions.FIELD)) {
                JSONObject used = responseJson.optJSONObject("executionMetrics");
                result.put(RegressionOptions.FIELD, responseJson.getJSONObject(RegressionOptions.FIELD).putOpt("used", used == null ? null
                    : new JSONObject().put("ms", used.optLong("duration_ms")).put("cpuPct", Math.round(used.optDouble("cpu_pct_mean", -1)))
                        .put("meanMb", Math.round(used.optDouble("mem_mb_mean", -1))).put("peakMb", Math.round(used.optDouble("mem_mb_peak", -1)))
                        .put("readMb", Math.round(used.optDouble("bytes_read_mb", -1))).put("writeMb", Math.round(used.optDouble("bytes_write_mb", -1)))));
            }
            if (responseJson.has("storageRuns")) {
                result.put("shellStorage", request.optString("shellStorage", "disk"));
                result.put("storageRuns", responseJson.getJSONArray("storageRuns"));
            }
            // Copy flaky and attempts information if present
            if (responseJson.has("flaky")) {
                result.put("flaky", responseJson.getBoolean("flaky"));
            }
            // A pass without an OK line in the .result, as CTP counts it: shown as PASS*
            if (responseJson.optBoolean("passWithoutOk") && "pass".equals(result.getString("status"))) {
                result.put("passWithoutOk", true);
            }
            if (responseJson.has("attempts")) {
                result.put("attempts", responseJson.getInt("attempts"));
            }
            if (batchShard != null && responseJson.has("memMbPeak")) {
                result.put("memMbPeak", responseJson.optLong("memMbPeak"));
            }
            // shell_evict_mem_avail_floor_mb on the tester: runs stopped under memory pressure and run again
            if (responseJson.has("memoryEvictions")) {
                result.put("memoryEvictions", responseJson.optInt("memoryEvictions"));
                if (responseJson.has("memoryEvictionLog")) {
                    result.put("memoryEvictionLog", responseJson.getJSONArray("memoryEvictionLog"));
                }
            }

            // Save log files received via multipart
            if (!logFiles.isEmpty()) {
                try {
                    if (requestId != null && config.isRequestGroupingEnabled()) {
                        String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                        
                        taskLogger.info("Saving " + logFiles.size() + " log files from multipart response");
                        
                        Path lastLogPath = null;
                        for (Map.Entry<String, byte[]> entry : logFiles.entrySet()) {
                            String fileName = entry.getKey();
                            byte[] content = entry.getValue();
                            
                            Path logFile = Paths.get(testsDir, fileName);
                            Files.write(logFile, content);
                            lastLogPath = logFile;
                            
                            taskLogger.info("Saved log file: " + logFile.toString() + " (" + content.length + " bytes)");
                        }
                        
                        // logPath: the final attempt's run log (the map's last entry is arbitrary)
                        String finalLog = finalAttemptLogName(responseJson.optJSONArray("attemptLogMetadata"));
                        if (finalLog != null && logFiles.containsKey(finalLog)) {
                            result.put("logPath", Paths.get(testsDir, finalLog).toString());
                        } else if (lastLogPath != null) {
                            result.put("logPath", lastLogPath.toString());
                        }
                    }
                } catch (Exception e) {
                    taskLogger.warning("Failed to save multipart log files: " + e.getMessage());
                }
                // Preserve attempt/artifact metadata for report generation (files already saved above)
                if (responseJson.has("attemptLogMetadata")) {
                    try {
                        result.put("attemptLogMetadata", responseJson.getJSONArray("attemptLogMetadata"));
                    } catch (Exception ignore) { }
                }
                // A full-suite shard's verdicts, one line a case
                if (batchShard != null) {
                    for (Map.Entry<String, byte[]> entry : logFiles.entrySet()) {
                        if (entry.getKey().endsWith(SqlBatch.VERDICTS_SUFFIX)) {
                            result.put("batchVerdicts", new String(entry.getValue(), java.nio.charset.StandardCharsets.UTF_8));
                        }
                    }
                }
            }
            // A consumer VM sends its logs with the result; there is no host to fetch them from
            else if (responseJson.has("attemptLogMetadata") && consumerWorker) {
                taskLogger.warning("Consumer VM sent no log files for '" + testName + "'");
                try {
                    result.put("attemptLogMetadata", responseJson.getJSONArray("attemptLogMetadata"));
                } catch (Exception ignore) { }
            }
            // Handle attempt log metadata from JSON response - fetch actual log content from remote tester or copy from local filesystem
            else if (responseJson.has("attemptLogMetadata")) {
                try {
                    JSONArray metadata = responseJson.getJSONArray("attemptLogMetadata");
                    boolean isLocal = isLocalTester(host, port);
                    
                    if (isLocal) {
                        taskLogger.info("Received metadata for " + metadata.length() + " attempt logs - copying from local filesystem");
                    } else {
                        taskLogger.info("Received metadata for " + metadata.length() + " attempt logs - fetching content from remote tester");
                    }
                    
                    if (requestId != null && config.isRequestGroupingEnabled()) {
                        String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                        
                        for (int i = 0; i < metadata.length(); i++) {
                            JSONObject attemptMeta = metadata.getJSONObject(i);
                            String logFileName = attemptMeta.getString("logFileName");
                            if (!isSafeLogFileName(logFileName)) {
                                taskLogger.warning("Ignoring attempt log with an unsafe name: " + logFileName);
                                continue;
                            }
                            int attemptNum = attemptMeta.getInt("attempt");
                            String status = attemptMeta.optString("status", "unknown");
                            
                            // Add small delay between remote log fetches to avoid overwhelming the remote tester
                            if (!isLocal && i > 0) {
                                try {
                                    Thread.sleep(500); // 500ms delay between remote log fetches
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            
                            try {
                                if (isLocal) {
                                    // Local tester - copy log file directly from filesystem
                                    Path sourceLogFile = findLocalLogFile(requestId, logFileName);
                                    if (sourceLogFile != null && Files.exists(sourceLogFile)) {
                                        Path destLogFile = Paths.get(testsDir, logFileName);
                                        if (!sourceLogFile.equals(destLogFile)) {
                                            byte[] logContent = Files.readAllBytes(sourceLogFile);
                                            Files.write(destLogFile, logContent);
                                            taskLogger.info("Copied attempt " + attemptNum + " log (" + status + ") from " + sourceLogFile.toString() + " to: " + destLogFile.toString());
                                        } else {
                                            taskLogger.info("Log file already in correct location for attempt " + attemptNum + " (" + status + "): " + destLogFile.toString());
                                        }
                                    } else {
                                        // The local tester may keep its request logs elsewhere (another
                                        // log root); its /log endpoint still knows where they are.
                                        String logContent = fetchLogContentFromRemoteTester(host, port, logFileName);
                                        if (logContent != null && !logContent.isEmpty()) {
                                            Path destLogFile = Paths.get(testsDir, logFileName);
                                            Files.write(destLogFile, logContent.getBytes("UTF-8"));
                                            taskLogger.info("Local log file not found; fetched attempt " + attemptNum + " log (" + status + ") from the tester to: " + destLogFile);
                                        } else {
                                            taskLogger.warning("Local log file not found for: " + logFileName);
                                        }
                                    }
                                } else {
                                    // Remote tester - fetch log content via HTTP with retry
                                    String logContent = null;
                                    int maxRetries = 3;
                                    for (int retry = 0; retry < maxRetries; retry++) {
                                        try {
                                            logContent = fetchLogContentFromRemoteTester(host, port, logFileName);
                                            if (logContent != null && !logContent.isEmpty()) {
                                                break; // Success, exit retry loop
                                            }
                                            if (retry < maxRetries - 1) {
                                                taskLogger.info("Retrying log fetch for " + logFileName + " (attempt " + (retry + 2) + "/" + maxRetries + ")");
                                                Thread.sleep(1000 * (retry + 1)); // Exponential backoff: 1s, 2s, 3s
                                            }
                                        } catch (Exception fetchEx) {
                                            if (retry == maxRetries - 1) {
                                                throw fetchEx; // Re-throw on final attempt
                                            }
                                            taskLogger.warning("Log fetch attempt " + (retry + 1) + " failed for " + logFileName + ": " + fetchEx.getMessage());
                                            Thread.sleep(1000 * (retry + 1)); // Exponential backoff
                                        }
                                    }
                                    
                                    if (logContent != null && !logContent.isEmpty()) {
                                        Path logFile = Paths.get(testsDir, logFileName);
                                        Files.write(logFile, logContent.getBytes("UTF-8"));
                                        taskLogger.info("Saved attempt " + attemptNum + " log (" + status + ") to: " + logFile.toString());
                                    } else {
                                        taskLogger.warning("Empty or null log content received for: " + logFileName + " after " + maxRetries + " attempts");
                                    }
                                }
                            } catch (Exception logFetchEx) {
                                taskLogger.warning("Failed to " + (isLocal ? "copy" : "fetch") + " log content for " + logFileName + ": " + logFetchEx.getMessage());
                            }
                        }
                        
                        // Set logPath to the final attempt for backward compatibility
                        String finalLog = finalAttemptLogName(metadata);
                        if (finalLog != null) {
                            result.put("logPath", Paths.get(testsDir, finalLog).toString());
                        }
                    }
                    
                    // Store metadata for report generation
                    result.put("attemptLogMetadata", metadata);
                } catch (Exception e) {
                    taskLogger.warning("Failed to process attempt log metadata: " + e.getMessage());
                }
            }
            // A shard's verdicts that came without the files: a tester on this host writes them straight
            // into the request's tests/ (no multipart), a remote one keeps them for its /log endpoint
            if (batchShard != null && !result.has("batchVerdicts")) {
                JSONArray meta = responseJson.optJSONArray("attemptLogMetadata");
                for (int i = 0; meta != null && i < meta.length(); i++) {
                    JSONObject entry = meta.optJSONObject(i);
                    String name = entry == null ? "" : entry.optString("logFileName", "");
                    if (!name.endsWith(SqlBatch.VERDICTS_SUFFIX) || !name.matches("[A-Za-z0-9_.-]+")) {
                        continue;
                    }
                    try {
                        Path local = requestId != null ? findLocalLogFile(requestId, name) : null;
                        String tsv = local != null && Files.isRegularFile(local)
                            ? new String(Files.readAllBytes(local), java.nio.charset.StandardCharsets.UTF_8)
                            : (consumerWorker ? null : fetchLogContentFromRemoteTester(host, port, name));
                        if (tsv != null) {
                            result.put("batchVerdicts", tsv);
                        }
                    } catch (Exception e) {
                        taskLogger.warning("Could not read the verdicts of " + testName + ": " + e.getMessage());
                    }
                }
                if (!result.has("logPath") && responseJson.has("logPath")) {
                    result.put("logPath", responseJson.optString("logPath"));
                }
            }
            // Handle multiple attempt logs from tester (old JSON-embedded format for backward compatibility)
            if (responseJson.has("allAttemptLogs")) {
                try {
                    if (requestId != null && config.isRequestGroupingEnabled()) {
                        String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                        JSONArray allAttemptLogs = responseJson.getJSONArray("allAttemptLogs");
                        
                        taskLogger.info("Received " + allAttemptLogs.length() + " attempt logs from remote tester");
                        
                        for (int i = 0; i < allAttemptLogs.length(); i++) {
                            JSONObject attemptLog = allAttemptLogs.getJSONObject(i);
                            String logContent = attemptLog.getString("logContent");
                            String logFileName = attemptLog.getString("logFileName");
                            if (!isSafeLogFileName(logFileName)) {
                                taskLogger.warning("Ignoring attempt log with an unsafe name: " + logFileName);
                                continue;
                            }
                            boolean logTruncated = attemptLog.optBoolean("logTruncated", false);
                            int attemptNum = attemptLog.getInt("attempt");
                            
                            Path logFile = Paths.get(testsDir, logFileName);
                            Files.write(logFile, logContent.getBytes("UTF-8"));
                            
                            taskLogger.info("Saved attempt " + attemptNum + " log to: " + logFile.toString() + 
                                           (logTruncated ? " (truncated)" : ""));
                        }
                        
                        // Set logPath to the final attempt for backward compatibility
                        String finalLog = finalAttemptLogName(allAttemptLogs);
                        if (finalLog != null) {
                            result.put("logPath", Paths.get(testsDir, finalLog).toString());
                        }
                    }
                } catch (Exception e) {
                    taskLogger.warning("Failed to save multiple attempt logs: " + e.getMessage());
                }
            }
            // Handle single log content from tester (backward compatibility)
            else if (responseJson.has("logContent")) {
                String logContent = responseJson.getString("logContent");
                String logFileName = responseJson.optString("logFileName", null);
                if (logFileName != null && !isSafeLogFileName(logFileName)) {
                    taskLogger.warning("Ignoring unsafe log file name: " + logFileName);
                    logFileName = null;
                }
                boolean logTruncated = responseJson.optBoolean("logTruncated", false);
                
                // Save log to request directory
                try {
                    if (requestId != null && config.isRequestGroupingEnabled()) {
                        String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                        String safeTestName = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
                        String commitShort = commit.substring(0, Math.min(commit.length(), 7));
                        
                        // Use the filename from Tester if provided, otherwise generate one
                        String fileName = logFileName != null ? logFileName : 
                            String.format("test_%s_%s.log", commitShort, safeTestName);
                        
                        Path logFile = Paths.get(testsDir, fileName);
                        Files.write(logFile, logContent.getBytes("UTF-8"));
                        
                        taskLogger.info("Saved test execution log to: " + logFile.toString() + 
                                       (logTruncated ? " (truncated)" : ""));
                        
                        // Add log path to result for later reference
                        result.put("logPath", logFile.toString());
                    }
                } catch (Exception e) {
                    taskLogger.warning("Failed to save test log: " + e.getMessage());
                }
            }
            
            return result;
                
        } catch (CancelledException e) {
            throw e;
        } catch (Exception e) {
            if (isCancelRequested()) {
                throw new CancelledException("cancelled");
            }
            // Determine if this is a network/communication failure that should trigger circuit breaker
            boolean isNetworkFailure = isNetworkError(e);

            if (isNetworkFailure) {
                // Network failure - mark node as failed for circuit breaker
                String nodeId = workerIp.contains(":") ? workerIp : workerIp + ":8089";
                if (workloadDistributor != null && !CONSUMER_WORKER.equals(workerIp)) {
                    workloadDistributor.markNodeFailed(nodeId, e.getClass().getSimpleName() + ": " + e.getMessage());
                }
                taskLogger.log(Level.SEVERE, "Network failure testing commit " + commit +
                          " with test " + testPath + " on " + workerIp + " (node marked as failed)", e);
            } else {
                // Other failure (test execution error, not network issue)
                taskLogger.log(Level.SEVERE, "Failed to test commit " + commit +
                          " with test " + testPath + " on " + workerIp, e);
            }

            return new JSONObject()
                .put("commit", commit)
                .put("test", testPath)
                .put("status", "error")
                .put("message", watched != null && watched.lost() != null ? watched.lost() : e.getMessage())
                // No response: the tester may still hold the slot (read by the smart-scheduling caller)
                .put(RESPONSE_UNCERTAIN, !responded);
        } finally {
            if (watched != null) {
                watched.close();
            }
            if (conn != null) {
                inflightConnections.remove(conn);
                try {
                    conn.disconnect();
                } catch (Exception ignore) {
                    // ignore
                }
            }
        }
    }

    /**
     * The run log of the final attempt in attemptLogMetadata, or null. Artifacts (entries with an
     * artifactType: answer diff, case source, VM case files) follow the attempt logs, so the last
     * entry was the case source for every SQL result and the report's log link opened the .sql.
     */
    static String finalAttemptLogName(JSONArray metadata) {
        if (metadata == null || metadata.length() == 0) {
            return null;
        }
        String last = null;
        int lastAttempt = Integer.MIN_VALUE;
        for (int i = 0; i < metadata.length(); i++) {
            JSONObject entry = metadata.optJSONObject(i);
            if (entry == null || entry.has("artifactType") || entry.optString("logFileName", "").isEmpty()) {
                continue;
            }
            int attempt = entry.optInt("attempt", 0);
            if (attempt >= lastAttempt) {
                lastAttempt = attempt;
                last = entry.getString("logFileName");
            }
        }
        if (last == null) {
            JSONObject entry = metadata.optJSONObject(metadata.length() - 1);
            last = entry != null ? entry.optString("logFileName", null) : null;
        }
        return last == null || last.isEmpty() ? null : last;
    }

    /**
     * A log name from a tester or consumer response becomes a file under the request's tests/
     * directory: a plain file name only.
     */
    static boolean isSafeLogFileName(String name) {
        return name != null && !name.isEmpty() && name.length() <= 255 && !name.startsWith(".")
            && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }

    /**
     * Determines if an exception indicates a network/communication failure.
     * Used to trigger circuit breaker for unreachable nodes.
     */
    // ------------------------------------------------------------------ concurrent requests

    /** The Builder-wide scheduler: tester slots and fair turns shared with the other requests. */
    private ClusterScheduler clusterScheduler() {
        ClusterScheduler c = cluster;
        if (c == null) {
            c = ClusterScheduler.get(config);
            cluster = c;
        }
        return c;
    }

    /** This request in the slot ledger (its request ID). */
    private String requestKey() {
        String key = requestKey;
        return key != null ? key : request.optString("requestId", taskId);
    }

    /** A worker in the slot ledger: "host:port" as the scheduler polls it (consumer VMs by name). */
    private String slotKey(String worker) {
        if (worker == null || CONSUMER_WORKER.equals(worker) || worker.contains(":")) {
            return worker;
        }
        return worker + ":" + config.getTesterPort();
    }

    /**
     * Takes a slot of worker in the Builder's ledger for one test (legacy and batch dispatch, whose
     * threads are bound to a worker). Null when the request was cancelled, or noWorkLeft became true,
     * while waiting: a thread whose worker is busy must not wait on after the other workers' threads
     * took the last jobs.
     */
    private SlotArbiter.Lease acquireSlot(String worker, boolean heavy, java.util.function.BooleanSupplier noWorkLeft) {
        try {
            return clusterScheduler().arbiter().acquire(requestKey(), slotKey(worker), heavy,
                () -> isCancelRequested() || noWorkLeft.getAsBoolean());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Gives a tester slot back. After a cancel, not before the testers were told to stop the
     * request's tests: the calls to them were cut at once, but the tests run on until the tester
     * kills them, and a slot handed to another request meanwhile puts one test too many there.
     */
    private void releaseSlot(SlotArbiter.Lease lease) {
        if (lease == null) {
            return;
        }
        if (isCancelRequested()) {
            awaitCancelSettled();
        }
        lease.release();
    }

    /** Waits (at most a minute, through interrupts) until the testers were told to stop this request. */
    private void awaitCancelSettled() {
        long deadline = System.currentTimeMillis() + 60_000L;
        boolean interrupted = false;
        while (true) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                break;
            }
            try {
                if (cancelSettled.await(left, TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** A package this request tests: build-directory rotation keeps it until the request ends. */
    private void usePackage(String pkg) {
        if (pkg != null && !pkg.isEmpty()) {
            packagesInUse.add(pkg);
        }
    }

    /**
     * Waits for the Builder's build slot (one compile at a time). Null when the request was
     * cancelled while waiting.
     */
    private BuildGate.Permit acquireBuildSlot(String what) throws InterruptedException {
        BuildGate gate = BuildGate.get();
        String phase = currentPhase;
        if (gate.isBuilding()) {
            currentPhase = "waiting_for_build_slot";
        }
        try {
            return gate.acquire(requestKey() + " " + what, this::isCancelRequested, taskLogger);
        } finally {
            currentPhase = phase;
        }
    }

    /** A package of this commit that appeared while the request waited for the build slot, or null. */
    private String findBuiltMeanwhile(String cacheKey, String commitShort, String buildType, String baseline,
                                      String fullCommit) {
        String cached = buildCache.get(cacheKey);
        if (cached != null && new File(cached).exists() && validateCachedBaseline(cached, fullCommit, baseline)) {
            return cached;
        }
        return findExistingBuildPackageOnDisk(commitShort, buildType, baseline, fullCommit);
    }

    /**
     * Fetches branch of remote into refs/remotes/remote/branch and returns its commit, holding the
     * checkout's lock. FETCH_HEAD is neither read nor written: concurrent requests resolve their
     * testcase branches in the same checkout, and the tester on this host fetches there too, so
     * FETCH_HEAD could name another fetch's commit (a request then ran another branch's cases).
     */
    private String fetchBranchHead(ProcessBuilder pb, File repoRoot, String remote, String branch) throws Exception {
        String ref = "refs/remotes/" + remote + "/" + branch;
        String refspec = "+refs/heads/" + branch + ":" + ref;
        return RepoLocks.with(repoRoot, () -> {
            String failure = null;
            boolean noWriteFetchHead = true;
            for (int attempt = 1; attempt <= 3; attempt++) {
                String[] cmd = noWriteFetchHead
                    ? new String[]{"git", "fetch", "--no-write-fetch-head", remote, refspec}
                    : new String[]{"git", "fetch", remote, refspec};
                String[] out = new String[1];
                int rc = runGit(pb, out, cmd);
                if (rc == 0) {
                    failure = null;
                    break;
                }
                failure = out[0];
                if (noWriteFetchHead && failure.contains("no-write-fetch-head")) {
                    // git older than 2.29
                    noWriteFetchHead = false;
                    attempt--;
                    continue;
                }
                // A ref lock held by another process's fetch (the tester's) is gone in a moment
                Thread.sleep(1000L * attempt);
            }
            if (failure != null) {
                taskLogger.warning("git fetch " + remote + " " + refspec + " failed: " + failure.trim());
                throw new RuntimeException("Failed to fetch " + branch + " from " + remote);
            }
            return executeCommandAndGetOutput(pb, "git", "rev-parse", "--verify", ref + "^{commit}").trim();
        });
    }

    /** Runs a git command; its combined output goes to out[0]. */
    private static int runGit(ProcessBuilder pb, String[] out, String... command) throws IOException, InterruptedException {
        pb.command(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("\n");
            }
        }
        int rc = process.waitFor();
        out[0] = output.toString();
        return rc;
    }

    private boolean isNetworkError(Exception e) {
        if (e == null) return false;

        // Check exception types that indicate network issues
        if (e instanceof java.net.SocketTimeoutException) {
            // Distinguish connect timeouts (node unreachable) from read timeouts (tester busy/slow/long-running).
            // Marking a node failed on read timeout is too aggressive; /test can legitimately run for hours
            // with retry modes or long testcases.
            String msg = e.getMessage();
            if (msg != null && msg.toLowerCase().contains("connect timed out")) {
                return true;
            }
            return false;
        }
        if (e instanceof java.net.ConnectException) return true;
        if (e instanceof java.net.UnknownHostException) return true;
        if (e instanceof java.net.NoRouteToHostException) return true;
        if (e instanceof java.net.SocketException) return true;
        if (e instanceof java.io.IOException) {
            String msg = e.getMessage();
            if (msg != null) {
                msg = msg.toLowerCase();
                // Check for common network error messages
                if (msg.contains("connection refused") ||
                    msg.contains("connection reset") ||
                    msg.contains("network is unreachable") ||
                    msg.contains("connection timed out") ||
                    msg.contains("no route to host") ||
                    msg.contains("connection aborted") ||
                    msg.contains("broken pipe")) {
                    return true;
                }
            }
        }

        // Check cause chain for network errors
        Throwable cause = e.getCause();
        if (cause instanceof Exception) {
            return isNetworkError((Exception) cause);
        }

        return false;
    }
    
    /**
     * A tester is local when it shares this machine's filesystem, so the builder can hand it
     * package paths and read its logs directly. That is the tester on this host's configured
     * tester_port; a tester published on another port of this host (e.g. a VM-mode tester in a
     * container) is remote and gets a download URL like any other node.
     */
    private boolean isLocalTester(String host, int port) {
        return port == config.getTesterPort() && isLocalHost(host);
    }

    /** Variant for "host[:port]" worker strings. */
    private boolean isLocalTester(String worker) {
        String host = worker;
        int port = config.getTesterPort();
        int colon = worker.lastIndexOf(':');
        if (colon > 0) {
            host = worker.substring(0, colon);
            try {
                port = Integer.parseInt(worker.substring(colon + 1));
            } catch (NumberFormatException ignore) { }
        }
        return isLocalTester(host, port);
    }

    private boolean isLocalHost(String ip) {
        if ("localhost".equalsIgnoreCase(ip) || "127.0.0.1".equals(ip)) {
            taskLogger.info("Tester " + ip + " identified as LOCAL (localhost/127.0.0.1)");
            return true;
        }
        
        try {
            String localHost = InetAddress.getLocalHost().getHostAddress();
            boolean isLocal = ip.equals(localHost);
            return isLocal;
        } catch (Exception e) {
            taskLogger.warning("Failed to determine local host address for comparison with " + ip + ": " + e.getMessage());
            return false;
        }
    }
    
    /**
     * Fetches and checks out cubridBranch in cubrid_src_dir, holding that checkout's lock: requests
     * running at once share the checkout, and two fetches or checkouts at once fail on its locks.
     */
    private void setupCubridRepository(String cubridBranch) throws Exception {
        RepoLocks.with(new File(config.getCubridSrcDir()), () -> {
            setupCubridRepositoryLocked(cubridBranch);
            return null;
        });
    }

    private void setupCubridRepositoryLocked(String cubridBranch) throws Exception {
        File srcDir = new File(config.getCubridSrcDir());
        
        if (!srcDir.exists()) {
            taskLogger.info("Cloning CUBRID repository...");
            srcDir.getParentFile().mkdirs();
            ProcessBuilder pb = new ProcessBuilder();
            executeCommand(pb, "git", "clone", 
                          "https://github.com/CUBRID/cubrid.git", 
                          srcDir.getAbsolutePath());
        }
        
        ProcessBuilder pb = new ProcessBuilder();
        pb.directory(srcDir);
        
        // Fetch latest changes (all remotes); also fetch submodules on-demand
        taskLogger.info("Fetching latest changes (all remotes)...");
        try {
            executeCommand(pb, "git", "fetch", "--all", "--prune", "--recurse-submodules=on-demand");
        } catch (Exception e) {
            taskLogger.warning("Fetch --all failed: " + e.getMessage() + ". Falling back to origin only.");
            try { executeCommand(pb, "git", "fetch", "origin"); } catch (Exception ignore) {}
        }
        
        // Checkout the selected CUBRID branch, preferring an up-to-date remote ref.
        boolean checkedOut = false;
        try {
            executeCommand(pb, "git", "checkout", "-B", cubridBranch, "origin/" + cubridBranch);
            checkedOut = true;
            taskLogger.info("Checked out CUBRID branch from origin/" + cubridBranch);
        } catch (Exception originEx) {
            try {
                executeCommand(pb, "git", "checkout", "-B", cubridBranch, "upstream/" + cubridBranch);
                checkedOut = true;
                taskLogger.info("Checked out CUBRID branch from upstream/" + cubridBranch);
            } catch (Exception upstreamEx) {
                try {
                    executeCommand(pb, "git", "checkout", cubridBranch);
                    checkedOut = true;
                    taskLogger.warning("Falling back to existing local branch checkout: " + cubridBranch);
                } catch (Exception localEx) {
                    throw new RuntimeException("Failed to checkout CUBRID branch '" + cubridBranch + "'", localEx);
                }
            }
        }

        if (!checkedOut) {
            throw new RuntimeException("Failed to prepare CUBRID repository for branch '" + cubridBranch + "'");
        }
        executeCommand(pb, "git", "submodule", "update", "--init", "--recursive");
        
        taskLogger.info("CUBRID repository ready on branch: " + cubridBranch);
    }
    
    /**
     * Sends finalize requests to all testers that received tests for a requestId.
     * This signals the testers to flush and close the request journal.
     *
     * @param requestId The request ID to finalize
     * @param testersUsed Set of tester IPs (host:port format) that received tests
     */
    private void sendFinalizeRequests(String requestId, Set<String> testersUsed) {
        taskLogger.info("Sending finalize requests for requestId: " + requestId + " to " + testersUsed.size() + " tester(s)");
        
        for (String testerIp : testersUsed) {
            try {
                // Parse host and port from testerIp (supports "host:port" format)
                String host = testerIp;
                int port = config.getTesterPort();
                
                if (testerIp.contains(":")) {
                    String[] parts = testerIp.split(":");
                    host = parts[0];
                    try {
                        port = Integer.parseInt(parts[1]);
                    } catch (NumberFormatException e) {
                        taskLogger.warning("Invalid port in testerIp: " + testerIp);
                    }
                }
                
                // Send finalize request
                URL url = new URL("http://" + host + ":" + port + "/finalize-request");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(10000); // 10 second timeout for finalize
                
                JSONObject requestBody = new JSONObject()
                    .put("requestId", requestId);
                
                try (OutputStreamWriter writer = new OutputStreamWriter(conn.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8)) {
                    writer.write(requestBody.toString());
                }
                
                int responseCode = conn.getResponseCode();
                if (responseCode == 200) {
                    taskLogger.info("Finalize request sent successfully to " + testerIp + " for requestId: " + requestId);
                } else {
                    taskLogger.warning("Finalize request to " + testerIp + " returned HTTP " + responseCode + " for requestId: " + requestId);
                }
                
            } catch (Exception e) {
                taskLogger.log(Level.WARNING, "Failed to send finalize request to " + testerIp + " for requestId: " + requestId, e);
            }
        }
    }

    private void sendCancelRequests(String requestId, List<String> workerIps, boolean killAll) {
        if (requestId == null || requestId.trim().isEmpty() || workerIps == null || workerIps.isEmpty()) {
            return;
        }
        Set<String> targets = new LinkedHashSet<>(workerIps);
        if (taskLogger != null) {
            taskLogger.info("Sending cancel requests for requestId: " + requestId + " to " + targets.size() + " tester(s)");
        }

        for (String testerIp : targets) {
            try {
                String host = testerIp;
                int port = config.getTesterPort();

                if (testerIp.contains(":")) {
                    String[] parts = testerIp.split(":");
                    host = parts[0];
                    try {
                        port = Integer.parseInt(parts[1]);
                    } catch (NumberFormatException e) {
                        if (taskLogger != null) {
                            taskLogger.warning("Invalid port in testerIp: " + testerIp);
                        }
                    }
                }

                URL url = new URL("http://" + host + ":" + port + "/cancel-request");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(5000);

                JSONObject requestBody = new JSONObject()
                    .put("requestId", requestId)
                    .put("killAll", killAll);

                try (OutputStreamWriter writer = new OutputStreamWriter(conn.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8)) {
                    writer.write(requestBody.toString());
                }

                int responseCode = conn.getResponseCode();
                if (taskLogger != null) {
                    if (responseCode == 200) {
                        taskLogger.info("Cancel request sent successfully to " + testerIp + " for requestId: " + requestId);
                    } else {
                        taskLogger.warning("Cancel request to " + testerIp + " returned HTTP " + responseCode + " for requestId: " + requestId);
                    }
                }
            } catch (Exception e) {
                if (taskLogger != null) {
                    taskLogger.log(Level.WARNING, "Failed to send cancel request to " + testerIp + " for requestId: " + requestId, e);
                }
            }
        }
    }
    
    private void sendCallback(String callbackUrl, long durationMs) {
        try {
            // Include original requestId so the report server saves under the correct request directory
            String requestIdForCallback = RequestContext.getRequestId();
            if (requestIdForCallback == null || requestIdForCallback.trim().isEmpty()) {
                requestIdForCallback = request.optString("requestId", taskId);
            }

            // Format execution time in user-friendly format
            long durationSeconds = durationMs / 1000;
            String executionTime;
            if (durationSeconds < 60) {
                executionTime = durationSeconds + "s";
            } else if (durationSeconds < 3600) {
                long minutes = durationSeconds / 60;
                long seconds = durationSeconds % 60;
                executionTime = minutes + "m " + seconds + "s";
            } else {
                long hours = durationSeconds / 3600;
                long minutes = (durationSeconds % 3600) / 60;
                executionTime = hours + "h " + minutes + "m";
            }

            JSONObject response = new JSONObject()
                .put("requestId", requestIdForCallback)
                .put("taskId", taskId)
                .put("results", new JSONArray(results))
                .put("baselineCommit", this.baselineCommit)
                .put("commitBuildMode", this.commitBuildMode)
                .put("buildOnly", request.optBoolean("buildOnly", false))
                .put("testType", request.optString("testType", "shell"))
                .put("executionTime", executionTime)
                .put("timestamp", System.currentTimeMillis());

            if (this.tcSelection != null) {
                response.put(TcSelection.REQUEST_RESULT, this.tcSelection);
            }
            if (this.ctpProvenance != null) {
                response.put("ctpProvenance", this.ctpProvenance);
            }
            if (buildSources.length() > 0) {
                response.put("buildSources", buildSources);
            }
            if (officialVersions != null) {
                // Reports read 'commits' from request.json, which an official-build request has none of
                response.put("buildSource", "official");
                response.put("buildVersions", buildVersions);
                response.put("commits", new JSONArray(commitOrder));
            }
            if (request.optBoolean(SqlFullSuite.REQUEST_FIELD, false)) {
                response.put(SqlFullSuite.REQUEST_FIELD, true);
                if (sqlBatchSummary != null) {
                    response.put("sqlBatch", sqlBatchSummary);
                }
            }

            if (commitOrder != null && !commitOrder.isEmpty()) {
                response.put("commitOrder", new JSONArray(commitOrder));
            }
            if (commitTimestamps != null && !commitTimestamps.isEmpty()) {
                JSONObject timestamps = new JSONObject();
                for (Map.Entry<String, Long> entry : commitTimestamps.entrySet()) {
                    timestamps.put(entry.getKey(), entry.getValue());
                }
                response.put("commitTimestamps", timestamps);
            }
            // Run settings, so a report generated from the callback alone (the Builder's own
            // /callback, which has no request.json) shows them instead of defaults
            for (String key : new String[] {"buildType", "runMode", "minRuns", "maxRuns", "timeBudgetMs", "workerIps"}) {
                if (request.has(key)) {
                    response.put(key, request.get(key));
                }
            }

            postCallback(callbackUrl, response, "results");
        } catch (Exception e) {
            taskLogger.log(Level.SEVERE, "Failed to send callback", e);
        }
    }

    /**
     * Posts a callback payload. The payload is first saved as callback.json in the request's log
     * directory, so a run's results survive a report server that is down or rejects them. Transient
     * failures (connection errors, timeouts, 408/429/5xx) are retried with backoff; every attempt
     * has connect and read timeouts, so a stalled report server cannot hold the build slot.
     */
    private void postCallback(String callbackUrl, JSONObject payload, String what) throws InterruptedException {
        byte[] body = payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String requestId = payload.optString("requestId", taskId);
        try {
            if (RequestIds.isValid(requestId)) {
                Path saved = RequestLogManager.getInstance().getRequestLogDirectory(requestId).resolve("callback.json");
                Files.createDirectories(saved.getParent());
                Files.write(saved, body);
                taskLogger.info("Saved " + what + " callback payload to " + saved);
            }
        } catch (Exception e) {
            taskLogger.warning("Could not save callback payload: " + e.getMessage());
        }

        long[] backoffSeconds = {0, 5, 15, 30, 60};
        for (int attempt = 1; attempt <= backoffSeconds.length; attempt++) {
            if (backoffSeconds[attempt - 1] > 0) {
                Thread.sleep(backoffSeconds[attempt - 1] * 1000L);
            }
            taskLogger.info("Sending " + what + " to " + callbackUrl + " (attempt " + attempt + ", " + body.length + " bytes)");
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(callbackUrl).openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(300_000);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body);
                }
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    taskLogger.info("Callback response: " + code);
                    return;
                }
                taskLogger.warning("Callback " + what + " rejected with HTTP " + code + ": " + readErrorBody(conn));
                if (code < 500 && code != 408 && code != 429) {
                    break;  // the report server will reject a resend too
                }
            } catch (IOException e) {
                taskLogger.warning("Callback " + what + " attempt " + attempt + " failed: " + e.getMessage());
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        taskLogger.severe("Callback " + what + " was not delivered to " + callbackUrl
            + "; the payload is kept as callback.json in the request's log directory");
    }

    private static String readErrorBody(HttpURLConnection conn) {
        try (InputStream err = conn.getErrorStream()) {
            if (err == null) {
                return "";
            }
            byte[] buf = new byte[2048];
            int n = err.read(buf);
            return n > 0 ? new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }
    
    private void sendErrorCallback(String callbackUrl, String errorMessage) {
        try {
            // Include original requestId so the report server saves under the correct request directory
            String requestIdForCallback = RequestContext.getRequestId();
            if (requestIdForCallback == null || requestIdForCallback.trim().isEmpty()) {
                requestIdForCallback = request.optString("requestId", taskId);
            }

            JSONObject response = new JSONObject()
                .put("requestId", requestIdForCallback)
                .put("taskId", taskId)
                .put("status", "error")
                .put("message", errorMessage)
                .put("timestamp", System.currentTimeMillis());

            postCallback(callbackUrl, response, "error");
        } catch (Exception e) {
            taskLogger.log(Level.SEVERE, "Failed to send error callback", e);
        }
    }

    private void persistRequestMetadataSnapshot(String requestId) {
        if (requestId == null || requestId.trim().isEmpty() || !config.isRequestGroupingEnabled()) {
            return;
        }
        try {
            Path requestDir = RequestLogManager.getInstance().getRequestLogDirectory(requestId);
            Files.createDirectories(requestDir);
            Path requestFile = requestDir.resolve("request.json");
            Files.write(requestFile, sanitizeRequestForLog(request).toString(2).getBytes("UTF-8"));
        } catch (Exception e) {
            taskLogger.warning("Failed to update request metadata snapshot: " + e.getMessage());
        }
    }

    private JSONObject sanitizeRequestForLog(JSONObject original) {
        JSONObject sanitized = new JSONObject(original.toString());
        if (sanitized.has("buildUpload")) {
            Object raw = sanitized.get("buildUpload");
            if (raw instanceof JSONObject) {
                ((JSONObject) raw).put("password", "***");
            }
        }
        return sanitized;
    }
    
    private void executeCommand(ProcessBuilder pb, String... command) 
            throws IOException, InterruptedException {
        pb.command(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        
        // Capture output for logging
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("\n");
            }
        }
        
        int exitCode = process.waitFor();
        
        if (exitCode != 0) {
            taskLogger.warning("Command failed: " + String.join(" ", command));
            taskLogger.warning("Output: " + output.toString());
            throw new RuntimeException("Command failed with exit code " + exitCode);
        }
    }

    private String executeCommandAndGetOutput(ProcessBuilder pb, String... command)
            throws IOException, InterruptedException {
        pb.command(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("\n");
            }
        }
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            taskLogger.warning("Command failed: " + String.join(" ", command));
            taskLogger.warning("Output: " + output.toString());
            throw new RuntimeException("Command failed with exit code " + exitCode);
        }
        return output.toString();
    }

    private void deleteRecursively(File path) {
        if (path == null || !path.exists()) return;
        // Never descend through a symbolic link (a worktree may contain committed links)
        if (path.isDirectory() && !java.nio.file.Files.isSymbolicLink(path.toPath())) {
            File[] files = path.listFiles();
            if (files != null) {
                for (File f : files) {
                    deleteRecursively(f);
                }
            }
        }
        
        try {
            boolean deleted = path.delete();
            
            // If deletion failed and path still exists, try privileged deletion
            if (!deleted && path.exists()) {
                String pathStr = path.getAbsolutePath();
                // Validate path to prevent command injection
                if (pathStr.contains(";") || pathStr.contains("|") || pathStr.contains("&") || pathStr.contains("`")) {
                    taskLogger.warning("Refusing to delete path with suspicious characters: " + pathStr);
                    return;
                }
                
                ProcessBuilder pb = new ProcessBuilder("sudo", "-n", "rm", "-rf", pathStr);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                int exitCode = p.waitFor();
                
                if (exitCode == 0) {
                    taskLogger.fine("Privileged deletion succeeded for: " + pathStr);
                } else {
                    taskLogger.warning("Privileged deletion failed (exit=" + exitCode + ") for: " + pathStr);
                }
            }
        } catch (Exception e) {
            taskLogger.warning("Failed deletion for " + path.getAbsolutePath() + ": " + e.getMessage());
        }
    }
    
    private void cleanBuildCache(int maxSize) {
        if (buildCache.size() > maxSize) {
            // Evict oldest entries without deleting files on disk.
            int toRemove = buildCache.size() - maxSize;
            Iterator<Map.Entry<String, String>> iter = buildCache.entrySet().iterator();
            while (iter.hasNext() && toRemove > 0) {
                iter.next();
                iter.remove();
                toRemove--;
            }
        }
    }
    
    public Set<String> getPackagesInUse() {
        return Collections.unmodifiableSet(packagesInUse);
    }

    public JSONObject getProgress() {
        JSONObject progressJson = new JSONObject();
        for (Map.Entry<String, Integer> entry : progress.entrySet()) {
            progressJson.put(entry.getKey(), entry.getValue());
        }
        return progressJson;
    }

    /**
     * Returns a summarized progress object for real-time monitoring.
     * Includes current phase, commit, test, and overall completion percentage.
     */
    public JSONObject getProgressSummary() {
        JSONObject summary = new JSONObject();
        summary.put("phase", currentPhase);
        summary.put("currentCommit", currentCommit);
        summary.put("currentTest", currentTest);
        summary.put("buildsCompleted", buildsCompleted.get());
        summary.put("buildsTotal", buildsTotal);
        summary.put("testsCompleted", testsCompleted.get());
        summary.put("testsTotal", testsTotal);

        int totalTasks = buildsTotal + testsTotal;
        int completedTasks = buildsCompleted.get() + testsCompleted.get();
        
        int percent = 0;
        if (totalTasks > 0) {
            percent = (int) (100.0 * completedTasks / totalTasks);
        }

        // Rule: clamp to 99% unless the task is completely done (callback finished)
        if (percent >= 100 && !"done".equals(currentPhase)) {
            percent = 99;
        }
        
        summary.put("percent", percent);
        if (batchShardRunsTotal > 0) {
            // The full SQL suite in CTP batches: shards, then the failed cases one by one
            summary.put("sqlBatch", new JSONObject()
                .put("shards", batchShardsPerBuild)
                .put("shardRuns", batchShardRunsTotal)
                .put("shardRunsDone", batchShardRunsDone.get())
                .put("rerun", batchRerunTotal));
        }
        summary.put("totalTasks", totalTasks);
        summary.put("completedTasks", completedTasks);
        
        return summary;
    }
    
    /**
     * Create a build log entry for cached builds to maintain consistent log structure
     */
    private void createCachedBuildLog(String commit, String packagePath, String cacheType) {
        // Create build log content for cached build
        StringBuilder logContent = new StringBuilder();
        logContent.append("Build retrieved from ").append(cacheType).append("\n");
        logContent.append("Commit: ").append(commit).append("\n");
        logContent.append("Package: ").append(packagePath).append("\n");
        logContent.append("Timestamp: ").append(new java.util.Date()).append("\n");
        logContent.append("Status: CACHED (no rebuild required)\n");
        if (new File(packagePath).exists()) {
            logContent.append("Package size: ").append(new File(packagePath).length()).append(" bytes\n");
        }
        writeBuildLog(commit, logContent.toString());
    }

    private static final String CI_SOURCE = "ci";

    /** A CI package for a commit (pkg), or why none is used (reason). */
    private static final class CiOutcome {
        final String pkg;
        final String reason;

        CiOutcome(String pkg, String reason) {
            this.pkg = pkg;
            this.reason = reason;
        }
    }

    /**
     * ciBuilds as it applies to this request. CI packages are builds of a commit's own tree, so
     * they stand in for checkout-mode commits and PR heads, in build-only requests too (uploaded as
     * cubrid_<sha>.tar.gz with CUBRID/ at its root, like a Builder package); a baseline cherry-pick
     * builds another tree, and official builds
     * are not built. ciBuilds=off (Skip CI Builds) builds every commit on the Builder.
     */
    private String resolveCiBuildsMode(boolean pullRequest) {
        String mode = CiBuilds.parseMode(request.opt(CiBuilds.REQUEST_FIELD), config.getCiBuildsDefault());
        if (CiBuilds.OFF.equals(mode) || officialVersions != null) {
            return CiBuilds.OFF;
        }
        String notApplicable = null;
        if (!pullRequest && !COMMIT_BUILD_MODE_CHECKOUT.equals(commitBuildMode)) {
            notApplicable = "commitBuildMode " + commitBuildMode + " builds each commit on a baseline, not its own tree";
        }
        if (notApplicable != null) {
            if (CiBuilds.ONLY.equals(mode)) {
                throw new IllegalArgumentException(CiBuilds.REQUEST_FIELD + "=only does not apply: " + notApplicable);
            }
            taskLogger.info("CI packages not used: " + notApplicable);
            return CiBuilds.OFF;
        }
        taskLogger.info(String.format("CI packages: %s (%s, namespaces %s)", mode, config.getCiBuildStoreUrl(),
            String.join(",", config.getCiBuildNamespaces())));
        return mode;
    }

    /** Records that commit is (or was) built by the Builder; ciReason says why no CI package was used. */
    private JSONObject recordBuilt(String commit, String ciReason) {
        JSONObject source = new JSONObject().put("source", "built");
        if (ciReason != null) {
            source.put("ciUnavailable", ciReason);
        }
        buildSources.put(commit, source);
        return source;
    }

    /**
     * The package of a CI build of fullCommit for buildType, reused from work_dir or downloaded and
     * checked now; otherwise why there is none, logged. Records the source of the commit either way
     * when ciBuilds is only (a commit without a package fails then) or a package is used.
     */
    private CiOutcome useCiPackage(String commit, String fullCommit, String buildType) {
        if (CiBuilds.OFF.equals(ciBuildsMode)) {
            return new CiOutcome(null, null);
        }
        String shortCommit = shortSha(fullCommit);
        String mode = CiBuilds.modeOf(buildType);
        String reason;
        if (mode == null) {
            reason = "CI publishes release and debug packages only, not " + buildType;
        } else if (!CiBuilds.isFullSha(fullCommit)) {
            reason = "commit " + commit + " is not in the Builder's repository, so its full sha is unknown";
        } else {
            Object lock = CI_PACKAGE_LOCKS.computeIfAbsent(fullCommit + "_" + mode, k -> new Object());
            synchronized (lock) {
                String cacheKey = fullCommit + "_" + buildType + "_" + CI_SOURCE;
                String cached = findCiPackageOnDisk(buildCache.get(cacheKey), fullCommit, buildType);
                if (cached != null) {
                    buildCache.put(cacheKey, cached);
                    JSONObject source = readCiRecord(cached).put("cached", true);
                    buildSources.put(commit, source);
                    writeCiBuildLog(commit, cached, source, "reused from " + new File(cached).getParentFile().getName());
                    taskLogger.info("CI package of " + shortCommit + " (" + buildType + ") reused: " + cached);
                    return new CiOutcome(cached, null);
                }
                reason = fetchCiPackage(commit, fullCommit, buildType, mode, cacheKey);
                if (reason == null) {
                    return new CiOutcome(buildCache.get(cacheKey), null);
                }
            }
        }
        if (CiBuilds.ONLY.equals(ciBuildsMode)) {
            taskLogger.severe("No usable CI package of " + shortCommit + " (" + CiBuilds.REQUEST_FIELD + "=only): " + reason);
            buildSources.put(commit, new JSONObject().put("source", CI_SOURCE).put("error", reason));
            writeBuildLog(commit, "No usable CI package (" + CiBuilds.REQUEST_FIELD + "=only), so commit " + commit
                + " was neither fetched nor built.\nReason: " + reason + "\nTimestamp: " + new java.util.Date() + "\n");
        } else {
            taskLogger.info("No usable CI package of " + shortCommit + " (" + buildType + "), building it: " + reason);
        }
        return new CiOutcome(null, reason);
    }

    /** Looks the package up, downloads and checks it into a build directory; null on success, else why not. */
    private String fetchCiPackage(String commit, String fullCommit, String buildType, String mode, String cacheKey) {
        CiBuilds.Lookup lookup = CiBuilds.find(config.getCiBuildStoreUrl(), config.getCiBuildNamespaces(), fullCommit, mode, 5000);
        if (lookup.pkg == null) {
            return lookup.reason();
        }
        String shortCommit = shortSha(fullCommit);
        File dir = null;
        try {
            dir = Files.createTempDirectory(Paths.get(config.getWorkDir()), "build_" + shortCommit + "_ci_").toFile();
            File pkg = new File(dir, "cubrid_" + shortCommit + ".tar.gz");
            taskLogger.info("Downloading CI package of " + shortCommit + " (" + buildType + "): " + lookup.pkg.url);
            long start = System.currentTimeMillis();
            long bytes = CiBuilds.download(lookup.pkg, pkg, config.getCiBuildMaxBytes(), CI_PACKAGE_DISK_RESERVE, 10_000,
                this::isCancelRequested);
            long downloaded = System.currentTimeMillis();
            String problem = CiBuilds.verifyArchive(pkg, fullCommit, mode);
            if (problem != null) {
                deleteRecursively(dir);
                return "the " + lookup.pkg.namespace + " package failed its check: " + problem;
            }
            JSONObject source = lookup.pkg.describe()
                .put("bytes", bytes)
                .put("downloadSeconds", (downloaded - start) / 1000.0)
                .put("checkSeconds", (System.currentTimeMillis() - downloaded) / 1000.0);
            JSONObject meta = new JSONObject()
                .put("commit", fullCommit)
                .put("commitShort", shortCommit)
                .put("buildType", buildType)
                .put("source", CI_SOURCE)
                .put("bytes", bytes)
                .put("ci", lookup.pkg.describe())
                .put("createdAt", System.currentTimeMillis());
            Files.write(new File(dir, pkg.getName() + ".meta.json").toPath(), meta.toString().getBytes("UTF-8"));
            buildCache.put(cacheKey, pkg.getAbsolutePath());
            cleanBuildCache(config.getBuildCacheSize());
            buildSources.put(commit, source.put("cached", false));
            writeCiBuildLog(commit, pkg.getAbsolutePath(), source, String.format("downloaded %d bytes in %.1f s, checked in %.1f s",
                bytes, source.getDouble("downloadSeconds"), source.getDouble("checkSeconds")));
            taskLogger.info(String.format("CI package of %s (%s) from %s run %s: %s", shortCommit, buildType,
                lookup.pkg.namespace, lookup.pkg.runId(), pkg.getAbsolutePath()));
            return null;
        } catch (Exception e) {
            if (dir != null) {
                try { deleteRecursively(dir); } catch (Exception ignore) { }
            }
            return "downloading the " + lookup.pkg.namespace + " package failed: " + e.getMessage();
        }
    }

    /**
     * A CI package of fullCommit and buildType in work_dir: the remembered one when it still holds,
     * else the newest found. Its meta.json, written only after the package passed its check, must
     * name the commit and build type and the package's size.
     */
    private String findCiPackageOnDisk(String remembered, String fullCommit, String buildType) {
        if (remembered != null && isCiPackageOf(new File(remembered), fullCommit, buildType)) {
            return remembered;
        }
        String shortCommit = shortSha(fullCommit);
        File[] dirs = new File(config.getWorkDir()).listFiles(f -> f.isDirectory() && f.getName().startsWith("build_" + shortCommit + "_ci_"));
        File best = null;
        for (File dir : dirs == null ? new File[0] : dirs) {
            File pkg = new File(dir, "cubrid_" + shortCommit + ".tar.gz");
            if (isCiPackageOf(pkg, fullCommit, buildType) && (best == null || pkg.lastModified() > best.lastModified())) {
                best = pkg;
            }
        }
        return best == null ? null : best.getAbsolutePath();
    }

    private static boolean isCiPackageOf(File pkg, String fullCommit, String buildType) {
        try {
            File meta = new File(pkg.getParentFile(), pkg.getName() + ".meta.json");
            if (!pkg.isFile() || !meta.isFile()) {
                return false;
            }
            JSONObject j = new JSONObject(new String(Files.readAllBytes(meta.toPath()), "UTF-8"));
            return CI_SOURCE.equals(j.optString("source")) && fullCommit.equals(j.optString("commit"))
                && buildType.equals(j.optString("buildType")) && j.optLong("bytes", -1) == pkg.length();
        } catch (Exception e) {
            return false;
        }
    }

    private static JSONObject readCiRecord(String pkg) {
        try {
            File meta = new File(pkg + ".meta.json");
            JSONObject ci = new JSONObject(new String(Files.readAllBytes(meta.toPath()), "UTF-8")).optJSONObject("ci");
            return ci != null ? ci : new JSONObject().put("source", CI_SOURCE);
        } catch (Exception e) {
            return new JSONObject().put("source", CI_SOURCE);
        }
    }

    /** The build log of a commit tested on a CI package, in place of a compiler's. */
    private void writeCiBuildLog(String commit, String pkg, JSONObject source, String how) {
        String runId = source.optString("runId");
        writeBuildLog(commit, "CI package (built by CUBRID GHA CI, not by the Builder)\n"
            + "Commit: " + commit + "\n"
            + "Namespace: " + source.optString("namespace") + "\n"
            + "Mode: " + source.optString("mode") + " (" + source.optString("binary") + " binary)\n"
            + "CI run: " + runId + (runId.isEmpty() ? "" : " (https://github.com/CUBRID/cubrid/actions/runs/" + runId + ")") + "\n"
            + "Built at: " + source.optString("builtAt") + "\n"
            + "Recipe: " + source.optString("recipe") + "\n"
            + "Package URL: " + source.optString("package") + "\n"
            + "Package: " + pkg + " (" + how + ")\n"
            + "Checked: build.meta and " + CiBuilds.EMBEDDED_META + " name this commit and mode; every path stays under CUBRID/\n"
            + "Timestamp: " + new java.util.Date() + "\n");
    }

    /**
     * Writes a commit's builds/build_&lt;sha7&gt;.log in the request's log directory, for a build that
     * was not compiled for this request (a cached or an official build).
     */
    private void writeBuildLog(String commit, String content) {
        try {
            String requestId = RequestContext.getRequestId();
            if (requestId != null && config.isRequestGroupingEnabled()) {
                String buildsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "builds");
                Path logFile = Paths.get(buildsDir, String.format("build_%s.log", shortSha(commit)));
                Files.write(logFile, content.getBytes("UTF-8"));
                taskLogger.info("Created build log: " + logFile);
            }
        } catch (Exception e) {
            taskLogger.warning("Failed to create build log: " + e.getMessage());
        }
    }
    
    /**
     * Parse multipart response data
     */
    private MultipartHelper.MultipartRequest parseMultipartResponse(byte[] data, String boundary) throws IOException {
        MultipartHelper.MultipartRequest request = new MultipartHelper.MultipartRequest();
        String boundaryDelimiter = "--" + boundary;
        
        // Convert to string for easier parsing (assuming ISO-8859-1 for binary safety)
        String dataStr = new String(data, "ISO-8859-1");
        String[] parts = dataStr.split(boundaryDelimiter);
        
        for (String part : parts) {
            if (part.isEmpty() || part.equals("--\r\n") || part.equals("--")) {
                continue;
            }
            
            // Find the double CRLF that separates headers from content
            int headerEnd = part.indexOf("\r\n\r\n");
            if (headerEnd == -1) {
                continue;
            }
            
            String headers = part.substring(0, headerEnd);
            String contentStr = part.substring(headerEnd + 4);
            
            // Remove trailing CRLF
            if (contentStr.endsWith("\r\n")) {
                contentStr = contentStr.substring(0, contentStr.length() - 2);
            }
            
            // Parse headers
            String fieldName = null;
            String fileName = null;
            
            String[] headerLines = headers.split("\r\n");
            for (String header : headerLines) {
                if (header.toLowerCase().startsWith("content-disposition:")) {
                    // Parse Content-Disposition header
                    String[] dispositionParts = header.split(";");
                    for (String disPart : dispositionParts) {
                        disPart = disPart.trim();
                        if (disPart.startsWith("name=")) {
                            fieldName = extractQuotedValue(disPart.substring(5));
                        } else if (disPart.startsWith("filename=")) {
                            fileName = extractQuotedValue(disPart.substring(9));
                        }
                    }
                }
            }
            
            if (fieldName != null) {
                if (fileName != null) {
                    // It's a file
                    request.addFile(fieldName, fileName, contentStr.getBytes("ISO-8859-1"));
                } else {
                    // It's a regular field
                    request.addField(fieldName, contentStr);
                }
            }
        }
        
        return request;
    }
    
    /**
     * Find local log file by searching the same request directory structure
     */
    private Path findLocalLogFile(String requestId, String logFileName) {
        try {
            if (requestId != null && config.isRequestGroupingEnabled()) {
                // First try the current request's tests directory
                String testsDir = RequestLogManager.getInstance().createRequestSubdir(requestId, "tests");
                Path localLogFile = Paths.get(testsDir, logFileName);
                if (Files.exists(localLogFile)) {
                    return localLogFile;
                }
                
                // If not found, search across all request directories (most recent first)
                String logBaseDir = System.getProperty("user.home") + "/cubrid-testtools/CTP/builder_tester/log/requests";
                Path requestsDir = Paths.get(logBaseDir);
                if (Files.exists(requestsDir) && Files.isDirectory(requestsDir)) {
                    try (java.util.stream.Stream<Path> requestDirs = Files.list(requestsDir)) {
                        List<Path> sortedDirs = requestDirs.filter(Files::isDirectory)
                            .sorted((a, b) -> {
                                try {
                                    return Long.compare(Files.getLastModifiedTime(b).toMillis(), 
                                                      Files.getLastModifiedTime(a).toMillis());
                                } catch (IOException e) {
                                    return b.getFileName().toString().compareTo(a.getFileName().toString());
                                }
                            })
                            .collect(Collectors.toList());
                        
                        for (Path requestDir : sortedDirs) {
                            Path testsSubDir = requestDir.resolve("tests");
                            if (Files.exists(testsSubDir) && Files.isDirectory(testsSubDir)) {
                                Path logFile = testsSubDir.resolve(logFileName);
                                if (Files.exists(logFile)) {
                                    return logFile;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            taskLogger.warning("Error searching for local log file " + logFileName + ": " + e.getMessage());
        }
        return null;
    }

    /**
     * Fetch log content from remote tester
     */
    private String fetchLogContentFromRemoteTester(String host, int port, String logFileName) throws Exception {
        String url = "http://" + host + ":" + port + "/log/" + logFileName;
        // Log names carry no request ID; name the request so the tester looks in its directory
        // instead of returning an earlier request's log of the same commit and test.
        String requestId = request.optString("requestId", taskId);
        if (RequestIds.isValid(requestId)) {
            url += "?requestId=" + requestId;
        }
        int connectTimeout = config.getLogFetchConnectTimeoutSeconds();
        int readTimeout = config.getLogFetchReadTimeoutSeconds();
        taskLogger.info(String.format("Fetching log from: %s (connect timeout: %ds, read timeout: %ds)", 
            url, connectTimeout, readTimeout));
        
        HttpURLConnection conn = null;
        try {
            URL logUrl = new URL(url);
            conn = (HttpURLConnection) logUrl.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(config.getLogFetchConnectTimeoutSeconds() * 1000); // Convert to milliseconds
            conn.setReadTimeout(config.getLogFetchReadTimeoutSeconds() * 1000); // Convert to milliseconds
            
            int responseCode = conn.getResponseCode();
            if (responseCode == 200) {
                StringBuilder content = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        content.append(line).append("\n");
                    }
                }
                return content.toString();
            } else if (responseCode == 404) {
                taskLogger.warning("Log file not found on remote tester: " + logFileName);
                return null;
            } else {
                taskLogger.warning("Failed to fetch log from remote tester. HTTP " + responseCode + " for: " + url);
                return null;
            }
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
    
    /**
     * Extract value from quoted string
     */
    private String extractQuotedValue(String value) {
        value = value.trim();
        if (value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static boolean isShellRootedTestPath(String raw) {
        if (raw == null) return false;
        String t = raw.trim();
        return t.startsWith("shell/")
            || t.startsWith("shell_heavy/")
            || t.startsWith("shell_perf/");
    }

    /**
     * Normalizes a raw test path for distribution. The legacy convenience of
     * prepending "shell/" to bare paths applies to shell requests only; SQL
     * paths are already rooted at sql/ and must pass through untouched.
     */
    private String normalizeTestPathForDistribution(String raw) {
        String t = raw == null ? "" : raw.trim().replaceFirst("^/+", "");
        if ("sql".equals(request.optString("testType", "shell"))) {
            return t;
        }
        return isShellRootedTestPath(t) ? t : ("shell/" + t);
    }

    /**
     * Legacy distribution: shared work queue pulled by all tester threads.
     */
    /** A build's shard to run. */
    private static final class BatchJob {
        final String commit;
        final String buildPackage;
        final SqlFullSuite.Shard shard;
        int attempt = 1;

        BatchJob(String commit, String buildPackage, SqlFullSuite.Shard shard) {
            this.commit = commit;
            this.buildPackage = buildPackage;
            this.shard = shard;
        }
    }

    /**
     * The full SQL suite as cubridci's gha-ci runs it, then its re-run of the failures, in one request.
     * Phase 1: each build's cases in shards of whole top-level sql/ directories, each shard one
     * normal CTP SQL run on a tester (Docker: the test image's entrypoint; VM: ctp.sh sql), a
     * Docker tester running up to sql_batch_per_tester at once. A shard that leaves no verdict
     * runs once more. Phase 2: the cases a shard reported nok, or never ran, one by one as single
     * cases (retries, a fresh environment for a failure, a diff each).
     */
    private void runFullSuiteInBatches(Map<String, String> builtPackages, JSONArray tests, List<String> workerIps,
                                       Map<String, Integer> workerCapacities, Map<String, Integer> workerPeakCaps,
                                       Map<String, AtomicInteger> dispatchCounts, String buildType, String testRequestId,
                                       Set<String> testersUsed, boolean consumerMode) throws InterruptedException {
        if (isCancelRequested()) {
            return;
        }
        List<String> cases = new ArrayList<>();
        for (int i = 0; i < tests.length(); i++) {
            cases.add(tests.getString(i));
        }
        boolean dockerSuite = "docker".equals(request.optString("executionMode", "docker"));
        boolean byTime = dockerSuite && "time".equals(config.getSqlBatchPlan());
        Path timesFile = SqlCaseTimes.fileFor(config.getSqlCaseTimesFile(), buildType);
        // Shards each tester runs at once: a consumer's or a VM's capacity as before; a Docker tester's
        // from its free slots and memory now (SqlShardCount), at most sql_batch_per_tester when set
        int perTesterCap = config.getSqlBatchPerTester();
        Map<String, Integer> slotsPer = new LinkedHashMap<>();
        for (String worker : workerIps) {
            int capacity = Math.max(1, workerCapacities.getOrDefault(worker, 1));
            slotsPer.put(worker, consumerMode || !dockerSuite || perTesterCap <= 0 ? capacity : Math.min(capacity, perTesterCap));
        }
        Map<String, Long> history = new HashMap<>();
        long shardPeakMb = -1, shardTypicalMb = -1;
        if (dockerSuite) {
            try {
                history.putAll(SqlCaseTimes.load(timesFile));
                shardPeakMb = SqlCaseTimes.loadShardPeakMb(timesFile);
                shardTypicalMb = SqlCaseTimes.loadShardTypicalMb(timesFile);
                if (history.isEmpty() && !"release".equalsIgnoreCase(buildType)) {
                    // relative times still balance the shards: a debug build's from the release history
                    history.putAll(SqlCaseTimes.load(config.getSqlCaseTimesFile()));
                }
            } catch (IOException e) {
                taskLogger.warning("SQL case times not readable (" + e.getMessage() + "); balancing by case count");
            }
        }
        SqlShardCount.Decision decision = null;
        sqlShardDemand = SqlShardCount.shardDemand(shardPeakMb, config.getSqlBatchShardMemMb(), config.isSqlBatchBookMeasuredPeak());
        if (dockerSuite && !consumerMode) {
            List<SqlShardCount.Tester> loads = new ArrayList<>();
            for (String worker : workerIps) {
                loads.add(fetchTesterLoad(worker, workerPeakCaps.getOrDefault(worker, workerCapacities.getOrDefault(worker, 1)),
                    sqlShardDemand));
            }
            long fallback = SqlFullSuite.DEFAULT_CASE_MS;
            if (!history.isEmpty()) {
                long sum = 0;
                for (long v : history.values()) sum += v;
                fallback = Math.max(1, sum / history.size());
            }
            long caseMs = 0;
            Set<String> units = new HashSet<>();
            for (String c : cases) {
                caseMs += history.getOrDefault(c, fallback);
                units.add(SqlFullSuite.unitOf(c));
            }
            long firstMb = SqlShardCount.shardMemMb(shardPeakMb, config.getSqlBatchShardMemMb());
            long restMb = config.isSqlBatchCountTypicalPeak() ? SqlShardCount.typicalMemMb(shardTypicalMb, firstMb) : firstMb;
            decision = SqlShardCount.decide(loads, firstMb, restMb,
                caseMs, byTime ? units.size() : Integer.MAX_VALUE, byTime ? config.getSqlBatchMaxShards() : Integer.MAX_VALUE,
                byTime ? config.getSqlBatchShards() : 0, perTesterCap);
            for (int i = 0; i < workerIps.size(); i++) {
                slotsPer.put(workerIps.get(i), decision.perTester.get(i));
            }
            taskLogger.info("SQL suite " + (byTime ? "" : "(dirs plan: shards at once only) ") + decision.why
                + "; a shard declares " + sqlShardDemand);
        }
        List<SqlFullSuite.Shard> plan;
        if (byTime) {
            int atOnce = 0;
            for (int n : slotsPer.values()) atOnce += n;
            int wanted = decision != null ? decision.shards
                : (config.getSqlBatchShards() > 0 ? config.getSqlBatchShards() : Math.max(1, atOnce));
            plan = SqlFullSuite.planShardsByTime(cases, wanted, history);
            int known = 0;
            for (String c : cases) {
                if (history.containsKey(c)) known++;
            }
            taskLogger.info(String.format("SQL shards planned by time: %d case time(s) known of %d (%s); %d shard(s),"
                + " predicted %.1f to %.1f min each", known, cases.size(), timesFile, plan.size(),
                plan.get(plan.size() - 1).predictedMs / 60000.0, plan.get(0).predictedMs / 60000.0));
        } else {
            plan = SqlFullSuite.planShards(cases, config.getSqlBatchShards() > 0 ? config.getSqlBatchShards() : 10);
            Path timingsDir = config.getSqlBatchTimingsDir();
            if (timingsDir != null && dockerSuite) {
                try {
                    int known = SqlFullSuite.orderByHistory(plan, timingsDir);
                    taskLogger.info("SQL duration history matched " + known + " of " + cases.size() + " cases");
                } catch (IOException | IllegalArgumentException e) {
                    taskLogger.warning("Keeping default SQL shard order: " + e.getMessage());
                }
            }
        }
        batchShards.clear();
        for (SqlFullSuite.Shard shard : plan) {
            batchShards.put(shard.label(), shard);
        }
        taskLogger.info(String.format("Full SQL suite: %d cases in %d CTP batch(es) of %s per build,"
            + " then the failed cases one by one", cases.size(), plan.size(),
            byTime ? "sql/ directories balanced by time" : "whole sql/ directories"));
        for (SqlFullSuite.Shard shard : plan) {
            taskLogger.info(String.format("  shard %s: %d cases%s in %s", shard.label(), shard.cases.size(),
                shard.predictedMs >= 0 ? String.format(", predicted %.1f min", shard.predictedMs / 60000.0) : "",
                String.join(", ", shard.dirs)));
        }

        // Phase 1
        LinkedBlockingDeque<BatchJob> queue = new LinkedBlockingDeque<>();
        this.batchShardsPerBuild = plan.size();
        for (Map.Entry<String, String> build : builtPackages.entrySet()) {
            if (build.getValue() == null || build.getValue().isEmpty()) {
                for (String c : cases) {
                    results.add(new JSONObject().put("commit", build.getKey()).put("test", c).put("testType", "sql")
                        .put("status", "build_failed").put("message", "Build failed for commit " + build.getKey()));
                }
                continue;
            }
            for (SqlFullSuite.Shard shard : plan) {
                queue.add(new BatchJob(build.getKey(), build.getValue(), shard));
            }
        }
        Map<String, List<String>> rerun = new ConcurrentHashMap<>();
        Map<String, String> rerunWhy = new ConcurrentHashMap<>();
        Map<String, Long> observedMs = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicLong shardPeakSeen = new java.util.concurrent.atomic.AtomicLong(-1);
        shardPeaksOfRun.clear();
        AtomicInteger outstanding = new AtomicInteger(queue.size());
        this.batchShardRunsTotal = queue.size();
        AtomicInteger shardsRun = new AtomicInteger();
        List<Runnable> slots = new ArrayList<>();
        for (String worker : workerIps) {
            int slotsHere = slotsPer.getOrDefault(worker, 1);
            for (int s = 0; s < slotsHere; s++) {
                slots.add(() -> runBatchSlot(worker, queue, outstanding, shardsRun, rerun, rerunWhy, observedMs, shardPeakSeen,
                    buildType, testRequestId, testersUsed));
            }
        }
        taskLogger.info(String.format("Running %d shard(s) on %d slot(s) across %d tester(s)",
            queue.size(), slots.size(), workerIps.size()));
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, slots.size()));
        try {
            List<Future<?>> running = new ArrayList<>();
            for (Runnable slot : slots) {
                running.add(pool.submit(slot));
            }
            for (Future<?> f : running) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    taskLogger.log(Level.WARNING, "A full-suite shard slot failed", e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        if (dockerSuite && timesFile != null && (!observedMs.isEmpty() || shardPeakSeen.get() > 0) && !isCancelRequested()) {
            try {
                long typical = -1;
                if (!shardPeaksOfRun.isEmpty()) {
                    long sum = 0;
                    for (long p : shardPeaksOfRun) sum += p;
                    typical = Math.round((double) sum / shardPeaksOfRun.size());
                }
                int kept = SqlCaseTimes.update(timesFile, observedMs, shardPeakSeen.get(), typical);
                taskLogger.info(String.format("SQL case times: %d measured in this run folded into %s (%d cases); largest shard memory %d MiB, mean of %d shard peaks %d MiB",
                    observedMs.size(), timesFile, kept, shardPeakSeen.get(), shardPeaksOfRun.size(), typical));
            } catch (IOException e) {
                taskLogger.warning("Could not save SQL case times to " + timesFile + ": " + e.getMessage());
            }
        }

        // Phase 2: each build's failed cases, one by one
        int rerunTotal = 0;
        int toRerun = 0;
        for (List<String> failed : rerun.values()) {
            toRerun += failed.size() > config.getSqlBatchRerunMax() ? 0 : failed.size();
        }
        this.batchRerunTotal = toRerun;
        for (Map.Entry<String, String> build : builtPackages.entrySet()) {
            List<String> failed = rerun.get(build.getKey());
            if (failed == null || failed.isEmpty() || isCancelRequested()) {
                continue;
            }
            List<String> sorted = new ArrayList<>(failed);
            Collections.sort(sorted);
            int cap = config.getSqlBatchRerunMax();
            if (sorted.size() > cap) {
                // So many failures say the build and the testcases branch do not match (an 11.4 build
                // on develop's cases), not that cases broke: re-running them one by one would take
                // hours to say the same. The batch's verdicts are the results.
                taskLogger.warning(String.format("%d case(s) of %s failed or did not run in their CTP batch, over"
                    + " sql_batch_rerun_max (%d): reporting the batch's verdicts without re-running them",
                    sorted.size(), shortSha(build.getKey()), cap));
                for (String c : sorted) {
                    String why = rerunWhy.getOrDefault(build.getKey() + "|" + c, "nok in its CTP batch");
                    boolean notRun = why.startsWith("not run");
                    results.add(new JSONObject().put("commit", build.getKey()).put("test", c).put("testType", "sql")
                        .put("status", notRun ? "execution_error" : "fail").put("attempts", 1)
                        .put("batchVerdict", why)
                        .put("message", why + "; not re-run alone: " + sorted.size()
                            + " failures in this build exceed sql_batch_rerun_max (" + cap + ")"));
                }
                testsCompleted.addAndGet(sorted.size());
                continue;
            }
            rerunTotal += sorted.size();
            taskLogger.info(String.format("Re-running %d case(s) of %s one by one (nok or not run in their CTP batch)",
                sorted.size(), shortSha(build.getKey())));
            Map<String, String> one = new LinkedHashMap<>();
            one.put(build.getKey(), build.getValue());
            for (String c : sorted) {
                batchRerunCases.add(build.getKey() + "|" + c);
            }
            JSONArray failedTests = new JSONArray(sorted);
            if (consumerMode || !config.isSmartSchedulingEnabled()) {
                distributeTestsLegacy(one, failedTests, workerCapacities, dispatchCounts, buildType, testRequestId,
                    sorted.size(), testersUsed);
            } else {
                distributeTestsWithSmartScheduling(one, failedTests, workerIps, buildType, testRequestId,
                    workerCapacities, workerPeakCaps, testersUsed);
            }
            markRerunResults(build.getKey(), new HashSet<>(sorted), rerunWhy);
        }
        this.sqlBatchSummary = new JSONObject()
            .put("shards", plan.size())
            .put("shardRuns", shardsRun.get())
            .put("rerunOneByOne", rerunTotal);
        taskLogger.info(String.format("Full SQL suite: %d shard run(s); %d case(s) re-run one by one",
            shardsRun.get(), rerunTotal));
    }

    /** One slot on worker: takes shards until none are left, and records their verdicts. */
    private void runBatchSlot(String worker, LinkedBlockingDeque<BatchJob> queue, AtomicInteger outstanding,
                              AtomicInteger shardsRun, Map<String, List<String>> rerun, Map<String, String> rerunWhy,
                              Map<String, Long> observedMs, java.util.concurrent.atomic.AtomicLong shardPeakSeen,
                              String buildType, String testRequestId, Set<String> testersUsed) {
        if (testRequestId != null) {
            RequestContext.setRequestId(testRequestId);
        }
        try {
            while (!isCancelRequested() && outstanding.get() > 0) {
                if (queue.isEmpty()) {
                    // Shards still running elsewhere may come back for a second run
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                // A slot of this tester in the Builder's ledger (a shard counts as heavy: a tester on
                // the Builder's host starts none while a compile runs)
                SlotArbiter.Lease lease = acquireSlot(worker, true, queue::isEmpty);
                if (lease == null) {
                    if (isCancelRequested()) {
                        return;
                    }
                    continue;  // the queue emptied while waiting; a shard may still come back for a second run
                }
                try {
                    BatchJob job = queue.poll();
                    if (job == null) {
                        continue;
                    }
                    String label = job.shard.label();
                    this.currentTest = "sql batch " + label + " (" + shortSha(job.commit) + ")";
                    JSONObject res;
                    try {
                        res = runTest(job.commit, job.buildPackage, SqlFullSuite.BATCH_TEST_PREFIX + label, worker,
                            this.baselineKey, buildType, null);
                    } catch (Exception e) {
                        res = new JSONObject().put("status", "execution_error").put("message", String.valueOf(e.getMessage()));
                    }
                    testersUsed.add(worker);
                    shardsRun.incrementAndGet();
                    long peak = res.optLong("memMbPeak", -1);
                    if (peak > 0) {
                        shardPeakSeen.accumulateAndGet(peak, Math::max);
                        shardPeaksOfRun.add(peak);
                    }
                    String tsv = res.optString("batchVerdicts", null);
                    if (tsv == null || tsv.trim().isEmpty()) {
                        if (job.attempt == 1 && !isCancelRequested()) {
                            taskLogger.warning(String.format("Shard %s of %s on %s left no verdict (%s); running it once more",
                                label, shortSha(job.commit), worker, res.optString("message")));
                            job.attempt = 2;
                            queue.addLast(job);
                            continue;
                        }
                        String message = "CTP batch shard " + label + " ran twice without a verdict: " + res.optString("message");
                        for (String c : job.shard.cases) {
                            results.add(new JSONObject().put("commit", job.commit).put("test", c).put("testType", "sql")
                                .put("status", "execution_error").put("message", message).put("batch", label));
                        }
                        testsCompleted.addAndGet(job.shard.cases.size());
                        outstanding.decrementAndGet();
                        batchShardRunsDone.incrementAndGet();
                        continue;
                    }
                    Map<String, SqlBatch.Verdict> verdicts = SqlBatch.fromTsv(tsv);
                    String logPath = res.optString("logPath", "");
                    int ok = 0;
                    int nok = 0;
                    int unrun = 0;
                    for (String c : job.shard.cases) {
                        SqlBatch.Verdict v = verdicts.get(c);
                        if (v != null && v.ms >= 0) {
                            observedMs.put(c, v.ms);   // ok or nok, the case ran this long: the next plan's history
                        }
                        if (v != null && v.ok) {
                            JSONObject pass = new JSONObject().put("commit", job.commit).put("test", c).put("testType", "sql")
                                .put("status", "pass").put("message", "").put("attempts", 1)
                                .put("batch", label).put("durationMs", v.ms);
                            if (!logPath.isEmpty()) {
                                pass.put("logPath", logPath);
                            }
                            results.add(pass);
                            ok++;
                        } else {
                            rerun.computeIfAbsent(job.commit, k -> Collections.synchronizedList(new ArrayList<>())).add(c);
                            rerunWhy.put(job.commit + "|" + c, (v == null ? "not run" : "nok") + " in CTP batch shard " + label);
                            if (v == null) {
                                unrun++;
                            } else {
                                nok++;
                            }
                        }
                    }
                    testsCompleted.addAndGet(ok);
                    taskLogger.info(String.format("Shard %s of %s on %s: %d ok, %d nok, %d not run", label,
                        shortSha(job.commit), worker, ok, nok, unrun));
                    outstanding.decrementAndGet();
                    batchShardRunsDone.incrementAndGet();
                } finally {
                    releaseSlot(lease);
                }
            }
        } finally {
            RequestContext.clear();
        }
    }

    /**
     * Notes on a re-run case's result what its batch said: a pass alone after a batch nok is a
     * case whose outcome depends on what ran before it (marked flaky, as mixed attempts are).
     */
    /**
     * GHA safety item 1 (ShellRerun): after the request's other cases, its failed shell cases run
     * once more, alone, at most shell_rerun_failed_alone_parallel at a time; the suite run's logs
     * are kept under tests/suite-run/ and its verdict in the result's suiteRun.
     */
    private void rerunFailedShellCasesAlone(Map<String, String> builtPackages, List<String> workerIps,
                                            String buildType, String testRequestId, Set<String> testersUsed) {
        int max = config.getShellRerunFailedAloneMax();
        if (max <= 0 || isCancelRequested() || workerIps == null || workerIps.isEmpty()) {
            return;
        }
        int candidates = 0;
        synchronized (results) {
            for (JSONObject r : results) {
                if (ShellRerun.isCandidate(r)) {
                    candidates++;
                }
            }
        }
        List<JSONObject> chosen = ShellRerun.select(results, max);
        if (chosen.isEmpty()) {
            if (candidates > max) {
                taskLogger.warning(String.format("%d shell case(s) failed, over shell_rerun_failed_alone_max (%d):"
                    + " none is re-run alone", candidates, max));
            }
            return;
        }
        Path testsDir = null;
        if (testRequestId != null && config.isRequestGroupingEnabled()) {
            try {
                testsDir = Paths.get(RequestLogManager.getInstance().createRequestSubdir(testRequestId, "tests"));
            } catch (Exception e) {
                taskLogger.warning("Shell re-run: no tests dir (" + e.getMessage() + "); suite-run logs may be overwritten");
            }
        }
        int parallel = Math.min(chosen.size(), config.getShellRerunFailedAloneParallel());
        taskLogger.info(String.format("Re-running %d failed shell case(s) alone, %d at a time", chosen.size(), parallel));
        final Path dir = testsDir;
        AtomicInteger next = new AtomicInteger();
        AtomicInteger passedAlone = new AtomicInteger();
        AtomicInteger skippedCore = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        try {
            List<Future<?>> running = new ArrayList<>();
            for (int i = 0; i < chosen.size(); i++) {
                final JSONObject r = chosen.get(i);
                running.add(pool.submit(() -> {
                    if (testRequestId != null) {
                        RequestContext.setRequestId(testRequestId);
                    }
                    try {
                        if (isCancelRequested()) {
                            return;
                        }
                        String commit = r.optString("commit");
                        String test = r.getString("test");
                        String buildPackage = null;
                        for (Map.Entry<String, String> b : builtPackages.entrySet()) {
                            if (b.getKey().equals(commit) || b.getKey().startsWith(commit) || commit.startsWith(b.getKey())) {
                                buildPackage = b.getValue();
                                break;
                            }
                        }
                        if (buildPackage == null || buildPackage.isEmpty()) {
                            return;
                        }
                        String name = buildShellTestName(test, duplicateShellBasenames).replaceAll("[^a-zA-Z0-9_.-]", "_");
                        List<Path> moved;
                        try {
                            moved = ShellRerun.moveSuiteRunFiles(dir, shortSha(commit), name);
                        } catch (IOException e) {
                            taskLogger.warning("Shell re-run of " + test + " skipped: suite-run logs not kept (" + e.getMessage() + ")");
                            return;
                        }
                        JSONObject suite = ShellRerun.suiteRecord(r, dir);
                        if (ShellRerun.mentionsCore(moved)) {
                            skippedCore.incrementAndGet();
                            synchronized (results) {
                                r.put("suiteRun", suite);
                                if (r.has("logPath") && suite.has("logPath")) {
                                    r.put("logPath", suite.getString("logPath"));
                                }
                                r.put("rerunAlone", "skipped: " + ShellRerun.CORE_MARK);
                            }
                            return;
                        }
                        String worker = workerIps.get(next.getAndIncrement() % workerIps.size());
                        testersUsed.add(worker);
                        this.currentTest = "re-run alone: " + test;
                        JSONObject alone;
                        try {
                            alone = runTest(commit, buildPackage, test, worker, this.baselineKey, buildType, null);
                            alone.remove(RESPONSE_UNCERTAIN);
                        } catch (CancelledException e) {
                            return;
                        } catch (Exception e) {
                            alone = new JSONObject().put("status", "execution_error").put("message", String.valueOf(e.getMessage()));
                        }
                        synchronized (results) {
                            ShellRerun.merge(r, suite, alone);
                        }
                        if ("pass".equals(alone.optString("status"))) {
                            passedAlone.incrementAndGet();
                        }
                        taskLogger.info(String.format("Shell re-run alone: %s on %s: %s", test, worker, alone.optString("status")));
                    } finally {
                        RequestContext.clear();
                    }
                }));
            }
            for (Future<?> f : running) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    taskLogger.log(Level.WARNING, "A shell re-run failed", e.getCause());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        taskLogger.info(String.format("Shell re-run alone: %d case(s), %d passed alone, %d not re-run (core file)",
            chosen.size(), passedAlone.get(), skippedCore.get()));
    }

    private void markRerunResults(String commit, Set<String> rerunCases, Map<String, String> rerunWhy) {
        synchronized (results) {
            for (JSONObject r : results) {
                if (!commit.equals(r.optString("commit")) || r.has("batch") || !rerunCases.contains(r.optString("test"))) {
                    continue;
                }
                String why = rerunWhy.getOrDefault(commit + "|" + r.optString("test"), "nok in its CTP batch");
                r.put("batchVerdict", why);
                if ("pass".equals(r.optString("status")) && why.startsWith("nok")) {
                    r.put("flaky", true);
                    String msg = r.optString("message", "");
                    r.put("message", why + "; passed when run alone" + (msg.isEmpty() ? "" : ". " + msg));
                }
            }
        }
    }

    private void distributeTestsLegacy(Map<String, String> builtPackages, JSONArray tests,
                                       Map<String, Integer> workerCapacities, Map<String, AtomicInteger> dispatchCounts,
                                       String buildType, String testRequestId, int totalTestExecutions,
                                       Set<String> testersUsed) {
        if (isCancelRequested()) {
            taskLogger.warning("Cancellation requested; skipping legacy test distribution");
            return;
        }
        ConcurrentLinkedQueue<TestJob> pendingJobs = new ConcurrentLinkedQueue<>();
        AtomicInteger globalTestIndex = new AtomicInteger(0);

        // Build job queue
        for (Map.Entry<String, String> entry : builtPackages.entrySet()) {
            String commit = entry.getKey();
            String buildPackage = entry.getValue();
            if (buildPackage == null || buildPackage.isEmpty()) {
                for (int i = 0; i < tests.length(); i++) {
                    results.add(new JSONObject()
                        .put("commit", commit)
                        .put("test", tests.getString(i))
                        .put("status", "build_failed")
                        .put("message", "Build failed for commit " + commit));
                }
                continue;
            }

            for (int i = 0; i < tests.length(); i++) {
                String testPath = normalizeTestPathForDistribution(tests.getString(i));
                pendingJobs.offer(new TestJob(commit, buildPackage, testPath));
            }
        }

        // Create thread pool with total capacity
        int totalSlots = Math.max(1, workerCapacities.values().stream().mapToInt(Integer::intValue).sum());
        ExecutorService testPool = Executors.newFixedThreadPool(totalSlots);
        List<Future<Void>> slotFutures = new ArrayList<>();

        // Create worker threads
        for (String worker : workerCapacities.keySet()) {
            int capacity = workerCapacities.get(worker);
            for (int slot = 0; slot < capacity; slot++) {
                final String finalWorker = worker;
                final int slotIndex = slot;
                slotFutures.add(testPool.submit(() -> {
                    while (true) {
                        if (isCancelRequested()) {
                            break;
                        }
                        if (pendingJobs.isEmpty()) {
                            break;
                        }
                        // A slot of this worker in the Builder's ledger, shared fairly with the
                        // other requests running, before taking the next job
                        SlotArbiter.Lease lease = acquireSlot(finalWorker, false, pendingJobs::isEmpty);
                        if (lease == null) {
                            break;  // cancelled, or the other slots took the last jobs
                        }
                        try {
                            TestJob job = pendingJobs.poll();
                            if (job == null) break;

                            int testNumber = globalTestIndex.incrementAndGet();
                            dispatchCounts.get(finalWorker).incrementAndGet();
                            taskLogger.info(String.format(
                                "Dispatching test %d/%d: %s (commit %s) → worker %s (slot %d)",
                                testNumber, totalTestExecutions, job.testPath,
                                job.commit.substring(0, Math.min(7, job.commit.length())),
                                finalWorker, slotIndex));

                            try {
                                if (testRequestId != null) {
                                    RequestContext.setRequestId(testRequestId);
                                }
                                // Track that this tester received a test for this requestId
                                testersUsed.add(finalWorker);
                                this.currentCommit = job.commit;
                                this.currentTest = job.testPath;
                                JSONObject testResult = runTest(job.commit, job.buildPackage, job.testPath,
                                    finalWorker, this.baselineKey, buildType);
                                testResult.remove(RESPONSE_UNCERTAIN);  // the smart-scheduling caller's only
                                results.add(testResult);
                            } catch (CancelledException e) {
                                taskLogger.warning("Cancellation requested; stopping legacy test dispatch");
                                break;
                            } catch (Exception e) {
                                taskLogger.log(Level.WARNING, "Test execution threw", e);
                                results.add(new JSONObject()
                                    .put("commit", job.commit)
                                    .put("test", job.testPath)
                                    .put("status", "error")
                                    .put("message", e.getMessage()));
                            } finally {
                                testsCompleted.incrementAndGet();
                                RequestContext.clear();
                            }
                        } finally {
                            releaseSlot(lease);
                        }
                    }
                    return null;
                }));
            }
        }

        // Wait for completion (allow early cancellation)
        for (Future<Void> f : slotFutures) {
            while (true) {
                if (isCancelRequested()) {
                    f.cancel(true);
                    break;
                }
                try {
                    f.get(1, TimeUnit.SECONDS);
                    break;
                } catch (TimeoutException e) {
                    // poll until done or cancelled
                } catch (Exception e) {
                    taskLogger.log(Level.WARNING, "Test dispatcher error", e);
                    break;
                }
            }
        }
        if (isCancelRequested()) {
            testPool.shutdownNow();
        } else {
            testPool.shutdown();
        }

        // Log utilization summary
        taskLogger.info("Dynamic tester utilization summary:");
        for (Map.Entry<String, AtomicInteger> entry : dispatchCounts.entrySet()) {
            String worker = entry.getKey();
            taskLogger.info(String.format("  Worker %s (%s) handled %d tests (capacity=%d)",
                worker,
                isLocalTester(worker) ? "local" : "remote",
                entry.getValue().get(),
                workerCapacities.get(worker)));
        }
    }

    /** Keeps the result of a test that was sent to a tester; sent: {@link RegressionRequest#sent}. */
    private void addResult(Assignment a, int sent, JSONObject result) {
        results.add(regression == null ? result
            : regression.finished(a.getTargetNodeId(), a.getTestKey(), sent, result, System.currentTimeMillis()));
    }

    /**
     * What a case took goes into the profile. Not from a repeat, which had its tester nearly to itself.
     */
    private void learn(CaseProfile profile, String buildType, String test, NodeSnapshot tester, JSONObject result) {
        try {
            JSONObject used = result.getJSONObject(RegressionOptions.FIELD).optJSONObject("used");
            if (used == null || tester == null || regression.options.alone()) return;
            profile.ran(CaseProfile.type(buildType), test, tester.getMachineKind(), "pass".equals(result.optString("status")), used.optLong("ms"),
                used.optDouble("cpuPct", -1), used.optDouble("meanMb", -1), used.optDouble("peakMb", -1), System.currentTimeMillis());
            if (testsCompleted.get() % 200 == 199) profile.save();
        } catch (RuntimeException e) {
            taskLogger.log(Level.WARNING, "What " + test + " took is not kept; its result is", e);
        }
    }

    /**
     * Smart scheduling distribution: uses scheduler for intelligent test placement.
     */
    private void distributeTestsWithSmartScheduling(Map<String, String> builtPackages, JSONArray tests,
                                                     List<String> workerIps, String buildType, String testRequestId,
                                                     Map<String, Integer> workerCapacities, Map<String, Integer> workerPeakCaps,
                                                     Set<String> testersUsed) {
        if (isCancelRequested()) {
            taskLogger.warning("Cancellation requested; skipping smart scheduling");
            return;
        }
        taskLogger.info("[Smart Scheduling] Initializing scheduler...");

        // Load test profiles for heavy test classification from Tester's WAL system
        // The WAL system exports latest.json.gz every 5 minutes with all test statistics
        java.nio.file.Path walStatsPath = config.getTesterProfilesDir().resolve("latest.json.gz");
        taskLogger.info("[Smart Scheduling] Loading profiles from WAL stats: " + walStatsPath);
        
        TestProfileLoader profileLoader = new TestProfileLoader(walStatsPath);
        Map<String, TestProfile> testProfiles = profileLoader.load();
        taskLogger.info("[Smart Scheduling] Loaded " + testProfiles.size() + " test profiles");
        taskLogger.info("[Smart Scheduling] " + HeavyProfiler.summarize(testProfiles));

        // Compute elephant threshold from profiles (P75 of durations, min 60s)
        long elephantThresholdMs = ElephantThresholdCalculator.computeFromProfiles(
            testProfiles.values(), 
            config.getElephantMinMs()
        );
        taskLogger.info("[Smart Scheduling] Elephant threshold: " + elephantThresholdMs + "ms");

        // NOTE: Demand inflation is DISABLED - it kills throughput by artificially inflating
        // resource predictions and causing hasResourceHeadroom() to reject test placements.
        // Heavy classification is used ONLY for queue ordering and soft scoring preference.

        // One tester directory, slot ledger and set of tester limits for every request of this
        // Builder (ClusterScheduler): the request's own scheduler still picks which test goes where
        // by the tests' profiles, but a tester's slots are shared with the other requests running.
        ClusterScheduler cluster = clusterScheduler();
        SlotArbiter arbiter = cluster.arbiter();
        TesterLimits testerLimits = cluster.limits();
        final String slotRequest = requestKey();
        List<String> schedulerNodes = normalizeTesterNodes(workerIps);
        final long miceThreshold = config.getSchedulingMiceThresholdMs();

        // How slow a tester's disk is for a regression case (NodeSnapshot.getSlowDisk); of one that takes no tests: as slow as can be.
        // One tester alone is no choice
        java.util.function.ToIntFunction<String> slowDisk = node -> {
            if (regression == null || schedulerNodes.size() == 1) return 0;
            NodeSnapshot healthy = cluster.directory().getHealthyNode(node);
            return healthy == null ? 2 : healthy.getSlowDisk();
        };

        // Load penalty from every request's tests on the node, not only this request's
        ScoreFunction.NodeLoadProvider loadProvider = nodeId -> {
            String workerKey = extractWorkerKey(nodeId);
            int capacity = Math.max(1, testerLimits.caps(workerKey).heavy);
            double basePenalty = 0.2 * (arbiter.inflight(workerKey) / (double) capacity);
            double elephantPenalty = config.getSchedulingElephantLoadPenalty()
                * (arbiter.inflightHeavy(workerKey) / (double) capacity);
            return basePenalty + elephantPenalty + 1e6 * slowDisk.applyAsInt(nodeId);  // more than all the rest of a score
        };

        java.util.function.BiPredicate<String, TestInstance> takesNow = (node, test) -> arbiter.canPlace(node, slotRequest, test, false)
            && (regression == null || regression.admits(node, arbiter.held(slotRequest, node), System.currentTimeMillis())
                && !regression.leftToQuicker(node, schedulerNodes, slowDisk, System.currentTimeMillis()));
        // regression_scheduling=fleet: a regression request has a scheduler of its own kind
        final CaseProfile caseProfile = regression == null ? null : cluster.profile();
        final FleetScheduler fleet = regression == null || !config.isRegressionFleet() ? null
            : new FleetScheduler(cluster.fleet(), schedulerNodes, new FleetScheduler.Testers() {
                @Override
                public NodeSnapshot healthy(String node) {
                    return cluster.directory().getHealthyNode(node);
                }

                @Override
                public boolean takes(String node) {
                    return takesNow.test(node, null);
                }

                @Override
                public boolean rests(String node) {
                    long now = System.currentTimeMillis();
                    return regression.rests(node, now) || regression.leftToQuicker(node, schedulerNodes, slowDisk, now);
                }

                @Override
                public int limit(String node) {
                    return testerLimits.quietLimit(node);
                }
            }, caseProfile.view(CaseProfile.type(buildType), regression.options::knownMs), regression.options.maxPerTester,
                () -> System.nanoTime() / 1_000_000);   // the wall clock can jump

        cluster.useNodes(schedulerNodes);
        if (regression != null && regression.options.testerMaxTests > 0) {
            testerLimits.keepQuiet(slotRequest, schedulerNodes, regression.options.testerMaxTests);
        }
        try {
            NodeDirectory sharedDirectory = cluster.directory();
            // Seed snapshots before offering thousands of tests
            sharedDirectory.pollNow();
            // This request's view: its testers, and only those with a free slot in the ledger that take
            // the test now (no heavy test beside a compile on the same host; a VM kept for its request)
            NodeDirectory nodeDirectory = sharedDirectory.view(schedulerNodes, takesNow);
            if (nodeDirectory.getHealthyNodes().isEmpty()) {
                try {
                    Thread.sleep(Math.max(1000, config.getSchedulingNodePollIntervalSeconds() * 1000));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }

            ScoreFunction scoreFunction = new ScoreFunction(
                config.getSchedulingWeightPressure(),
                config.getSchedulingWeightDuration(),
                config.getSchedulingWeightImageCache(),
                config.getSchedulingWeightPackageCache(),
                config.getSchedulingWeightAgeBoost(),
                config.getSchedulingWeightHeavy(),  // w6: heavy test penalty
                config.getSchedulingWeightIo(),
                config.getSchedulingWeightCpu(),
                config.getSchedulingWeightMem(),
                config.getSchedulingWeightNet(),
                loadProvider
            );

            // Use computed elephant threshold for queue separation
            ReadyQueue readyQueue = new ReadyQueue(elephantThresholdMs);
            SchedulerService scheduler = fleet != null ? fleet
                : new SchedulerService(nodeDirectory, scoreFunction, readyQueue, config.getSchedulingElephantWeight(), config);

            // Normalize tests once for scoring and instance creation
            List<String> normalizedTests = new ArrayList<>();
            for (int i = 0; i < tests.length(); i++) {
                normalizedTests.add(normalizeTestPathForDistribution(tests.getString(i)));
            }

            // Without its predictions a suite would run for hours in a poor order and with every case at the default
            // size: a tester that is slow just now is asked again, for a minute in all
            final long askUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);

            // Build test instances
            List<TestInstance> testInstances = new ArrayList<>();
            for (Map.Entry<String, String> entry : builtPackages.entrySet()) {
                String commit = entry.getKey();
                String buildPackage = entry.getValue();
                if (isCancelRequested()) {
                    taskLogger.warning("Cancellation requested; stopping test instance build");
                    break;
                }

                if (buildPackage == null || buildPackage.isEmpty()) {
                    for (int i = 0; i < tests.length(); i++) {
                        results.add(new JSONObject()
                            .put("commit", commit)
                            .put("test", tests.getString(i))
                            .put("status", "build_failed")
                            .put("message", "Build failed for commit " + commit));
                    }
                    continue;
                }

                // Each tester keeps its own run history, and any one of them may be down or new: ask
                // every reachable tester and keep the most confident prediction per test.
                Map<String, ScorePrediction> scorePredictions = new HashMap<>();
                String baselineToken = (this.baselineKey != null && !this.baselineKey.trim().isEmpty())
                    ? this.baselineKey
                    : "unknown";
                List<String> scorers = new ArrayList<>();
                for (String node : schedulerNodes) {
                    if (nodeDirectory.getSnapshot(node) != null) {
                        scorers.add(node);
                    }
                }
                if (scorers.isEmpty()) {
                    scorers.addAll(schedulerNodes);
                }
                for (String scorerNode : scorers) {
                    for (Map.Entry<String, ScorePrediction> e : fetchScorePredictions(scorerNode, commit, baselineToken, normalizedTests, 5_000, askUntil).entrySet()) {
                        ScorePrediction known = scorePredictions.get(e.getKey());
                        if (known == null || e.getValue().confidence > known.confidence) {
                            scorePredictions.put(e.getKey(), e.getValue());
                        }
                    }
                }

                for (String testPath : normalizedTests) {
                    if (isCancelRequested()) {
                        break;
                    }
                    ScorePrediction pred = scorePredictions.get(testPath);

                    // Create test instance with default predictions (actual prediction would query /score endpoint)
                    TestInstance.Builder tib = TestInstance.builder()
                        .testKey(testPath)
                        .commit(commit)
                        .baseline(this.baselineKey != null && !this.baselineKey.trim().isEmpty() ? this.baselineKey : "unknown")
                        .buildPackage(buildPackage)
                        // a case of a regression run must get its result, however big it looks
                        .takesIdleNode(regression != null);

                    long expectedMs = pred == null ? 0 : pred.tpredMs;
                    if (regression != null) {
                        expectedMs = regression.options.expectedMs(testPath, expectedMs, pred == null ? 0 : pred.confidence);
                    }
                    if (expectedMs > 0) {
                        tib.predictedDurationMs(expectedMs);
                    }
                    if (pred != null) {
                        if (pred.cpuPct >= 0) {
                            tib.predictedCpuPct(pred.cpuPct);
                        }
                        if (pred.memMb >= 0) {
                            tib.predictedMemMb(pred.memMb);
                        }

                        // Prefer separate I/O read/write values if available (from score endpoint)
                        // Fall back to combined ioMbPerSec if separate values not available
                        boolean hasSeparateIoValues = pred.ioReadMbPerSec >= 0 && pred.ioWriteMbPerSec >= 0;
                        if (hasSeparateIoValues) {
                            tib.predictedIoReadMbPerSec(pred.ioReadMbPerSec);
                            tib.predictedIoWriteMbPerSec(pred.ioWriteMbPerSec);
                        } else if (pred.ioMbPerSec >= 0) {
                            // Fallback: use combined value (Builder will auto-split 50/50)
                            tib.predictedIoMbPerSec(pred.ioMbPerSec);
                        }

                        // IOPS predictions can be disabled via config (use_iops_predictions=false)
                        // Disabled by default until node capacity is increased or predictions are calibrated
                        if (config.useIopsPredictions() && pred.iops > 0) {
                            tib.predictedIops(pred.iops);
                        }
                        if (pred.netMbPerSec >= 0) {
                            tib.predictedNetMbPerSec(pred.netMbPerSec);
                        }
                        if (pred.confidence >= 0) {
                            tib.confidence(pred.confidence);
                        }
                    }

                    // Apply heavy test classification from profile (for queue ordering and soft scoring only)
                    // NOTE: We do NOT inflate demands - that kills throughput by making hasResourceHeadroom()
                    // think nodes are more loaded than they are. Heavy classification is used only for:
                    // 1. Queue ordering: HEAVY/EXTREME tests go to elephant queue (start early)
                    // 2. Soft scoring: small nudge to spread heavy tests across nodes when possible
                    TestProfile profile = TestProfileLoader.getOrDefault(testProfiles, testPath);
                    tib.fromProfile(profile);
                    // Without a confident prediction the test would be sized at the 512MB default here and
                    // on the tester; a test whose profile shows it uses more must be sized by that instead.
                    if ((pred == null || pred.confidence <= 0.0) && profile != null
                            && profile.getAvgMemMb() > (pred != null && pred.memMb > 0 ? pred.memMb : 512.0)) {
                        tib.predictedMemMb(profile.getAvgMemMb());
                    }

                    TestInstance instance = tib.build();
                    testInstances.add(instance);
                }
            }

            // Log how many tests are classified as heavy (HEAVY or EXTREME)
            int heavyCandidates = 0;
            int extremeCandidates = 0;
            for (TestInstance ti : testInstances) {
                if (ti.isHeavy()) {
                    heavyCandidates++;
                    if (ti.isExtreme()) {
                        extremeCandidates++;
                    }
                }
            }
            taskLogger.info(String.format(
                    "[Smart Scheduling] Heavy tests: %d HEAVY + %d EXTREME = %d/%d total (threshold=%dms)",
                    heavyCandidates - extremeCandidates,
                    extremeCandidates,
                    heavyCandidates,
                    testInstances.size(),
                    elephantThresholdMs));

            taskLogger.info("[Smart Scheduling] Offering " + testInstances.size() + " tests to scheduler");
            if (isCancelRequested()) {
                taskLogger.warning("Cancellation requested; skipping scheduler offer");
                return;
            }
            scheduler.offer(testInstances);
            if (regression != null) regression.offered(testInstances.size(), schedulerNodes, fleet == null ? 0 : REGRESSION_START_WITHIN_MS + 3_000L);

            // This request runs at most as many tests at once as its testers' peak limits add up to;
            // how many it actually gets is its fair share of the slots (SlotArbiter)
            int totalPeak = workerPeakCaps.values().stream().mapToInt(Integer::intValue).sum();
            if (totalPeak <= 0) {
                totalPeak = Math.max(1, workerIps.size());
            }
            if (regression != null && regression.options.maxPerTester > 0) {
                totalPeak = Math.min(totalPeak, regression.options.maxPerTester * schedulerNodes.size());
            }
            SmartDispatch dispatch = new SmartDispatch(slotRequest, schedulerNodes, scheduler, arbiter, totalPeak,
                TimeUnit.SECONDS.toMillis(config.getSchedulingStallTimeoutSeconds()), miceThreshold,
                this::isCancelRequested, taskLogger, this::releaseSlot);
            SmartDispatch.Result outcome = dispatch.run(heavyCandidates, testInstances.size(), a -> {
                // Keep the port: two testers can share a host (e.g. Docker on 8090 and a VM-mode
                // tester published on another port), and runTest/finalize parse "host:port".
                String workerIp = extractWorkerKey(a.getTargetNodeId());
                boolean released = false;  // the tester confirmed the slot free by responding
                boolean refused = false;   // it did not start the case: another tester gets it
                int sent = regression == null ? 0 : regression.sent(a.getTargetNodeId());
                try {
                    if (testRequestId != null) {
                        RequestContext.setRequestId(testRequestId);
                    }
                    if (isCancelRequested()) {
                        return;
                    }
                    // Track that this tester received a test for this requestId
                    testersUsed.add(workerIp);
                    this.currentCommit = a.getCommit();
                    this.currentTest = a.getTestKey();
                    JSONObject testResult = runTest(a.getCommit(), a.getTest().getBuildPackage(),
                        a.getTestKey(), workerIp, this.baselineKey, buildType, a.getTest());
                    released = !testResult.optBoolean(RESPONSE_UNCERTAIN, false);
                    testResult.remove(RESPONSE_UNCERTAIN);
                    if (fleet != null && testResult.has(RegressionOptions.NO_ROOM)) {
                        refused = true;
                        regression.refused(a.getTargetNodeId());
                        fleet.refused(a.getTest(), testResult.optString(RegressionOptions.NO_ROOM));
                        return;
                    }
                    if (regression != null && !RegressionRequest.isFault(testResult)) {
                        if (fleet != null) fleet.over(a.getTest());
                        learn(caseProfile, buildType, a.getTestKey(), cluster.directory().getSnapshot(a.getTargetNodeId()), testResult);
                    }
                    addResult(a, sent, testResult);
                } catch (CancelledException e) {
                    taskLogger.warning("Cancellation requested; stopping smart scheduling test");
                } catch (Exception e) {
                    taskLogger.log(Level.WARNING, "[Smart Scheduling] Test execution error", e);
                    addResult(a, sent, new JSONObject()
                        .put("commit", a.getCommit())
                        .put("test", a.getTestKey())
                        .put("status", "error")
                        .put("message", e.getMessage()));
                } finally {
                    if (!refused) testsCompleted.incrementAndGet();
                    RequestContext.clear();
                    // scheduling_slot_accounting=exact: its reservation is free from now on. The fleet has books of its own and never took one here
                    if (fleet == null) nodeDirectory.recordCompletion(a.getTargetNodeId(), a.getTest(), released);
                }
            }, (unplaced, reason) -> {
                if (regression != null) {
                    // They have no result, and the runner sends them again
                    failure = unplaced.size() + " case(s) not run: " + reason;
                    return;
                }
                for (TestInstance t : unplaced) {
                    results.add(new JSONObject()
                        .put("commit", t.getCommit())
                        .put("test", t.getTestKey())
                        .put("status", "error")
                        .put("message", reason));
                }
            });

            taskLogger.info("[Smart Scheduling] Completed: assigned " + outcome.assigned + " tests");
        } finally {
            testerLimits.quietEnds(slotRequest);
            if (fleet != null) {
                fleet.close();
                if (!fleet.refusals().isEmpty()) taskLogger.info("[Smart Scheduling] Cases that testers did not start at once: " + fleet.refusals());
            }
            if (caseProfile != null) caseProfile.save();
            arbiter.kick();
            cluster.releaseNodes(schedulerNodes);
        }
    }

    private static final class TestJob {
        private final String commit;
        private final String buildPackage;
        private final String testPath;

        private TestJob(String commit, String buildPackage, String testPath) {
            this.commit = commit;
            this.buildPackage = buildPackage;
            this.testPath = testPath;
        }
    }

    /**
     * Ensures smart scheduling polls the actual tester port even if the request
     * only supplied bare IPs (legacy behavior).
     */
    private List<String> normalizeTesterNodes(List<String> workerIps) {
        return workerIps.stream()
            .map(ip -> ip.contains(":") ? ip : ip + ":" + config.getTesterPort())
            .distinct()
            .collect(Collectors.toList());
    }

    /**
     * Capacity of a scheduler node. Node ids are always "host:port"; workerCapacities is keyed by
     * the request's workerIps, which may omit the default tester port.
     */
    private int capacityFor(Map<String, Integer> workerCapacities, String nodeId) {
        Integer cap = workerCapacities.get(nodeId);
        String defaultPortSuffix = ":" + config.getTesterPort();
        if (cap == null && nodeId.endsWith(defaultPortSuffix)) {
            cap = workerCapacities.get(nodeId.substring(0, nodeId.length() - defaultPortSuffix.length()));
        }
        return cap != null ? cap : config.getMaxConcurrentTests();
    }

    /**
     * Key for a scheduler node's in-flight counters and dispatch: its full "host:port" id, so two
     * testers on one host stay distinct.
     */
    private String extractWorkerKey(String nodeId) {
        return nodeId == null ? "" : nodeId.trim();
    }

    /**
     * Calls tester /score endpoint to fetch predictions, including IOPS, for the given tests.
     * A tester that takes the connection and does not answer in time is asked again until askUntil (System.nanoTime).
     * Returns an empty map on failure to keep scheduling resilient.
     */
    private Map<String, ScorePrediction> fetchScorePredictions(String scorerNode, String commit, String baseline,
                                                               List<String> tests, int answerMs, long askUntil) {
        Map<String, ScorePrediction> out = new HashMap<>();
        if (scorerNode == null || scorerNode.isEmpty() || tests == null || tests.isEmpty()) {
            return out;
        }
        boolean connected = false;
        try {
            URL url = new URL("http://" + scorerNode + "/score");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(answerMs);
            conn.setDoOutput(true);
            conn.connect();
            connected = true;

            JSONObject req = new JSONObject();
            req.put("commit", commit);
            req.put("baseline", baseline);
            JSONArray arr = new JSONArray();
            for (String t : tests) {
                arr.put(t);
            }
            req.put("tests", arr);
            if (regression != null) {
                req.put("series", RegressionOptions.statsSeries(request.optString("buildType", "release")));
            }

            byte[] payload = req.toString().getBytes("UTF-8");
            conn.getOutputStream().write(payload);
            conn.getOutputStream().flush();

            int code = conn.getResponseCode();
            if (code != 200) {
                taskLogger.warning("[Smart Scheduling] /score returned non-200 (" + code + ") from " + scorerNode);
                return out;
            }

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }
            JSONObject resp = new JSONObject(sb.toString());
            if (!resp.has("predictions")) {
                return out;
            }
            JSONObject preds = resp.getJSONObject("predictions");
            for (String key : preds.keySet()) {
                JSONObject p = preds.getJSONObject(key);
                ScorePrediction sp = new ScorePrediction();
                sp.tpredMs = (long) p.optDouble("tpred_ms", -1.0);
                sp.cpuPct = p.optDouble("cpu_pct", -1.0);
                sp.memMb = p.optDouble("mem_mb", -1.0);
                sp.ioMbPerSec = p.optDouble("io_mb_s", -1.0);

                // Parse separate I/O read/write values from score endpoint (in bytes/sec)
                // Convert from bytes/sec to MB/s for consistency with other metrics
                if (p.has("ioReadBytesPerSec")) {
                    sp.ioReadMbPerSec = p.getDouble("ioReadBytesPerSec") / (1024.0 * 1024.0);
                } else {
                    sp.ioReadMbPerSec = -1.0;
                }
                if (p.has("ioWriteBytesPerSec")) {
                    sp.ioWriteMbPerSec = p.getDouble("ioWriteBytesPerSec") / (1024.0 * 1024.0);
                } else {
                    sp.ioWriteMbPerSec = -1.0;
                }

                sp.iops = p.optDouble("iops", -1.0);
                sp.netMbPerSec = p.optDouble("net_mb_s", -1.0);
                sp.confidence = p.optDouble("confidence", -1.0);
                out.put(key, sp);
            }
        } catch (Exception e) {
            if (connected && e instanceof java.net.SocketTimeoutException && System.nanoTime() - askUntil < 0 && !isCancelRequested()) {
                return fetchScorePredictions(scorerNode, commit, baseline, tests, answerMs, askUntil);
            }
            taskLogger.warning("[Smart Scheduling] Failed to fetch /score predictions from " + scorerNode + ": " + e.getMessage());
        }
        return out;
    }

    private static final class ScorePrediction {
        long tpredMs;
        double cpuPct;
        double memMb;
        double ioMbPerSec;
        double ioReadMbPerSec;
        double ioWriteMbPerSec;
        double iops;
        double netMbPerSec;
        double confidence;
    }
}
