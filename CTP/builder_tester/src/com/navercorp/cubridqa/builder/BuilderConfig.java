/**
 * Copyright (c) 2016, Search Solution Corporation. All rights reserved.
 */
package com.navercorp.cubridqa.builder;

import java.io.*;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import java.util.Locale;

/**
 * BuilderConfig - Configuration for builder/tester services
 */
public class BuilderConfig {
    private final Properties properties;
    
    // Configuration keys
    private static final String LISTEN_PORT = "listen_port";
    private static final String CUBRID_SRC_DIR = "cubrid_src_dir";
    private static final String SHELL_TC_DIR = "shell_tc_dir";
    private static final String SHELL_TC_OVERLAY_MODE = "shell_tc_overlay_mode";
    private static final String SHELL_TC_OVERLAY_DIR = "shell_tc_overlay_dir";
    private static final String SHELL_TC_BRANCH = "shell_tc_branch";
    private static final String SHELL_TC_PREFERRED_REMOTE = "shell_tc_preferred_remote";
    private static final String BUILD_ARG = "build_arg";
    private static final String BUILD_DIR = "build_dir";
    private static final String WORK_DIR = "work_dir";
    private static final String TESTER_PORT = "tester_port";
    private static final String MAX_CONCURRENT_BUILDS = "max_concurrent_builds";
    private static final String MAX_CONCURRENT_TESTS = "max_concurrent_tests"; // Only valid in tester.conf
    private static final String MAX_CONCURRENT_TESTS_HEAVY_QUEUE = "max_concurrent_tests_heavy_queue";
    private static final String MAX_CONCURRENT_TESTS_POST_HEAVY = "max_concurrent_tests_post_heavy";
    private static final String USE_DOCKER = "use_docker";
    private static final String USE_PREBUILT_DOCKER_IMAGES = "use_prebuilt_docker_images";
    private static final String DOCKER_BUILD_IMAGE = "docker_build_image";
    private static final String DOCKER_TEST_IMAGE = "docker_test_image";
    private static final String BUILD_CACHE_SIZE = "build_cache_size";
    private static final String MAX_REQUEST_LOGS = "max_request_logs";
    private static final String MAX_TAR_FILES = "max_tar_files";
    private static final String ENABLE_REQUEST_GROUPING = "enable_request_grouping";
    private static final String RETRY_COUNT = "retry_count"; // DEPRECATED v1: number of retries/repeats (kept for migration)
    private static final String RUN_MODE = "run_mode"; // Builder: test execution mode (until-pass, until-fail, fixed-runs)
    // v2 unified run semantics
    private static final String MIN_RUNS = "min_runs";
    private static final String MAX_RUNS = "max_runs";
    private static final String TIME_BUDGET_MS = "time_budget_ms";
    private static final String TEST_READ_TIMEOUT_MINUTES = "test_read_timeout_minutes"; // Tester: HTTP read timeout for /test
    private static final String LOG_FETCH_CONNECT_TIMEOUT_SECONDS = "log_fetch_connect_timeout_seconds";
    private static final String LOG_FETCH_READ_TIMEOUT_SECONDS = "log_fetch_read_timeout_seconds";
    private static final String LOG_FILE_VERIFICATION_TIMEOUT_SECONDS = "log_file_verification_timeout_seconds";
    private static final String SFTP_KNOWN_HOSTS_PATH = "sftp_known_hosts_path";
    private static final String SFTP_STRICT_HOST_KEY_CHECKING = "sftp_strict_host_key_checking";
    private static final String SFTP_CONNECT_TIMEOUT_MS = "sftp_connect_timeout_ms";
    private static final String STATS_ENABLED = "stats_enabled"; // Tester: enable per-test metrics/WAL
    private static final String WAL_COLLECTION_ENABLED = "wal_collection_enabled"; // Tester: enable WAL persistence
    private static final String DOCKER_STATS_INTERVAL_MS = "docker_stats_interval_ms"; // Tester: docker stats sampling interval
    private static final String OPTIMIZED_DOCKER_ENABLED = "optimized_docker_enabled"; // Enable Docker image caching
    private static final String DOCKER_ENFORCE_MEMORY_LIMITS = "docker_enforce_memory_limits"; // Enforce Docker memory limits from predictions (default false)
    private static final String DOCKER_ENFORCE_CPU_LIMITS = "docker_enforce_cpu_limits"; // Enforce Docker CPU limits from predictions (default false)
    // Resource limit override values (null = use predicted demand)
    private static final String DOCKER_CPU_LIMIT_MILLICORES = "docker_cpu_limit_millicores";
    private static final String DOCKER_MEMORY_LIMIT_MB = "docker_memory_limit_mb";
    private static final String DOCKER_IO_READ_LIMIT_MBPS = "docker_io_read_limit_mbps";
    private static final String DOCKER_IO_WRITE_LIMIT_MBPS = "docker_io_write_limit_mbps";
    private static final String DOCKER_IO_DEVICE = "docker_io_device"; // Block device for I/O limits (auto-detect if not set)
    private static final String CCACHE_ENABLED = "ccache_enabled";
    private static final String CCACHE_DIR = "ccache_dir";
    private static final String CCACHE_MAX_SIZE = "ccache_max_size";
    private static final String CCACHE_COMPILERCHECK = "ccache_compilercheck";
    private static final String CCACHE_HARDLINK = "ccache_hardlink";
    private static final String CCACHE_READONLY_DIRECT = "ccache_readonly_direct";
    private static final String CCACHE_STATS = "ccache_stats";
    private static final String CCACHE_NAMESPACE = "ccache_namespace";
    private static final String CCACHE_SLOPPINESS = "ccache_sloppiness";
    private static final String BUILD_ACCEL_ENABLED = "build_accel_enabled";
    private static final String BUILD_WORKSPACE_REUSE = "build_workspace_reuse";
    private static final String BUILD_WORKSPACE_REUSE_MAX = "build_workspace_reuse_max";
    private static final String BUILD_WORKSPACE_REUSE_BRANCHES = "build_workspace_reuse_branches";
    private static final String PARALLEL_JOBS = "parallel_jobs";
    private static final String SHELL_TC_SYNC_INTERVAL_SECONDS = "shell_tc_sync_interval_seconds";
    private static final String SHELL_TC_SYNC_MODE = "shell_tc_sync_mode";
    private static final String COMMIT_BUILD_MODE = "commit_build_mode";

    // SQL tester configuration (cubrid-testcases repo + CTP payload + execution)
    private static final String SQL_TC_DIR = "sql_tc_dir";
    private static final String SQL_TC_BRANCH = "sql_tc_branch";
    private static final String SQL_TC_PREFERRED_REMOTE = "sql_tc_preferred_remote";
    private static final String SQL_TC_SYNC_MODE = "sql_tc_sync_mode";
    private static final String SQL_TC_SYNC_INTERVAL_SECONDS = "sql_tc_sync_interval_seconds";
    private static final String CTP_SQL_REPO = "ctp_sql_repo";
    private static final String OFFICIAL_BUILD_STORE_URL = "official_build_store_url";
    private static final String TC_PIN_REPO_URL = "tc_pin_repo_url";
    private static final String CI_BUILDS = "ci_builds";
    private static final String CI_BUILD_STORE_URL = "ci_build_store_url";
    private static final String CI_BUILD_NAMESPACES = "ci_build_namespaces";
    private static final String CI_BUILD_MAX_MB = "ci_build_max_mb";
    private static final String CTP_SQL_REF = "ctp_sql_ref";
    private static final String CTP_SQL_PIN = "ctp_sql_pin";
    private static final String CTP_SQL_PAYLOAD_KEEP = "ctp_sql_payload_keep";
    private static final String SQL_EXEC_MODE = "sql_exec_mode";
    private static final String SQL_CASE_TIMEOUT_SEC = "sql_case_timeout_sec";
    private static final String SQL_DB_NAME = "sql_db_name";
    private static final String SQL_DB_CHARSET = "sql_db_charset";
    private static final String SQL_CREATEDB_OPTS = "sql_createdb_opts";
    private static final String SQL_LOAD_STORED_PROCEDURES = "sql_load_stored_procedures";
    private static final String SQL_NEED_MAKE_LOCALE = "sql_need_make_locale";
    private static final String SQL_HA_MODE = "sql_ha_mode";
    private static final String SQL_FRESH_VERIFY_ON_FAIL = "sql_fresh_verify_on_fail";
    private static final String SQL_AGENTS_PER_COMMIT = "sql_agents_per_commit";
    private static final String SQL_AGENT_IDLE_TIMEOUT_SEC = "sql_agent_idle_timeout_sec";
    private static final String SQL_AGENT_MAX_CASES = "sql_agent_max_cases";

    // Smart scheduling configuration
    private static final String SMART_SCHEDULING_ENABLED = "smart_scheduling_enabled";
    private static final String SCHEDULING_MICE_THRESHOLD_MS = "scheduling_mice_threshold_ms";
    private static final String SCHEDULING_ELEPHANT_WEIGHT = "scheduling_elephant_weight";
    private static final String SCHEDULING_ELEPHANT_LOAD_PENALTY = "scheduling_elephant_load_penalty";
    private static final String SCHEDULING_WEIGHT_PRESSURE = "scheduling_weight_pressure";
    private static final String SCHEDULING_WEIGHT_DURATION = "scheduling_weight_duration";
    private static final String SCHEDULING_WEIGHT_IMAGE_CACHE = "scheduling_weight_image_cache";
    private static final String SCHEDULING_WEIGHT_PACKAGE_CACHE = "scheduling_weight_package_cache";
    private static final String SCHEDULING_WEIGHT_AGE_BOOST = "scheduling_weight_age_boost";
    private static final String SCHEDULING_NODE_POLL_INTERVAL_SECONDS = "scheduling_node_poll_interval_seconds";
    private static final String SCHEDULING_NODE_STALE_THRESHOLD_SECONDS = "scheduling_node_stale_threshold_seconds";
    private static final String SCHEDULING_IO_LIGHT_THRESHOLD = "scheduling_io_light_threshold";
    private static final String SCHEDULING_IO_HEAVY_THRESHOLD = "scheduling_io_heavy_threshold";
    private static final String SCHEDULING_MIX_LONG_FRACTION = "scheduling_mix_long_fraction";
    private static final String SCHEDULING_MIX_MEDIUM_FRACTION = "scheduling_mix_medium_fraction";
    private static final String SCHEDULING_MIX_SHORT_FRACTION = "scheduling_mix_short_fraction";
    private static final String PULL_SCHEDULING_ENABLED = "pull_scheduling_enabled";

    // Dimension-specific safety margins for resource headroom checks
    private static final String SCHEDULING_MARGIN_CPU_BASE = "scheduling_margin_cpu_base";
    private static final String SCHEDULING_MARGIN_MEM_BASE = "scheduling_margin_mem_base";
    private static final String SCHEDULING_MARGIN_IO_BASE = "scheduling_margin_io_base";
    private static final String SCHEDULING_MARGIN_NET_BASE = "scheduling_margin_net_base";
    private static final String SCHEDULING_MARGIN_IOPS_BASE = "scheduling_margin_iops_base";
    private static final String SCHEDULING_MARGIN_CONFIDENCE_FACTOR = "scheduling_margin_confidence_factor";
    private static final String USE_IOPS_PREDICTIONS = "use_iops_predictions";

    // Elastic Overcommit Configuration
    private static final String SCHEDULING_OVERCOMMIT_CPU = "scheduling_overcommit_cpu";
    private static final String SCHEDULING_OVERCOMMIT_MEM = "scheduling_overcommit_mem";
    private static final String SCHEDULING_CIRCUIT_BREAKER_CPU = "scheduling_circuit_breaker_cpu";
    private static final String SCHEDULING_CIRCUIT_BREAKER_MEM = "scheduling_circuit_breaker_mem";

    // Heavy Test Scheduling Configuration
    private static final String ELEPHANT_MIN_MS = "elephant_min_ms";
    private static final String SCHEDULING_WEIGHT_HEAVY = "scheduling_weight_heavy";
    private static final String HEAVY_CPU_FACTOR = "heavy_cpu_factor";
    private static final String HEAVY_MEM_FACTOR = "heavy_mem_factor";
    private static final String HEAVY_IO_FACTOR = "heavy_io_factor";
    private static final String EXTREME_IO_CAPACITY_FRACTION = "extreme_io_capacity_fraction";

    // Predictor configuration
    private static final String PREDICTOR_PEAK_BLEND_CPU_MAX = "predictor_peak_blend_cpu_max";
    private static final String PREDICTOR_PEAK_BLEND_MEM_MAX = "predictor_peak_blend_mem_max";
    private static final String PREDICTOR_PEAK_BLEND_IO_MAX = "predictor_peak_blend_io_max";
    private static final String PREDICTOR_PEAK_BLEND_IOPS_MAX = "predictor_peak_blend_iops_max";
    private static final String PREDICTOR_PEAK_BLEND_NET_MAX = "predictor_peak_blend_net_max";
    private enum ShellTcOverlayMode { AUTO, ENABLED, DISABLED }

    private static final Object SHELL_TC_OVERLAY_LOCK = new Object();

    private Path shellTcSourceDir;
    private Path shellTcEffectiveDir;
    private Path shellTcOverlayDir;
    private ShellTcOverlayMode shellTcOverlayMode;
    
    // Base directory for resolving relative paths (parent of config file)
    private Path configBaseDir;

    public BuilderConfig(String configFile) throws IOException {
        this.properties = new Properties();
        loadConfiguration(configFile);
        validateConfiguration();
        initializeShellTestcaseWorkspace();
    }
    
