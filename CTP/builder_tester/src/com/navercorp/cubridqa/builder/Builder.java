/**
 * Copyright (c) 2016, Search Solution Corporation. All rights reserved.
 */
package com.navercorp.cubridqa.builder;

import com.navercorp.cubridqa.builder.logging.RequestIds;
import com.navercorp.cubridqa.builder.docker.DockerLabels;
import com.navercorp.cubridqa.builder.consumer.ConsumerHandler;
import com.navercorp.cubridqa.builder.consumer.ConsumerPool;
import com.navercorp.cubridqa.builder.concurrency.BuildGate;
import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.git.TcPinLookup;
import com.navercorp.cubridqa.builder.git.TcPinTable;
import com.navercorp.cubridqa.builder.git.TcSelection;
import com.navercorp.cubridqa.builder.regression.CaseFiles;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.RegressionRequests;
import com.navercorp.cubridqa.builder.regression.ShellPlan;
import com.navercorp.cubridqa.builder.scheduler.ClusterScheduler;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.logging.*;
import com.sun.net.httpserver.*;
import org.json.JSONObject;
import org.json.JSONArray;
import com.navercorp.cubridqa.builder.logging.*;
import com.navercorp.cubridqa.builder.docker.DockerUtils;
import com.navercorp.cubridqa.builder.tester.TestRequestValidator;
import com.navercorp.cubridqa.builder.tester.TestRequestValidator.ValidationResult;

/**
 * Builder - Receives build requests and builds CUBRID at specified commits
 * 
 * This service receives HTTP requests to build CUBRID at multiple commits
 * concurrently using Docker containers. Built packages are then sent to the
 * Tester service for testing.
 */