    private void loadConfiguration(String configFile) throws IOException {
        File file = new File(configFile);
        if (!file.exists()) {
            throw new FileNotFoundException("Configuration file not found: " + configFile);
        }
        
        // Store the config file's parent directory for resolving relative paths
        this.configBaseDir = file.getAbsoluteFile().getParentFile().getParentFile().toPath();
        
        try (FileInputStream fis = new FileInputStream(file)) {
            properties.load(fis);
        }
        stripTrailingCommentsAndSpace();

        // Expand environment variables in property values
        expandEnvironmentVariables();
    }
    
    /**
     * Returns the base directory for the builder (parent of conf/).
     * Used for resolving relative paths in configuration.
     */
    public Path getConfigBaseDir() {
        return configBaseDir;
    }
    
    /**
     * Resolves a path relative to the config base directory.
     * If the path is already absolute, returns it unchanged.
     */
    public Path resolveConfigPath(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        Path p = Paths.get(expandEnvironmentVariables(path));
        if (p.isAbsolute()) {
            return p;
        }
        return configBaseDir.resolve(p);
    }
    
    /**
     * java.util.Properties keeps everything after '=' as the value, so `key=true   ` reads as
     * "true   " (Boolean.parseBoolean -> false) and `key=300   # note` keeps the note.
     * Treat whitespace, '#', then whitespace or the end of the line as the start of a comment and
     * trim the rest. A '#' directly followed by text (e.g. "-DFOO=a #b", a URL fragment) is kept,
     * and every stripped comment is logged so a truncated value is visible.
     */
    private void stripTrailingCommentsAndSpace() {
        for (String key : properties.stringPropertyNames()) {
            String value = properties.getProperty(key);
            String cleaned = value.replaceFirst("\\s+#(\\s.*)?$", "").trim();
            if (!cleaned.equals(value)) {
                if (!cleaned.equals(value.trim())) {
                    System.err.println("[config] " + key + ": ignoring inline comment; value is '" + cleaned + "'");
                }
                properties.setProperty(key, cleaned);
            }
        }
    }

    private void expandEnvironmentVariables() {
        for (String key : properties.stringPropertyNames()) {
            String value = properties.getProperty(key);
            String expandedValue = expandEnvironmentVariables(value);
            properties.setProperty(key, expandedValue);
        }
    }
    