public class Builder {
    private static final Logger logger = Logger.getLogger(Builder.class.getName());
    // Requests run at once: max_concurrent_requests (default 1, one after the other as before).
    // Their tests share the testers through the Builder-wide slot ledger (ClusterScheduler) and
    // their compiles take turns (BuildGate); more requests wait in pendingRequests.
    private final int maxConcurrentRequests;
    private final int maxConcurrentBulkRequests;
    // Running requests that count as bulk (isBulkRequest)
    private final Set<String> bulkTasks = ConcurrentHashMap.newKeySet();
    // Running requests of QAHome's regression: they last hours and take no place of the others (canStartLocked)
    private final Set<String> regressionTasks = ConcurrentHashMap.newKeySet();
    // Log rotation and stale-container cleanup, off the request path and one at a time (see
    // scheduleHousekeeping)
    private final ExecutorService housekeeping = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "builder-housekeeping");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.atomic.AtomicBoolean housekeepingPending = new java.util.concurrent.atomic.AtomicBoolean();
    private static final String DEFAULT_CUBRID_BRANCH = "develop";
    // Supported shell testcase roots (request "tests" must start with one of these)
    private static final String[] ALLOWED_SHELL_TEST_ROOTS = new String[] { "shell/", "shell_heavy/", "shell_perf/" };
    // Supported SQL testcase roots (cubrid-testcases repo; requires /cases/ component and .sql suffix)
    private static final String[] ALLOWED_SQL_TEST_ROOTS = new String[] { "sql/" };
    // Custom script attachments safety limits (JSON base64 payloads)
    private static final int MAX_CUSTOM_ATTACHMENTS = 20;
    private static final long MAX_CUSTOM_ATTACHMENTS_BYTES = 5L * 1024 * 1024; // 5MB decoded total
    
    private final BuilderConfig config;
    private final HttpServer server;
    private final ExecutorService buildExecutor;
    private final Map<String, BuilderTask> activeTasks;
    private final BlockingQueue<QueuedBuildRequest> pendingRequests;
    private final DockerBuildManager dockerManager;
    private final LogRotationManager logRotationManager;
    // Guards capacity checks + queue/task transitions to prevent over-admitting tasks under concurrency
    private final Object taskDispatchLock = new Object();
    // Requests that ended without results, newest last: taken off the queue or cancelled through
    // /queue/remove (their logs are deleted), or interrupted by a Builder restart. Without this,
    // /status could only answer not_found for them. Kept in system/ended_requests.jsonl too.
    private static final int MAX_ENDED_REQUESTS = 1000;
    private final Map<String, JSONObject> endedRequests = Collections.synchronizedMap(
        new LinkedHashMap<String, JSONObject>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
                return size() > MAX_ENDED_REQUESTS;
            }
        });
    // Marker files in a request's log directory while this Builder holds it, waiting for a slot or
    // running. The queue and the running tasks live in memory only: after a restart the markers
    // tell which requests the restart dropped (recoverRequestsOfLastRun).
    static final String QUEUED_MARKER = ".bt_queued";
    static final String RUNNING_MARKER = ".bt_running";
    static final String ENDED_REQUESTS_FILE = "ended_requests.jsonl";
    private LogConfig logConfig;
    // Requests of a regression run (request field "regression"): their journals and leases
    private final RegressionRequests regressions;

    public Builder(BuilderConfig config) throws IOException {
        this.config = config;
        List<String> ignoredRunKeys = config.getIgnoredRunSettingKeys();
        if (!ignoredRunKeys.isEmpty()) {
            logger.warning("builder.conf sets " + ignoredRunKeys + ", which have no effect: run settings come from each "
                + "request (runMode/minRuns/maxRuns/timeBudgetMs; defaults until-pass, 1, 1)");
        }
        this.maxConcurrentRequests = config.getMaxConcurrentRequests();
        this.maxConcurrentBulkRequests = config.getMaxConcurrentBulkRequests();
        this.buildExecutor = Executors.newFixedThreadPool(2 * maxConcurrentRequests);   // the regression's places beside the others'
        this.activeTasks = new ConcurrentHashMap<>();
        this.pendingRequests = new LinkedBlockingQueue<>();
        this.dockerManager = new DockerBuildManager(config);
        
        // Initialize logging infrastructure
        this.logConfig = new LogConfig(
            config.getMaxRequestLogs(),
            config.getMaxTarFiles(),
            System.getProperty("user.home") + "/cubrid-testtools/CTP/builder_tester/log",
            config.isRequestGroupingEnabled()
        );
        RequestLogManager.initialize(logConfig);
        this.logRotationManager = new LogRotationManager(logConfig);
        this.regressions = new RegressionRequests(new File(logConfig.getLogRootDir(), "regression"),
                TimeUnit.SECONDS.toMillis(config.getRegressionTesterRestSeconds()), new RegressionRequests.Host() {
            @Override
            public void cancel(String requestId, String why) {
                cancelRegression(requestId, why);
            }

            @Override
            public JSONObject endedRequest(String requestId) {
                return endedRequests.get(requestId);
            }
        });

        // Create HTTP server
        this.server = HttpServer.create(new InetSocketAddress(config.getListenPort()), 0);
        this.server.createContext("/build", new BuildRequestHandler());
        this.server.createContext("/build-single", new SingleBuildHandler());
        this.server.createContext("/status", new StatusHandler());
        this.server.createContext("/health", new HealthCheckHandler());
        this.server.createContext("/tc-pins", new TcPinsHandler());
        this.server.createContext("/download/build/", new BuildDownloadHandler());
        this.server.createContext("/queue/remove", new QueueRemoveHandler());
        // For the runner of a regression run (docs/QAHOME_REGRESSION.md, section 6)
        this.server.createContext("/results", exchange -> answer(exchange, "GET", () -> regressions.results(queryParams(exchange))));
        this.server.createContext("/shell-plan", exchange -> answer(exchange, "POST", () -> shellPlan(new JSONObject(readRequestBody(exchange)))));
        this.server.createContext("/testers", exchange -> answer(exchange, "GET", () -> testersHealth(queryParams(exchange).getOrDefault("ips", ""))));
        // Consumer execution: the runners on QAHome consumer VMs lease cases here
        if (config.isConsumerQueueEnabled()) {
            String consumerUrl = consumerBuilderUrl(config);
            // run_builder_tester.sh and the runner accept http(s)://host:port only
            if (consumerUrl.matches("https?://[A-Za-z0-9.:_-]+")) {
                ConsumerPool.initialize(config, consumerUrl);
            } else {
                logger.severe("Consumer execution disabled: VMs cannot use " + consumerUrl
                    + " as the Builder address; set consumer_builder_url=http://<host>:<port>");
            }
        }
        this.server.createContext("/consumer/", new ConsumerHandler(config));
        
        // Add report handler for viewing test results
        try {
            String logDir = System.getProperty("user.home") + "/cubrid-testtools/CTP/builder_tester/log";
            com.navercorp.cubridqa.builder.report.ReportHandler reportHandler = new com.navercorp.cubridqa.builder.report.ReportHandler(logDir);
            this.server.createContext("/report", reportHandler);
            this.server.createContext("/callback", reportHandler);
            this.server.createContext("/api/log/", reportHandler);
            this.server.createContext("/api/logs/", reportHandler);
        } catch (IOException e) {
            logger.warning("Failed to initialize report handler: " + e.getMessage());
        }
        
        // A pool, not the JDK default (null), which runs every handler on the single dispatcher
        // thread: a /build-single build or a package download to a remote tester would otherwise
        // stall /status, /queue/remove (cancel), /callback and every other request.
        this.server.setExecutor(Executors.newFixedThreadPool(32, r -> {
            Thread t = new Thread(r, "builder-http");
            t.setDaemon(true);
            return t;
        }));
    }

    /**
     * How consumer VMs reach this Builder: consumer_builder_url, else this host's address. The
     * host name often resolves to a loopback address, which the VMs cannot use; then the first
     * non-loopback IPv4 address of an interface that is up.
     */
    private static String consumerBuilderUrl(BuilderConfig config) {
        String configured = config.getConsumerBuilderUrl();
        if (!configured.isEmpty()) {
            return configured;
        }
        String host = null;
        try {
            InetAddress local = InetAddress.getLocalHost();
            if (local instanceof Inet4Address && !local.isLoopbackAddress()) {
                host = local.getHostAddress();
            }
        } catch (IOException ignore) {
            // fall through to the interfaces
        }
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (host != null) {
                    break;
                }
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                        host = address.getHostAddress();
                        break;
                    }
                }
            }
        } catch (IOException ignore) {
            // no usable interface
        }
        return "http://" + (host != null ? host : "localhost") + ":" + config.getListenPort();
    }

    private static boolean isAllowedShellTestPath(String t) {
        if (t == null) return false;
        for (String root : ALLOWED_SHELL_TEST_ROOTS) {
            if (t.startsWith(root)) return true;
        }
        return false;
    }

    /** A path a request may name as an SQL case: sql/**&#47;cases/&lt;name&gt;.sql (also SqlFullSuite's filter). */
    static boolean isAllowedSqlTestPath(String t) {
        if (t == null) return false;
        boolean rootOk = false;
        for (String root : ALLOWED_SQL_TEST_ROOTS) {
            if (t.startsWith(root)) {
                rootOk = true;
                break;
            }
        }
        if (!rootOk) return false;
        if (!t.endsWith(".sql")) return false;
        if (!t.contains("/cases/")) return false;
        // Reject path traversal and other suspicious segments
        if (t.contains("..") || t.contains("//") || t.contains("\\")) return false;
        return true;
    }

    /**
     * Normalizes the request's testType field: explicit "shell"/"sql", or inferred
     * from test paths (all paths under sql/ → sql). The normalized value is written
     * back into the request so downstream components see a concrete type.
     */
    private String normalizeTestType(JSONObject request, boolean buildOnly) {
        String raw = request.optString("testType", "").trim().toLowerCase();
        if (!raw.isEmpty()) {
            if (!raw.equals("shell") && !raw.equals("sql")) {
                throw new IllegalArgumentException("Invalid 'testType': " + raw + ". Must be one of [shell, sql].");
            }
            request.put("testType", raw);
            return raw;
        }
        String inferred = "shell";
        if (!buildOnly && request.optBoolean(SqlFullSuite.REQUEST_FIELD, false)) {
            request.put("testType", "sql");
            return "sql";
        }
        if (!buildOnly && request.has("tests")) {
            try {
                JSONArray tests = request.getJSONArray("tests");
                boolean anyTest = false;
                boolean allSql = true;
                for (int i = 0; i < tests.length(); i++) {
                    String t = String.valueOf(tests.get(i)).trim();
                    if (t.isEmpty() || "custom_script_test".equals(t)) continue;
                    anyTest = true;
                    if (!t.startsWith("sql/")) {
                        allSql = false;
                        break;
                    }
                }
                if (anyTest && allSql) {
                    inferred = "sql";
                    logger.info("Inferred testType=sql from test paths");
                }
            } catch (Exception ignore) {
                // Malformed tests array is reported by the dedicated validation below
            }
        }
        request.put("testType", inferred);
        return inferred;
    }

    private String normalizeSqlTcBranch(JSONObject request) {
        String defaultBranch = config.getSqlTcBranch();
        if (defaultBranch == null || defaultBranch.trim().isEmpty()) {
            defaultBranch = "develop";
        }
        String sqlTcBranch = request.optString("sqlTcBranch", defaultBranch).trim();
        if (sqlTcBranch.isEmpty()) {
            sqlTcBranch = defaultBranch;
        }
        String error = validateGitRefName(sqlTcBranch);
        if (error != null) {
            throw new IllegalArgumentException("Invalid sqlTcBranch '" + sqlTcBranch + "': " + error);
        }
        request.put("sqlTcBranch", sqlTcBranch);
        return sqlTcBranch;
    }


    public void start() {
        // Ensure work directory exists
        File workDir = new File(config.getWorkDir());
        if (!workDir.exists()) {
            workDir.mkdirs();
        }
        
        // Ensure ccache directory structure exists if ccache is enabled
        if (config.isCcacheEnabled()) {
            try {
                File ccacheDir = new File(config.getCcacheDir());
                if (!ccacheDir.exists()) {
                    ccacheDir.mkdirs();
                }
                File ccacheLogsDir = new File(config.getCcacheDir(), "logs");
                if (!ccacheLogsDir.exists()) {
                    ccacheLogsDir.mkdirs();
                }
                File ccacheTmpDir = new File(config.getCcacheDir(), "tmp");
                if (!ccacheTmpDir.exists()) {
                    ccacheTmpDir.mkdirs();
                }
                logger.info("Ccache directory structure initialized at: " + config.getCcacheDir());
            } catch (Exception e) {
                logger.warning("Failed to create ccache directory structure: " + e.getMessage());
            }
        }

        // Initialize Docker environment if enabled
        if (config.useDocker()) {
            try {
                dockerManager.initialize();
                logger.info("Docker build environment initialized");
            } catch (Exception e) {
                logger.warning("Failed to initialize Docker: " + e.getMessage());
                logger.warning("Will use direct build method");
            }
        }
        
        loadEndedRequests();
        recoverRequestsOfLastRun();
        server.start();
        logger.info("Builder service started on port " + config.getListenPort());
        logger.info("Code: " + BuildStamp.describe());
        logger.info("CUBRID source: " + config.getCubridSrcDir());
        logger.info("Work directory: " + config.getWorkDir());
        logger.info("Max concurrent requests: " + maxConcurrentRequests + " (bulk: " + maxConcurrentBulkRequests
            + ", from " + config.getBulkRequestMinCases() + " test executions); compiles: one at a time");
        logger.info("Docker enabled: " + config.useDocker());
        // Requests of the last run queued again by recoverRequestsOfLastRun
        processNextQueuedRequest();
    }
    
    public void stop() {
        server.stop(0);
        housekeeping.shutdownNow();
        buildExecutor.shutdown();
        try {
            if (!buildExecutor.awaitTermination(60, TimeUnit.SECONDS)) {
                buildExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            buildExecutor.shutdownNow();
        }
        logger.info("Builder service stopped");
    }
    
    private class BuildRequestHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method not allowed");
                return;
            }
            
            try {
                // Generate request ID for this build request
                String requestId = RequestContext.generateRequestId();
                
                // Old logs, packages and containers are cleaned up in the background
                scheduleHousekeeping();
                
                // Read request body
                String requestBody = readRequestBody(exchange);
                JSONObject request = new JSONObject(requestBody);
                
                // A runner that did not get its answer sends its request again: the first one goes on
                String takenBefore = regressions.known(RegressionOptions.of(request));
                if (takenBefore != null) {
                    sendTakenBefore(exchange, takenBefore);
                    return;
                }

                // Add request ID to the request object
                request.put("requestId", requestId);

                // Execution mode: "docker" (default) runs cases in containers on the worker nodes;
                // "vm" runs shell cases one at a time on QA VM testers (execution_mode=vm), which
                // the request may name in workerIps or which come from vm_tester_nodes;
                // "consumer" runs them on the QAHome consumer VMs that are idle, through
                // consumer_queue (see ConsumerPool).
                String executionMode = request.optString("executionMode", "docker").trim().toLowerCase(Locale.ROOT);
                if (!"docker".equals(executionMode) && !"vm".equals(executionMode) && !"consumer".equals(executionMode)) {
                    throw new IllegalArgumentException("Invalid executionMode '" + executionMode + "': expected docker, vm or consumer");
                }
                request.put("executionMode", executionMode);
                com.navercorp.cubridqa.builder.tester.ShellStorage.validate(
                    request.optString("shellStorage", "disk"), "docker".equals(executionMode)
                        && "shell".equals(request.optString("testType", "shell"))
                        && !request.optBoolean("buildOnly", false));
                if ("consumer".equals(executionMode) && !request.optBoolean("buildOnly", false)) {
                    if (ConsumerPool.get() == null) {
                        throw new IllegalArgumentException("VM (regression) execution requested, but this Builder has no consumer queue "
                            + "(consumer_activemq_url in builder.conf)");
                    }
                    if (request.has("workerIps") && request.getJSONArray("workerIps").length() > 0) {
                        throw new IllegalArgumentException("VM (regression) execution takes its VMs from the regression queue; remove workerIps");
                    }
                    request.put("workerIps", new JSONArray().put(BuilderTask.CONSUMER_WORKER));
                }
                if ("vm".equals(executionMode) && !request.optBoolean("buildOnly", false)) {
                    if (!request.has("workerIps") || request.getJSONArray("workerIps").length() == 0) {
                        List<String> vmTesters = config.getVmTesterNodes();
                        if (vmTesters.isEmpty()) {
                            throw new IllegalArgumentException("VM execution requested, but no VM testers are configured "
                                + "(vm_tester_nodes in builder.conf) and the request names none in workerIps");
                        }
                        // The configured VM testers that are up: a VM may be down (rebooted, taken
                        // for other work) without failing requests the others can run.
                        List<String> reachable = new ArrayList<>();
                        for (String node : vmTesters) {
                            try {
                                validateTesterReachability(node, "vm");
                                reachable.add(node);
                            } catch (IllegalArgumentException down) {
                                logger.warning("Skipping configured VM tester " + node + ": " + down.getMessage());
                            }
                        }
                        if (reachable.isEmpty()) {
                            throw new IllegalArgumentException("VM execution requested, but none of the configured VM testers "
                                + vmTesters + " is reachable as a VM tester");
                        }
                        request.put("workerIps", new JSONArray(reachable));
                    }
                }

                // Validate request
                validateRequest(request);

                // Extract parameters (commits optional when using prNumber)
                JSONArray commits = request.has("commits") ? request.getJSONArray("commits") : new JSONArray();
                JSONArray tests = request.has("tests") ? request.getJSONArray("tests") : new JSONArray();
                boolean buildOnly = request.optBoolean("buildOnly", false);
                // callbackUrl is passed through to the BuilderTask via the request JSON
                boolean regression = request.has(RegressionOptions.FIELD);
                if (!regression) {
                    request.getString("callbackUrl");
                }
                
                // Support both workerIp (singular) and workerIps (array) for backward compatibility
                JSONArray workerIps = new JSONArray();
                if (!buildOnly) {
                    if (request.has("workerIps")) {
                        workerIps = request.getJSONArray("workerIps");
                        if (workerIps.length() == 0) {
                            throw new IllegalArgumentException("workerIps array cannot be empty");
                        }
                    } else {
                        // Backward compatibility: convert single workerIp to array
                        String workerIp = request.optString("workerIp", "localhost");
                        workerIps = new JSONArray().put(workerIp);
                    }
                }
                
                // buildType is used by BuilderTask via the request JSON
                @SuppressWarnings("unused")
                String buildType = request.optString("buildType", "release");
                
                // Check tester reachability for all worker IPs
                if (!buildOnly && !"consumer".equals(executionMode)) {
                    for (int i = 0; i < workerIps.length(); i++) {
                        validateTesterReachability(workerIps.getString(i), executionMode);
                    }
                }
                
                if (regression) {
                    takenBefore = regressions.take(requestId, request);
                    if (takenBefore != null) {
                        sendTakenBefore(exchange, takenBefore);
                        return;
                    }
                }

                // Record the request in metadata (with secrets redacted) once it is accepted: recording
                // it before the checks above left a request folder behind for every rejected request.
                logRotationManager.recordRequest(requestId, sanitizeRequestForLog(request));

                // Log request with request ID
                if (buildOnly) {
                    JSONObject upload = request.getJSONObject("buildUpload");
                    String remoteDirLog = upload.optString("remoteDir", "").trim();
                    if (remoteDirLog.isEmpty()) {
                        remoteDirLog = "~";
                    }
                    if (request.has("prNumber")) {
                        logger.info(String.format("[%s] Received build-only PR request for PR #%s (upload to %s:%d%s)",
                            requestId,
                            request.get("prNumber").toString(),
                            upload.optString("host", "unknown"),
                            upload.optInt("port", 22),
                            remoteDirLog));
                    } else {
                        logger.info(String.format("[%s] Received build-only request for %d commits (upload to %s:%d%s)",
                            requestId,
                            commits.length(),
                            upload.optString("host", "unknown"),
                            upload.optInt("port", 22),
                            remoteDirLog));
                    }
                } else if (request.has(OfficialBuilds.REQUEST_FIELD)) {
                    logger.info(String.format("[%s] Received request for official build(s) %s and %s",
                        requestId, request.getJSONArray(OfficialBuilds.REQUEST_FIELD).join(", ").replace("\"", ""),
                        request.optBoolean(SqlFullSuite.REQUEST_FIELD, false) ? "the full SQL suite" : tests.length() + " tests"));
                } else if (request.has("prNumber")) {
                    logger.info(String.format("[%s] Received PR build request for PR #%s and %d tests",
                        requestId, request.get("prNumber").toString(), tests.length()));
                } else {
                    logger.info(String.format("[%s] Received build request for %d commits and %d tests",
                        requestId, commits.length(), tests.length()));
                }
                
                // Create task ID (use request ID as task ID)
                String taskId = requestId;
                
                // Capacity check + queue/task admission must be atomic to prevent over-admission
                synchronized (taskDispatchLock) {
                    RegressionRequest taken = regressions.get(taskId);
                    if (taken != null && taken.isStopping()) {
                        // /queue/remove finds a request by its run and key as soon as it is taken
                        logger.info("[" + taskId + "] Cancelled before it was queued");
                        regressions.ended(taskId, "cancelled", null);
                        logRotationManager.deleteRequestLogDir(taskId);
                        sendJsonResponse(exchange, 202, new JSONObject().put("status", "accepted").put("taskId", taskId)
                            .put("message", "Cancelled before it was queued"));
                        return;
                    }
                    // Queue the request if at capacity, or if others are already waiting: requests
                    // start in arrival order (a slot freed by a finishing task belongs to the
                    // head of the queue, which processNextQueuedRequest starts).
                    if (!canStartLocked(taskId, request) || anyQueuedCanStartLocked()) {
                        QueuedBuildRequest queuedRequest = new QueuedBuildRequest(taskId, request);
                        pendingRequests.offer(queuedRequest);
                        markRequestState(taskId, QUEUED_MARKER);

                        // Calculate queue position (1-based)
                        int queuePosition = pendingRequests.size();

                        logger.info(String.format("[%s] Build request queued at position %d (running: %d/%d, regression %d, bulk %d/%d)",
                            requestId, queuePosition, activeTasks.size() - regressionTasks.size(), maxConcurrentRequests,
                            regressionTasks.size(), bulkTasks.size(), maxConcurrentBulkRequests));

                        JSONObject response = new JSONObject()
                            .put("status", "queued")
                            .put("taskId", taskId)
                            .put("queuePosition", queuePosition)
                            .put("message", "Build request queued - will start when capacity available");

                        // Start the queue head if a slot is free (a task just finished)
                        processNextQueuedRequest();
                        sendJsonResponse(exchange, 202, response);
                        return;
                    }

                    // Admit task
                    submitTaskLocked(taskId, request);
                }

                // Send accepted response
                JSONObject response = new JSONObject()
                    .put("status", "accepted")
                    .put("taskId", taskId)
                    .put("message", "Build request received and processing");

                sendJsonResponse(exchange, 202, response);
                
            } catch (Exception e) {
                // A request the validation refused, or a body that is not the JSON it must be, is the
                // client's error (400). As SEVERE with a stack trace, they were every SEVERE line of a
                // week's log; and a failure of the Builder itself was answered 400 as well.
                boolean clientError = e instanceof IllegalArgumentException || e instanceof org.json.JSONException;
                if (clientError) {
                    logger.warning("Rejected build request: " + e.getMessage());
                } else {
                    logger.log(Level.SEVERE, "Error handling request", e);
                }
                JSONObject error = new JSONObject()
                    .put("status", "error")
                    .put("message", e.getMessage());
                sendJsonResponse(exchange, clientError ? 400 : 500, error);
            }
        }
    }

    /** The answer to a regression request this Builder has under the same run and key. */
    private void sendTakenBefore(HttpExchange exchange, String taskId) throws IOException {
        logger.info("[" + taskId + "] Its runner sent it again; nothing new is started");
        sendJsonResponse(exchange, 202, new JSONObject().put("status", "accepted").put("taskId", taskId)
            .put("message", "This Builder took the request before"));
    }

    /**
     * Submit a task while holding {@link #taskDispatchLock} to reserve capacity.
     */
    private void submitTaskLocked(String taskId, JSONObject request) {
        BuilderTask task = new BuilderTask(taskId, request, config, dockerManager);
        RegressionRequest regression = regressions.get(taskId);
        if (regression != null) {
            task.setRegression(regression);
            regression.started();
            regressionTasks.add(taskId);
        }
        activeTasks.put(taskId, task);
        if (isBulkRequest(request)) {
            bulkTasks.add(taskId);
        }
        markRequestState(taskId, RUNNING_MARKER);

        CompletableFuture.runAsync(() -> {
            try {
                task.run();
            } finally {
                markRequestState(taskId, null);
                String failure = task.getFailure();
                regressions.ended(taskId, task.isCancelRequested() ? "cancelled" : failure != null ? "error" : "done", failure);
                synchronized (taskDispatchLock) {
                    activeTasks.remove(taskId);
                    bulkTasks.remove(taskId);
                    regressionTasks.remove(taskId);
                }
                if (task.isCancelRequested() && task.shouldDeleteLogsOnCancel()) {
                    logRotationManager.deleteRequestLogDir(taskId);
                }
                processNextQueuedRequest();
            }
        }, buildExecutor);
    }
    
    private class StatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method not allowed");
                return;
            }
            
            try {
                // Get task ID from query parameter
                String query = exchange.getRequestURI().getQuery();
                String taskId = null;
                if (query != null) {
                    for (String param : query.split("&")) {
                        String[] pair = param.split("=");
                        if (pair.length == 2 && "taskId".equals(pair[0])) {
                            taskId = pair[1];
                            break;
                        }
                    }
                }
                
                JSONObject response = new JSONObject();
                
                if (taskId != null) {
                    BuilderTask task = activeTasks.get(taskId);
                    int queuePosition = queuePosition(taskId);
                    JSONObject removed = endedRequests.get(taskId);
                    if (task != null) {
                        response.put("status", "running")
                                .put("taskId", taskId)
                                .put("progress", task.getProgress())
                                .put("progressSummary", task.getProgressSummary());
                        if (task.isCancelRequested()) {
                            response.put("cancelRequested", true);
                        }
                    } else if (queuePosition > 0) {
                        // Accepted and waiting for a slot (not_found here read as a lost request)
                        response.put("status", "queued")
                                .put("taskId", taskId)
                                .put("queuePosition", queuePosition);
                    } else if (removed != null) {
                        response = new JSONObject(removed.toString());
                    } else {
                        response.put("status", "not_found")
                                .put("taskId", taskId);
                    }
                } else {
                    // Return all active tasks
                    JSONArray tasks = new JSONArray();
                    for (Map.Entry<String, BuilderTask> entry : activeTasks.entrySet()) {
                        tasks.put(new JSONObject()
                            .put("taskId", entry.getKey())
                            .put("progress", entry.getValue().getProgress())
                            .put("progressSummary", entry.getValue().getProgressSummary()));
                    }
                    response.put("activeTasks", tasks);

                    // Also return queued requests for visibility in dashboards
                    JSONArray queuedTaskIds = new JSONArray();
                    for (QueuedBuildRequest qr : pendingRequests) {
                        queuedTaskIds.put(qr.getRequestId());
                    }
                    response.put("queuedRequests", pendingRequests.size());
                    response.put("queuedTaskIds", queuedTaskIds);
                    response.put("maxConcurrentRequests", maxConcurrentRequests);
                    response.put("buildGate", BuildGate.get().toJSON());
                    ClusterScheduler cluster = ClusterScheduler.peek();
                    if (cluster != null) {
                        response.put("testerSlots", cluster.toJSON());
                    }
                }
                
                sendJsonResponse(exchange, 200, response);
                
            } catch (Exception e) {
                logger.log(Level.WARNING, "Error in status handler", e);
                JSONObject error = new JSONObject()
                    .put("status", "error")
                    .put("message", e.getMessage());
                sendJsonResponse(exchange, 500, error);
            }
        }
    }
    
    /**
     * GET /tc-pins?testType=shell|sql&branch=<testcase branch>&commits=<sha,...>: the testcase
     * branch head and each commit's TC pin row (TcPinLookup), for the dashboard to show which
     * testcase commit each build gets under head and under pin.
     */
    private class TcPinsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method not allowed");
                return;
            }
            try {
                Map<String, String> params = new HashMap<>();
                String query = exchange.getRequestURI().getRawQuery();
                if (query != null) {
                    for (String param : query.split("&")) {
                        int eq = param.indexOf('=');
                        if (eq > 0) {
                            params.put(URLDecoder.decode(param.substring(0, eq), "UTF-8"),
                                URLDecoder.decode(param.substring(eq + 1), "UTF-8"));
                        }
                    }
                }
                boolean sql = "sql".equals(params.getOrDefault("testType", "shell"));
                String defaultBranch = sql ? config.getSqlTcBranch() : config.getShellTcBranch();
                if (defaultBranch == null || defaultBranch.trim().isEmpty()) {
                    defaultBranch = "develop";
                }
                String branch = params.getOrDefault("branch", "").trim();
                if (branch.isEmpty()) {
                    branch = defaultBranch;
                }
                String error = validateGitRefName(branch);
                if (error != null) {
                    sendJsonResponse(exchange, 400, new JSONObject().put("error", "Invalid branch '" + branch + "': " + error));
                    return;
                }
                List<String> commits = new ArrayList<>();
                for (String c : params.getOrDefault("commits", "").split(",")) {
                    if (!c.trim().isEmpty()) {
                        commits.add(c.trim());
                    }
                }
                File repoDir = new File(sql ? config.getSqlTcDir() : config.getShellTcDir());
                String preferred = sql ? config.getSqlTcPreferredRemote() : config.getShellTcPreferredRemote();
                List<String> remotes = new ArrayList<>();
                remotes.add(preferred == null || preferred.trim().isEmpty() ? "upstream" : preferred.trim());
                for (String r : new String[]{"upstream", "origin"}) {
                    if (!remotes.contains(r)) {
                        remotes.add(r);
                    }
                }
                String repo = TcPinLookup.repoName(repoDir, remotes, sql ? "cubrid-testcases" : "cubrid-testcases-private-ex");
                JSONObject out = TcPinLookup.lookup(new File(config.getTcPinCacheDir()), config.getTcPinRepoUrl(),
                    repoDir, repo, remotes, branch, commits, logger);
                sendJsonResponse(exchange, 200, out);
            } catch (Exception e) {
                logger.warning("tc-pins lookup failed: " + e.getMessage());
                sendJsonResponse(exchange, 500, new JSONObject().put("error", e.getMessage()));
            }
        }
    }

    private class HealthCheckHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method not allowed");
                return;
            }
            
            try {
                // Check for requestId query parameter for queue position lookup
                String query = exchange.getRequestURI().getQuery();
                String requestId = null;
                if (query != null) {
                    for (String param : query.split("&")) {
                        String[] pair = param.split("=");
                        if (pair.length == 2 && "requestId".equals(pair[0])) {
                            requestId = pair[1];
                            break;
                        }
                    }
                }
                
                JSONObject healthResponse = new JSONObject()
                    .put("status", "healthy")
                    .put("service", "Builder")
                    .put("timestamp", System.currentTimeMillis())
                    .put("activeTasks", activeTasks.size())
                    .put("queuedRequests", pendingRequests.size())
                    // Compiles run one at a time; requests up to maxConcurrentRequests at once
                    .put("maxConcurrentBuilds", 1)
                    .put("maxConcurrentRequests", maxConcurrentRequests)
                    .put("maxConcurrentBulkRequests", maxConcurrentBulkRequests)
                    .put("buildGate", BuildGate.get().toJSON())
                    .put("workDir", config.getWorkDir())
                    .put("dockerEnabled", config.useDocker())
                    // The dashboard lists official builds from the store the Builder takes them from
                    .put("officialBuildStoreUrl", config.getOfficialBuildStoreUrl())
                    .put("ciBuilds", new JSONObject()
                        .put("default", config.getCiBuildsDefault())
                        .put("storeUrl", config.getCiBuildStoreUrl())
                        .put("namespaces", new JSONArray(config.getCiBuildNamespaces())))
                    .put("commitBuildMode", config.getCommitBuildMode())
                    .put("vmTesterNodes", new JSONArray(config.getVmTesterNodes()));
                ConsumerPool consumerPool = ConsumerPool.get();
                JSONObject consumerQueue = new JSONObject().put("enabled", consumerPool != null);
                if (consumerPool != null) {
                    consumerQueue.put("queue", config.getConsumerQueue())
                        .put("maxParallel", consumerPool.getMaxParallel());
                    JSONObject open = new JSONObject();
                    for (Map.Entry<String, int[]> entry : consumerPool.snapshot().entrySet()) {
                        int[] counts = entry.getValue();
                        open.put(entry.getKey(), new JSONObject().put("waiting", counts[0]).put("running", counts[1])
                            .put("queuedMessages", counts[2]).put("runners", counts[3]));
                    }
                    consumerQueue.put("requests", open);
                }
                healthResponse.put("consumerQueue", consumerQueue);
                
                // If requestId provided, check its position in queue
                if (requestId != null) {
                    int position = 0;
                    boolean found = false;
                    
                    // Check if it's currently running
                    if (activeTasks.containsKey(requestId)) {
                        healthResponse.put("requestStatus", "running");
                        found = true;
                    } else {
                        // Check queue position
                        int pos = 1;
                        for (QueuedBuildRequest qr : pendingRequests) {
                            if (qr.getRequestId().equals(requestId)) {
                                position = pos;
                                found = true;
                                break;
                            }
                            pos++;
                        }
                        
                        JSONObject removed = endedRequests.get(requestId);
                        if (found) {
                            healthResponse.put("requestStatus", "queued");
                            healthResponse.put("queuePosition", position);
                        } else if (removed != null) {
                            healthResponse.put("requestStatus", removed.getString("status"));
                        } else {
                            healthResponse.put("requestStatus", "not_found");
                        }
                    }
                }
                
                sendJsonResponse(exchange, 200, healthResponse);
                
            } catch (Exception e) {
                logger.log(Level.WARNING, "Error in health check", e);
                JSONObject error = new JSONObject()
                    .put("status", "error")
                    .put("message", e.getMessage());
                sendJsonResponse(exchange, 500, error);
            }
        }
    }

    private class QueueRemoveHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method not allowed");
                return;
            }

            String taskId = null;
            BuilderTask runningTask = null;
            boolean removedFromQueue = false;
            boolean logsDeleted = false;
            int remainingQueued = 0;

            try {
                String body = readRequestBody(exchange);
                JSONObject payload = new JSONObject(body);
                taskId = payload.optString("taskId", "").trim();

                if (taskId.isEmpty() && payload.has("key")) {
                    // A regression runner whose answer got lost knows only what it sent
                    taskId = regressions.known(payload.optString("run"), payload.optString("key"));
                    if (taskId == null) {
                        sendJsonResponse(exchange, 200, new JSONObject().put("status", "not_found"));
                        return;
                    }
                }
                if (taskId.isEmpty()) {
                    sendJsonResponse(exchange, 400, new JSONObject()
                        .put("status", "error")
                        .put("message", "Missing taskId"));
                    return;
                }

                int queuePosition;
                RegressionRequest regression;
                synchronized (taskDispatchLock) {
                    queuePosition = queuePosition(taskId);
                    runningTask = activeTasks.get(taskId);
                    regression = regressions.get(taskId);
                    if (regression != null) {
                        regression.stopping("cancelled", "Cancelled through /queue/remove");
                    }
                    if (runningTask != null) {
                        runningTask.requestCancel(true);
                        removedFromQueue = removeFromPendingQueue(taskId);
                    } else {
                        removedFromQueue = removeFromPendingQueue(taskId);
                    }
                    remainingQueued = pendingRequests.size();
                }

                if (runningTask != null || removedFromQueue) {
                    // Who asked: the request is gone from the queue, status and reports from now on
                    String requester = describeRequester(exchange);
                    String status = runningTask != null ? "cancelled" : "removed";
                    logger.info("[" + taskId + "] " + (runningTask != null
                        ? "Cancel requested (running) by " + requester
                        : "Removed from the queue (position " + queuePosition + ") by " + requester));
                    recordEndedRequest(taskId, new JSONObject()
                        .put("status", status)
                        .put("taskId", taskId)
                        .put("removedAt", System.currentTimeMillis())
                        .put("removedBy", requester)
                        .put("message", runningTask != null
                            ? "Cancelled while running through /queue/remove; its logs and report were deleted"
                            : "Removed from the queue through /queue/remove before it started; its logs were deleted"));
                }

                if (runningTask != null) {
                    try {
                        cleanupContainersForCancel(taskId);
                    } catch (Exception cleanupEx) {
                        logger.warning("Cancel cleanup failed: " + cleanupEx.getMessage());
                    }

                    JSONObject response = new JSONObject()
                        .put("status", "cancel_requested")
                        .put("taskId", taskId)
                        .put("queuedRemaining", remainingQueued);
                    sendJsonResponse(exchange, 200, response);
                    return;
                }

                if (removedFromQueue) {
                    regressions.ended(taskId, "cancelled", null);
                    logsDeleted = logRotationManager.deleteRequestLogDir(taskId);
                    JSONObject response = new JSONObject()
                        .put("status", "removed")
                        .put("taskId", taskId)
                        .put("logsDeleted", logsDeleted)
                        .put("queuedRemaining", remainingQueued);
                    sendJsonResponse(exchange, 200, response);
                    return;
                }

                // A regression request that is neither: its /build is about to queue it, or it is being stopped already
                JSONObject response = new JSONObject()
                    .put("status", regression != null ? "cancel_requested" : "not_found")
                    .put("taskId", taskId);
                sendJsonResponse(exchange, 200, response);

            } catch (Exception e) {
                logger.log(Level.WARNING, "Error removing queued request", e);
                JSONObject error = new JSONObject()
                    .put("status", "error")
                    .put("taskId", taskId)
                    .put("message", e.getMessage());
                sendJsonResponse(exchange, 500, error);
            }
        }
    }
    
    private class BuildDownloadHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method not allowed");
                return;
            }

            try {
                // Extract filename from path: /download/build/{filename}
                String path = exchange.getRequestURI().getPath();
                String prefix = "/download/build/";
                if (!path.startsWith(prefix)) {
                    sendResponse(exchange, 404, "Not found");
                    return;
                }

                // /download/build/<build dir>/<file>, or the legacy /download/build/<file>
                String relative = path.substring(prefix.length());
                String[] segments = relative.split("/");
                for (String segment : segments) {
                    if (segment.isEmpty() || segment.startsWith(".")) {
                        sendResponse(exchange, 400, "Invalid filename");
                        return;
                    }
                }
                String filename = segments[segments.length - 1];
                File buildFile;
                if (segments.length == 2 && segments[0].startsWith("build_")) {
                    buildFile = new File(new File(config.getWorkDir(), segments[0]), filename);
                } else if (segments.length == 1) {
                    // Legacy URL without the build directory: ambiguous when a commit was built
                    // more than once (release/debug, other baselines).
                    buildFile = findBuildFile(config.getWorkDir(), filename);
                } else {
                    sendResponse(exchange, 400, "Invalid filename");
                    return;
                }
                if (buildFile == null || !buildFile.exists() || !buildFile.isFile()) {
                    sendResponse(exchange, 404, "Build package not found");
                    return;
                }

                // Send file
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + filename + "\"");
                exchange.sendResponseHeaders(200, buildFile.length());

                try (OutputStream os = exchange.getResponseBody();
                     FileInputStream fis = new FileInputStream(buildFile)) {
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = fis.read(buffer)) != -1) {
                        os.write(buffer, 0, bytesRead);
                    }
                }

                logger.info("Served build package: " + filename);

            } catch (Exception e) {
                logger.log(Level.WARNING, "Error serving build package", e);
                sendResponse(exchange, 500, "Internal server error");
            }
        }
    }

    private class SingleBuildHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method not allowed");
                return;
            }

            try {
                // Read request body
                String requestBody = readRequestBody(exchange);
                JSONObject request = new JSONObject(requestBody);

                // Extract parameters
                String commit = request.getString("commit");
                String buildType = request.optString("buildType", "release");
                String baselineCommit = request.optString("baselineCommit", null);
                String commitBuildMode = request.optString("commitBuildMode", config.getCommitBuildMode());
                // Backward-compatible alias: use_baseline_cherrypick=true implies baseline_cherrypick if commitBuildMode isn't provided.
                if (!request.has("commitBuildMode") && request.has("use_baseline_cherrypick")) {
                    Object rawMode = request.get("use_baseline_cherrypick");
                    boolean useBaseline = rawMode instanceof Boolean ? (Boolean) rawMode : Boolean.parseBoolean(String.valueOf(rawMode));
                    if (useBaseline) {
                        commitBuildMode = "baseline_cherrypick";
                    }
                }
                if (!"baseline_cherrypick".equals(commitBuildMode) && !"checkout".equals(commitBuildMode)) {
                    commitBuildMode = config.getCommitBuildMode();
                }

                logger.info(String.format("Received single build request: commit=%s, type=%s, mode=%s", commit, buildType, commitBuildMode));

                // Create unique work directory for this build
                String workDirPath = config.getWorkDir() + "/build_" + commit.substring(0, 7) + "_" + System.currentTimeMillis();
                File workDir = new File(workDirPath);
                workDir.mkdirs();

                try (BuildGate.Permit buildSlot = BuildGate.get().acquire("build-single " + commit.substring(0, 7), null, logger)) {
                    // Execute build (one compile at a time, with the requests' compiles; without
                    // Docker it works in cubrid_src_dir, which requests fetch into: its lock too)
                    final String c = commit, bt = buildType, base = baselineCommit, mode = commitBuildMode;
                    String packagePath = config.useDocker() && dockerManager.isReady()
                        ? dockerManager.buildCubrid(c, workDir, bt, base, mode)
                        : com.navercorp.cubridqa.builder.concurrency.RepoLocks.with(new File(config.getCubridSrcDir()),
                            () -> dockerManager.buildCubrid(c, workDir, bt, base, mode));

                    if (packagePath != null && !packagePath.isEmpty()) {
                        // Build succeeded
                        logger.info(String.format("Single build succeeded: commit=%s, package=%s", commit, packagePath));

                        JSONObject response = new JSONObject()
                            .put("status", "success")
                            .put("commit", commit)
                            .put("packagePath", packagePath)
                            .put("message", "Build completed successfully");

                        sendJsonResponse(exchange, 200, response);
                    } else {
                        // Build failed
                        logger.warning(String.format("Single build failed: commit=%s", commit));

                        JSONObject response = new JSONObject()
                            .put("status", "failed")
                            .put("commit", commit)
                            .put("message", "Build failed");

                        sendJsonResponse(exchange, 200, response);
                    }

                } catch (Exception e) {
                    logger.log(Level.SEVERE, "Error during single build", e);

                    JSONObject error = new JSONObject()
                        .put("status", "error")
                        .put("commit", commit)
                        .put("message", e.getMessage());

                    sendJsonResponse(exchange, 500, error);
                }

            } catch (Exception e) {
                logger.log(Level.SEVERE, "Error handling single build request", e);
                JSONObject error = new JSONObject()
                    .put("status", "error")
                    .put("message", e.getMessage());
                sendJsonResponse(exchange, 400, error);
            }
        }
    }
    
    /**
     * Find build file in work directory subdirectories.
     * Build files are stored in directories like build_<commit>_<id>/cubrid_<commit>.tar.gz
     */
    private File findBuildFile(String workDir, String filename) {
        File workDirectory = new File(workDir);
        if (!workDirectory.exists() || !workDirectory.isDirectory()) {
            return null;
        }
        
        // Look through all build_* subdirectories
        File[] buildDirs = workDirectory.listFiles(file -> 
            file.isDirectory() && file.getName().startsWith("build_"));
            
        if (buildDirs == null) {
            return null;
        }
        
        for (File buildDir : buildDirs) {
            File candidate = new File(buildDir, filename);
            if (candidate.exists() && candidate.isFile()) {
                return candidate;
            }
        }
        
        return null;
    }
    
    private void validateRequest(JSONObject request) throws IllegalArgumentException {
        boolean buildOnly = request.optBoolean("buildOnly", false);
        normalizeCubridBranch(request);
        String testType = normalizeTestType(request, buildOnly);
        boolean sqlMode = "sql".equals(testType);
        String tcBranch = sqlMode ? normalizeSqlTcBranch(request) : normalizeShellTcBranch(request, buildOnly);
        if (!buildOnly) {
            // tcSource / tcCommit / tcSourceByCommit: refused here, before the request queues
            TcSelection.Spec tcSpec = TcSelection.Spec.of(request);
            boolean anyPin = tcSpec.source == TcSelection.Source.PIN
                || tcSpec.byCommit.containsValue(TcSelection.Source.PIN);
            if (anyPin && !TcPinTable.pinsApplyTo(tcBranch)) {
                throw new IllegalArgumentException("A TC pin is for the develop and feature/* testcase branches, as in CTP's "
                    + "prepare_tc; this request's testcase branch is " + tcBranch + ". Take its head or a commit instead.");
            }
        }
        boolean hasCommits = request.has("commits") && request.getJSONArray("commits").length() > 0;
        boolean hasPrNumber = request.has("prNumber") && (
            (request.get("prNumber") instanceof Number && ((Number) request.get("prNumber")).intValue() > 0) ||
            (request.get("prNumber") instanceof String && ((String) request.get("prNumber")).trim().matches("\\d+"))
        );
        validateCiBuilds(request, buildOnly, hasPrNumber);
        if (request.has(OfficialBuilds.REQUEST_FIELD)) {
            validateOfficialBuilds(request, buildOnly, hasCommits, hasPrNumber);
        } else if (!hasCommits && !hasPrNumber) {
            throw new IllegalArgumentException("Request must contain non-empty 'commits' array, a valid 'prNumber', "
                + "or '" + OfficialBuilds.REQUEST_FIELD + "'");
        }

        if (!buildOnly) {
            // Strict validation of run parameters (runMode, minRuns, maxRuns, timeBudgetMs)
            ValidationResult validation = TestRequestValidator.validate(request);
            if (!validation.isValid()) {
                throw new IllegalArgumentException("Invalid run parameters: " + String.join("; ", validation.getErrors()));
            }
            
            // Update request with normalized/defaulted values from validation
            request.put("runMode", validation.getRunMode());
            request.put("minRuns", validation.getMinRuns());
            request.put("maxRuns", validation.getMaxRuns());
            if (validation.getTimeBudgetMs() != null) {
                request.put("timeBudgetMs", validation.getTimeBudgetMs());
            }
        }

        // Custom script mode - if provided, tests can be empty. Shell requests use
        // 'customShellScript'; SQL requests use 'customSqlScript' + 'customSqlAnswer'.
        // 'customShellScriptBase64' is the same script as exact bytes: a JSON string carries only
        // text, and some cases' scripts are EUC-KR.
        boolean hasScriptText = request.has("customShellScript") &&
                                  !request.getString("customShellScript").trim().isEmpty();
        boolean hasScriptBytes = request.has("customShellScriptBase64") &&
                                  !request.getString("customShellScriptBase64").trim().isEmpty();
        if (hasScriptText && hasScriptBytes) {
            throw new IllegalArgumentException("Send either 'customShellScript' or 'customShellScriptBase64', not both");
        }
        if (hasScriptBytes) {
            validateCustomShellScriptBase64(request.getString("customShellScriptBase64").trim());
        }
        boolean hasCustomShellScript = hasScriptText || hasScriptBytes;
        boolean hasCustomSqlScript = request.has("customSqlScript") &&
                                  !request.getString("customSqlScript").trim().isEmpty();
        if (sqlMode && hasCustomShellScript) {
            throw new IllegalArgumentException("'customShellScript' is not supported with testType=sql; use 'customSqlScript'");
        }
        if (!sqlMode && hasCustomSqlScript) {
            throw new IllegalArgumentException("'customSqlScript' requires testType=sql");
        }
        if (hasCustomSqlScript) {
            // A verdict is only possible with an expected answer.
            if (!request.has("customSqlAnswer") || request.getString("customSqlAnswer").isEmpty()) {
                throw new IllegalArgumentException("'customSqlAnswer' (expected output) is required with 'customSqlScript'");
            }
        }
        boolean hasCustomScript = hasCustomShellScript || hasCustomSqlScript;
        validateRegression(request, buildOnly || sqlMode || hasCustomScript);

        // Every SQL case of the SQL testcases branch, listed by BuilderTask at the commit it pins
        boolean sqlFullSuite = request.optBoolean(SqlFullSuite.REQUEST_FIELD, false);
        if (sqlFullSuite) {
            if (buildOnly) {
                throw new IllegalArgumentException("'" + SqlFullSuite.REQUEST_FIELD + "' runs tests; it cannot be combined with buildOnly");
            }
            if (!sqlMode) {
                throw new IllegalArgumentException("'" + SqlFullSuite.REQUEST_FIELD + "' requires testType=sql");
            }
            if (hasCustomScript) {
                throw new IllegalArgumentException("'" + SqlFullSuite.REQUEST_FIELD + "' cannot be combined with a custom script");
            }
            if (request.has("tests") && request.getJSONArray("tests").length() > 0) {
                throw new IllegalArgumentException("Send either 'tests' or '" + SqlFullSuite.REQUEST_FIELD + "', not both");
            }
            request.put(SqlFullSuite.REQUEST_FIELD, true);
            request.put("tests", new JSONArray());
        }
        if (request.has(SqlFullSuite.DIRS_FIELD)) {
            Object raw = request.get(SqlFullSuite.DIRS_FIELD);
            if (!sqlFullSuite) {
                throw new IllegalArgumentException("'" + SqlFullSuite.DIRS_FIELD + "' limits the full SQL suite; it requires '"
                    + SqlFullSuite.REQUEST_FIELD + "'");
            }
            if (!(raw instanceof JSONArray) || ((JSONArray) raw).length() == 0 || ((JSONArray) raw).length() > 100) {
                throw new IllegalArgumentException("'" + SqlFullSuite.DIRS_FIELD + "' must be an array of 1 to 100 top-level sql/ directories");
            }
            JSONArray dirs = (JSONArray) raw;
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < dirs.length(); i++) {
                String d = String.valueOf(dirs.get(i)).trim().replaceAll("/+$", "");
                if (!SqlFullSuite.isTopLevelDir(d)) {
                    throw new IllegalArgumentException("Invalid entry in '" + SqlFullSuite.DIRS_FIELD + "': " + d
                        + ". Expected a top-level sql/ directory such as sql/_01_object");
                }
                seen.add(d);
            }
            request.put(SqlFullSuite.DIRS_FIELD, new JSONArray(seen));
        }

        // Validate custom attachments (only allowed when customShellScript is present)
        if (request.has("customAttachments")) {
            Object raw = request.get("customAttachments");
            if (!(raw instanceof JSONArray)) {
                throw new IllegalArgumentException("'customAttachments' must be an array");
            }
            JSONArray atts = (JSONArray) raw;
            if (atts.length() > 0 && !hasCustomShellScript) {
                throw new IllegalArgumentException("'customAttachments' is only supported with 'customShellScript'");
            }
            if (atts.length() > 0) {
                validateCustomAttachments(atts);
            }
        }

        if (!buildOnly && !sqlFullSuite) {
            if (!hasCustomScript) {
                // Standard mode - tests array is required
                if (!request.has("tests") || request.getJSONArray("tests").length() == 0) {
                    throw new IllegalArgumentException("Request must contain non-empty 'tests' array");
                }
            } else {
                // Custom script mode - tests can be empty or missing
                if (!request.has("tests")) {
                    // Create placeholder test if tests array is missing
                    request.put("tests", new JSONArray().put("custom_script_test"));
                } else if (request.getJSONArray("tests").length() == 0) {
                    // Create placeholder test if tests array is empty
                    request.put("tests", new JSONArray().put("custom_script_test"));
                }
            }

            // Validate test paths early to prevent malformed inputs (e.g., report URLs) from becoming "shell/http://..."
            if (request.has("tests")) {
                JSONArray tests = request.getJSONArray("tests");
                List<String> invalid = new ArrayList<>();
                for (int i = 0; i < tests.length(); i++) {
                    String raw = String.valueOf(tests.get(i));
                    if (raw == null) continue;
                    String t = raw.trim();
                    if (t.isEmpty()) {
                        // An empty entry passed validation and failed every commit at dispatch
                        // ("String index out of range: -1")
                        invalid.add("\"\" (empty)");
                        continue;
                    }
                    if ("custom_script_test".equals(t)) continue;

                    if (sqlMode) {
                        // Enforce strict SQL test paths: sql/**/cases/<name>.sql
                        // (nesting depth between sql/ and cases/ varies in cubrid-testcases; key on /cases/)
                        if (!isAllowedSqlTestPath(t)) {
                            invalid.add(t);
                            continue;
                        }
                    } else {
                        // Enforce strict shell test paths. Reject anything not starting with an allowed shell root.
                        if (!isAllowedShellTestPath(t)) {
                            invalid.add(t);
                            continue;
                        }
                        if (!t.endsWith(".sh")) {
                            invalid.add(t);
                            continue;
                        }
                    }
                }
                if (!invalid.isEmpty()) {
                    throw new IllegalArgumentException(
                        "Invalid test path(s): " + String.join(", ", invalid) +
                        (sqlMode
                            ? ". Expected SQL testcase paths like sql/.../cases/<name>.sql (must contain a /cases/ component and end with .sql)."
                            : ". Expected filesystem paths starting with one of: shell/, shell_heavy/, shell_perf/ (ending with .sh)."
                        )
                    );
                }
            }
        } else if (buildOnly) {
            validateBuildUpload(request);
        }
        
        // Support both workerIp (singular) and workerIps (array) for backward compatibility
        boolean hasWorkerIp = request.has("workerIp") && !request.getString("workerIp").trim().isEmpty();
        boolean hasWorkerIps = request.has("workerIps") && request.getJSONArray("workerIps").length() > 0;
        
        if (!buildOnly && !hasWorkerIp && !hasWorkerIps) {
            throw new IllegalArgumentException("Request must contain either non-empty 'workerIp' or non-empty 'workerIps' array");
        }

        // Network checks last, once everything else holds
        checkOfficialBuildsAvailable(request);
    }

    /** regression: shell cases of one official build in Docker, each run once. */
    private void validateRegression(JSONObject request, boolean otherKind) {
        if (RegressionOptions.of(request) == null) {
            return;
        }
        if (otherKind || !"docker".equals(request.optString("executionMode", "docker"))) {
            throw new IllegalArgumentException("'" + RegressionOptions.FIELD + "' is for shell cases in Docker, without custom scripts");
        }
        request.put("runMode", "fixed-runs").put("minRuns", 1).put("maxRuns", 1).remove("timeBudgetMs");
    }

    /**
     * ciBuilds: auto, only or off. "only" is refused where CI packages cannot stand in for the
     * builds: official builds, build-only uploads, and commits built on a baseline.
     */
    private void validateCiBuilds(JSONObject request, boolean buildOnly, boolean hasPrNumber) {
        if (!request.has(CiBuilds.REQUEST_FIELD)) {
            return;
        }
        String mode = CiBuilds.parseMode(request.get(CiBuilds.REQUEST_FIELD), CiBuilds.AUTO);
        request.put(CiBuilds.REQUEST_FIELD, mode);
        if (!CiBuilds.ONLY.equals(mode)) {
            return;
        }
        if (request.has(OfficialBuilds.REQUEST_FIELD)) {
            throw new IllegalArgumentException(CiBuilds.REQUEST_FIELD + "=only does not apply to official builds");
        }
        if (buildOnly) {
            throw new IllegalArgumentException(CiBuilds.REQUEST_FIELD + "=only does not apply to build-only requests");
        }
        String commitBuildMode = request.has("commitBuildMode")
            ? String.valueOf(request.get("commitBuildMode")).trim().toLowerCase(java.util.Locale.ROOT)
            : request.optBoolean("use_baseline_cherrypick", false) ? "baseline_cherrypick" : config.getCommitBuildMode();
        if (!hasPrNumber && "baseline_cherrypick".equals(commitBuildMode)) {
            throw new IllegalArgumentException(CiBuilds.REQUEST_FIELD
                + "=only needs commitBuildMode checkout: CI packages are builds of each commit's own tree");
        }
    }

    /** officialBuilds: versions of the build store, tested as published instead of built. */
    private void validateOfficialBuilds(JSONObject request, boolean buildOnly, boolean hasCommits, boolean hasPrNumber) {
        if (buildOnly) {
            throw new IllegalArgumentException("Official builds are already built; buildOnly does not apply to them");
        }
        if (hasCommits || hasPrNumber) {
            throw new IllegalArgumentException("Send either '" + OfficialBuilds.REQUEST_FIELD + "' or 'commits'/'prNumber', not both");
        }
        String buildType = request.optString("buildType", "release");
        if (!OfficialBuilds.isSupportedBuildType(buildType)) {
            throw new IllegalArgumentException("Official builds are published as release and debug packages only, not '"
                + buildType + "'");
        }
        List<String> versions = OfficialBuilds.parse(request.get(OfficialBuilds.REQUEST_FIELD));
        request.put(OfficialBuilds.REQUEST_FIELD, new JSONArray(versions));
    }

    /**
     * Each official build's package must be on the store now, so a typo or an unpublished debug
     * package is refused here rather than failing every case on the testers. Checked last, after
     * the cheap checks, and all at once: the dashboard's gateway gives up on /build after 30 s.
     */
    private void checkOfficialBuildsAvailable(JSONObject request) {
        if (!request.has(OfficialBuilds.REQUEST_FIELD)) {
            return;
        }
        String buildType = request.optString("buildType", "release").trim();
        String store = config.getOfficialBuildStoreUrl();
        JSONArray versions = request.getJSONArray(OfficialBuilds.REQUEST_FIELD);
        // A regression run tests the package its message names
        RegressionOptions regression = RegressionOptions.of(request);
        List<String> urls = new ArrayList<>();
        List<Callable<String>> checks = new ArrayList<>();
        for (int i = 0; i < versions.length(); i++) {
            String url = regression != null ? regression.packageUrl
                : OfficialBuilds.packageUrl(store, versions.getString(i), buildType);
            urls.add(url);
            checks.add(() -> OfficialBuilds.checkAvailable(url, 5000));
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(checks.size(), 8));
        List<String> unavailable = new ArrayList<>();
        try {
            List<Future<String>> answers = pool.invokeAll(checks, 15, TimeUnit.SECONDS);
            for (int i = 0; i < answers.size(); i++) {
                String problem;
                try {
                    problem = answers.get(i).get();
                } catch (CancellationException | ExecutionException e) {
                    problem = "no answer within 15 s";
                }
                if (problem != null) {
                    unavailable.add(versions.getString(i) + " (" + urls.get(i) + ": " + problem + ")");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while checking the official build store", e);
        } finally {
            pool.shutdownNow();
        }
        if (!unavailable.isEmpty()) {
            throw new IllegalArgumentException("No " + (buildType.isEmpty() ? "release" : buildType.toLowerCase(Locale.ROOT))
                + " package for official build(s): " + String.join("; ", unavailable));
        }
    }

    private String normalizeCubridBranch(JSONObject request) {
        String cubridBranch = request.optString("cubridBranch", DEFAULT_CUBRID_BRANCH).trim();
        if (cubridBranch.isEmpty()) {
            cubridBranch = DEFAULT_CUBRID_BRANCH;
        }
        String error = validateGitRefName(cubridBranch);
        if (error != null) {
            throw new IllegalArgumentException("Invalid cubridBranch '" + cubridBranch + "': " + error);
        }
        request.put("cubridBranch", cubridBranch);
        return cubridBranch;
    }

    private String normalizeShellTcBranch(JSONObject request, boolean buildOnly) {
        if (buildOnly && !request.has("shellTcBranch")) {
            return null;
        }
        String defaultShellTcBranch = config.getShellTcBranch();
        if (defaultShellTcBranch == null || defaultShellTcBranch.trim().isEmpty()) {
            defaultShellTcBranch = "develop";
        }
        String shellTcBranch = request.optString("shellTcBranch", defaultShellTcBranch).trim();
        if (shellTcBranch.isEmpty()) {
            shellTcBranch = defaultShellTcBranch;
        }
        String error = validateGitRefName(shellTcBranch);
        if (error != null) {
            throw new IllegalArgumentException("Invalid shellTcBranch '" + shellTcBranch + "': " + error);
        }
        request.put("shellTcBranch", shellTcBranch);
        return shellTcBranch;
    }

    private String validateGitRefName(String branch) {
        String v = branch == null ? "" : branch.trim();
        if (v.isEmpty()) {
            return "branch is required";
        }
        if ("@".equals(v)) {
            return "branch cannot be '@'";
        }
        if (v.startsWith("-")) {
            return "branch cannot start with '-'";
        }
        if (v.startsWith("/") || v.endsWith("/")) {
            return "branch cannot start or end with '/'";
        }
        if (v.startsWith(".") || v.endsWith(".")) {
            return "branch cannot start or end with '.'";
        }
        if (v.endsWith(".lock")) {
            return "branch cannot end with '.lock'";
        }
        if (v.contains("..")) {
            return "branch cannot contain '..'";
        }
        if (v.contains("//")) {
            return "branch cannot contain '//'";
        }
        if (v.contains("@{")) {
            return "branch cannot contain '@{'";
        }
        if (v.matches(".*[\\x00-\\x20~\\^:?*\\[\\\\].*")) {
            return "branch contains unsupported characters";
        }
        return null;
    }

    private void validateBuildUpload(JSONObject request) {
        if (!request.has("buildUpload")) {
            throw new IllegalArgumentException("buildUpload is required when buildOnly is true");
        }
        Object raw = request.get("buildUpload");
        if (!(raw instanceof JSONObject)) {
            throw new IllegalArgumentException("buildUpload must be an object");
        }
        JSONObject buildUpload = (JSONObject) raw;

        String host = buildUpload.optString("host", "").trim();
        String username = buildUpload.optString("username", "").trim();
        String remoteDir = buildUpload.optString("remoteDir", "").trim();
        String password = buildUpload.has("password") ? String.valueOf(buildUpload.get("password")) : "";

        if (host.isEmpty()) {
            throw new IllegalArgumentException("buildUpload.host is required");
        }
        if (username.isEmpty()) {
            throw new IllegalArgumentException("buildUpload.username is required");
        }
        if (password.isEmpty()) {
            throw new IllegalArgumentException("buildUpload.password is required");
        }
        int port = 22;
        if (buildUpload.has("port")) {
            Object portRaw = buildUpload.get("port");
            try {
                port = portRaw instanceof Number
                    ? ((Number) portRaw).intValue()
                    : Integer.parseInt(portRaw.toString().trim());
            } catch (Exception e) {
                throw new IllegalArgumentException("buildUpload.port must be a valid integer");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("buildUpload.port must be between 1 and 65535");
            }
        }

        buildUpload.put("host", host);
        buildUpload.put("username", username);
        buildUpload.put("remoteDir", remoteDir);
        buildUpload.put("port", port);
    }

    private JSONObject sanitizeRequestForLog(JSONObject request) {
        JSONObject sanitized = new JSONObject(request.toString());
        if (sanitized.has("buildUpload")) {
            Object raw = sanitized.get("buildUpload");
            if (raw instanceof JSONObject) {
                ((JSONObject) raw).put("password", "***");
            }
        }
        return sanitized;
    }

    private void validateCustomShellScriptBase64(String scriptBase64) {
        byte[] decoded;
        try {
            decoded = java.util.Base64.getDecoder().decode(scriptBase64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("'customShellScriptBase64' is not valid base64");
        }
        if (decoded.length == 0) {
            throw new IllegalArgumentException("'customShellScriptBase64' decodes to an empty script");
        }
        if (decoded.length > MAX_CUSTOM_ATTACHMENTS_BYTES) {
            throw new IllegalArgumentException("'customShellScriptBase64' is " + decoded.length
                + " bytes (max " + MAX_CUSTOM_ATTACHMENTS_BYTES + ")");
        }
    }

    private void validateCustomAttachments(JSONArray atts) {
        if (atts.length() > MAX_CUSTOM_ATTACHMENTS) {
            throw new IllegalArgumentException("Too many attachments: " + atts.length() + " (max " + MAX_CUSTOM_ATTACHMENTS + ")");
        }
        long totalBytes = 0L;
        for (int i = 0; i < atts.length(); i++) {
            Object o = atts.get(i);
            if (!(o instanceof JSONObject)) {
                throw new IllegalArgumentException("customAttachments[" + i + "] must be an object");
            }
            JSONObject a = (JSONObject) o;
            String targetPath = a.optString("targetPath", "").trim();
            String contentBase64 = a.optString("contentBase64", "").trim();
            if (targetPath.isEmpty()) {
                throw new IllegalArgumentException("customAttachments[" + i + "].targetPath is required");
            }
            if (contentBase64.isEmpty()) {
                throw new IllegalArgumentException("customAttachments[" + i + "].contentBase64 is required");
            }
            validateAttachmentTargetPath(targetPath, i);

            // Validate base64 + compute decoded length
            try {
                byte[] decoded = java.util.Base64.getDecoder().decode(contentBase64);
                totalBytes += decoded.length;
                if (totalBytes > MAX_CUSTOM_ATTACHMENTS_BYTES) {
                    throw new IllegalArgumentException("Total attachments size exceeds limit: " + totalBytes +
                        " bytes (max " + MAX_CUSTOM_ATTACHMENTS_BYTES + ")");
                }
            } catch (IllegalArgumentException e) {
                // Could be invalid base64 or our size limit error above
                if (e.getMessage() != null && e.getMessage().startsWith("Total attachments size")) {
                    throw e;
                }
                throw new IllegalArgumentException("customAttachments[" + i + "].contentBase64 is not valid base64");
            }
        }
    }

    private void validateAttachmentTargetPath(String targetPath, int idx) {
        String p = targetPath.trim().replace('\\', '/');
        if (p.startsWith("/")) {
            throw new IllegalArgumentException("customAttachments[" + idx + "].targetPath must be relative (no leading '/')");
        }
        if (p.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("customAttachments[" + idx + "].targetPath contains NUL byte");
        }
        // Disallow whitespace to keep shell quoting and UX predictable
        if (p.matches(".*\\s+.*")) {
            throw new IllegalArgumentException("customAttachments[" + idx + "].targetPath must not contain whitespace");
        }
        // Disallow characters that complicate safe shell embedding
        if (p.contains("'") || p.contains("\"") || p.contains("`") || p.contains("$")) {
            throw new IllegalArgumentException("customAttachments[" + idx + "].targetPath contains unsupported characters (quotes or shell metacharacters)");
        }
        // Disallow traversal segments
        String[] parts = p.split("/");
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            if (".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("customAttachments[" + idx + "].targetPath must not contain '.' or '..' segments");
            }
        }
    }
    
    /**
     * Checks that the tester answers /health and runs in the requested execution mode: a Docker
     * run sent to a VM tester (or the reverse) would run in the wrong environment.
     */
    private void validateTesterReachability(String workerIp, String executionMode) throws Exception {
        // Parse host and port from workerIp (supports "host:port" format)
        String host = workerIp;
        int port = config.getTesterPort();
        
        if (workerIp.contains(":")) {
            String[] parts = workerIp.split(":");
            host = parts[0];
            try {
                port = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid port in workerIp: " + workerIp);
            }
        }
        
        logger.info("Checking tester at " + host + ":" + port + " (execution mode " + executionMode + ")");

        String testerMode;
        try {
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                new java.net.URL("http://" + host + ":" + port + "/health").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("/health returned HTTP " + code);
            }
            String body;
            try (java.io.InputStream in = conn.getInputStream()) {
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                body = new String(buf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            }
            testerMode = new JSONObject(body).optString("executionMode", "docker");
        } catch (Exception e) {
            String errorMsg = "Tester at " + host + ":" + port + 
                            " is not reachable: " + e.getMessage();
            logger.severe(errorMsg);
            throw new IllegalArgumentException(errorMsg, e);
        }

        boolean vmTester = "vm".equalsIgnoreCase(testerMode);
        if ("vm".equals(executionMode) && !vmTester) {
            throw new IllegalArgumentException("Tester at " + host + ":" + port + " runs in " + testerMode
                + " mode, not vm; choose a VM tester or Docker execution");
        }
        if (!"vm".equals(executionMode) && vmTester) {
            throw new IllegalArgumentException("Tester at " + host + ":" + port + " is a VM tester; select VM execution to use it");
        }
        logger.info("Tester at " + host + ":" + port + " is reachable (" + testerMode + " mode)");
    }
    
    private String readRequestBody(HttpExchange exchange) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(exchange.getRequestBody(), java.nio.charset.StandardCharsets.UTF_8))) {
            StringBuilder body = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                body.append(line);
            }
            return body.toString();
        }
    }
    
    private void sendResponse(HttpExchange exchange, int statusCode, String response) 
            throws IOException {
        byte[] bytes = response.getBytes("UTF-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
    
    private void sendJsonResponse(HttpExchange exchange, int statusCode, JSONObject response)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        sendResponse(exchange, statusCode, response.toString());
    }

    // Remove containers left from prior runs. Per requirement, perform from Builder only.
    // Runs on every POST /build, possibly while other requests are testing on this host's Docker
    // daemon, so it must never touch a running test or build container.
    private void cleanupStaleContainers() throws IOException, InterruptedException {
        if (!DockerUtils.isDockerAvailable()) {
            logger.info("Docker not available; skipping container cleanup");
            return;
        }
        // Requests run concurrently: containers of a request this Builder still holds, and
        // containers that exited moments ago (a test whose results are being collected, an image
        // being provisioned between docker run and docker commit), are left alone.
        Set<String> held = heldRequestIds();
        // 1) Failed-test containers kept alive for debugging (keep_failed_containers)
        removeStaleContainers("kept debug containers", held, "--filter", "label=" + DockerLabels.KEEP + "=true");
        // 2) Exited tester containers and exited containers of our known images
        removeStaleContainers("exited tester containers", held, "--filter", "status=exited", "--filter", "name=tester_");
        String buildImage = config.getDockerBuildImage();
        if (buildImage != null && !buildImage.trim().isEmpty()) {
            removeStaleContainers("exited build containers", held, "--filter", "status=exited", "--filter", "ancestor=" + buildImage);
        }
        String testImage = config.getDockerTestImage();
        if (testImage != null && !testImage.trim().isEmpty()) {
            removeStaleContainers("exited test containers", held, "--filter", "status=exited", "--filter", "ancestor=" + testImage);
        }
    }

    // An exited container younger than this may still be in use (results copied out, image commit)
    private static final long STALE_CONTAINER_MIN_AGE_MS = 10L * 60 * 1000;

    /** Removes the containers filters select, except those of held requests and those that just exited. */
    private void removeStaleContainers(String what, Set<String> heldRequests, String... filters)
            throws IOException, InterruptedException {
        List<String> listCmd = new ArrayList<>(Arrays.asList("docker", "ps", "-a", "--format",
            "{{.ID}}\t{{.Label \"" + DockerLabels.REQUEST + "\"}}\t{{.State}}"));
        listCmd.addAll(Arrays.asList(filters));
        List<String> candidates = new ArrayList<>();
        List<String> exited = new ArrayList<>();
        for (String line : readCommandOutput(listCmd.toArray(new String[0]))) {
            String[] f = line.split("\t", -1);
            if (f.length < 3 || f[0].trim().isEmpty()) {
                continue;
            }
            String request = f[1].trim();
            if (!request.isEmpty() && heldRequests.contains(request)) {
                continue;
            }
            if ("exited".equalsIgnoreCase(f[2].trim()) || "dead".equalsIgnoreCase(f[2].trim())) {
                exited.add(f[0].trim());
            } else {
                candidates.add(f[0].trim());
            }
        }
        if (!exited.isEmpty()) {
            List<String> inspect = new ArrayList<>(Arrays.asList("docker", "inspect", "--format", "{{.Id}} {{.State.FinishedAt}}"));
            inspect.addAll(exited);
            long now = System.currentTimeMillis();
            for (String line : readCommandOutput(inspect.toArray(new String[0]))) {
                String[] f = line.trim().split(" ");
                if (f.length < 2) {
                    continue;
                }
                try {
                    if (now - java.time.Instant.parse(f[1]).toEpochMilli() < STALE_CONTAINER_MIN_AGE_MS) {
                        continue;
                    }
                } catch (RuntimeException unparsable) {
                    continue;
                }
                for (String id : exited) {
                    if (f[0].startsWith(id)) {
                        candidates.add(id);
                        break;
                    }
                }
            }
        }
        if (!candidates.isEmpty()) {
            logger.info("Removing " + what + ": " + String.join(",", candidates));
            List<String> cmd = new ArrayList<>(Arrays.asList("docker", "rm", "-f"));
            cmd.addAll(candidates);
            new ProcessBuilder(cmd).inheritIO().start().waitFor();
        }
    }

    /** Removes the cancelled request's own build and test containers on this host. */
    private void cleanupContainersForCancel(String requestId) throws IOException, InterruptedException {
        if (!DockerUtils.isDockerAvailable()) {
            logger.info("Docker not available; skipping cancel cleanup");
            return;
        }
        if (!RequestIds.isValid(requestId)) {
            return;
        }
        removeContainers("containers of cancelled request " + requestId,
            "--filter", DockerLabels.requestFilter(requestId));
    }

    private void removeContainers(String what, String... filters) throws IOException, InterruptedException {
        List<String> listCmd = new ArrayList<>(Arrays.asList("docker", "ps", "-aq"));
        listCmd.addAll(Arrays.asList(filters));
        List<String> ids = readCommandOutput(listCmd.toArray(new String[0]));
        if (!ids.isEmpty()) {
            logger.info("Removing " + what + ": " + String.join(",", ids));
            List<String> cmd = new ArrayList<>(Arrays.asList("docker", "rm", "-f"));
            cmd.addAll(ids);
            new ProcessBuilder(cmd).inheritIO().start().waitFor();
        }
    }

    /** Leaves only the given marker (or none) in the request's log directory, if it has one. */
    private void markRequestState(String requestId, String marker) {
        try {
            java.nio.file.Path dir = RequestIds.resolveUnder(java.nio.file.Paths.get(logConfig.getRequestsDir()), requestId);
            if (!java.nio.file.Files.isDirectory(dir)) {
                return;
            }
            java.nio.file.Files.deleteIfExists(dir.resolve(QUEUED_MARKER));
            java.nio.file.Files.deleteIfExists(dir.resolve(RUNNING_MARKER));
            if (marker != null) {
                java.nio.file.Files.write(dir.resolve(marker),
                    String.valueOf(System.currentTimeMillis()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            logger.fine("[" + requestId + "] Could not mark request state: " + e.getMessage());
        }
    }

    /** /status answers entry for taskId from now on, also after a restart. */
    private void recordEndedRequest(String taskId, JSONObject entry) {
        endedRequests.put(taskId, entry);
        try {
            java.nio.file.Path file = java.nio.file.Paths.get(logConfig.getSystemDir(), ENDED_REQUESTS_FILE);
            java.nio.file.Files.createDirectories(file.getParent());
            java.nio.file.Files.write(file, (entry.toString() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            logger.warning("[" + taskId + "] Could not keep the record of its end: " + e.getMessage());
        }
    }

    /** The records of ended requests from before this start (the newest MAX_ENDED_REQUESTS). */
    void loadEndedRequests() {
        java.nio.file.Path file = java.nio.file.Paths.get(logConfig.getSystemDir(), ENDED_REQUESTS_FILE);
        if (!java.nio.file.Files.isRegularFile(file)) {
            return;
        }
        try {
            List<String> lines = java.nio.file.Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8);
            List<String> kept = lines.subList(Math.max(0, lines.size() - MAX_ENDED_REQUESTS), lines.size());
            for (String line : kept) {
                try {
                    JSONObject entry = new JSONObject(line);
                    endedRequests.put(entry.getString("taskId"), entry);
                } catch (Exception badLine) {
                    // a line cut short by a crash
                }
            }
            if (lines.size() > 2 * MAX_ENDED_REQUESTS) {
                java.nio.file.Files.write(file, (String.join("\n", kept) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            logger.warning("Could not read " + file + ": " + e.getMessage());
        }
    }

    /**
     * Requests the last Builder process held when it stopped: queued ones are queued again, in
     * arrival order (they never started); running ones were cut off, so they are recorded as
     * interrupted and their callback gets an error, as for a request that failed, so the client
     * and the report see an end instead of a request that vanished.
     */
    void recoverRequestsOfLastRun() {
        File[] dirs = new File(logConfig.getRequestsDir()).listFiles(File::isDirectory);
        if (dirs == null) {
            return;
        }
        Arrays.sort(dirs, Comparator.comparing(File::getName));
        int requeued = 0;
        for (File dir : dirs) {
            String requestId = dir.getName();
            boolean wasQueued = new File(dir, QUEUED_MARKER).isFile();
            boolean wasRunning = new File(dir, RUNNING_MARKER).isFile();
            if (!wasQueued && !wasRunning) {
                continue;
            }
            markRequestState(requestId, null);
            JSONObject request = null;
            try {
                request = new JSONObject(new String(java.nio.file.Files.readAllBytes(new File(dir, "request.json").toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception e) {
                logger.warning("[" + requestId + "] Cannot read the request of the last run: " + e.getMessage());
            }
            if (request != null && request.has(RegressionOptions.FIELD)) {
                try {
                    regressions.accept(requestId, request);
                } catch (IOException | RuntimeException e) {
                    logger.warning("[" + requestId + "] Cannot open the results of the last run: " + e.getMessage());
                }
            }
            JSONObject upload = request != null ? request.optJSONObject("buildUpload") : null;
            boolean secretLost = upload != null && "***".equals(upload.optString("password"));
            if (wasQueued && request != null && !secretLost) {
                request.put("requestId", requestId);
                pendingRequests.offer(new QueuedBuildRequest(requestId, request));
                markRequestState(requestId, QUEUED_MARKER);
                requeued++;
                logger.info("[" + requestId + "] Queued again: it was waiting when the Builder stopped");
                continue;
            }
            String message = wasRunning
                ? "The Builder restarted while this request was running; it did not finish. Send it again."
                : "The Builder restarted while this request was queued and could not queue it again"
                    + (secretLost ? " (its upload password is not kept on disk)" : "") + ". Send it again.";
            logger.warning("[" + requestId + "] " + message);
            recordEndedRequest(requestId, new JSONObject()
                .put("status", "interrupted")
                .put("taskId", requestId)
                .put("removedAt", System.currentTimeMillis())
                .put("message", message));
            interruptRegression(requestId, request, message);
            String callbackUrl = request != null ? request.optString("callbackUrl", "") : "";
            if (!callbackUrl.isEmpty()) {
                sendInterruptedCallback(callbackUrl, requestId, message);
            }
        }
        if (requeued > 0) {
            logger.info("Queued " + requeued + " request(s) of the last run again");
        }
    }

    /**
     * The cases of a regression request that was running go on at its testers. Its runner will send
     * the rest again as soon as it sees the request's end, so that comes after they were stopped.
     */
    private void interruptRegression(String requestId, JSONObject request, String message) {
        RegressionRequest regression = regressions.get(requestId);
        if (regression == null) {
            return;
        }
        regression.started();
        regression.stopping("interrupted", message);
        Thread stopper = new Thread(() -> {
            try {
                new BuilderTask(requestId, request, config, null).cancelAtTesters();
            } catch (RuntimeException e) {
                logger.warning("[" + requestId + "] Stopping its cases at the testers failed: " + e);
            } finally {
                regressions.ended(requestId, "interrupted", message);
            }
        }, "interrupted-regression-" + requestId);
        stopper.setDaemon(true);
        stopper.start();
    }

    /** Stops a regression request whose runner went away. Unlike /queue/remove, its results stay. */
    private void cancelRegression(String taskId, String why) {
        RegressionRequest regression = regressions.get(taskId);
        BuilderTask running;
        boolean queued;
        synchronized (taskDispatchLock) {
            running = activeTasks.get(taskId);
            queued = running == null && removeFromPendingQueue(taskId);
        }
        if (regression == null || (running == null && !queued)) {
            return;
        }
        regression.stopping("cancelled", why);
        logger.warning("[" + taskId + "] Regression request cancelled: " + why);
        recordEndedRequest(taskId, new JSONObject().put("status", "cancelled").put("taskId", taskId)
            .put("removedAt", System.currentTimeMillis()).put("message", why));
        if (running != null) {
            running.requestCancel(false);
        } else {
            markRequestState(taskId, null);
            regressions.ended(taskId, "cancelled", why);
        }
    }

    /** The cases of a testcase commit as CTP would select them (ShellPlan), and the CTP commit to run them with. */
    private JSONObject shellPlan(JSONObject body) throws Exception {
        String commit = body.getString("tcCommit").trim();
        File repo = new File(config.getShellTcDir());
        Set<String> remotes = new LinkedHashSet<>();
        String preferred = config.getShellTcPreferredRemote();
        if (preferred != null && !preferred.trim().isEmpty()) {
            remotes.add(preferred.trim());
        }
        remotes.add("upstream");
        remotes.add("origin");
        if (!commit.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("tcCommit must be 40 hex digits");
        }
        String root = body.optString("root", "shell");
        String excludeFile = body.optString("excludeFile", "");
        if (!root.matches("[A-Za-z0-9_]+") || excludeFile.startsWith("/") || excludeFile.contains("..")) {
            throw new IllegalArgumentException("root and excludeFile are paths in the testcase repository");
        }
        List<String> extra = new ArrayList<>();
        JSONArray more = body.optJSONArray("extraExcludes");
        for (int i = 0; more != null && i < more.length(); i++) {
            extra.add(more.getString(i));
        }
        CaseFiles files = CaseFiles.of(body.optJSONArray("files"));
        ShellPlan.ensureCommit(repo, remotes, commit, 60_000L);   // the runner waits 120 s for its answer
        JSONObject ctp = CtpProvisioner.resolveRemoteProvenance(config.getCtpSqlRepo(), config.getCtpSqlRef(), config.getCtpSqlPin(), logger);
        String ctpCommit = ctp == null ? "" : ctp.optString("baseSha");
        if (!ctpCommit.matches("[0-9a-f]{40}")) {
            throw new ShellPlan.Unavailable("The CTP commit the cases would run with cannot be resolved: " + config.getCtpSqlRef()
                + " of " + config.getCtpSqlRepo());
        }
        return ShellPlan.of(repo, commit, root, body.optString("excludeMacro", ""), excludeFile, extra, files).toJSON()
            .put("tcCommit", commit).put("ctpCommit", ctpCommit);
    }

    /** What each tester says about itself: {"testers": {"host:port": {health} or {"error": reason}}}. */
    private JSONObject testersHealth(String ips) throws InterruptedException {
        Map<String, Callable<JSONObject>> asks = new LinkedHashMap<>();
        for (String ip : ips.split(",")) {
            String node = ip.trim();
            if (!node.isEmpty()) {
                if (!node.matches("[A-Za-z0-9.-]+(:\\d{1,5})?")) {
                    throw new IllegalArgumentException("Not a tester's address: " + node);
                }
                asks.put(node, () -> testerHealth(node.contains(":") ? node : node + ":" + config.getTesterPort()));
            }
        }
        JSONObject testers = new JSONObject();
        if (asks.isEmpty()) {
            return new JSONObject().put("testers", testers);
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(16, asks.size()));
        try {
            List<Future<JSONObject>> answers = pool.invokeAll(asks.values());
            int i = 0;
            for (String node : asks.keySet()) {
                JSONObject health;
                try {
                    health = answers.get(i++).get();
                } catch (ExecutionException e) {
                    health = new JSONObject().put("error", String.valueOf(e.getCause()));
                }
                testers.put(node, health);
            }
        } finally {
            pool.shutdownNow();
        }
        return new JSONObject().put("testers", testers);
    }

    private static JSONObject testerHealth(String node) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://" + node + "/health").openConnection();
        conn.setConnectTimeout(5_000);
        conn.setReadTimeout(15_000);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                return new JSONObject().put("error", "HTTP " + code);
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    body.write(buffer, 0, n);
                }
            }
            return new JSONObject(new String(body.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            conn.disconnect();
        }
    }

    private static Map<String, String> queryParams(HttpExchange exchange) throws IOException {
        Map<String, String> params = new HashMap<>();
        String query = exchange.getRequestURI().getRawQuery();
        for (String param : query == null ? new String[0] : query.split("&")) {
            int eq = param.indexOf('=');
            if (eq > 0) {
                params.put(URLDecoder.decode(param.substring(0, eq), "UTF-8"), URLDecoder.decode(param.substring(eq + 1), "UTF-8"));
            }
        }
        return params;
    }

    /** Sends what body returns: 200, or 400 for a request that cannot be answered, or 500. */
    private void answer(HttpExchange exchange, String method, Callable<JSONObject> body) throws IOException {
        if (!method.equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method not allowed");
            return;
        }
        int code = 200;
        JSONObject answer;
        try {
            answer = body.call();
        } catch (Exception e) {
            boolean clientError = e instanceof IllegalArgumentException || e instanceof org.json.JSONException;
            code = clientError ? 400 : e instanceof ShellPlan.Unavailable ? 503 : 500;
            logger.log(clientError ? Level.INFO : Level.WARNING, exchange.getRequestURI().getPath() + ": " + e);
            answer = new JSONObject().put("status", "error").put("message", String.valueOf(e.getMessage()));
        }
        sendJsonResponse(exchange, code, answer);
    }

    /** The error callback BuilderTask sends for a failed request, in the background with retries. */
    private void sendInterruptedCallback(String callbackUrl, String requestId, String message) {
        byte[] body = new JSONObject()
            .put("requestId", requestId)
            .put("taskId", requestId)
            .put("status", "error")
            .put("message", message)
            .put("timestamp", System.currentTimeMillis())
            .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Thread sender = new Thread(() -> {
            // The report server may be restarting with the Builder
            for (int attempt = 1; attempt <= 5; attempt++) {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(callbackUrl).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    conn.setConnectTimeout(10_000);
                    conn.setReadTimeout(60_000);
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(body.length);
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(body);
                    }
                    int code = conn.getResponseCode();
                    if (code >= 200 && code < 300) {
                        logger.info("[" + requestId + "] Sent the interrupted request's error callback to " + callbackUrl);
                        return;
                    }
                    logger.warning("[" + requestId + "] Error callback rejected with HTTP " + code);
                    if (code < 500) {
                        return;
                    }
                } catch (IOException e) {
                    logger.fine("[" + requestId + "] Error callback attempt " + attempt + " failed: " + e.getMessage());
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
                try {
                    Thread.sleep(attempt * 15_000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
            logger.warning("[" + requestId + "] The interrupted request's error callback was not delivered to " + callbackUrl);
        }, "interrupted-callback-" + requestId);
        sender.setDaemon(true);
        sender.start();
    }

    /** 1-based position of requestId in the queue, or 0 when it is not queued. */
    private int queuePosition(String requestId) {
        int position = 1;
        for (QueuedBuildRequest qr : pendingRequests) {
            if (qr != null && requestId.equals(qr.getRequestId())) {
                return position;
            }
            position++;
        }
        return 0;
    }

    /**
     * The client behind a request: the address the dashboard gateway forwards (X-Forwarded-For)
     * or the peer address, with its User-Agent.
     */
    private static String describeRequester(HttpExchange exchange) {
        String address = exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null
            ? exchange.getRemoteAddress().getAddress().getHostAddress() : "unknown";
        String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.trim().isEmpty()) {
            address = forwarded.split(",")[0].trim() + " (via " + address + ")";
        }
        String agent = exchange.getRequestHeaders().getFirst("User-Agent");
        return agent == null || agent.trim().isEmpty() ? address : address + ", " + agent.trim();
    }

    private boolean removeFromPendingQueue(String requestId) {
        boolean removed = false;
        Iterator<QueuedBuildRequest> it = pendingRequests.iterator();
        while (it.hasNext()) {
            QueuedBuildRequest qr = it.next();
            if (qr != null && requestId.equals(qr.getRequestId())) {
                it.remove();
                removed = true;
            }
        }
        return removed;
    }

    private List<String> readCommandOutput(String[] cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line; while ((line = r.readLine()) != null) { if (!line.trim().isEmpty()) lines.add(line.trim()); }
        }
        p.waitFor();
        return lines;
    }
    
    /**
     * Rotates old logs and build directories and removes stale containers, in the background and
     * one round at a time (a round asked for while one is pending is not added). This ran inside
     * POST /build: on a busy disk it took longer than clients wait (10 s), so a request the
     * Builder accepted looked failed to its client, which could send it again. The running and
     * queued requests' logs, packages and containers are kept.
     */
    private void scheduleHousekeeping() {
        if (!housekeepingPending.compareAndSet(false, true)) {
            return;
        }
        try {
            housekeeping.submit(() -> {
                housekeepingPending.set(false);
                try {
                    Set<String> packagesInUse = new HashSet<>();
                    for (BuilderTask running : activeTasks.values()) {
                        packagesInUse.addAll(running.getPackagesInUse());
                    }
                    logRotationManager.performCleanup(config.getWorkDir(), packagesInUse, heldRequestIds());
                } catch (RuntimeException e) {
                    logger.warning("Log rotation failed: " + e.getMessage());
                }
                try {
                    cleanupStaleContainers();
                } catch (Exception cleanupEx) {
                    logger.warning("Container cleanup skipped due to error: " + cleanupEx.getMessage());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            housekeepingPending.set(false);
        }
    }

    /**
     * Whether a request may start now: fewer than max_concurrent_requests run, and for a bulk
     * request fewer than max_concurrent_bulk_requests bulk ones. QAHome's regression is counted by
     * itself: its request runs for hours, and beside it the others keep all their places.
     * Called holding taskDispatchLock.
     */
    private boolean canStartLocked(String taskId, JSONObject request) {
        int running = regressions.get(taskId) != null ? regressionTasks.size() : activeTasks.size() - regressionTasks.size();
        if (running >= maxConcurrentRequests) {
            return false;
        }
        return !isBulkRequest(request) || bulkTasks.size() < maxConcurrentBulkRequests;
    }

    /** Whether a queued request could start now (then it goes first; arrival order is kept). */
    private boolean anyQueuedCanStartLocked() {
        for (QueuedBuildRequest queued : pendingRequests) {
            if (canStartLocked(queued.getRequestId(), queued.getRequest())) {
                return true;
            }
        }
        return false;
    }

    /**
     * A bulk request: the full SQL suite, or at least bulk_request_min_cases test executions
     * (cases x builds). Bulk requests take hours and fill every tester; at most
     * max_concurrent_bulk_requests run at once, while small requests keep starting beside them.
     */
    boolean isBulkRequest(JSONObject request) {
        if (request == null) {
            return false;
        }
        if (request.optBoolean(SqlFullSuite.REQUEST_FIELD, false)) {
            return true;
        }
        if (request.optBoolean("buildOnly", false)) {
            return false;
        }
        JSONArray tests = request.optJSONArray("tests");
        int cases = tests != null ? tests.length() : 0;
        int builds = 1;
        if (request.has(OfficialBuilds.REQUEST_FIELD)) {
            try {
                builds = Math.max(1, OfficialBuilds.parse(request.get(OfficialBuilds.REQUEST_FIELD)).size());
            } catch (RuntimeException ignore) {
                builds = 1;
            }
        } else if (request.optJSONArray("commits") != null) {
            builds = Math.max(1, request.optJSONArray("commits").length());
        }
        return (long) cases * builds >= config.getBulkRequestMinCases();
    }

    /** Requests this Builder holds (running or queued): log rotation keeps their directories. */
    private Set<String> heldRequestIds() {
        Set<String> held = new HashSet<>(activeTasks.keySet());
        for (QueuedBuildRequest queued : pendingRequests) {
            held.add(queued.getRequestId());
        }
        return held;
    }

    /**
     * Process the next queued build request if capacity is available.
     * Called automatically when a build task completes.
     */
    private void processNextQueuedRequest() {
        // Drain queue while capacity is available; admission is lock-protected to prevent races.
        while (true) {
            QueuedBuildRequest queuedRequest;
            synchronized (taskDispatchLock) {
                // The first queued request that may start now: a bulk request waiting for the bulk
                // slot does not hold up the small requests behind it
                queuedRequest = null;
                for (QueuedBuildRequest candidate : pendingRequests) {
                    if (canStartLocked(candidate.getRequestId(), candidate.getRequest())) {
                        queuedRequest = candidate;
                        break;
                    }
                }
                if (queuedRequest == null || !pendingRequests.remove(queuedRequest)) {
                    return;
                }

                String taskId = queuedRequest.getRequestId();
                JSONObject request = queuedRequest.getRequest();

                logger.info(String.format("[%s] Starting queued build request (waited %dms, remaining in queue: %d)",
                    taskId, queuedRequest.getWaitTimeMs(), pendingRequests.size()));

                try {
                    submitTaskLocked(taskId, request);
                } catch (Exception e) {
                    logger.log(Level.SEVERE, String.format("[%s] Error processing queued request", taskId), e);
                    activeTasks.remove(taskId);
                    bulkTasks.remove(taskId);
                    regressionTasks.remove(taskId);
                    // Continue loop to try next queued request
                }
            }
        }
    }
    
    public static void main(String[] args) {
        try {
            // Setup logging
            LogManager.getLogManager().reset();
            Logger rootLogger = Logger.getLogger("");
            ConsoleHandler consoleHandler = new ConsoleHandler();
            consoleHandler.setLevel(Level.INFO);
            consoleHandler.setFormatter(new SimpleFormatter());
            rootLogger.addHandler(consoleHandler);
            
            // System log directory
            String systemLogDir = System.getProperty("user.home") + "/cubrid-testtools/CTP/builder_tester/log/system";
            new File(systemLogDir).mkdirs();
            
            // Clean up any existing lock files and numbered log files
            File logDir = new File(systemLogDir);
            File[] oldLogFiles = logDir.listFiles((dir, name) -> 
                name.matches("builder\\.log\\.(\\d+|lck)"));
            if (oldLogFiles != null) {
                for (File oldFile : oldLogFiles) {
                    oldFile.delete();
                }
            }
            
            // Use StreamHandler with FileOutputStream for direct control over file append
            // This avoids FileHandler's automatic rotation behavior
            String logFilePath = systemLogDir + "/builder.log";
            FileOutputStream fos = new FileOutputStream(logFilePath, true); // true = append mode
            StreamHandler streamHandler = new StreamHandler(fos, new SimpleFormatter());
            streamHandler.setLevel(Level.ALL);
            rootLogger.addHandler(streamHandler);

            rootLogger.setLevel(Level.INFO);
            
            // Load configuration
            String configFile = "conf/builder.conf";
            if (args.length > 0) {
                configFile = args[0];
            }
            
            BuilderConfig config = new BuilderConfig(configFile);
            
            // Create and start builder
            Builder builder = new Builder(config);
            builder.start();
            
            // Add shutdown hook
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                logger.info("Shutting down...");
                builder.stop();
                
                // Flush and close the stream handler
                streamHandler.flush();
                streamHandler.close();
                
                // Clean up any lock files that might have been created
                File lockFile = new File(systemLogDir + "/builder.log.lck");
                if (lockFile.exists()) {
                    lockFile.delete();
                }
            }));
            
            // Keep running
            Thread.currentThread().join();
            
        } catch (Exception e) {
            logger.log(Level.SEVERE, "Failed to start Builder", e);
            System.exit(1);
        }
    }
}