    private static final java.util.regex.Pattern ENV_REFERENCE =
        java.util.regex.Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}|\\$([A-Za-z_][A-Za-z0-9_]*)");

    private String expandEnvironmentVariables(String value) {
        if (value == null) {
            return null;
        }
        
        String result = value;
        
        // Expand a leading tilde (~) to the home directory
        if (result.startsWith("~/")) {
            result = System.getProperty("user.home") + result.substring(1);
        }

        // Expand $VAR and ${VAR} by whole name. Replacing "$" + name for every environment variable
        // in turn let a shorter name corrupt a longer one ($CUBRID inside $CUBRID_DATABASES,
        // depending on HashMap order) and left ${VAR} unexpanded. Undefined variables stay as written.
        java.util.regex.Matcher m = ENV_REFERENCE.matcher(result);
        StringBuffer expanded = new StringBuffer();
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : m.group(2);
            String envValue = System.getenv(name);
            m.appendReplacement(expanded, java.util.regex.Matcher.quoteReplacement(envValue != null ? envValue : m.group()));
        }
        m.appendTail(expanded);
        return expanded.toString();
    }
    
    private void validateConfiguration() throws IllegalArgumentException {
        // Check required properties
        String[] required = {
            CUBRID_SRC_DIR, SHELL_TC_DIR
        };
        
        for (String key : required) {
            if (!properties.containsKey(key)) {
                throw new IllegalArgumentException("Missing required configuration: " + key);
            }
        }
        
        // Validate directories exist (CUBRID_SRC_DIR will be created/cloned automatically)
        validateDirectory(SHELL_TC_DIR);
    }
    
    private void validateDirectory(String key) {
        String path = properties.getProperty(key);
        File dir = new File(path);
        if (!dir.exists() || !dir.isDirectory()) {
            throw new IllegalArgumentException(
                "Directory does not exist: " + key + " = " + path);
        }
    }

    private void initializeShellTestcaseWorkspace() throws IOException {
        shellTcSourceDir = resolvePath(properties.getProperty(SHELL_TC_DIR));
        shellTcOverlayMode = parseShellTcOverlayMode(properties.getProperty(SHELL_TC_OVERLAY_MODE, "auto"));

        if (shellTcSourceDir == null || !Files.exists(shellTcSourceDir.resolve(".git"))) {
            shellTcEffectiveDir = shellTcSourceDir;
            shellTcOverlayDir = null;
            return;
        }

        boolean useOverlay = shouldUseOverlay(shellTcOverlayMode, shellTcSourceDir);
        if (!useOverlay) {
            shellTcEffectiveDir = shellTcSourceDir;
            shellTcOverlayDir = null;
            return;
        }

        String overlayDirProp = properties.getProperty(SHELL_TC_OVERLAY_DIR);
        Path candidateOverlayDir;
        if (overlayDirProp != null && !overlayDirProp.trim().isEmpty()) {
            candidateOverlayDir = resolvePath(overlayDirProp);
        } else {
            candidateOverlayDir = resolvePath(Paths.get(getWorkDir()).resolve("shell_tc_overlay").toString());
        }

        if (candidateOverlayDir.equals(shellTcSourceDir)) {
            shellTcEffectiveDir = shellTcSourceDir;
            shellTcOverlayDir = null;
            return;
        }

        shellTcOverlayDir = candidateOverlayDir;
        shellTcEffectiveDir = prepareShellTcOverlay(shellTcSourceDir, shellTcOverlayDir);
    }

    private Path resolvePath(String rawPath) {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            return null;
        }
        return Paths.get(rawPath).toAbsolutePath().normalize();
    }

    private ShellTcOverlayMode parseShellTcOverlayMode(String raw) {
        if (raw == null) {
            return ShellTcOverlayMode.AUTO;
        }
        String normalized = raw.trim().toLowerCase(Locale.ENGLISH);
        switch (normalized) {
            case "enabled":
            case "enable":
            case "true":
                return ShellTcOverlayMode.ENABLED;
            case "disabled":
            case "disable":
            case "false":
                return ShellTcOverlayMode.DISABLED;
            case "auto":
            case "":
                return ShellTcOverlayMode.AUTO;
            default:
                throw new IllegalArgumentException("Invalid shell_tc_overlay_mode: " + raw);
        }
    }

    private boolean shouldUseOverlay(ShellTcOverlayMode mode, Path source) {
        if (mode == ShellTcOverlayMode.ENABLED) {
            return true;
        }
        if (mode == ShellTcOverlayMode.DISABLED) {
            return false;
        }
        try {
            return source == null || !Files.isWritable(source);
        } catch (SecurityException e) {
            return true;
        }
    }

    // Marks a shell_tc_overlay_dir created here, so a broken clone may be deleted and recreated
    private static final String OVERLAY_MARKER = ".bt_shell_tc_overlay";

    private Path prepareShellTcOverlay(Path source, Path overlay) throws IOException {
        if (overlay == null) {
            return source;
        }

        Path parent = overlay.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        if (source != null && overlay.startsWith(source)) {
            throw new IOException("shell_tc_overlay_dir must not reside inside shell_tc_dir: " + overlay);
        }
        if (source != null && source.toAbsolutePath().normalize().startsWith(overlay.toAbsolutePath().normalize())) {
            throw new IOException("shell_tc_overlay_dir must not contain shell_tc_dir: " + overlay);
        }

        synchronized (SHELL_TC_OVERLAY_LOCK) {
            if (Files.exists(overlay) && !Files.exists(overlay.resolve(".git"))) {
                // Only replace what is ours to replace: a misconfigured overlay path ($HOME, a data
                // directory) used to be deleted recursively here.
                boolean empty;
                try (java.util.stream.Stream<Path> entries = Files.list(overlay)) {
                    empty = !entries.findAny().isPresent();
                }
                if (!empty && !Files.exists(overlay.resolve(OVERLAY_MARKER))) {
                    throw new IOException("shell_tc_overlay_dir exists, is not a git checkout and was not created by "
                        + "Builder-Tester; refusing to delete it: " + overlay);
                }
                deleteRecursively(overlay);
            }
            if (!Files.exists(overlay.resolve(".git"))) {
                cloneShellTestcases(source, overlay);
                Files.write(overlay.resolve(OVERLAY_MARKER), new byte[0]);
            }
            replicateGitRemotes(source, overlay);
        }
        return overlay;
    }

    private void cloneShellTestcases(Path source, Path overlay) throws IOException {
        Path parent = overlay.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        runCommand(parent, true,
            "git", "clone", "--no-hardlinks", source.toString(), overlay.toString());
    }

    private void replicateGitRemotes(Path source, Path overlay) throws IOException {
        CommandResult remoteList = runCommand(source, false, "git", "remote");
        if (!remoteList.isSuccess()) {
            return;
        }

        Set<String> remotes = new LinkedHashSet<>();
        for (String line : remoteList.output.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                remotes.add(trimmed);
            }
        }
        if (remotes.isEmpty()) {
            remotes.add("origin");
        }

        for (String remote : remotes) {
            Optional<String> urlOpt = readGitRemoteUrl(source, remote);
            if (!urlOpt.isPresent()) {
                continue;
            }
            String url = urlOpt.get().trim();
            if (url.isEmpty()) {
                continue;
            }
            configureGitRemote(overlay, remote, url);
        }
    }

    private Optional<String> readGitRemoteUrl(Path repo, String remote) throws IOException {
        CommandResult result = runCommand(repo, false,
            "git", "config", "--get", "remote." + remote + ".url");
        if (!result.isSuccess()) {
            return Optional.empty();
        }
        String output = result.output.trim();
        return output.isEmpty() ? Optional.empty() : Optional.of(output);
    }

    private void configureGitRemote(Path repo, String remote, String url) throws IOException {
        CommandResult setResult = runCommand(repo, false,
            "git", "remote", "set-url", remote, url);
        if (setResult.isSuccess()) {
            return;
        }
        CommandResult addResult = runCommand(repo, false,
            "git", "remote", "add", remote, url);
        if (!addResult.isSuccess()) {
            throw new IOException("Failed to configure git remote '" + remote + "' for " + repo + ": " + addResult.output);
        }
    }

    private void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private CommandResult runCommand(Path workingDir, String... command) throws IOException {
        return runCommand(workingDir, true, command);
    }

    private CommandResult runCommand(Path workingDir, boolean failOnNonZero, String... command) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command);
        if (workingDir != null) {
            pb.directory(workingDir.toFile());
        }
        pb.redirectErrorStream(true);
        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append(System.lineSeparator());
            }
        }
        int exitCode;
        try {
            exitCode = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running command: " + String.join(" ", command), e);
        }
        if (failOnNonZero && exitCode != 0) {
            throw new IOException("Command failed (" + exitCode + "): " + String.join(" ", command) +
                (output.length() > 0 ? System.lineSeparator() + output : ""));
        }
        return new CommandResult(exitCode, output.toString());
    }

    private static final class CommandResult {
        private final int exitCode;
        private final String output;

        private CommandResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }

        private boolean isSuccess() {
            return exitCode == 0;
        }
    }
    
    // Getters with defaults
    
    public int getListenPort() {
        return Integer.parseInt(properties.getProperty(LISTEN_PORT, "8089"));
    }
    
    public String getCubridSrcDir() {
        return properties.getProperty(CUBRID_SRC_DIR);
    }
    
    public String getShellTcDir() {
        if (shellTcEffectiveDir == null) {
            return properties.getProperty(SHELL_TC_DIR);
        }
        return shellTcEffectiveDir.toString();
    }

    public String getShellTcSourceDir() {
        return shellTcSourceDir != null ? shellTcSourceDir.toString() : properties.getProperty(SHELL_TC_DIR);
    }

    public boolean isShellTcOverlayActive() {
        return shellTcEffectiveDir != null && shellTcSourceDir != null && !shellTcEffectiveDir.equals(shellTcSourceDir);
    }

    public String getShellTcOverlayDir() {
        return shellTcOverlayDir != null ? shellTcOverlayDir.toString() : null;
    }

    public String getShellTcBranch() {
        return properties.getProperty(SHELL_TC_BRANCH, "develop");
    }

    public String getShellTcPreferredRemote() {
        return properties.getProperty(SHELL_TC_PREFERRED_REMOTE, "upstream");
    }
    
    public String getBuildArg() {
        return properties.getProperty(BUILD_ARG, "-g ninja -c -DENABLE_SYSTEMTAP=OFF build");
    }

    /**
     * Get build directory for a specific build type.
     * Build directory is constructed dynamically: build_x86_64_{buildType}
     *
     * @param buildType "debug" or "release"
     * @return build directory path
     */
    public String getBuildDir(String buildType) {
        if (buildType == null || buildType.trim().isEmpty()) {
            buildType = "release";
        }
        String mode = buildType.trim().equalsIgnoreCase("debug") ? "debug" : "release";
        return "build_x86_64_" + mode;
    }

    /**
     * Get build directory with default type (release).
     * Kept for backward compatibility.
     */
    public String getBuildDir() {
        return getBuildDir("release");
    }
    
    public String getWorkDir() {
        return properties.getProperty(WORK_DIR, "/tmp/builder_work");
    }

    public String getShellTcRequestsRootDir() {
        return Paths.get(getWorkDir()).resolve("shell_tc_requests").toString();
    }
    
    public int getTesterPort() {
        return Integer.parseInt(properties.getProperty(TESTER_PORT, "8090"));
    }
    
    public int getMaxConcurrentBuilds() {
        return Integer.parseInt(properties.getProperty(MAX_CONCURRENT_BUILDS, "4"));
    }

    public int getMaxConcurrentTests() {
        // Represents the peak concurrency (post-heavy). Falls back to heavy-mode limit if not specified.
        return Math.max(getMaxConcurrentTestsWhileHeavy(), getMaxConcurrentTestsAfterHeavy());
    }

    public int getMaxConcurrentTestsWhileHeavy() {
        if (isVmMode() || !useDockerForTester()) {
            // A VM runs one case at a time, as in regression: cases share ~/CUBRID and kill
            // the user's CUBRID processes between runs. Direct (no-Docker) mode shares ~/CUBRID
            // the same way.
            return 1;
        }
        String raw = properties.getProperty(MAX_CONCURRENT_TESTS_HEAVY_QUEUE);
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                return Math.max(1, Integer.parseInt(raw.trim()));
            } catch (NumberFormatException e) {
                System.err.println("Invalid integer for " + MAX_CONCURRENT_TESTS_HEAVY_QUEUE + ": " + raw
                        + ". Falling back to legacy max_concurrent_tests.");
            }
        }
        return Math.max(1, Integer.parseInt(properties.getProperty(MAX_CONCURRENT_TESTS, "4")));
    }

    public int getMaxConcurrentTestsAfterHeavy() {
        if (isVmMode() || !useDockerForTester()) {
            return 1;
        }
        String raw = properties.getProperty(MAX_CONCURRENT_TESTS_POST_HEAVY);
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                return Math.max(1, Integer.parseInt(raw.trim()));
            } catch (NumberFormatException e) {
                System.err.println("Invalid integer for " + MAX_CONCURRENT_TESTS_POST_HEAVY + ": " + raw
                        + ". Falling back to heavy-queue limit.");
            }
        }
        return getMaxConcurrentTestsWhileHeavy();
    }
    
    public boolean useDocker() {
        return Boolean.parseBoolean(properties.getProperty(USE_DOCKER, "true"));
    }

    public long getShellTcSyncIntervalSeconds() {
        return Long.parseLong(properties.getProperty(SHELL_TC_SYNC_INTERVAL_SECONDS, "300"));
    }
    
    /**
     * Get the shell testcases sync mode.
     * @return SyncMode - one of PER_REQUEST (default), PER_TEST, or DISABLED
     */
    public com.navercorp.cubridqa.builder.git.TcRepoSync.SyncMode getShellTcSyncMode() {
        return parseSyncMode(properties.getProperty(SHELL_TC_SYNC_MODE, "per_request"));
    }

    // ---------- SQL tester configuration ----------

    public String getSqlTcDir() {
        String raw = properties.getProperty(SQL_TC_DIR, "${HOME}/cubrid-testcases");
        return expandHome(raw);
    }

    public String getSqlTcBranch() {
        return properties.getProperty(SQL_TC_BRANCH, "develop");
    }

    public String getSqlTcPreferredRemote() {
        return properties.getProperty(SQL_TC_PREFERRED_REMOTE, "upstream");
    }

    public String getSqlTcRequestsRootDir() {
        return Paths.get(getWorkDir()).resolve("sql_tc_requests").toString();
    }

    public long getSqlTcSyncIntervalSeconds() {
        return Long.parseLong(properties.getProperty(SQL_TC_SYNC_INTERVAL_SECONDS, "300"));
    }

    public com.navercorp.cubridqa.builder.git.TcRepoSync.SyncMode getSqlTcSyncMode() {
        return parseSyncMode(properties.getProperty(SQL_TC_SYNC_MODE, "per_request"));
    }

    public String getCtpSqlRepo() {
        return properties.getProperty(CTP_SQL_REPO, "https://github.com/CUBRID/cubrid-testtools.git");
    }

    /** Read-only Docker testcase caches are opt-in. Direct and VM executors stay private. */
    public boolean isTcCheckoutShared() {
        return "shared".equalsIgnoreCase(properties.getProperty("tc_checkout_mode", "per_request").trim());
    }

    /** Store a pristine offline SQL environment and clone it on a reflink-capable filesystem. */
    public boolean isSqlSeedEnabled() {
        return Boolean.parseBoolean(properties.getProperty("sql_seed_enabled", "false").trim());
    }

    public int getShellRamSlots() {
        return Integer.parseInt(properties.getProperty("shell_ram_slots", "0").trim());
    }

    /**
     * Host-pressure admission pause (GHA safety item 2; tester.HostPressure). Each limit 0 = off
     * (the default); with all four 0 there is no gate.
     */
    public long getAdmissionMemAvailFloorMb() {
        return intProperty("admission_mem_avail_floor_mb", 0, 0, 10_000_000);
    }

    public int getAdmissionRamDeviceMaxPct() {
        return intProperty("admission_ram_device_max_pct", 0, 0, 100);
    }

    public long getAdmissionDiskFreeMinGb() {
        return intProperty("admission_disk_free_min_gb", 0, 0, 1_000_000);
    }

    public long getAdmissionSwapFreeMinMb() {
        return intProperty("admission_swap_free_min_mb", 0, 0, 10_000_000);
    }

    /** Running tests below which the host-pressure gate never holds. */
    public int getAdmissionHostFloor() {
        return intProperty("admission_host_floor", 1, 1, 1000);
    }

    /** true: the host-pressure gate logs the pauses it would make and admits anyway. */
    public boolean isAdmissionHostLogOnly() {
        return Boolean.parseBoolean(properties.getProperty("admission_host_log_only", "false").trim());
    }

    /**
     * Memory eviction (exec.MemoryEviction): under this MemAvailable (MiB) the tester stops one
     * running Docker shell case and runs it again later. 0 = off (the default).
     */
    public long getShellEvictMemAvailFloorMb() {
        return intProperty("shell_evict_mem_avail_floor_mb", 0, 0, 10_000_000);
    }

    /** How often one case may be stopped by the memory eviction. */
    public int getShellEvictMaxPerCase() {
        return intProperty("shell_evict_max_per_case", 2, 1, 10);
    }

    /** Least time between two memory evictions, except under half the floor. */
    public int getShellEvictGapSeconds() {
        return intProperty("shell_evict_gap_seconds", 10, 0, 3600);
    }

    /** A stopped case starts again after this wait whatever the memory. */
    public int getShellEvictWaitMaxMinutes() {
        return intProperty("shell_evict_wait_max_minutes", 30, 0, 24 * 60);
    }

    /**
     * Memory eviction, restart first: once a stopped case has waited this many seconds, the tester
     * admits no new case until it runs again, and a case already stopped is chosen again only when
     * no other can be. 0 = off (the default).
     */
    public int getShellEvictRestartFirstAfterSeconds() {
        return intProperty("shell_evict_restart_first_after_seconds", 0, 0, 24 * 3600);
    }

    /** true: the memory eviction logs the case it would stop and stops nothing. */
    public boolean isShellEvictLogOnly() {
        return Boolean.parseBoolean(properties.getProperty("shell_evict_log_only", "false").trim());
    }

    /** Block device for the opt-in device-pressure admission gate (e.g. vda); empty disables it. */
    public String getAdmissionIoDevice() {
        return properties.getProperty("admission_io_device", "").trim();
    }

    /** Running tests below which the device-pressure gate never holds. */
    public int getAdmissionIoFloor() {
        return Integer.parseInt(properties.getProperty("admission_io_floor", "4").trim());
    }

    public double getAdmissionIoUtilPct() {
        return Double.parseDouble(properties.getProperty("admission_io_util_pct", "90").trim());
    }

    public double getAdmissionIoAwaitMs() {
        return Double.parseDouble(properties.getProperty("admission_io_await_ms", "15").trim());
    }

    public int getAdmissionIoWindowSeconds() {
        return Integer.parseInt(properties.getProperty("admission_io_window_s", "5").trim());
    }

    /** Wait after each admission above the floor before the next, so the signal can react. */
    public int getAdmissionIoSettleSeconds() {
        return Integer.parseInt(properties.getProperty("admission_io_settle_s", "10").trim());
    }

    /** The settle wait applies only while the device is this busy and this slow (warm). */
    public double getAdmissionIoSettleUtilPct() {
        return Double.parseDouble(properties.getProperty("admission_io_settle_util_pct", "75").trim());
    }

    public double getAdmissionIoSettleAwaitMs() {
        return Double.parseDouble(properties.getProperty("admission_io_settle_await_ms", "10").trim());
    }

    public Path getSqlBatchTimingsDir() {
        return resolveConfigPath(properties.getProperty("sql_batch_timings_dir", "").trim());
    }

    /**
     * sqlFullSuite runs as cubridci's gha-ci runs the SQL suite: shards of whole top-level sql/
     * directories, each one normal CTP SQL run on a tester, then the failed cases one by one.
     * false runs every case one by one.
     */
    public boolean isSqlFullSuiteBatch() {
        return Boolean.parseBoolean(properties.getProperty("sql_full_suite_batch", "true").trim());
    }

    /**
     * How many shards a build's full SQL suite is split into. 0 (the default): with
     * sql_batch_plan=time one shard a batch slot (testers x sql_batch_per_tester), with dirs 10
     * (gha-ci's sql default).
     */
    public int getSqlBatchShards() {
        return intProperty("sql_batch_shards", 0, 0, 256);
    }

    /**
     * How a Docker full SQL suite is cut into shards. time (the default): the directories one level
     * below the top-level ones, balanced by each case's measured time (SqlCaseTimes), longest shard
     * first; dirs: whole top-level directories balanced by case count, as gha-ci splits them. A VM
     * suite always uses dirs.
     */
    public String getSqlBatchPlan() {
        String v = properties.getProperty("sql_batch_plan", "time").trim().toLowerCase(java.util.Locale.ROOT);
        if (!"time".equals(v) && !"dirs".equals(v)) {
            throw new IllegalArgumentException("sql_batch_plan must be time or dirs, not " + v);
        }
        return v;
    }

    /**
     * Where the builder keeps the SQL cases' measured times (SqlCaseTimes; one file a build type, a
     * debug build's next to it with _debug in its name). Default: sql_case_times.tsv in work_dir.
     * Empty: no history (shards balanced by case count at the same directory level).
     */
    public Path getSqlCaseTimesFile() {
        String v = properties.getProperty("sql_case_times_file", null);
        if (v == null) {
            return Paths.get(getWorkDir()).resolve("sql_case_times.tsv");
        }
        return v.trim().isEmpty() ? null : resolveConfigPath(v.trim());
    }

    /**
     * Runs alone of a case its full-suite shard failed (default 1: the shard's run was the first, a
     * fresh container the second). Each runs in a fresh container, never on a warm agent. 2 gives a
     * case that fails alone once more chance (until-pass).
     */
    public int getSqlBatchRerunRuns() {
        return intProperty("sql_batch_rerun_runs", 1, 1, 5);
    }

    /**
     * How many shards one Docker tester runs at once. 0 (the default): what its free slots
     * (max_concurrent_tests_*) and free memory allow when the suite starts (SqlShardCount); a
     * number: at most that. A VM tester runs one at a time; VM (regression) runs one a VM.
     */
    public int getSqlBatchPerTester() {
        return intProperty("sql_batch_per_tester", 0, 0, 256);
    }

    /** The most shards a build's full SQL suite is cut into when the count is decided (SqlShardCount). */
    public int getSqlBatchMaxShards() {
        return intProperty("sql_batch_max_shards", 16, 1, 256);
    }

    // ------------------------------------------------------------------ concurrent requests

    /**
     * Requests the Builder runs at once (max_concurrent_requests; 1, the default, runs them one
     * after the other as before). Their tests share the testers fairly (SlotArbiter); compiles
     * stay one at a time (BuildGate).
     */
    public int getMaxConcurrentRequests() {
        return intProperty("max_concurrent_requests", 1, 1, 32);
    }

    /**
     * Bulk requests (a full suite, or at least bulk_request_min_cases test executions) the Builder
     * runs at once. A bulk request waiting for its turn does not hold up small requests queued
     * behind it.
     */
    public int getMaxConcurrentBulkRequests() {
        return intProperty("max_concurrent_bulk_requests", 1, 1, 32);
    }

    /** Test executions (cases x builds) from which a request counts as bulk. */
    public int getBulkRequestMinCases() {
        return intProperty("bulk_request_min_cases", 1000, 1, Integer.MAX_VALUE);
    }

    /**
     * Share of its heavy limit a tester on the Builder's host keeps while a compile runs
     * (build_colocated_tester_share, 0..1; 0 sends it nothing new until the compile ends).
     */
    public double getBuildColocatedTesterShare() {
        return doubleProperty("build_colocated_tester_share", 0.5, 0.0, 1.0);
    }

    /** Whether a tester on the Builder's host takes heavy tests while a compile runs (default no). */
    public boolean isBuildColocatedHeavyTests() {
        return Boolean.parseBoolean(properties.getProperty("build_colocated_heavy_tests", "false").trim());
    }

    /**
     * Testers ("host:port") that share the Builder's host (build_colocated_testers). Empty, the
     * default, means the tester on tester_port at any address of this host.
     */
    public List<String> getBuildColocatedTesters() {
        List<String> nodes = new ArrayList<>();
        for (String n : properties.getProperty("build_colocated_testers", "").split(",")) {
            if (!n.trim().isEmpty()) {
                nodes.add(n.trim());
            }
        }
        return nodes;
    }

    /** A single-slot (VM) tester stays with its request until left idle this long. */
    public int getVmTesterAffinityIdleSeconds() {
        return intProperty("vm_tester_affinity_idle_seconds", 120, 0, 86400);
    }

    /** ... or until it served that request this long. */
    public int getVmTesterAffinityMaxMinutes() {
        return intProperty("vm_tester_affinity_max_minutes", 60, 0, 1440);
    }

    /**
     * Tester: a test image used within this many minutes is not evicted, even past build_cache_size
     * (concurrent requests rotate through more images than one request did).
     */
    public int getImageEvictGraceMinutes() {
        return intProperty("image_evict_grace_minutes", 30, 0, 1440);
    }

    private double doubleProperty(String key, double dflt, double min, double max) {
        double value;
        try {
            value = Double.parseDouble(properties.getProperty(key, String.valueOf(dflt)).trim());
        } catch (NumberFormatException e) {
            value = dflt;
        }
        if (Double.isNaN(value)) {
            value = dflt;
        }
        return Math.max(min, Math.min(max, value));
    }

    /**
     * The most failed cases of a build re-run one by one after its batches. More say the build and
     * the testcases branch do not match; then the batch's verdicts are reported as they are.
     */
    public int getSqlBatchRerunMax() {
        return intProperty("sql_batch_rerun_max", 1000, 0, 100000);
    }

    /**
     * Failed shell cases re-run alone after the request's other cases (GHA safety item 1; see
     * ShellRerun). The most failed cases of a request that are re-run; more failures than this and
     * none is re-run. 0 (the default) = off.
     */
    public int getShellRerunFailedAloneMax() {
        return intProperty("shell_rerun_failed_alone_max", 0, 0, 100000);
    }

    /** How many of those re-runs at a time (low load). */
    public int getShellRerunFailedAloneParallel() {
        return intProperty("shell_rerun_failed_alone_parallel", 2, 1, 64);
    }

    /** A shard's wall clock on the tester. */
    public int getSqlBatchTimeoutMinutes() {
        return intProperty("sql_batch_timeout_minutes", 180, 10, 1440);
    }

    /**
     * A shard's memory: its hard container limit in Docker (applied whatever the tester's
     * docker_enforce_memory_limits says), and what it declares to the tester's admission control.
     */
    public int getSqlBatchShardMemMb() {
        return intProperty("sql_batch_shard_mem_mb", 4096, 1024, 65536);
    }

    /**
     * Full SQL suite shard count (SqlShardCount.typicalMemMb): false (default) counts every shard at
     * the largest measured peak x 1.25 (at most sql_batch_shard_mem_mb); true counts one shard so and
     * every other at the typical (mean) shard peak x 1.10, once a typical peak has been measured.
     */
    public boolean isSqlBatchCountTypicalPeak() {
        return Boolean.parseBoolean(properties.getProperty("sql_batch_count_typical_peak", "false").trim());
    }

    /**
     * What a shard declares to the tester's admission (SqlShardCount.shardDemand): false (default)
     * sql_batch_shard_mem_mb at confidence 0; true the largest measured shard peak x 1.25 (at most
     * that limit) at confidence 1, once a peak has been measured.
     */
    public boolean isSqlBatchBookMeasuredPeak() {
        return Boolean.parseBoolean(properties.getProperty("sql_batch_book_measured_peak", "false").trim());
    }

    /**
     * Per-case shell timeout (GHA safety item 4; exec.CaseTimeout): a shell run's wall clock is
     * this factor x the longest time the tester has observed for the case, kept within
     * shell_case_timeout_min_minutes..shell_case_timeout_max_minutes and never above
     * test_read_timeout_minutes. 0 = off (the default): every case keeps test_read_timeout_minutes.
     */
    public int getShellCaseTimeoutFactor() {
        return intProperty("shell_case_timeout_factor", 0, 0, 100);
    }

    public int getShellCaseTimeoutMinMinutes() {
        return intProperty("shell_case_timeout_min_minutes", 15, 1, 100_000);
    }

    public int getShellCaseTimeoutMaxMinutes() {
        return intProperty("shell_case_timeout_max_minutes", 90, 1, 100_000);
    }

    // ------------------------------------------------------------ regression runs (docs/QAHOME_REGRESSION.md)

    /**
     * regression_ssh_host: the address of this tester's host that QAHome's crash links and analysis
     * use (CTP's TEST_SSH_HOST). Empty (default): the host's own address.
     */
    public String getRegressionSshHost() {
        return properties.getProperty("regression_ssh_host", "").trim();
    }

    /**
     * regression_container_prefix: the start of the names of regression containers ("regression" by
     * default). Only for telling the containers of test setups apart; cleanup goes by label.
     */
    public String getRegressionContainerPrefix() {
        String prefix = properties.getProperty("regression_container_prefix", "regression").trim();
        return prefix.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,40}") ? prefix : "regression";
    }

    /** regression_ssh_port: the SSH port of that account (CTP's TEST_SSH_PORT), 22 by default. */
    public int getRegressionSshPort() {
        return intProperty("regression_ssh_port", 22, 1, 65535);
    }

    /** regression_ssh_user: the account QAHome logs in to (CTP's USER). Empty (default): the tester's own user. */
    public String getRegressionSshUser() {
        String user = properties.getProperty("regression_ssh_user", "").trim();
        return user.isEmpty() ? System.getProperty("user.name", "") : user;
    }

    /**
     * regression_tester_lost_seconds (Builder): when a tester that has a regression case takes no connection
     * for this long, the case is a system fault and runs again elsewhere (300 by default;
     * regression.TesterWatch). A new case waits as long for a connection to its tester, at most 5 minutes.
     */
    public int getRegressionTesterLostSeconds() {
        return intProperty("regression_tester_lost_seconds", 300, 1, 86_400);
    }

    /**
     * regression_tester_silent_seconds (Builder): the same for a tester that takes the connection and gives no
     * answer, or says that its disk hangs (1800 by default). It stands still, and goes on afterwards.
     */
    public int getRegressionTesterSilentSeconds() {
        return intProperty("regression_tester_silent_seconds", 1800, 1, 86_400);
    }

    /**
     * delete_daily_packages (tester): whether the packages of the daily builds in the work directory are deleted like all others,
     * which leaves the ten used last (true by default).
     */
    public boolean isDeleteDailyPackages() {
        return Boolean.parseBoolean(properties.getProperty("delete_daily_packages", "true").trim());
    }

    /**
     * regression_beat_seconds (Builder): how often a tester sends a sign of life on the connection of a regression case that still
     * runs, so that no router on the way forgets it. 0: never.
     */
    public int getRegressionBeatSeconds() {
        return intProperty("regression_beat_seconds", 60, 0, 3600);
    }

    /**
     * storage_name (tester): a name for the storage below the work directory when other testers' machines use it too; the same
     * name on each of them. Their regression cases then share one budget of storage work. Empty (default): nobody else's.
     */
    public String getStorageName() {
        return properties.getProperty("storage_name", "").trim();
    }

    /**
     * regression_profile_file (Builder): where it keeps how long each regression case takes on each kind of tester, and what it
     * needs there (CaseProfile). Empty (default): it keeps nothing.
     */
    public Path getRegressionProfileFile() {
        String path = properties.getProperty("regression_profile_file", "").trim();
        return path.isEmpty() ? null : Paths.get(expandEnvironmentVariables(path));
    }

    /**
     * regression_scheduling (Builder): "fleet" gives regression cases to testers by the profile, each tester's speed and the
     * budgets for CPUs, memory and storage, and a tester starts a case at once or refuses it (docs/QAHOME_REGRESSION.md).
     * "scheduling_order" (default): in the order of the other requests.
     */
    public boolean isRegressionFleet() {
        return "fleet".equalsIgnoreCase(properties.getProperty("regression_scheduling", "scheduling_order").trim());
    }

    /**
     * regression_storage_work (Builder, with regression_scheduling=fleet): NAME:N[,NAME:N...], the work that all testers with this
     * storage_name may have on their storage at once. N counts cases by the part of their time that waits for the storage; 45 is what
     * a storage takes that serves about 40. *:N is for every storage_name that is not here; without it such a storage has no limit.
     * Empty by default; what is not NAME:N is left out.
     */
    public Map<String, Double> getRegressionStorageWork() {
        Map<String, Double> work = new HashMap<>();
        for (String one : properties.getProperty("regression_storage_work", "").split(",")) {
            int colon = one.lastIndexOf(':');
            if (one.trim().isEmpty()) continue;
            try {
                double n = Double.parseDouble(one.substring(colon + 1).trim());
                String name = colon < 0 ? "" : one.substring(0, colon).trim();
                if (name.isEmpty() || !(n > 0)) throw new NumberFormatException(one);
                work.put(name, n);
            } catch (NumberFormatException e) {
                java.util.logging.Logger.getLogger(BuilderConfig.class.getName()).warning("regression_storage_work: not NAME:NUMBER, left out: " + one.trim());
            }
        }
        return work;
    }

    /**
     * regression_long_case_quiet (Builder, with regression_scheduling=fleet): a quiet place for the case the suite is expected to end
     * with. While it runs, its tester gets only cases under 60 s that keep less than one CPU busy. Such a case is one whose figures are
     * in the profile and whose expected time is at least regression_long_case_share of the time the suite has left when it starts.
     * false (default): off.
     */
    public boolean isRegressionLongCaseQuiet() {
        return "true".equalsIgnoreCase(properties.getProperty("regression_long_case_quiet", "false").trim());
    }

    /** regression_long_case_share (Builder): see regression_long_case_quiet; 0.6 by default. */
    public double getRegressionLongCaseShare() {
        try {
            double v = Double.parseDouble(properties.getProperty("regression_long_case_share", "0.6").trim());
            return v > 0 && v <= 1 ? v : 0.6;
        } catch (NumberFormatException e) {
            return 0.6;
        }
    }

    /**
     * regression_tester_rest_seconds (Builder): how long a tester gets no case of a regression request after three
     * system faults of it in a row there (300 by default). After that it gets up to three cases to try.
     */
    public int getRegressionTesterRestSeconds() {
        return intProperty("regression_tester_rest_seconds", 300, 1, 86_400);
    }

    /**
     * regression_disk_free_min_mb: a regression case whose filesystems had less free space than this
     * while it ran is a system fault, run again elsewhere (1024 by default).
     */
    public int getRegressionDiskFreeMinMb() {
        return intProperty("regression_disk_free_min_mb", 1024, 0, 10_000_000);
    }

    /**
     * regression_disk_probe_seconds: how often the tester times a synced 4 KB write to its work directory
     * (regression.DiskProbe; 10 by default, 0: never). The next six settings use the times.
     */
    public int getRegressionDiskProbeSeconds() {
        return intProperty("regression_disk_probe_seconds", 10, 0, 3600);
    }

    /**
     * regression_disk_slow_ms: while the median of the last 12 times is this or more, the tester starts no new
     * regression case as long as regression_disk_slow_min_cases tests run (10 s and 4 by default).
     */
    public int getRegressionDiskSlowMs() {
        return intProperty("regression_disk_slow_ms", 10_000, 1, 3_600_000);
    }

    public int getRegressionDiskSlowMinCases() {
        return intProperty("regression_disk_slow_min_cases", 4, 1, 10_000);
    }

    /**
     * regression_disk_alone_slow_ms: the same median from which on a failed case that runs once more, alone, waits until the
     * disk is fast again, however few tests run (500 by default, never more than regression_disk_slow_ms).
     */
    public int getRegressionDiskAloneSlowMs() {
        return intProperty("regression_disk_alone_slow_ms", 500, 1, 3_600_000);
    }

    /** regression_disk_alone_wait_minutes: it waits no longer than this after the disk turned slow (30 by default). */
    public int getRegressionDiskAloneWaitMinutes() {
        return intProperty("regression_disk_alone_wait_minutes", 30, 0, 24 * 60);
    }

    /**
     * regression_disk_stall_ms: a write that waits this long means that the disk hangs: the tester is not usable
     * meanwhile, and a case that failed without a crash while it hung is a system fault (60 s by default).
     */
    public int getRegressionDiskStallMs() {
        return intProperty("regression_disk_stall_ms", 60_000, 100, 3_600_000);
    }

    /**
     * regression_disk_alone_stall_ms: for a case that failed while it ran alone, a write that waited this long is enough
     * (10 s by default), because that failure would be recorded.
     */
    public int getRegressionDiskAloneStallMs() {
        return intProperty("regression_disk_alone_stall_ms", 10_000, 100, 3_600_000);
    }

    /**
     * regression_reserve_percent: how much of its expected CPU and memory a case of a suite counts in the tester's
     * books (75 by default). The expectation is near the case's highest use, with a margin while few runs are known;
     * all cases together use half to three quarters of the sum. Only where the memory eviction is on: it stops a case
     * and starts it again when memory does get short. A case that runs alone counts in full.
     */
    public int getRegressionReservePercent() {
        return intProperty("regression_reserve_percent", 75, 1, 100);
    }

    /**
     * regression_memory_limit_mb: a memory limit for each regression container; 0 (default): none, as
     * CTP runs a case. The CPU and memory limits of docker_enforce_* never apply to regression cases.
     */
    public int getRegressionMemoryLimitMb() {
        return intProperty("regression_memory_limit_mb", 0, 0, 1_000_000);
    }

    /** regression_core_limit_mb: the core file size limit of a regression container (10240 by default). */
    public int getRegressionCoreLimitMb() {
        return intProperty("regression_core_limit_mb", 10240, 0, 1_000_000);
    }

    /**
     * regression_finish_minutes: after a timeout or the case's end, how long the after-case check may
     * take before the container is removed (30 by default: on a busy disk each step of it can take minutes).
     */
    public int getRegressionFinishMinutes() {
        return intProperty("regression_finish_minutes", 30, 1, 240);
    }

    /**
     * regression_error_backup_dir: where crash archives of regression cases go: ERROR_BACKUP in the home of
     * the account QAHome logs in to (regression_ssh_user). Default: ~/ERROR_BACKUP of the tester's own user.
     */
    public String getRegressionErrorBackupDir() {
        String dir = properties.getProperty("regression_error_backup_dir", "").trim();
        return dir.isEmpty() ? System.getProperty("user.home") + "/ERROR_BACKUP" : dir;
    }

    /** regression_crash_keep_days: crash archives are deleted after this many days (15 by default, as CTP's old cleanup). */
    public int getRegressionCrashKeepDays() {
        return intProperty("regression_crash_keep_days", 15, 1, 3650);
    }

    /**
     * regression_crash_unpacked_keep_hours: QAHome's "Analyze Failure" unpacks a crash archive beside it (about seven
     * times its size); the unpacked directory goes this many hours after its last use, the archive stays and can be
     * analysed again (72 by default: from a Friday's analysis to a Monday's report).
     */
    public int getRegressionCrashUnpackedKeepHours() {
        return intProperty("regression_crash_unpacked_keep_hours", 72, 1, 3650 * 24);
    }

    /**
     * regression_crash_disk_free_min_gb: below this free space the oldest crash archives go first, and a new
     * crash keeps only its stacks (20 by default).
     */
    public int getRegressionCrashDiskFreeMinGb() {
        return intProperty("regression_crash_disk_free_min_gb", 20, 0, 100_000);
    }

    /**
     * regression_crash_minutes: how long the after-case check may take when the case left a core: the stacks
     * and the archive of a large one take minutes (60 by default). Without a core regression_finish_minutes holds.
     */
    public int getRegressionCrashMinutes() {
        return intProperty("regression_crash_minutes", 60, 1, 24 * 60);
    }

    /** --pids-limit for each shell test container; 0 = not set (the default). */
    public int getShellContainerPidsLimit() {
        return intProperty("shell_container_pids_limit", 0, 0, 10_000_000);
    }

    private int intProperty(String key, int dflt, int min, int max) {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(key, String.valueOf(dflt)).trim());
        } catch (NumberFormatException e) {
            value = dflt;
        }
        return Math.max(min, Math.min(max, value));
    }

    /** The repository whose tc-pin branch holds the TC pin table (CUBRID/cubrid). */
    public String getTcPinRepoUrl() {
        String raw = properties.getProperty(TC_PIN_REPO_URL, com.navercorp.cubridqa.builder.git.TcPinTable.DEFAULT_URL).trim();
        return raw.isEmpty() ? com.navercorp.cubridqa.builder.git.TcPinTable.DEFAULT_URL : raw;
    }

    /** A bare repository the Builder keeps the tc-pin branch in. */
    public String getTcPinCacheDir() {
        return Paths.get(getWorkDir()).resolve("tc_pin.git").toString();
    }

    /**
     * Directory listing of the official CUBRID builds (one directory per version, each with
     * drop/CUBRID-&lt;version&gt;-Linux.x86_64[-debug].tar.gz). Requests naming officialBuilds are
     * tested on those packages instead of building. Always ends with '/'.
     */
    public String getOfficialBuildStoreUrl() {
        String raw = properties.getProperty(OFFICIAL_BUILD_STORE_URL, OfficialBuilds.DEFAULT_STORE_URL).trim();
        if (raw.isEmpty()) {
            raw = OfficialBuilds.DEFAULT_STORE_URL;
        }
        return raw.endsWith("/") ? raw : raw + "/";
    }

    /** Whether requests use CI packages when they do not say (ciBuilds): auto, only or off. */
    public String getCiBuildsDefault() {
        try {
            return CiBuilds.parseMode(properties.getProperty(CI_BUILDS), CiBuilds.AUTO);
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid " + CI_BUILDS + " '" + properties.getProperty(CI_BUILDS) + "', defaulting to auto");
            return CiBuilds.AUTO;
        }
    }

    public String getCiBuildStoreUrl() {
        String raw = properties.getProperty(CI_BUILD_STORE_URL, CiBuilds.DEFAULT_STORE_URL).trim();
        if (raw.isEmpty()) {
            raw = CiBuilds.DEFAULT_STORE_URL;
        }
        return raw.endsWith("/") ? raw : raw + "/";
    }

    /** The store namespaces tried in order; invalid names are dropped. */
    public List<String> getCiBuildNamespaces() {
        String raw = properties.getProperty(CI_BUILD_NAMESPACES, "").trim();
        if (raw.isEmpty()) {
            return CiBuilds.DEFAULT_NAMESPACES;
        }
        List<String> namespaces = new ArrayList<>();
        for (String ns : raw.split(",")) {
            ns = ns.trim();
            if (CiBuilds.isValidNamespace(ns)) {
                if (!namespaces.contains(ns)) {
                    namespaces.add(ns);
                }
            } else if (!ns.isEmpty()) {
                System.err.println("Ignoring invalid " + CI_BUILD_NAMESPACES + " entry '" + ns + "'");
            }
        }
        return namespaces;
    }

    /** Largest CI package downloaded, in bytes. */
    public long getCiBuildMaxBytes() {
        return (long) intProperty(CI_BUILD_MAX_MB, (int) (CiBuilds.DEFAULT_MAX_BYTES >> 20), 64, 16384) << 20;
    }

    public String getCtpSqlRef() {
        return properties.getProperty(CTP_SQL_REF, "develop");
    }

    /** Optional pinned base SHA for the CTP payload (reproducibility override). */
    public String getCtpSqlPin() {
        String raw = properties.getProperty(CTP_SQL_PIN, "").trim();
        return raw.isEmpty() ? null : raw;
    }

    public int getCtpSqlPayloadKeep() {
        return Integer.parseInt(properties.getProperty(CTP_SQL_PAYLOAD_KEEP, "4"));
    }

    /** "per_case" (one container per case execution) or "pool" (warm agent containers per commit). */
    public String getSqlExecMode() {
        String raw = properties.getProperty(SQL_EXEC_MODE, "pool").trim().toLowerCase(Locale.ROOT);
        return "per_case".equals(raw) ? "per_case" : "pool";
    }

    public int getSqlCaseTimeoutSec() {
        return Integer.parseInt(properties.getProperty(SQL_CASE_TIMEOUT_SEC, "300"));
    }

    public String getSqlDbName() {
        return properties.getProperty(SQL_DB_NAME, "basic");
    }

    /**
     * DB provisioning defaults (charset, createdb opts, make_locale, ha_mode) come
     * from the CTP payload's own conf/sql.conf at runtime, so they always track
     * latest develop. The getters below return null/absent unless the operator
     * explicitly set an override in tester.conf.
     */
    public String getSqlDbCharsetOverride() {
        String raw = properties.getProperty(SQL_DB_CHARSET, "").trim();
        return raw.isEmpty() ? null : raw;
    }

    public String getSqlCreatedbOptsOverride() {
        String raw = properties.getProperty(SQL_CREATEDB_OPTS, "").trim();
        return raw.isEmpty() ? null : raw;
    }

    public boolean isSqlLoadStoredProcedures() {
        return Boolean.parseBoolean(properties.getProperty(SQL_LOAD_STORED_PROCEDURES, "true"));
    }

    public Boolean getSqlNeedMakeLocaleOverride() {
        String raw = properties.getProperty(SQL_NEED_MAKE_LOCALE, "").trim();
        return raw.isEmpty() ? null : Boolean.parseBoolean(raw);
    }

    public Boolean getSqlHaModeOverride() {
        String raw = properties.getProperty(SQL_HA_MODE, "").trim();
        return raw.isEmpty() ? null : Boolean.parseBoolean(raw);
    }

    public boolean isSqlFreshVerifyOnFail() {
        return Boolean.parseBoolean(properties.getProperty(SQL_FRESH_VERIFY_ON_FAIL, "true"));
    }

    public int getSqlAgentsPerCommit() {
        return Math.max(1, Integer.parseInt(properties.getProperty(SQL_AGENTS_PER_COMMIT, "4")));
    }

    public int getSqlAgentIdleTimeoutSec() {
        return Integer.parseInt(properties.getProperty(SQL_AGENT_IDLE_TIMEOUT_SEC, "120"));
    }

    public int getSqlAgentMaxCases() {
        return Math.max(1, Integer.parseInt(properties.getProperty(SQL_AGENT_MAX_CASES, "500")));
    }

    private String expandHome(String raw) {
        if (raw == null) {
            return null;
        }
        String home = System.getProperty("user.home");
        String value = raw.trim();
        if (value.startsWith("${HOME}")) {
            value = home + value.substring("${HOME}".length());
        } else if (value.startsWith("~/")) {
            value = home + value.substring(1);
        }
        return value;
    }

    private com.navercorp.cubridqa.builder.git.TcRepoSync.SyncMode parseSyncMode(String raw) {
        switch (raw == null ? "" : raw.toLowerCase(Locale.ROOT).trim()) {
            case "per_test":
                return com.navercorp.cubridqa.builder.git.TcRepoSync.SyncMode.PER_TEST;
            case "disabled":
                return com.navercorp.cubridqa.builder.git.TcRepoSync.SyncMode.DISABLED;
            case "per_request":
            default:
                return com.navercorp.cubridqa.builder.git.TcRepoSync.SyncMode.PER_REQUEST;
        }
    }

    public boolean usePrebuiltDockerImages() {
        return Boolean.parseBoolean(properties.getProperty(USE_PREBUILT_DOCKER_IMAGES, "true"));
    }
    
    public boolean useDockerForTester() {
        if (isVmMode()) {
            return false;
        }
        return Boolean.parseBoolean(properties.getProperty("use_docker_tester", "true").trim());
    }

    /**
     * host:port other nodes use to reach this tester, reported as its nodeId; null = local address
     * and tester_port. Set it when the tester sits behind a published port (e.g. in a container).
     */
    public String getTesterAdvertisedAddress() {
        String raw = properties.getProperty("tester_advertised_address");
        return raw == null || raw.trim().isEmpty() ? null : raw.trim();
    }

    /**
     * Tester execution mode: "docker" (containers), "direct" (legacy host run) or "vm".
     * "vm" runs shell cases one at a time on a dedicated QA VM as the VM's own user,
     * replicating CTP's per-case steps (see exec/VmShellExecutor). Defaults to
     * "docker" or "direct" according to use_docker_tester.
     */
    public String getExecutionMode() {
        String raw = properties.getProperty("execution_mode");
        if (raw != null && !raw.trim().isEmpty()) {
            return raw.trim().toLowerCase(Locale.ENGLISH);
        }
        return Boolean.parseBoolean(properties.getProperty("use_docker_tester", "true").trim()) ? "docker" : "direct";
    }

    public boolean isVmMode() {
        return "vm".equals(getExecutionMode());
    }

    /** VM mode: CUBRID installation the cases run against (CTP's $CUBRID). */
    public String getVmCubridHome() {
        return vmProperty("vm_cubrid_home", System.getProperty("user.home") + "/CUBRID");
    }

    /** VM mode: CTP checkout whose shell/init_path the cases source (empty = auto-detect). */
    public String getVmCtpHome() {
        return vmProperty("vm_ctp_home", "");
    }

    /** VM mode: per-case timeout, same meaning as CTP's testcase_timeout_in_secs. */
    public int getVmCaseTimeoutSeconds() {
        try {
            int seconds = Integer.parseInt(vmProperty("vm_testcase_timeout_in_secs", "7200"));
            // CTP's -1 (no timeout) or 0 became 60 s, killing every case; they get the default
            return seconds <= 0 ? 7200 : Math.max(60, seconds);
        } catch (NumberFormatException e) {
            return 7200;
        }
    }

    /** VM mode: value exported as TEST_SSH_PORT (CTP's default.ssh.port). */
    public String getVmSshPort() {
        return vmProperty("vm_ssh_port", "22");
    }

    /** VM mode: TEST_BIG_SPACE directory (CTP's big_space_dir); empty = not set. */
    public String getVmBigSpaceDir() {
        return vmProperty("vm_big_space_dir", "");
    }

    /** VM mode: CUBRID_CHARSET exported for each case (CTP's default dbcharset); empty = inherit. */
    public String getVmDefaultDbcharset() {
        return vmProperty("vm_default_dbcharset", "");
    }

    /** VM mode: CTP's ignore_core_by_keywords (EXCLUDED_CORES_BY_ASSERT_LINE). */
    public String getVmIgnoreCoreByKeywords() {
        return vmProperty("vm_ignore_core_by_keywords", "");
    }

    /**
     * VM mode, SQL cases: which of the VM's CTP/conf files to provision with, by build version,
     * as QAHome's job.conf picks MKEY_CONFIG for its SQL jobs: "patterns=conf;patterns=conf",
     * patterns being job.conf acceptversions globs (10.1.*,10.2.*). Default: today's job.conf.
     */
    public String getVmSqlConfRules() {
        return vmProperty("vm_sql_conf_rules", "10.1.*,10.2.*=sql_dont_reuse_heap.conf");
    }

    /** VM mode, SQL cases: the conf when no rule matches (run_sql.sh without MKEY_CONFIG). */
    public String getVmSqlDefaultConf() {
        return vmProperty("vm_sql_default_conf", "sql_local.conf");
    }

    /**
     * VM mode: fetch the testcase repositories with git_user/git_pwd from the VM's
     * CTP/conf/common.conf, as CTP's run_git_update does (the private repo needs them).
     */
    public boolean isVmGitCredentialsFromCtp() {
        return Boolean.parseBoolean(vmProperty("vm_git_credentials_from_ctp", "true"));
    }

    /**
     * VM mode: give vm_ctp_home a conf/common.conf with git_user/git_pwd/git_email when it has
     * none (keys already there are kept). CTP's run_git_update, which cases call to put
     * ~/cubrid-testcases on their branch, exits at once without that file.
     */
    public boolean isVmInstallCommonConf() {
        return Boolean.parseBoolean(vmProperty("vm_install_common_conf", "true"));
    }

    /** VM mode: git_user for an installed common.conf; empty fetches public repositories only. */
    public String getVmGitUser() {
        return vmProperty("vm_git_user", "");
    }

    /** VM mode: git_pwd (password or token) for an installed common.conf. */
    public String getVmGitPwd() {
        return vmProperty("vm_git_pwd", "");
    }

    /** VM mode: git_email for an installed common.conf. */
    public String getVmGitEmail() {
        return vmProperty("vm_git_email", "");
    }

    /**
     * VM mode: testcase checkouts shell cases use in place, beside their own (cbrd_23613_6 runs
     * SQL suites from ~/cubrid-testcases). Before each case they are put on the request's shell
     * testcase branch, at the head it had when the request started; missing ones are skipped.
     * They follow sql_tc_sync_mode: disabled leaves them alone. Empty = none.
     */
    public List<String> getVmSiblingTcDirs() {
        String raw = properties.getProperty("vm_sibling_tc_dirs");
        if (raw == null) {
            raw = "~/cubrid-testcases,~/cubrid-testcases-private";
        }
        List<String> dirs = new ArrayList<>();
        for (String dir : raw.split(",")) {
            if (!dir.trim().isEmpty()) {
                dirs.add(expandHome(dir.trim()));
            }
        }
        return dirs;
    }

    /**
     * VM mode: before a case, put the request's CTP (ctp_sql_repo at the commit the Builder pinned,
     * as Docker cases use) into vm_ctp_home, every directory but conf, as CTP's upgrade.sh keeps
     * a regression VM's CTP current. Off: the VM's CTP as it is.
     */
    public boolean isVmCtpFromRepo() {
        return Boolean.parseBoolean(vmProperty("vm_ctp_from_repo", "true"));
    }

    /** VM mode: when to archive the case directory after a run: fail (default), always or never. */
    public String getVmKeepArtifacts() {
        return vmProperty("vm_keep_artifacts", "fail").toLowerCase(Locale.ENGLISH);
    }

    private String vmProperty(String key, String defaultValue) {
        String raw = properties.getProperty(key);
        if (raw == null || raw.trim().isEmpty()) {
            return defaultValue;
        }
        return raw.trim();
    }
    
    /**
     * Docker shell cases run with the CTP of ctp_sql_repo/ctp_sql_ref (CUBRID/cubrid-testtools
     * develop, pinned per request by the Builder), as regression VMs keep their CTP current, rather
     * than with this host's ~/cubrid-testtools/CTP checkout, which falls behind: cases written for
     * the current init.sh (wait_until) failed with "command not found".
     */
    public boolean isShellCtpFromRepo() {
        return Boolean.parseBoolean(properties.getProperty("shell_ctp_from_repo", "true").trim());
    }

    /**
     * shell_overlay_volatile=true: Docker shell runs mount their scratch overlay with the overlayfs
     * "volatile" option, which skips fsync on it. Unlike a RAM disk the files stay on disk, so free
     * space is unchanged. Off by default; a hypothesis under benchmark (docs/perf/PLAN.md 3.3).
     */
    public boolean isShellOverlayVolatile() {
        return Boolean.parseBoolean(properties.getProperty("shell_overlay_volatile", "false").trim());
    }

    /**
     * shell_scratch_dir: host directory that holds each Docker shell run's scratch layer (the
     * overlay's upper layer and the run's databases) instead of the tester's work directory.
     * Meant for a filesystem on a compressed RAM block device. Empty (default): unchanged.
     */
    public String getShellScratchDir() {
        return properties.getProperty("shell_scratch_dir", "").trim();
    }

    /**
     * shell_scratch_max_used_percent: a run starts on shell_scratch_dir only while the compressed
     * RAM device under it uses less than this share of its memory limit; otherwise the run stays
     * on the work directory. 0 turns the check off. No effect when the directory is not on such
     * a device or the device has no limit.
     */
    public int getShellScratchMaxUsedPercent() {
        return intProperty("shell_scratch_max_used_percent", 70, 0, 100);
    }

    /**
     * shell_scratch_max_case_write_mb: a run whose predicted write volume (predicted write rate x
     * predicted duration) is above this many MiB stays on the work directory instead of
     * shell_scratch_dir. 0 (default): no such check. A run without a prediction is not judged.
     */
    public long getShellScratchMaxCaseWriteMb() {
        try {
            return Math.max(0L, Long.parseLong(properties.getProperty("shell_scratch_max_case_write_mb", "0").trim()));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * shell_container_prestart=true: while a Docker shell run is in flight, one more container
     * with the same docker run arguments is started and waits for the request's next run, which
     * then skips docker create and start. One container per run as before, none is reused.
     * Default false.
     */
    public boolean isShellContainerPrestart() {
        return Boolean.parseBoolean(properties.getProperty("shell_container_prestart", "false").trim());
    }

    /**
     * shell_release_slot_at_script_end=true: a Docker shell run is reported when its script has
     * ended; container exit, removal and directory cleanup finish in the background.
     * Default false.
     */
    public boolean isShellReleaseSlotAtScriptEnd() {
        return Boolean.parseBoolean(properties.getProperty("shell_release_slot_at_script_end", "false").trim());
    }

    /**
     * Runs of one fixed-runs test that a Docker tester may execute at once; 1 (default) runs them
     * one after another, as before. Every run beyond the first takes its own reservation, so it
     * starts only when the node admits it. A request can lower it with "attemptParallelism".
     */
    public int getAttemptParallelism() {
        return intProperty("attempt_parallelism", 1, 1, 16);
    }

    /**
     * With ccache: build every commit as version x.y.z.0000-0000000 rather than its own
     * (commit count and hash, as regression builds report). Faster across commits (ccache direct
     * mode), but a case that prints or checks its build string sees zeros.
     */
    public boolean isDeterministicBuildVersion() {
        return Boolean.parseBoolean(properties.getProperty("deterministic_build_version", "false").trim());
    }

    public String getDockerBuildImage() {
        return properties.getProperty(DOCKER_BUILD_IMAGE, "cubridci/cubridci:develop");
    }
    
    public String getDockerTestImage() {
        return properties.getProperty(DOCKER_TEST_IMAGE, "cubridci/cubridci:test_rl8.10");
    }
    
    public int getBuildCacheSize() {
        return Integer.parseInt(properties.getProperty(BUILD_CACHE_SIZE, "10"));
    }
    
    public boolean getKeepFailedContainers() {
        return Boolean.parseBoolean(properties.getProperty("keep_failed_containers", "false"));
    }

    public int getBuildTimeoutMinutes() {
        return Integer.parseInt(properties.getProperty("build_timeout_minutes", "180"));
    }
    
    public String getDockerHostRoot() {
        return properties.getProperty("docker_host_root", System.getProperty("user.home") + "/docker-work");
    }
    
    public int getMaxRequestLogs() {
        return Integer.parseInt(properties.getProperty(MAX_REQUEST_LOGS, "5"));
    }
    
    public int getMaxTarFiles() {
        return Integer.parseInt(properties.getProperty(MAX_TAR_FILES, "5"));
    }
    
    public boolean isRequestGroupingEnabled() {
        return Boolean.parseBoolean(properties.getProperty(ENABLE_REQUEST_GROUPING, "true"));
    }
    
    /**
     * Check if optimized Docker execution with pre-built images is enabled.
     * Default is true when Docker is enabled.
     */
    public boolean isOptimizedDockerEnabled() {
        return Boolean.parseBoolean(properties.getProperty(OPTIMIZED_DOCKER_ENABLED, "true"));
    }
    
    /**
     * Whether to enforce Docker memory limits based on configured or predicted demand.
     * Default is true with configured limits providing safe resource constraints.
     * When enabled, applies --memory and --memory-swap flags to Docker containers.
     * Set to false to disable memory limits entirely.
     */
    public boolean isDockerEnforceMemoryLimits() {
        return Boolean.parseBoolean(properties.getProperty(DOCKER_ENFORCE_MEMORY_LIMITS, "true"));
    }

    /**
     * Whether to enforce Docker CPU limits based on configured or predicted demand.
     * Default is true with configured limits providing safe resource constraints.
     * When enabled, applies --cpus flag to Docker containers.
     * Set to false to disable CPU limits entirely.
     */
    public boolean isDockerEnforceCpuLimits() {
        return Boolean.parseBoolean(properties.getProperty(DOCKER_ENFORCE_CPU_LIMITS, "true"));
    }

    /**
     * Get the configured CPU limit in millicores for Docker containers.
     * If set, this overrides the predicted demand value.
     * @return CPU limit in millicores, or null to use predicted demand
     */
    public Integer getDockerCpuLimitMillicores() {
        String value = properties.getProperty(DOCKER_CPU_LIMIT_MILLICORES);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            int millicores = Integer.parseInt(value.trim());
            return millicores > 0 ? millicores : null;
        } catch (NumberFormatException e) {
            System.err.println("Invalid docker_cpu_limit_millicores value: " + value + ". Using predicted demand.");
            return null;
        }
    }

    /**
     * Get the configured memory limit in MB for Docker containers.
     * If set, this overrides the predicted demand value.
     * @return Memory limit in MB, or null to use predicted demand
     */
    /**
     * Source of the container memory limit when docker_enforce_memory_limits=true: "predicted"
     * (default; the configured docker_memory_limit_mb, else the predicted demand) or "peak" (the
     * tester's observed peak for the test x docker_memory_limit_peak_factor, at least
     * docker_memory_limit_floor_mb; tests without an observed peak fall back to the configured
     * limit, or run unlimited).
     */
    public boolean isDockerMemoryLimitFromPeak() {
        return "peak".equalsIgnoreCase(properties.getProperty("docker_memory_limit_source", "predicted").trim());
    }

    /**
     * admission_memory_source: what the tester reserves for a test's memory when it admits it.
     * "predicted" (default, unchanged) is the builder's prediction, which at high confidence is the
     * test's mean memory. "peak" raises it to the tester's own observed peak for the test x
     * admission_memory_peak_factor, so that tests whose peaks would not fit together are not
     * started together. Tests the tester has not measured keep the prediction.
     */
    public boolean isAdmissionMemoryFromPeak() {
        return "peak".equalsIgnoreCase(properties.getProperty("admission_memory_source", "predicted").trim());
    }

    public double getAdmissionMemoryPeakFactor() {
        return Double.parseDouble(properties.getProperty("admission_memory_peak_factor", "1.0").trim());
    }

    public double getDockerMemoryLimitPeakFactor() {
        return Double.parseDouble(properties.getProperty("docker_memory_limit_peak_factor", "2.0").trim());
    }

    public long getDockerMemoryLimitFloorMb() {
        return Long.parseLong(properties.getProperty("docker_memory_limit_floor_mb", "512").trim());
    }

    public Integer getDockerMemoryLimitMb() {
        String value = properties.getProperty(DOCKER_MEMORY_LIMIT_MB);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            int mb = Integer.parseInt(value.trim());
            return mb > 0 ? mb : null;
        } catch (NumberFormatException e) {
            System.err.println("Invalid docker_memory_limit_mb value: " + value + ". Using predicted demand.");
            return null;
        }
    }

    /**
     * Get the configured I/O read limit in MB/s for Docker containers.
     * If set, this overrides the predicted demand value.
     * @return I/O read limit in MB/s, or null to use predicted demand
     */
    public Integer getDockerIoReadLimitMbps() {
        String value = properties.getProperty(DOCKER_IO_READ_LIMIT_MBPS);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            int mbps = Integer.parseInt(value.trim());
            return mbps > 0 ? mbps : null;
        } catch (NumberFormatException e) {
            System.err.println("Invalid docker_io_read_limit_mbps value: " + value + ". Using predicted demand.");
            return null;
        }
    }

    /**
     * Get the configured I/O write limit in MB/s for Docker containers.
     * If set, this overrides the predicted demand value.
     * @return I/O write limit in MB/s, or null to use predicted demand
     */
    public Integer getDockerIoWriteLimitMbps() {
        String value = properties.getProperty(DOCKER_IO_WRITE_LIMIT_MBPS);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            int mbps = Integer.parseInt(value.trim());
            return mbps > 0 ? mbps : null;
        } catch (NumberFormatException e) {
            System.err.println("Invalid docker_io_write_limit_mbps value: " + value + ". Using predicted demand.");
            return null;
        }
    }

    /**
     * Get the configured block device for Docker I/O limits.
     * If not set, the system will attempt to auto-detect the root device.
     * @return Device path (e.g., "/dev/sda"), or null for auto-detection
     */
    public String getDockerIoDevice() {
        String value = properties.getProperty(DOCKER_IO_DEVICE);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    /**
     * Run settings set in this file. Requests carry their own run settings (TestRequestValidator
     * defaults: until-pass, 1, 1), so these keys have no effect on what a request runs.
     */
    public List<String> getIgnoredRunSettingKeys() {
        List<String> keys = new ArrayList<>();
        for (String key : new String[] {RUN_MODE, MIN_RUNS, MAX_RUNS, TIME_BUDGET_MS}) {
            if (properties.getProperty(key) != null) {
                keys.add(key);
            }
        }
        return keys;
    }

    // ---- V2 unified config with migration from v1 (retry_count) ----
    public String getRunMode() {
        String mode = properties.getProperty(RUN_MODE, "until-pass").toLowerCase();
        if (!mode.equals("until-pass") && !mode.equals("until-fail") && !mode.equals("fixed-runs")) {
            System.err.println("Invalid run_mode '" + mode + "' in builder.conf. Using default 'until-pass'");
            return "until-pass";
        }
        return mode;
    }

    public int getMinRuns() {
        String mode = getRunMode();
        Integer configured = parsePositiveInt(properties.getProperty(MIN_RUNS, null));
        if (configured != null) {
            return Math.max(1, configured);
        }
        // Migrate from v1 retry_count
        int retry = getRetryCountForMigration();
        if ("fixed-runs".equals(mode)) {
            return Math.max(1, retry);
        }
        return 1; // until-pass / until-fail default lower bound
    }

    public int getMaxRuns() {
        String mode = getRunMode();
        Integer configured = parsePositiveInt(properties.getProperty(MAX_RUNS, null));
        if (configured != null) {
            return Math.max(1, configured);
        }
        // Migrate from v1 retry_count
        int retry = getRetryCountForMigration();
        if ("until-pass".equals(mode)) {
            return 1 + Math.max(0, retry);
        } else if ("until-fail".equals(mode)) {
            int mr = Math.max(1, retry);
            if (retry == 0) {
                System.err.println("[config] WARNING: retry_count=0 no longer means unlimited; capped at 1. Use time_budget_ms or a large max_runs.");
            }
            return mr;
        } else { // fixed-runs
            int mr = Math.max(1, retry);
            if (retry == 0) {
                System.err.println("[config] WARNING: fixed-runs requires ≥1 run; upgraded to 1.");
            }
            return mr;
        }
    }

    public Long getTimeBudgetMs() {
        String v = properties.getProperty(TIME_BUDGET_MS, null);
        if (v == null || v.trim().isEmpty() || v.trim().equalsIgnoreCase("null")) return null;
        try {
            long val = Long.parseLong(v.trim());
            return val >= 1 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer parsePositiveInt(String v) {
        if (v == null) return null;
        try {
            int i = Integer.parseInt(v.trim());
            return i >= 1 ? i : 1;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int getRetryCountForMigration() {
        try {
            return Math.max(0, Integer.parseInt(properties.getProperty(RETRY_COUNT, "0").trim()));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Test execution mode that determines how tests are run.
     * - until-pass: Run up to retry_count attempts or until first success (default)
     * - until-fail: Run repeatedly until first failure (reproduce mode)
     * - fixed-runs: Run exactly retry_count times regardless of pass/fail
     * Configured in builder.conf; default is "until-pass" when not specified.
     */
    // Removed retry_count feature usage; callers must use min/max runs.

    /**
     * Tester-side preferred HTTP read timeout, in minutes, for Builder -> Tester /test calls.
     * Default is 60 minutes when not specified in tester.conf.
     */
    public int getTestReadTimeoutMinutes() {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(TEST_READ_TIMEOUT_MINUTES, "60"));
        } catch (NumberFormatException e) {
            value = 60;
        }
        return Math.max(1, value);
    }
    
    /**
     * Get the HTTP connect timeout for fetching logs from remote testers (in seconds).
     * Default is 10 seconds.
     */
    public int getLogFetchConnectTimeoutSeconds() {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(LOG_FETCH_CONNECT_TIMEOUT_SECONDS, "10"));
        } catch (NumberFormatException e) {
            value = 10;
        }
        return Math.max(1, value);
    }
    
    /**
     * Get the HTTP read timeout for fetching logs from remote testers (in seconds).
     * Default is 120 seconds (2 minutes) to handle large log files.
     */
    public int getLogFetchReadTimeoutSeconds() {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(LOG_FETCH_READ_TIMEOUT_SECONDS, "120"));
        } catch (NumberFormatException e) {
            value = 120;
        }
        return Math.max(1, value);
    }
    
    /**
     * Get the timeout for verifying log file availability after write (in seconds).
     * This prevents timing issues where files are written but not yet accessible via HTTP.
     * Default is 5 seconds.
     */
    public int getLogFileVerificationTimeoutSeconds() {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(LOG_FILE_VERIFICATION_TIMEOUT_SECONDS, "5"));
        } catch (NumberFormatException e) {
            value = 5;
        }
        return Math.max(1, value);
    }

    /**
     * Optional known_hosts path for SFTP uploads (build-only mode).
     * If set, relative paths are resolved against the config base directory.
     */
    public String getSftpKnownHostsPath() {
        String raw = properties.getProperty(SFTP_KNOWN_HOSTS_PATH, "");
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        Path resolved = resolveConfigPath(raw.trim());
        return resolved != null ? resolved.toString() : null;
    }

    /**
     * Whether to enforce strict host key checking for SFTP uploads.
     * Default is true when configured.
     */
    public boolean isSftpStrictHostKeyChecking() {
        return Boolean.parseBoolean(properties.getProperty(SFTP_STRICT_HOST_KEY_CHECKING, "true"));
    }

    /**
     * SFTP connection timeout in milliseconds (build-only uploads).
     * Default is 10000ms.
     */
    public int getSftpConnectTimeoutMs() {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(SFTP_CONNECT_TIMEOUT_MS, "10000"));
        } catch (NumberFormatException e) {
            value = 10000;
        }
        return Math.max(1000, value);
    }

    /**
     * Enables per-test metrics collection and observation recording.
     * Default is true.
     */
    public boolean isStatsEnabled() {
        return Boolean.parseBoolean(properties.getProperty(STATS_ENABLED, "true"));
    }

    /**
     * Whether WAL persistence is enabled for stats.
     * Default is true.
     */
    public boolean isWalCollectionEnabled() {
        return Boolean.parseBoolean(properties.getProperty(WAL_COLLECTION_ENABLED, "true"));
    }

    /**
     * Docker "stats --no-stream" polling interval (in milliseconds).
     * Default is 600ms; clamped to 200ms minimum.
     */
    public long getDockerStatsIntervalMs() {
        long value;
        try {
            value = Long.parseLong(properties.getProperty(DOCKER_STATS_INTERVAL_MS, "600"));
        } catch (NumberFormatException e) {
            value = 600L;
        }
        return Math.max(200L, value);
    }
    
    // Ccache configuration methods
    
    public boolean isCcacheEnabled() {
        return Boolean.parseBoolean(properties.getProperty(CCACHE_ENABLED, "true"));
    }

    /**
     * Whether a build may satisfy the Temurin JDK, the 3rdparty tarballs and the
     * submodule clones from what the host and the build image already hold, instead
     * of re-downloading them. See src/com/navercorp/cubridqa/builder/build-accel.sh.
     * Turning this off restores the all-downloads build path.
     */
    public boolean isBuildAccelEnabled() {
        return Boolean.parseBoolean(properties.getProperty(BUILD_ACCEL_ENABLED, "true"));
    }

    /**
     * Whether a build may reuse the previous build's workspace instead of cloning
     * into a wiped directory. This is the only thing that makes the 3rdparty
     * ExternalProjects skip their configure/build/install steps, because CMake
     * re-runs them whenever CMakeCache.txt is regenerated from scratch.
     *
     * Defaults to false: it trades per-build isolation for speed, so enabling it is
     * a deliberate choice. A build that does not finish cleanly forces the next one
     * to wipe, and {@link #getBuildWorkspaceReuseMax()} bounds how long a workspace
     * may live regardless.
     */
    public boolean isBuildWorkspaceReuseEnabled() {
        return Boolean.parseBoolean(properties.getProperty(BUILD_WORKSPACE_REUSE, "false"));
    }

    /**
     * Branches whose builds may reuse a workspace, as a comma-separated list; default
     * "develop".
     *
     * Defence in depth rather than the main guard. The measured contamination came from
     * a submodule pointer moving between two develop commits, which bt_guard_build_inputs
     * is what actually catches. This additionally keeps a maintenance branch - a 11.4
     * line built right after develop, say - from ever reusing a workspace built from a
     * different release, where far more than a submodule differs.
     */
    public java.util.Set<String> getBuildWorkspaceReuseBranches() {
        java.util.Set<String> branches = new java.util.LinkedHashSet<>();
        for (String b : properties.getProperty(BUILD_WORKSPACE_REUSE_BRANCHES, "develop").split(",")) {
            String t = b.trim();
            if (!t.isEmpty()) {
                branches.add(t);
            }
        }
        if (branches.isEmpty()) {
            branches.add("develop");
        }
        return branches;
    }

    /** Builds a reused workspace may serve before it is wiped and rebuilt. */
    public int getBuildWorkspaceReuseMax() {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(BUILD_WORKSPACE_REUSE_MAX, "20").trim());
        } catch (NumberFormatException e) {
            value = 20;
        }
        return Math.max(1, value);
    }
    
    public String getCcacheDir() {
        String dir = properties.getProperty(CCACHE_DIR, System.getProperty("user.home") + "/ccache");
        return expandEnvironmentVariables(dir);
    }
    
    public String getCcacheMaxSize() {
        return properties.getProperty(CCACHE_MAX_SIZE, "15G");
    }
    
    public String getCcacheCompilerCheck() {
        return properties.getProperty(CCACHE_COMPILERCHECK, "content");
    }
    
    public boolean getCcacheHardlink() {
        return Boolean.parseBoolean(properties.getProperty(CCACHE_HARDLINK, "true"));
    }
    
    public boolean getCcacheReadonlyDirect() {
        return Boolean.parseBoolean(properties.getProperty(CCACHE_READONLY_DIRECT, "false"));
    }
    
    public boolean getCcacheStatsEnabled() {
        return Boolean.parseBoolean(properties.getProperty(CCACHE_STATS, "true"));
    }
    
    public String getCcacheNamespace() {
        return properties.getProperty(CCACHE_NAMESPACE, "").trim();
    }
    
    public String getCcacheSloppiness() {
        return properties.getProperty(CCACHE_SLOPPINESS, "").trim();
    }
    
    public int getParallelJobs() {
        int value;
        try {
            value = Integer.parseInt(properties.getProperty(PARALLEL_JOBS, "0"));
        } catch (NumberFormatException e) {
            value = 0;
        }
        // 0 means auto-detect from CPU cores
        if (value == 0) {
            value = Runtime.getRuntime().availableProcessors();
        }
        return Math.max(1, value);
    }

    public String getCommitBuildMode() {
        String mode = properties.getProperty(COMMIT_BUILD_MODE, "checkout").trim().toLowerCase(Locale.ROOT);
        if ("baseline_cherrypick".equals(mode) || "checkout".equals(mode)) {
            return mode;
        }
        System.err.println("Invalid commit_build_mode '" + mode + "', defaulting to 'checkout'");
        return "checkout";
    }

    public boolean isCommitBuildModeCheckout() {
        return "checkout".equals(getCommitBuildMode());
    }
    
    /**
     * Gets a long value from configuration with a default fallback.
     *
     * @param key The configuration key
     * @param defaultValue The default value if key is not found or invalid
     * @return The configured long value or default
     */
    public long getLongOrDefault(String key, long defaultValue) {
        String value = properties.getProperty(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            System.err.println("Invalid long value for key '" + key + "': " + value + ". Using default: " + defaultValue);
            return defaultValue;
        }
    }

    // Smart scheduling configuration getters

    public boolean isSmartSchedulingEnabled() {
        return Boolean.parseBoolean(properties.getProperty(SMART_SCHEDULING_ENABLED, "false"));
    }

    public boolean isPullSchedulingEnabled() {
        return Boolean.parseBoolean(properties.getProperty(PULL_SCHEDULING_ENABLED, "false"));
    }

    public long getSchedulingMiceThresholdMs() {
        return Long.parseLong(properties.getProperty(SCHEDULING_MICE_THRESHOLD_MS, "30000"));
    }

    public double getSchedulingElephantWeight() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_ELEPHANT_WEIGHT, "0.80"));
    }

    public double getSchedulingElephantLoadPenalty() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_ELEPHANT_LOAD_PENALTY, "0.30"));
    }

    public double getSchedulingWeightPressure() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_WEIGHT_PRESSURE, "0.45"));
    }

    public double getSchedulingWeightDuration() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_WEIGHT_DURATION, "0.25"));
    }

    public double getSchedulingWeightImageCache() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_WEIGHT_IMAGE_CACHE, "0.15"));
    }

    public double getSchedulingWeightPackageCache() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_WEIGHT_PACKAGE_CACHE, "0.05"));
    }

    public double getSchedulingWeightAgeBoost() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_WEIGHT_AGE_BOOST, "0.10"));
    }

    /**
     * How the Builder corrects a tester's last /health snapshot between polls.
     * {@code grace} (default): its own dispatches count as extra load until a snapshot arrives
     * 10 s after them; a test that returned still counts as running until the next poll.
     * {@code exact}: dispatches count until a snapshot requested after them (1 s grace), a returned
     * test frees its slot and predicted CPU/memory at once, its own tests in flight are never
     * undercounted, and the scheduler wakes when a test returns instead of sleeping 5 s.
     * Every eligibility and headroom check is unchanged; only their inputs are fresher.
     */
    /**
     * Order in which pending tests of a request are offered for placement. {@code weighted} (default):
     * 80% of picks try the longest elephant first, 20% the shortest mouse first
     * (scheduling_elephant_weight). {@code longest}: always the longest predicted duration among
     * elephants and mice, ties by path; tests that fit no node are skipped (backfilled) as before.
     */
    public boolean isLongestFirstOrder() {
        return "longest".equalsIgnoreCase(properties.getProperty("scheduling_order", "weighted").trim());
    }

    /**
     * {@code scheduling_order=groups}: each pick goes to the work group (scheduling_groups_file) furthest
     * below its share of the request's remaining predicted test-seconds times the request's cap, less
     * its tests in flight; the longest fitting test inside it; other groups when none of it fits.
     * Without a readable groups file it falls back to {@code longest}.
     */
    public boolean isGroupsOrder() {
        return "groups".equalsIgnoreCase(properties.getProperty("scheduling_order", "weighted").trim());
    }

    /**
     * CSV with the columns {@code case} (exact test path) and {@code group}; empty (default) = off. When
     * set, every smart-scheduling assignment logs its test's group, prediction and the group deficits,
     * whatever scheduling_order is; scheduling_order=groups also orders by them.
     */
    public String getSchedulingGroupsFile() {
        return properties.getProperty("scheduling_groups_file", "").trim();
    }

    public boolean isExactSlotAccounting() {
        return "exact".equalsIgnoreCase(properties.getProperty("scheduling_slot_accounting", "grace").trim());
    }

    public long getSchedulingNodePollIntervalSeconds() {
        return Long.parseLong(properties.getProperty(SCHEDULING_NODE_POLL_INTERVAL_SECONDS, "5"));
    }

    /**
     * Smart scheduling gives up on the remaining tests (reporting them as errors) when none could be
     * placed on any tester for this long while nothing was running: every tester is down, or a test
     * needs more than any tester has.
     */
    public long getSchedulingStallTimeoutSeconds() {
        return Math.max(60L, Long.parseLong(properties.getProperty("smart_scheduling_stall_timeout_minutes", "10").trim()) * 60L);
    }

    /**
     * Address the tester's HTTP server listens on; empty = every interface. The consumer runner
     * uses 127.0.0.1, so its tester is reachable only from the runner.
     */
    public String getTesterBindAddress() {
        return vmProperty("tester_bind_address", "");
    }

    /** Testers running execution_mode=vm that VM-mode requests go to when they name no workers. */
    public List<String> getVmTesterNodes() {
        List<String> nodes = new ArrayList<>();
        for (String node : properties.getProperty("vm_tester_nodes", "").split(",")) {
            if (!node.trim().isEmpty()) {
                nodes.add(node.trim());
            }
        }
        return nodes;
    }

    /**
     * ActiveMQ broker of the QAHome consumers (tcp://host:61616). Requests with
     * "executionMode": "consumer" put messages on consumer_queue there; empty disables the mode.
     */
    public String getConsumerActiveMqUrl() {
        return vmProperty("consumer_activemq_url", "");
    }

    public String getConsumerActiveMqUser() {
        return vmProperty("consumer_activemq_user", "");
    }

    public String getConsumerActiveMqPassword() {
        return vmProperty("consumer_activemq_pwd", "");
    }

    public boolean isConsumerQueueEnabled() {
        return !getConsumerActiveMqUrl().isEmpty();
    }

    /** Queue the consumer nodes listen on with -exec run_builder_tester. */
    public String getConsumerQueue() {
        return vmProperty("consumer_queue", "QUEUE_CUBRID_QA_BUILDER_TESTER_LINUX");
    }

    /**
     * Most consumer VMs one request runs on at the same time (one message per VM). At most 16:
     * every idle runner holds a Builder HTTP thread while it waits for a case.
     */
    public int getConsumerMaxParallel() {
        return Math.max(1, Math.min(16, intProperty("consumer_max_parallel", 4)));
    }

    /** JMS priority of the messages (0-9; the QAHome sender's default is 4). */
    public int getConsumerMessagePriority() {
        return Math.max(0, Math.min(9, intProperty("consumer_message_priority", 4)));
    }

    /**
     * URL the consumer VMs reach this Builder on. Empty = http://<this host's address>:<listen_port>,
     * which is wrong on a multi-homed host.
     */
    public String getConsumerBuilderUrl() {
        String url = vmProperty("consumer_builder_url", "");
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    /** A case nobody picked up for this long fails (no consumer free or listening). */
    public long getConsumerPickupTimeoutMillis() {
        return java.util.concurrent.TimeUnit.MINUTES.toMillis(Math.max(1, intProperty("consumer_pickup_timeout_minutes", 1440)));
    }

    /** A leased case whose VM sent no heartbeat for this long is handed to another VM. */
    public long getConsumerLeaseTimeoutMillis() {
        return java.util.concurrent.TimeUnit.SECONDS.toMillis(Math.max(30, intProperty("consumer_lease_timeout_seconds", 300)));
    }

    /**
     * Tester settings sent to every consumer runner: consumer_tester.<key>=<value> becomes
     * <key>=<value> in the runner's tester conf, over the runner's defaults.
     */
    public Map<String, String> getConsumerTesterOverrides() {
        Map<String, String> overrides = new TreeMap<>();
        String prefix = "consumer_tester.";
        for (String key : properties.stringPropertyNames()) {
            if (key.startsWith(prefix) && key.length() > prefix.length()) {
                overrides.put(key.substring(prefix.length()), properties.getProperty(key).trim());
            }
        }
        return overrides;
    }

    private int intProperty(String key, int defaultValue) {
        String raw = properties.getProperty(key);
        if (raw == null || raw.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public long getSchedulingNodeStaleThresholdSeconds() {
        return Long.parseLong(properties.getProperty(SCHEDULING_NODE_STALE_THRESHOLD_SECONDS, "30"));
    }

    public double getSchedulingIoLightThreshold() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_IO_LIGHT_THRESHOLD, "0.30"));
    }

    public double getSchedulingIoHeavyThreshold() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_IO_HEAVY_THRESHOLD, "20.0"));
    }

    public double getSchedulingMixLongFraction() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MIX_LONG_FRACTION, "0.40"));
    }

    public double getSchedulingMixMediumFraction() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MIX_MEDIUM_FRACTION, "0.30"));
    }

    public double getSchedulingMixShortFraction() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MIX_SHORT_FRACTION, "0.30"));
    }

    // Dimension-specific margin configuration getters

    public double getSchedulingMarginCpuBase() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MARGIN_CPU_BASE, "0.10"));
    }

    public double getSchedulingMarginMemBase() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MARGIN_MEM_BASE, "0.20"));
    }

    public double getSchedulingMarginIoBase() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MARGIN_IO_BASE, "0.30"));
    }

    public double getSchedulingMarginNetBase() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MARGIN_NET_BASE, "0.25"));
    }

    public double getSchedulingMarginIopsBase() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MARGIN_IOPS_BASE, "0.25"));
    }

    public double getSchedulingMarginConfidenceFactor() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_MARGIN_CONFIDENCE_FACTOR, "0.50"));
    }

    public boolean useIopsPredictions() {
        return Boolean.parseBoolean(properties.getProperty(USE_IOPS_PREDICTIONS, "false"));
    }

    // IO-first scheduling weights
    public double getSchedulingWeightIo() {
        return Double.parseDouble(properties.getProperty("scheduling_weight_io", "2.50"));
    }

    public double getSchedulingWeightCpu() {
        return Double.parseDouble(properties.getProperty("scheduling_weight_cpu", "1.00"));
    }

    public double getSchedulingWeightMem() {
        return Double.parseDouble(properties.getProperty("scheduling_weight_mem", "1.10"));
    }

    public double getSchedulingWeightNet() {
        return Double.parseDouble(properties.getProperty("scheduling_weight_net", "0.80"));
    }

    // IO margin configuration
    public double getSchedulingMarginIoReadBase() {
        return Double.parseDouble(properties.getProperty("scheduling_margin_io_read_base", "0.35"));
    }

    public double getSchedulingMarginIoWriteBase() {
        return Double.parseDouble(properties.getProperty("scheduling_margin_io_write_base", "0.35"));
    }

    public double getIoSafetyHeadroomRatio() {
        return Double.parseDouble(properties.getProperty("io_safety_headroom_ratio", "0.15"));
    }

    // Elastic Overcommit Getters
    public double getSchedulingOvercommitCpu() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_OVERCOMMIT_CPU, "1.0"));
    }

    public double getSchedulingOvercommitMem() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_OVERCOMMIT_MEM, "1.0"));
    }

    public double getSchedulingCircuitBreakerCpu() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_CIRCUIT_BREAKER_CPU, "90.0"));
    }

    public double getSchedulingCircuitBreakerMem() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_CIRCUIT_BREAKER_MEM, "90.0"));
    }

    // Heavy Test Scheduling Getters

    /**
     * Path to the Tester's WAL profiles directory containing latest.json.gz.
     * This is the primary source for test profile data, updated automatically
     * by the Tester's WAL system every 5 minutes.
     * Default is "~/tmp/tester_work/profiles".
     */
    public Path getTesterProfilesDir() {
        String path = properties.getProperty("tester_profiles_dir", "~/tmp/tester_work/profiles");
        return Paths.get(expandEnvironmentVariables(path));
    }

    /**
     * Minimum threshold in milliseconds for the elephant queue.
     * Tests shorter than this will go to the mice queue unless they are HEAVY/EXTREME.
     * Default is 60000 (60 seconds).
     */
    public long getElephantMinMs() {
        return Long.parseLong(properties.getProperty(ELEPHANT_MIN_MS, "60000"));
    }

    /**
     * Weight for heavy test penalty in the scoring function.
     * This is a soft preference for spreading heavy tests across nodes.
     * With a single tester, this has no effect since there's only one node.
     * Default is 0.05 (conservative - small nudge, not a blocker).
     */
    public double getSchedulingWeightHeavy() {
        return Double.parseDouble(properties.getProperty(SCHEDULING_WEIGHT_HEAVY, "0.05"));
    }

    /**
     * CPU inflation factor for HEAVY tests.
     * Default is 1.15 (15% inflation - conservative to avoid over-reserving).
     */
    public double getHeavyCpuFactor() {
        return Double.parseDouble(properties.getProperty(HEAVY_CPU_FACTOR, "1.15"));
    }

    /**
     * Memory inflation factor for HEAVY tests.
     * Default is 1.15 (15% inflation - conservative to avoid over-reserving).
     */
    public double getHeavyMemFactor() {
        return Double.parseDouble(properties.getProperty(HEAVY_MEM_FACTOR, "1.15"));
    }

    /**
     * I/O and IOPS inflation factor for HEAVY tests.
     * Default is 1.25 (25% inflation - conservative to avoid over-reserving).
     */
    public double getHeavyIoFactor() {
        return Double.parseDouble(properties.getProperty(HEAVY_IO_FACTOR, "1.25"));
    }

    /**
     * Fraction of node I/O capacity to claim for EXTREME tests.
     * Lower values allow more EXTREME tests to coexist on the same node.
     * Default is 0.5 (allows ~2 EXTREME tests per node).
     */
    public double getExtremeIoCapacityFraction() {
        return Double.parseDouble(properties.getProperty(EXTREME_IO_CAPACITY_FRACTION, "0.5"));
    }

    // Predictor peak blending (weight of peak over mean; 0..1 range recommended)
    public double getPredictorPeakBlendCpuMax() {
        return Double.parseDouble(properties.getProperty(PREDICTOR_PEAK_BLEND_CPU_MAX, "0.40"));
    }

    public double getPredictorPeakBlendMemMax() {
        return Double.parseDouble(properties.getProperty(PREDICTOR_PEAK_BLEND_MEM_MAX, "0.60"));
    }

    public double getPredictorPeakBlendIoMax() {
        return Double.parseDouble(properties.getProperty(PREDICTOR_PEAK_BLEND_IO_MAX, "0.50"));
    }

    public double getPredictorPeakBlendIopsMax() {
        return Double.parseDouble(properties.getProperty(PREDICTOR_PEAK_BLEND_IOPS_MAX, "0.50"));
    }

    public double getPredictorPeakBlendNetMax() {
        return Double.parseDouble(properties.getProperty(PREDICTOR_PEAK_BLEND_NET_MAX, "0.40"));
    }

    @Override
    public String toString() {
        return "BuilderConfig{" +
               "listenPort=" + getListenPort() +
               ", cubridSrcDir='" + getCubridSrcDir() + '\'' +
               ", shellTcDir='" + getShellTcDir() + '\'' +
               (isShellTcOverlayActive() ? ", shellTcSourceDir='" + getShellTcSourceDir() + '\'' : "") +
               ", buildArg='" + getBuildArg() + '\'' +
               ", buildDir='" + getBuildDir() + '\'' +
               ", workDir='" + getWorkDir() + '\'' +
               ", testerPort=" + getTesterPort() +
               ", maxConcurrentBuilds=" + getMaxConcurrentBuilds() +
               ", maxConcurrentTests=" + getMaxConcurrentTests() +
               ", useDocker=" + useDocker() +
               ", buildCacheSize=" + getBuildCacheSize() +
               '}';
    }
}
