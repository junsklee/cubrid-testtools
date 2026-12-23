package com.navercorp.cubridqa.builder.exec;

import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.docker.DockerImageBuilder;
import com.navercorp.cubridqa.builder.git.TcRepoSync;
import com.navercorp.cubridqa.builder.tester.CustomAttachment;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.TestRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.logging.Logger;

public class EnvScriptFactory {

    public static final String TESTCASE_MOUNT = "/workspace/testcases";

    /**
     * CTP directories staged into a shell test container at /workspace/CTP. isolation holds the
     * ctltool sources that cases build with make (bug_bts_14441/14506/22449) and the runner that
     * cases calling `ctp.sh isolation` use (cbrd_23039); without it those cases pass on nothing.
     */
    public static final String[] CTP_STAGED_DIRS = {"shell", "bin", "common", "conf", "isolation", "sql"};

    /**
     * docker run volumes for the shell testcase checkout at {@link #TESTCASE_MOUNT}. A request
     * workspace borrows the base repo's objects (TcRepoSync), which are mounted read-only at their
     * own paths so that git works in the container: cases read their checkout's branch.
     */
    public static void addTestcaseVolumes(List<String> dockerCommand, Path shellRepoRoot) {
        addTestcaseVolumes(dockerCommand, shellRepoRoot, false);
    }

    /**
     * readOnly: the checkout is shared by every request (TcRepoSync#prepareSharedCheckout); the run's
     * script puts its own overlay over the whole of it, so a case still sees a writable tree.
     */
    public static void addTestcaseVolumes(List<String> dockerCommand, Path shellRepoRoot, boolean readOnly) {
        addTestcaseVolumes(dockerCommand, shellRepoRoot, TESTCASE_MOUNT, readOnly);
    }

    /** The checkout at another place in the container (a regression case: RegressionScript.TESTCASE_MOUNT). */
    static void addTestcaseVolumes(List<String> dockerCommand, Path shellRepoRoot, String mountPoint, boolean readOnly) {
        dockerCommand.add("-v");
        dockerCommand.add(shellRepoRoot.toString() + ":" + mountPoint + (readOnly ? ":ro" : ":rw"));
        for (Path objects : TcRepoSync.borrowedObjectDirs(shellRepoRoot)) {
            dockerCommand.add("-v");
            dockerCommand.add(objects + ":" + objects + ":ro");
        }
    }

    /**
     * The CTP a Docker shell case is staged from: the request's pinned CTP of ctp_sql_repo when
     * shell_ctp_from_repo (see BuilderConfig#isShellCtpFromRepo), else, or when it cannot be
     * provisioned, this host's ~/cubrid-testtools/CTP.
     */
    public static Path shellCtpSource(Config config, CtpProvisioner provisioner, TestRequest request, Logger logger) {
        Path local = Paths.get(System.getProperty("user.home"), "cubrid-testtools", "CTP").toAbsolutePath().normalize();
        if (provisioner == null || !config.isShellCtpFromRepo()) {
            return local;
        }
        try {
            CtpProvisioner.CtpPayload payload = provisioner.preparePayload(request.getCtpSqlBaseSha(), logger);
            logger.info("Shell case CTP: " + config.getCtpSqlRepo() + " at " + payload.fingerprint);
            return payload.ctpDir;
        } catch (Exception e) {
            logger.warning("Could not provision CTP " + (request.getCtpSqlBaseSha() != null ? request.getCtpSqlBaseSha() : config.getCtpSqlRef())
                + " (" + e.getMessage() + "); the case runs with " + local + ", which may lack what it expects of current CTP");
            return local;
        }
    }

    /**
     * Saves what a timed-out case printed under the request's tests/ directory as fileName, ending
     * with a TIMEOUT line, and returns its path (null when not saved). A timeout returned before the
     * output was saved, so the run that most needed its log (a hang) had none.
     */
    public static Path saveTimedOutLog(String fileName, String output, int timeoutMinutes, Logger logger) {
        try {
            String requestId = com.navercorp.cubridqa.builder.logging.RequestContext.getRequestId();
            if (requestId == null || com.navercorp.cubridqa.builder.tester.CancelledRequests.isCancelled(requestId)) {
                return null;
            }
            Path testsDir = Paths.get(com.navercorp.cubridqa.builder.logging.RequestLogManager.getInstance()
                .createRequestSubdir(requestId, "tests"));
            Path log = testsDir.resolve(fileName);
            String text = (output == null ? "" : output) + "\n===== TIMEOUT after " + timeoutMinutes
                + " minutes: the container was stopped =====\n";
            Files.write(log, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return log;
        } catch (Exception e) {
            logger.warning("Could not save the timed-out case's output: " + e.getMessage());
            return null;
        }
    }

    /**
     * Why the core-file half of the final check cannot see a crash on this host, or null when it can: a core_pattern
     * that starts with "|" hands core dumps to a host program (systemd-coredump), so none appears in the container.
     */
    public static String coreFilesHiddenReason(String corePattern) {
        if (corePattern == null || !corePattern.startsWith("|")) return null;
        return "kernel.core_pattern sends core dumps to " + corePattern.substring(1).trim().split("\\s+")[0]
            + ", outside the containers: a case that crashes is failed only by its own checks or a FATAL ERROR in the"
            + " server log, not by a core file as under CTP";
    }

    /** Logs {@link #coreFilesHiddenReason} for this host, once at start. */
    public static void warnIfCoreFilesHidden(Logger logger) {
        try {
            String reason = coreFilesHiddenReason(new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/core_pattern")),
                java.nio.charset.StandardCharsets.UTF_8).trim());
            if (reason != null) logger.warning(reason);
        } catch (IOException e) {
            logger.fine("core_pattern not readable: " + e.getMessage());
        }
    }

    /** Replaces targetRoot with a copy of the {@link #CTP_STAGED_DIRS} of the CTP at sourceRoot. */
    public static void stageCtpResources(Path sourceRoot, Path targetRoot, Logger logger) throws IOException {
        SafeIo.deleteDirectory(targetRoot.toFile());
        Files.createDirectories(targetRoot);
        for (String dir : CTP_STAGED_DIRS) {
            Path sourceDir = sourceRoot.resolve(dir);
            Path targetDir = targetRoot.resolve(dir);
            if (Files.exists(sourceDir)) {
                SafeIo.copyTestCaseDirectory(sourceDir, targetDir);
            } else {
                logger.fine("CTP component missing: " + sourceDir);
            }
        }
    }

    public static String createDirectWrapperScript(String testDir, String testScript, String testName, String ctpHome,
                                                   String customShellScript, List<CustomAttachment> customAttachments) {
        StringBuilder script = new StringBuilder();
        script.append("#!/bin/bash\n");
        script.append("set -e\n\n");
        script.append("# Set up environment\n");
        script.append("export CTP_HOME=\"").append(ctpHome).append("\"\n");
        script.append("export PATH=\"$CTP_HOME/shell/init_path:$PATH\"\n");
        script.append("export PATH=\"$HOME/CUBRID/bin:$PATH\"\n");
        script.append("export LD_LIBRARY_PATH=\"$HOME/CUBRID/lib:$LD_LIBRARY_PATH\"\n\n");

        script.append("# Change to test directory\n");
        script.append("mkdir -p \"").append(testDir).append("\"\n");
        script.append("cd \"").append(testDir).append("\"\n\n");

        script.append("# Source shell test framework if available\n");
        script.append("if [ -f \"$CTP_HOME/shell/init_path/init.sh\" ]; then\n");
        script.append("    source \"$CTP_HOME/shell/init_path/init.sh\"\n");
        script.append("fi\n\n");

        appendCustomAttachments(script, "$PWD", customAttachments);

        if (customShellScript != null && !customShellScript.isEmpty()) {
            // Custom script mode: Replace the test file with custom script contents
            script.append("# Replacing test file with custom script contents\n");
            script.append("cat > \"").append(testScript).append("\" << 'CUSTOM_SCRIPT_EOF'\n");
            script.append(customShellScript);
            if (!customShellScript.endsWith("\n")) {
                script.append("\n");
            }
            script.append("CUSTOM_SCRIPT_EOF\n");
            script.append("chmod +x \"").append(testScript).append("\"\n\n");
        }

        // Execute test script normally (whether original or custom)
        script.append("# Execute test\n");
        script.append("set +e\n");
        script.append("set -x\n\n");
        script.append("sh \"").append(testScript).append("\"\n");
        script.append("TEST_EXIT_CODE=$?\n");
        script.append("set -e\n\n");

        script.append("exit $TEST_EXIT_CODE\n");
        return script.toString();
    }

    private static String normalizeRelativeDir(String relativeDir) {
        if (relativeDir == null) {
            return "";
        }
        String sanitized = relativeDir.trim().replace('\\', '/');
        while (sanitized.startsWith("/")) {
            sanitized = sanitized.substring(1);
        }
        while (sanitized.endsWith("/")) {
            sanitized = sanitized.substring(0, sanitized.length() - 1);
        }
        return sanitized.equals(".") ? "" : sanitized;
    }

    public static String createDockerScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir, String ctpHome, String customShellScript) {
        return createDockerScript(testScript, testName, expectedBuildVersion, relativeTestDir, ctpHome, TESTCASE_MOUNT, customShellScript);
    }

    public static String createDockerScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir,
                                           String ctpHome, String customShellScript, List<CustomAttachment> customAttachments,
                                           boolean customOnlyMode, String requestId) {
        return createDockerScript(testScript, testName, expectedBuildVersion, relativeTestDir, ctpHome, TESTCASE_MOUNT,
            customShellScript, customAttachments, customOnlyMode, requestId);
    }

    public static String createDockerScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir,
                                           String ctpHome, String testcaseMountPoint, String customShellScript) {
        return createDockerScript(testScript, testName, expectedBuildVersion, relativeTestDir, ctpHome, testcaseMountPoint,
            customShellScript, null, false, null);
    }

    public static String createDockerScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir,
                                           String ctpHome, String testcaseMountPoint, String customShellScript,
                                           List<CustomAttachment> customAttachments, boolean customOnlyMode, String requestId) {
        String normalizedRelativeDir = normalizeRelativeDir(relativeTestDir);
        String initPath = ctpHome + "/shell/init_path";
        String testcaseRoot = (testcaseMountPoint == null || testcaseMountPoint.trim().isEmpty())
            ? TESTCASE_MOUNT
            : testcaseMountPoint.trim();

        StringBuilder script = new StringBuilder();
        script.append("#!/bin/bash\n");
        script.append("set -e\n");

        if (customOnlyMode) {
            String safeTestName = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
            String safeReqId = requestId == null ? "unknown" : requestId.replaceAll("[^a-zA-Z0-9_.-]", "_");
            script.append("# Custom-only script mode (no shell testcase path). Use a dedicated working directory under /workspace.\n");
            script.append("SAFE_TEST_NAME=\"").append(safeTestName).append("\"\n");
            script.append("SAFE_REQUEST_ID=\"").append(safeReqId).append("\"\n");
            script.append("export TESTCASE_DIR=\"/workspace/custom_test_execution/${SAFE_REQUEST_ID}/${SAFE_TEST_NAME}\"\n");
            script.append("mkdir -p \"$TESTCASE_DIR\"\n\n");
        } else {
            script.append("# Resolve test directory inside the mounted shell testcase tree\n");
            script.append("export TESTCASE_ROOT=\"").append(testcaseRoot).append("\"\n");
            script.append("if [ ! -d \"$TESTCASE_ROOT\" ]; then\n");
            script.append("  echo \"ERROR: Shell testcase mount '$TESTCASE_ROOT' is unavailable\" >&2\n");
            script.append("  exit 2\n");
            script.append("fi\n");
            script.append("export TESTCASE_DIR=\"$TESTCASE_ROOT");
            if (!normalizedRelativeDir.isEmpty()) {
                script.append("/").append(normalizedRelativeDir);
            }
            script.append("\"\n");
            script.append("if [ ! -d \"$TESTCASE_DIR\" ]; then\n");
            script.append("  echo \"ERROR: Test directory '$TESTCASE_DIR' not found\" >&2\n");
            script.append("  exit 2\n");
            script.append("fi\n\n");
        }

        script.append("# Extract CUBRID build\n");
        script.append("echo \"Extracting CUBRID build...\"\n");
        script.append("mkdir -p /tmp/cubrid_install\n");
        script.append("cd /tmp/cubrid_install\n");
        script.append("if tar -tf /workspace/build.tar.gz 2>/dev/null | grep -m1 -q '^_install/CUBRID/'; then\n");
        script.append("  echo \"Detected packaged _install/CUBRID layout\"\n");
        script.append("  tar -xzf /workspace/build.tar.gz --strip-components=2 _install/CUBRID\n");
        script.append("  CUBRID_ROOT=/tmp/cubrid_install\n");
        // An official build has everything under CUBRID/ (its first entry), where the first bin
        // directory found below may be CUBRID/vm/jdk8/bin rather than CUBRID/bin
        script.append("elif { tar -tf /workspace/build.tar.gz 2>/dev/null || true; } | head -1 | grep -q '^CUBRID/'; then\n");
        script.append("  echo \"Detected official CUBRID/ layout\"\n");
        script.append("  tar -xzf /workspace/build.tar.gz --strip-components=1\n");
        script.append("  CUBRID_ROOT=/tmp/cubrid_install\n");
        script.append("else\n");
        script.append("  tar -xzf /workspace/build.tar.gz\n");
        script.append("  if [ -d /tmp/cubrid_install/_install/CUBRID ]; then\n");
        script.append("    CUBRID_ROOT=/tmp/cubrid_install/_install/CUBRID\n");
        script.append("  else\n");
        script.append("    CUBRID_ROOT=$(find /tmp/cubrid_install -name \"bin\" -type d | head -1 | xargs dirname)\n");
        script.append("  fi\n");
        script.append("fi\n");
        script.append("if [ -z \"$CUBRID_ROOT\" ]; then\n");
        script.append("    echo \"ERROR: Could not find CUBRID installation\"\n");
        script.append("    exit 1\n");
        script.append("fi\n\n");

        // As DockerImageBuilder's setup: CUBRID links lib{ncurses,form,tinfo}.so.5 to what `ldconfig -p`
        // lists, and test_rl8.10's cache still names removed files (libtinfo.so, libform.so), which
        // left cubrid_rel unable to load libncurses.so.5 and every test an execution error.
        script.append("ldconfig 2>/dev/null || true\n");
        script.append("# Run setup.sh to configure CUBRID if available (non-interactive)\n");
        script.append("if [ -f \"$CUBRID_ROOT/share/scripts/setup.sh\" ]; then\n");
        script.append("    echo \"Running setup.sh...\"\n");
        script.append("    cd \"$CUBRID_ROOT\"\n");
        script.append("    yes | sh share/scripts/setup.sh \"$CUBRID_ROOT\" || true\n");
        script.append("    cd -\n");
        script.append("elif [ -f \"$CUBRID_ROOT/setup.sh\" ]; then\n");
        script.append("    echo \"Running setup.sh...\"\n");
        script.append("    cd \"$CUBRID_ROOT\"\n");
        script.append("    yes | sh setup.sh \"$CUBRID_ROOT\" || true\n");
        script.append("    cd -\n");
        script.append("fi\n\n");

        script.append("# Set up CUBRID environment\n");
        script.append("if [ -f /root/.cubrid.sh ]; then\n");
        script.append("  . /root/.cubrid.sh\n");
        script.append("fi\n");
        script.append("export CUBRID=\"$CUBRID_ROOT\"\n");
        script.append("export PATH=\"$CUBRID/bin:").append(initPath).append(":").append(ctpHome).append("/bin:").append(ctpHome).append("/common/script:$PATH\"\n");
        script.append("export LD_LIBRARY_PATH=\"$CUBRID/lib:$CUBRID/cci/lib:$CUBRID/lib64:").append(ctpHome).append("/common/lib:$LD_LIBRARY_PATH\"\n");
        script.append("export CUBRID_LANG=\"en_US\"\n");
        script.append("export CUBRID_CHARSET=\"en_US\"\n");
        script.append("export CTP_HOME=\"").append(ctpHome).append("\"\n");
        script.append("export init_path=\"").append(initPath).append("\"\n");
        script.append("export WORKSPACE=\"/workspace\"\n\n");

        String safeTestName = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
        script.append("SAFE_TEST_NAME=\"").append(safeTestName).append("\"\n");
        script.append("RUNTIME_ROOT=\"/workspace/runtime\"\n");
        script.append("mkdir -p \"$RUNTIME_ROOT\"\n");
        script.append("TEST_RUNTIME_DIR=\"$RUNTIME_ROOT/${SAFE_TEST_NAME}_$(date +%s%N)\"\n");
        script.append("mkdir -p \"$TEST_RUNTIME_DIR/databases\"\n");
        script.append("if [ -d \"$CUBRID/databases\" ]; then\n");
        script.append("  if command -v rsync >/dev/null 2>&1; then\n");
        script.append("    rsync -a --exclude 'databases.txt' \"$CUBRID/databases\"/ \"$TEST_RUNTIME_DIR/databases\"/\n");
        script.append("  else\n");
        script.append("    (cd \"$CUBRID/databases\" && tar cpf - --exclude=databases.txt .) | (cd \"$TEST_RUNTIME_DIR/databases\" && tar xpf -)\n");
        script.append("  fi\n");
        script.append("fi\n");
        script.append(": > \"$TEST_RUNTIME_DIR/databases/databases.txt\"\n");
        script.append("export CUBRID_DATABASES=\"$TEST_RUNTIME_DIR/databases\"\n");
        script.append("ORIGINAL_TESTCASE_DIR=\"$TESTCASE_DIR\"\n");
        script.append("ORIGINAL_DB_DIR=\"$CUBRID/databases\"\n");
        script.append("MOUNT_MODE=\"\"\n");
        script.append("DB_BIND_ACTIVE=0\n");
        script.append("OVERLAY_ERROR_LOG=/tmp/overlay_setup.err\n");
        script.append("DB_BIND_ERROR_LOG=/tmp/db_bind.err\n");
        script.append(": > \"$OVERLAY_ERROR_LOG\"\n");
        script.append(": > \"$DB_BIND_ERROR_LOG\"\n");
        script.append("cleanup_runtime() {\n");
        script.append("  set +e\n");
        script.append("  if [ \"$MOUNT_MODE\" = \"overlay\" ]; then\n");
        script.append("    cd / >/dev/null 2>&1 || true\n");
        script.append("    umount \"$ORIGINAL_TESTCASE_DIR\" >/dev/null 2>&1 || true\n");
        script.append("    umount \"$TEST_RUNTIME_DIR/merged\" >/dev/null 2>&1 || true\n");
        script.append("  elif [ \"$MOUNT_MODE\" = \"bind\" ]; then\n");
        script.append("    cd / >/dev/null 2>&1 || true\n");
        script.append("    umount \"$ORIGINAL_TESTCASE_DIR\" >/dev/null 2>&1 || true\n");
        script.append("  fi\n");
        script.append("  if [ \"$DB_BIND_ACTIVE\" = \"1\" ]; then\n");
        script.append("    cd / >/dev/null 2>&1 || true\n");
        script.append("    umount \"$ORIGINAL_DB_DIR\" >/dev/null 2>&1 || true\n");
        script.append("  fi\n");
        script.append("  if [ \"$KEEP_RUNTIME_DIR\" != \"1\" ] && [ -n \"$TEST_RUNTIME_DIR\" ] && [ -d \"$TEST_RUNTIME_DIR\" ]; then\n");
            script.append("    rm -rf \"$TEST_RUNTIME_DIR\"\n");
        script.append("  fi\n");
        script.append("}\n");
        script.append("trap cleanup_runtime EXIT\n\n");

        script.append("make_writable_testcase_dir() {\n");
        script.append("  mkdir -p \"$TEST_RUNTIME_DIR/upper\" \"$TEST_RUNTIME_DIR/work\" \"$TEST_RUNTIME_DIR/merged\"\n");
        script.append("  if mount -t overlay overlay -o lowerdir=\"$TESTCASE_DIR\",upperdir=\"$TEST_RUNTIME_DIR/upper\",workdir=\"$TEST_RUNTIME_DIR/work\" \"$TEST_RUNTIME_DIR/merged\" 2>>\"$OVERLAY_ERROR_LOG\"; then\n");
        script.append("    if mount --bind \"$TEST_RUNTIME_DIR/merged\" \"$ORIGINAL_TESTCASE_DIR\" 2>>\"$OVERLAY_ERROR_LOG\"; then\n");
        script.append("      MOUNT_MODE=\"overlay\"\n");
        script.append("      return 0\n");
        script.append("    else\n");
        script.append("      umount \"$TEST_RUNTIME_DIR/merged\" >/dev/null 2>&1 || true\n");
        script.append("    fi\n");
        script.append("  fi\n");
        script.append("  if [ -s \"$OVERLAY_ERROR_LOG\" ]; then\n");
        script.append("    echo \"WARNING: overlayfs unavailable\" >&2\n");
        script.append("    cat \"$OVERLAY_ERROR_LOG\" >&2 || true\n");
        script.append("  else\n");
        script.append("    echo \"WARNING: overlayfs unavailable, falling back to writable copy\" >&2\n");
        script.append("  fi\n");
        script.append("  FALLBACK_DIR=\"$TEST_RUNTIME_DIR/case_copy\"\n");
        script.append("  rm -rf \"$FALLBACK_DIR\"\n");
        script.append("  mkdir -p \"$FALLBACK_DIR\"\n");
        script.append("  if command -v rsync >/dev/null 2>&1; then\n");
        script.append("    rsync -a \"$TESTCASE_DIR\"/ \"$FALLBACK_DIR\"/\n");
        script.append("  else\n");
        script.append("    cp -a \"$TESTCASE_DIR\"/. \"$FALLBACK_DIR\"/\n");
        script.append("  fi\n");
        script.append("  if mount --bind \"$FALLBACK_DIR\" \"$ORIGINAL_TESTCASE_DIR\" 2>>\"$OVERLAY_ERROR_LOG\"; then\n");
        script.append("    MOUNT_MODE=\"bind\"\n");
        script.append("    return 0\n");
        script.append("  fi\n");
        script.append("  if [ -s \"$OVERLAY_ERROR_LOG\" ]; then\n");
        script.append("    echo \"WARNING: bind mount unavailable\" >&2\n");
        script.append("    cat \"$OVERLAY_ERROR_LOG\" >&2 || true\n");
        script.append("  else\n");
        script.append("    echo \"WARNING: bind mount unavailable; running directly from copied directory $FALLBACK_DIR\" >&2\n");
        script.append("  fi\n");
        script.append("  echo \"WARNING: running directly from copied directory $FALLBACK_DIR\" >&2\n");
        script.append("  export TESTCASE_DIR=\"$FALLBACK_DIR\"\n");
        script.append("}\n");
        script.append("make_writable_testcase_dir\n\n");

        script.append("bind_runtime_databases() {\n");
        script.append("  mkdir -p \"$ORIGINAL_DB_DIR\"\n");
        script.append("  if mount --bind \"$CUBRID_DATABASES\" \"$ORIGINAL_DB_DIR\" 2>>\"$DB_BIND_ERROR_LOG\"; then\n");
        script.append("    DB_BIND_ACTIVE=1\n");
        script.append("    return 0\n");
        script.append("  fi\n");
        script.append("  if [ -s \"$DB_BIND_ERROR_LOG\" ]; then\n");
        script.append("    echo \"WARNING: failed to bind runtime databases onto $ORIGINAL_DB_DIR\" >&2\n");
        script.append("    cat \"$DB_BIND_ERROR_LOG\" >&2 || true\n");
        script.append("  else\n");
        script.append("    echo \"WARNING: could not bind runtime databases; continuing with CUBRID_DATABASES only\" >&2\n");
        script.append("  fi\n");
        script.append("}\n");
        script.append("bind_runtime_databases\n\n");

        script.append("# Emit debug env snapshot for docker exec sessions\n");
        script.append("cat > /workspace/debug_env.sh <<'EOS'\n");
        script.append("export CUBRID=\"$CUBRID\"\n");
        script.append("export CUBRID_DATABASES=\"$CUBRID_DATABASES\"\n");
        script.append("export PATH=\"$CUBRID/bin:$PATH\"\n");
        script.append("export LD_LIBRARY_PATH=\"$CUBRID/lib:$CUBRID/cci/lib:$CUBRID/lib64:$LD_LIBRARY_PATH\"\n");
        script.append("export CTP_HOME=\"").append(ctpHome).append("\"\n");
        script.append("export init_path=\"").append(initPath).append("\"\n");
        script.append("export WORKSPACE=\"/workspace\"\n");
        script.append("EOS\n");
        script.append("chmod +x /workspace/debug_env.sh\n\n");

        script.append("# Ensure configuration backups exist for restoration\n");
        script.append("for conf_file in $CUBRID/conf/cubrid.conf \\\n");
        script.append("  $CUBRID/conf/cubrid_broker.conf \\\n");
        script.append("  $CUBRID/conf/cubrid_gateway.conf \\\n");
        script.append("  $CUBRID/conf/cubrid_ha.conf; do\n");
        script.append("  if [ -f \"$conf_file\" ] && [ ! -f \"$conf_file.org\" ]; then\n");
        script.append("    cp \"$conf_file\" \"$conf_file.org\"\n");
        script.append("  fi\n");
        script.append("done\n\n");

        script.append(DockerImageBuilder.ncurses5Snippet("$CUBRID", ""));
        script.append("# Verify installation\n");
        script.append("echo \"Verifying CUBRID installation...\"\n");
        script.append("if ! cubrid_rel; then\n");
        script.append("    echo \"ERROR: CUBRID verification failed\"\n");
        script.append("    exit 1\n");
        script.append("fi\n\n");

        script.append("mkdir -p \"$CUBRID_DATABASES\"\n");
        script.append("mkdir -p \"$CUBRID/log/server\"\n");
        script.append("rm -f \"$CUBRID/log/server/\"* || true\n");
        script.append(": > \"$CUBRID_DATABASES/databases.txt\"\n\n");

        if (expectedBuildVersion != null && !expectedBuildVersion.isEmpty()) {
            script.append("# Verify build commit hash\n");
            script.append("INSTALLED_VER=$(cubrid_rel 2>/dev/null | sed -n 's/.*-\\([a-z0-9]\\{7\\}\\))/\\1/p' | head -1)\n");
            script.append("if [[ \"$INSTALLED_VER\" == *\"0000000\"* ]]; then\n");
            script.append("    echo \"Actual build commit hash: ").append(expectedBuildVersion).append(" (this build reports none: deterministic_build_version is set on the Builder).\"\n");
            script.append("elif [[ \"$INSTALLED_VER\" != *\"").append(expectedBuildVersion).append("\"* ]]; then\n");
            script.append("    echo \"WARNING: Expected build commit hash ").append(expectedBuildVersion);
            script.append(" not found in CUBRID build version (cubrid_rel)\"\n");
            script.append("fi\n\n");
        }

        appendRunAndCopyResult(script, testScript, customShellScript, customAttachments);
        return script.toString();
    }

    public static String createDockerOptimizedScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir, String ctpHome, String customShellScript) {
        return createDockerOptimizedScript(testScript, testName, expectedBuildVersion, relativeTestDir, ctpHome, TESTCASE_MOUNT, customShellScript);
    }

    public static String createDockerOptimizedScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir,
                                                     String ctpHome, String customShellScript, List<CustomAttachment> customAttachments,
                                                     boolean customOnlyMode, String requestId) {
        return createDockerOptimizedScript(testScript, testName, expectedBuildVersion, relativeTestDir, ctpHome, TESTCASE_MOUNT,
            customShellScript, customAttachments, customOnlyMode, requestId);
    }

    public static String createDockerOptimizedScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir,
                                                     String ctpHome, String testcaseMountPoint, String customShellScript) {
        return createDockerOptimizedScript(testScript, testName, expectedBuildVersion, relativeTestDir, ctpHome, testcaseMountPoint,
            customShellScript, null, false, null);
    }

    public static String createDockerOptimizedScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir,
                                                     String ctpHome, String testcaseMountPoint, String customShellScript,
                                                     List<CustomAttachment> customAttachments, boolean customOnlyMode, String requestId) {
        return createDockerOptimizedScript(testScript, testName, expectedBuildVersion, relativeTestDir, ctpHome, testcaseMountPoint,
            customShellScript, customAttachments, customOnlyMode, requestId, false);
    }

    /**
     * sharedCheckout: the testcase tree is a read-only mount shared by every request. The run's
     * overlay then covers the whole tree instead of the case directory, and the workspace is
     * chowned after the runtime directory is gone, without entering the testcase mount: a
     * chown -R through the overlay copied every file of the case directory up, with an fsync each
     * (1.4 GB and 30 s a run for ad-hoc scripts, whose case directory is all of shell/).
     */
    public static String createDockerOptimizedScript(String testScript, String testName, String expectedBuildVersion, String relativeTestDir,
                                                     String ctpHome, String testcaseMountPoint, String customShellScript,
                                                     List<CustomAttachment> customAttachments, boolean customOnlyMode, String requestId,
                                                     boolean sharedCheckout) {
        StringBuilder script = optimizedSetup(testName, expectedBuildVersion, relativeTestDir, ctpHome, testcaseMountPoint,
            customOnlyMode, requestId, sharedCheckout);
        appendRunAndCopyResult(script, testScript, customShellScript, customAttachments);
        return script.toString();
    }

    /**
     * The first part of an optimized Docker script: the testcase directory, the preinstalled CUBRID, a
     * private databases directory and a writable overlay of the testcase tree. The case itself is not run.
     * The regression executor uses it too.
     */
    static StringBuilder optimizedSetup(String testName, String expectedBuildVersion, String relativeTestDir,
                                        String ctpHome, String testcaseMountPoint, boolean customOnlyMode, String requestId,
                                        boolean sharedCheckout) {
        String normalizedRelativeDir = normalizeRelativeDir(relativeTestDir);
        String initPath = ctpHome + "/shell/init_path";
        String testcaseRoot = (testcaseMountPoint == null || testcaseMountPoint.trim().isEmpty())
            ? TESTCASE_MOUNT
            : testcaseMountPoint.trim();

        StringBuilder script = new StringBuilder();
        script.append("#!/bin/bash\n");
        script.append("set -e\n");

        if (customOnlyMode) {
            String safeTestName = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
            String safeReqId = requestId == null ? "unknown" : requestId.replaceAll("[^a-zA-Z0-9_.-]", "_");
            script.append("# Custom-only script mode (no shell testcase path). Use a dedicated working directory under /workspace.\n");
            script.append("SAFE_TEST_NAME=\"").append(safeTestName).append("\"\n");
            script.append("SAFE_REQUEST_ID=\"").append(safeReqId).append("\"\n");
            script.append("export TESTCASE_DIR=\"/workspace/custom_test_execution/${SAFE_REQUEST_ID}/${SAFE_TEST_NAME}\"\n");
            script.append("mkdir -p \"$TESTCASE_DIR\"\n\n");
        } else {
            script.append("# Resolve test directory inside the mounted shell testcase tree\n");
            script.append("export TESTCASE_ROOT=\"").append(testcaseRoot).append("\"\n");
            script.append("if [ ! -d \"$TESTCASE_ROOT\" ]; then\n");
            script.append("  echo \"ERROR: Shell testcase mount '$TESTCASE_ROOT' is unavailable\" >&2\n");
            script.append("  exit 2\n");
            script.append("fi\n");
            script.append("export TESTCASE_DIR=\"$TESTCASE_ROOT");
            if (!normalizedRelativeDir.isEmpty()) {
                script.append("/").append(normalizedRelativeDir);
            }
            script.append("\"\n");
            script.append("if [ ! -d \"$TESTCASE_DIR\" ]; then\n");
            script.append("  echo \"ERROR: Test directory '$TESTCASE_DIR' not found\" >&2\n");
            script.append("  exit 2\n");
            script.append("fi\n\n");
        }

        script.append("# CUBRID is pre-installed in /opt/cubrid\n");
        appendPreinstalledCubridEnv(script, initPath, ctpHome);

        String safeTestNameOpt = testName.replaceAll("[^a-zA-Z0-9_.-]", "_");
        script.append("SAFE_TEST_NAME=\"").append(safeTestNameOpt).append("\"\n");
        script.append("RUNTIME_ROOT=\"/workspace/runtime\"\n");
        script.append("mkdir -p \"$RUNTIME_ROOT\"\n");
        script.append("TEST_RUNTIME_DIR=\"$RUNTIME_ROOT/${SAFE_TEST_NAME}_$(date +%s%N)\"\n");
        script.append("mkdir -p \"$TEST_RUNTIME_DIR/databases\"\n");
        script.append("if [ -d \"$CUBRID/databases\" ]; then\n");
        script.append("  if command -v rsync >/dev/null 2>&1; then\n");
        script.append("    rsync -a --exclude 'databases.txt' \"$CUBRID/databases\"/ \"$TEST_RUNTIME_DIR/databases\"/\n");
        script.append("  else\n");
        script.append("    (cd \"$CUBRID/databases\" && tar cpf - --exclude=databases.txt .) | (cd \"$TEST_RUNTIME_DIR/databases\" && tar xpf -)\n");
        script.append("  fi\n");
        script.append("fi\n");
        script.append(": > \"$TEST_RUNTIME_DIR/databases/databases.txt\"\n");
        script.append("export CUBRID_DATABASES=\"$TEST_RUNTIME_DIR/databases\"\n");
        script.append("ORIGINAL_TESTCASE_DIR=\"$TESTCASE_DIR\"\n");
        // What the run's overlay covers: the whole (read-only, shared) tree, or the case directory
        script.append("WRITABLE_DIR=\"").append(sharedCheckout && !customOnlyMode ? "$TESTCASE_ROOT" : "$TESTCASE_DIR").append("\"\n");
        script.append("CHOWN_AFTER_CLEANUP=").append(sharedCheckout ? "1" : "0").append("\n");
        script.append("ORIGINAL_DB_DIR=\"$CUBRID/databases\"\n");
        script.append("MOUNT_MODE=\"\"\n");
        script.append("DB_BIND_ACTIVE=0\n");
        script.append("OVERLAY_ERROR_LOG=/tmp/overlay_setup.err\n");
        script.append("DB_BIND_ERROR_LOG=/tmp/db_bind.err\n");
        script.append(": > \"$OVERLAY_ERROR_LOG\"\n");
        script.append(": > \"$DB_BIND_ERROR_LOG\"\n");
        script.append("cleanup_runtime() {\n");
        script.append("  set +e\n");
        script.append("  if [ \"$MOUNT_MODE\" = \"overlay\" ]; then\n");
        script.append("    cd / >/dev/null 2>&1 || true\n");
        script.append("    umount \"$WRITABLE_DIR\" >/dev/null 2>&1 || true\n");
        script.append("    umount \"$TEST_RUNTIME_DIR/merged\" >/dev/null 2>&1 || true\n");
        script.append("  elif [ \"$MOUNT_MODE\" = \"bind\" ]; then\n");
        script.append("    cd / >/dev/null 2>&1 || true\n");
        script.append("    umount \"$WRITABLE_DIR\" >/dev/null 2>&1 || true\n");
        script.append("  fi\n");
        script.append("  if [ \"$DB_BIND_ACTIVE\" = \"1\" ]; then\n");
        script.append("    cd / >/dev/null 2>&1 || true\n");
        script.append("    umount \"$ORIGINAL_DB_DIR\" >/dev/null 2>&1 || true\n");
        script.append("  fi\n");
        script.append("  if [ \"$KEEP_RUNTIME_DIR\" != \"1\" ] && [ -n \"$TEST_RUNTIME_DIR\" ] && [ -d \"$TEST_RUNTIME_DIR\" ]; then\n");
        script.append("    rm -rf \"$TEST_RUNTIME_DIR\"\n");
        script.append("  fi\n");
        script.append("  # What is left in the workspace is the host user's to clean up; the testcase mount is not ours to touch\n");
        script.append("  if [ \"$CHOWN_AFTER_CLEANUP\" = \"1\" ] && [ -n \"$HOST_UID\" ] && [ -n \"$HOST_GID\" ]; then\n");
        script.append("    find /workspace -path ").append(TESTCASE_MOUNT).append(" -prune -o \\( ! -user \"$HOST_UID\" -o ! -group \"$HOST_GID\" \\) -exec chown -h \"$HOST_UID:$HOST_GID\" {} + 2>/dev/null || true\n");
        script.append("  fi\n");
        script.append("}\n");
        script.append("trap cleanup_runtime EXIT\n\n");

        script.append("make_writable_testcase_dir() {\n");
        script.append("  mkdir -p \"$TEST_RUNTIME_DIR/upper\" \"$TEST_RUNTIME_DIR/work\" \"$TEST_RUNTIME_DIR/merged\"\n");
        // shell_overlay_volatile (tester.conf, off by default): the run's scratch layer is mounted
        // with overlayfs "volatile", so fsync on files a case writes there returns at once while the
        // files stay on the real disk with its real free space. Falls back to a normal mount.
        script.append("  if { [ \"$BT_OVERLAY_VOLATILE\" = \"1\" ] && mount -t overlay overlay -o volatile,lowerdir=\"$WRITABLE_DIR\",upperdir=\"$TEST_RUNTIME_DIR/upper\",workdir=\"$TEST_RUNTIME_DIR/work\" \"$TEST_RUNTIME_DIR/merged\" 2>/dev/null && echo \"overlay: volatile (fsync skipped on the run's scratch layer)\"; } || mount -t overlay overlay -o lowerdir=\"$WRITABLE_DIR\",upperdir=\"$TEST_RUNTIME_DIR/upper\",workdir=\"$TEST_RUNTIME_DIR/work\" \"$TEST_RUNTIME_DIR/merged\" 2>>\"$OVERLAY_ERROR_LOG\"; then\n");
        script.append("    if mount --bind \"$TEST_RUNTIME_DIR/merged\" \"$WRITABLE_DIR\" 2>>\"$OVERLAY_ERROR_LOG\"; then\n");
        script.append("      MOUNT_MODE=\"overlay\"\n");
        script.append("      return 0\n");
        script.append("    else\n");
        script.append("      umount \"$TEST_RUNTIME_DIR/merged\" >/dev/null 2>&1 || true\n");
        script.append("    fi\n");
        script.append("  fi\n");
        script.append("  if [ -s \"$OVERLAY_ERROR_LOG\" ]; then\n");
        script.append("    echo \"WARNING: overlayfs unavailable\" >&2\n");
        script.append("    cat \"$OVERLAY_ERROR_LOG\" >&2 || true\n");
        script.append("  else\n");
        script.append("    echo \"WARNING: overlayfs unavailable, falling back to writable copy\" >&2\n");
        script.append("  fi\n");
        script.append("  FALLBACK_DIR=\"$TEST_RUNTIME_DIR/case_copy\"\n");
        script.append("  rm -rf \"$FALLBACK_DIR\"\n");
        script.append("  mkdir -p \"$FALLBACK_DIR\"\n");
        script.append("  if command -v rsync >/dev/null 2>&1; then\n");
        script.append("    rsync -a \"$WRITABLE_DIR\"/ \"$FALLBACK_DIR\"/\n");
        script.append("  else\n");
        script.append("    cp -a \"$WRITABLE_DIR\"/. \"$FALLBACK_DIR\"/\n");
        script.append("  fi\n");
        script.append("  if mount --bind \"$FALLBACK_DIR\" \"$WRITABLE_DIR\" 2>>\"$OVERLAY_ERROR_LOG\"; then\n");
        script.append("    MOUNT_MODE=\"bind\"\n");
        script.append("    return 0\n");
        script.append("  fi\n");
        script.append("  if [ -s \"$OVERLAY_ERROR_LOG\" ]; then\n");
        script.append("    echo \"WARNING: bind mount unavailable\" >&2\n");
        script.append("    cat \"$OVERLAY_ERROR_LOG\" >&2 || true\n");
        script.append("  else\n");
        script.append("    echo \"WARNING: bind mount unavailable; running directly from copied directory $FALLBACK_DIR\" >&2\n");
        script.append("  fi\n");
        script.append("  echo \"WARNING: running directly from copied directory $FALLBACK_DIR\" >&2\n");
        if (sharedCheckout && !customOnlyMode) {
            // A copy of the entire tree must still expose the original in-container paths.
            script.append("  echo 'ERROR: cannot mount private testcase tree' >&2\n  exit 2\n");
        } else {
            script.append("  export TESTCASE_DIR=\"$FALLBACK_DIR\"\n");
        }
        script.append("}\n");
        script.append("make_writable_testcase_dir\n\n");

        script.append("bind_runtime_databases() {\n");
        script.append("  mkdir -p \"$ORIGINAL_DB_DIR\"\n");
        script.append("  if mount --bind \"$CUBRID_DATABASES\" \"$ORIGINAL_DB_DIR\" 2>>\"$DB_BIND_ERROR_LOG\"; then\n");
        script.append("    DB_BIND_ACTIVE=1\n");
        script.append("    return 0\n");
        script.append("  fi\n");
        script.append("  if [ -s \"$DB_BIND_ERROR_LOG\" ]; then\n");
        script.append("    echo \"WARNING: failed to bind runtime databases onto $ORIGINAL_DB_DIR\" >&2\n");
        script.append("    cat \"$DB_BIND_ERROR_LOG\" >&2 || true\n");
        script.append("  else\n");
        script.append("    echo \"WARNING: could not bind runtime databases; continuing with CUBRID_DATABASES only\" >&2\n");
        script.append("  fi\n");
        script.append("}\n");
        script.append("bind_runtime_databases\n\n");

        script.append("# Ensure configuration backups exist for restoration\n");
        script.append("for conf_file in $CUBRID/conf/cubrid.conf \\\n");
        script.append("  $CUBRID/conf/cubrid_broker.conf \\\n");
        script.append("  $CUBRID/conf/cubrid_gateway.conf \\\n");
        script.append("  $CUBRID/conf/cubrid_ha.conf; do\n");
        script.append("  if [ -f \"$conf_file\" ] && [ ! -f \"$conf_file.org\" ]; then\n");
        script.append("    cp \"$conf_file\" \"$conf_file.org\"\n");
        script.append("  fi\n");
        script.append("done\n\n");

        script.append("# Verify CUBRID installation\n");
        script.append("echo \"Verifying CUBRID installation...\"\n");
        script.append("if ! cubrid_rel; then\n");
        script.append("    echo \"ERROR: CUBRID verification failed\"\n");
        script.append("    exit 1\n");
        script.append("fi\n\n");

        if (expectedBuildVersion != null && !expectedBuildVersion.isEmpty()) {
            script.append("# Verify expected build version\n");
            script.append("INSTALLED_VER=$(cubrid_rel 2>/dev/null | sed -n 's/.*-\\([a-z0-9]\\{7\\}\\))/\\1/p' | head -1)\n");
            script.append("if [[ \"$INSTALLED_VER\" == *\"0000000\"* ]]; then\n");
            script.append("    echo \"Actual build commit hash: ").append(expectedBuildVersion).append(" (this build reports none: deterministic_build_version is set on the Builder).\"\n");
            script.append("elif [[ \"$INSTALLED_VER\" != *\"").append(expectedBuildVersion).append("\"* ]]; then\n");
            script.append("    echo \"WARNING: Expected build commit hash ").append(expectedBuildVersion);
            script.append(" not found in CUBRID build version (cubrid_rel)\"\n");
            script.append("fi\n\n");
        }

        script.append("# Clean any previous database state but keep reference samples\n");
        script.append("if [ -d \"$CUBRID_DATABASES\" ]; then\n");
        script.append("  find \"$CUBRID_DATABASES\" -mindepth 1 ! -name 'databases.txt.sample' -exec rm -rf {} +\n");
        script.append("fi\n");
        script.append("mkdir -p \"$CUBRID_DATABASES\"\n");
        script.append(": > \"$CUBRID_DATABASES/databases.txt\"\n");
        script.append("if [ ! -f \"$CUBRID_DATABASES/databases.txt.sample\" ] && [ -f \"$CUBRID/databases/databases.txt.sample\" ]; then\n");
        script.append("  cp \"$CUBRID/databases/databases.txt.sample\" \"$CUBRID_DATABASES/databases.txt.sample\"\n");
        script.append("fi\n\n");
        return script;
    }

    private static void appendRunAndCopyResult(StringBuilder script, String testScript, String customShellScript,
                                               List<CustomAttachment> customAttachments) {
        script.append("# Run test\n");
        script.append("# The testcase checkout is the host user's, and git refuses a repository owned by another\n");
        script.append("# user (root here): cases read their checkout's branch with git rev-parse\n");
        script.append("git config --global --add safe.directory '*' >/dev/null 2>&1 || true\n");
        script.append("cd \"$TESTCASE_DIR\"\n");

        appendCustomAttachments(script, "$TESTCASE_DIR", customAttachments);

        if (customShellScript != null && !customShellScript.isEmpty()) {
            // Custom script mode: Replace the test file with custom script contents
            script.append("# Replacing test file with custom script contents\n");
            script.append("cat > \"").append(testScript).append("\" << 'CUSTOM_SCRIPT_EOF'\n");
            script.append(customShellScript);
            if (!customShellScript.endsWith("\n")) {
                script.append("\n");
            }
            script.append("CUSTOM_SCRIPT_EOF\n");
            script.append("chmod +x \"").append(testScript).append("\"\n\n");
        }

        String resultBase = testScript.endsWith(".sh") ?
            testScript.substring(0, testScript.length() - 3) :
            (testScript.contains(".") ? testScript.substring(0, testScript.lastIndexOf('.')) : testScript);
        // A <case>.result committed to the testcase repo (or left by an earlier attempt) must never
        // be read back as this run's verdict. CTP truncates it at "init test"; remove it up front so
        // a case that stops before that (or a broken build) leaves no result at all.
        script.append("rm -f \"").append(resultBase).append(".result\" \"/workspace/").append(resultBase).append(".result\"\n\n");

        // Execute test script normally (whether original or custom)
        script.append("set +e\n");
        VmScriptFactory.appendResultFileBeforeInit(script, "");
        script.append("set -x\n\n");
        script.append("sh ").append(testScript).append("\n");
        script.append("TEST_EXIT=$?\n");
        script.append("rm -f ").append(VmScriptFactory.RESULT_FILE_BEFORE_INIT).append("\n");
        appendFinalCheck(script, testScript);
        script.append("set -e\n\n");

        script.append("# Copy result file if generated (persist across overlay/fallback)\n");
        script.append("RESULT_SRC=\"").append(resultBase).append(".result\"\n");
        script.append("if [ -f \"$RESULT_SRC\" ]; then\n");
        script.append("  if [ -n \"$ORIGINAL_TESTCASE_DIR\" ] && [ -d \"$ORIGINAL_TESTCASE_DIR\" ] && [ \"$TESTCASE_DIR\" != \"$ORIGINAL_TESTCASE_DIR\" ]; then\n");
        script.append("    cp \"$RESULT_SRC\" \"$ORIGINAL_TESTCASE_DIR/\" 2>/dev/null || true\n");
        script.append("  fi\n");
        script.append("  cp \"$RESULT_SRC\" /workspace/ 2>/dev/null || true\n");
        script.append("fi\n\n");
        
        // Fix ownership of workspace files to allow host cleanup without sudo
        script.append("# Fix ownership of workspace files for host cleanup\n");
        script.append("if [ \"$CHOWN_AFTER_CLEANUP\" != \"1\" ] && [ -n \"$HOST_UID\" ] && [ -n \"$HOST_GID\" ]; then\n");
        script.append("  chown -R \"$HOST_UID:$HOST_GID\" /workspace 2>/dev/null || true\n");
        script.append("fi\n\n");
        
        script.append("exit $TEST_EXIT\n");
    }

    /**
     * CTP's check after every case (Test.doFinalCheck), run by CTP's own do_check_more_errors: a core file, or a
     * "FATAL ERROR" in $CUBRID/log that the case did not announce with SKIP_CHECK_FATAL_ERROR, adds a NOK to the
     * case's .result. The VM executor already does this. cp and tar are stubbed because they only make a backup
     * of $CUBRID (over 1 GB), which would go away with the container; the lines that matter go to the log.
     */
    static void appendFinalCheck(StringBuilder script, String testScript) {
        script.append("(\n");
        script.append("  { set +x; } 2>/dev/null\n");
        script.append("  case \"$TESTCASE_DIR\" in */cases) ;; *) echo \"[final check] skipped: $TESTCASE_DIR is not a cases directory\"; exit 0 ;; esac\n");
        script.append("  cd\n");
        script.append("  source /dev/stdin <<EOF\n");
        script.append("`grep -E \"SKIP_CHECK_FATAL_ERROR\" \"$TESTCASE_DIR/").append(testScript).append("\"`\n");
        script.append("EOF\n");
        script.append("  export TEST_SSH_HOST=`hostname -i` TEST_SSH_PORT=22 TEST_SSH_USER=root\n");
        script.append("  source $init_path/shell_utils.sh || { echo '[final check] CTP shell_utils.sh not found'; exit 0; }\n");
        script.append("  cp() { :; }\n");
        script.append("  tar() { :; }\n");
        script.append("  found=$(do_check_more_errors \"$TESTCASE_DIR\" 2>/dev/null | grep ': NOK ')\n");
        script.append("  if [ -n \"$found\" ]; then\n");
        script.append("    echo \"[final check] $found\"\n");
        script.append("    grep -r -n 'FATAL ERROR' $CUBRID/log | head -20\n");
        script.append("  fi\n");
        script.append(")\n");
    }

    private static void appendCustomAttachments(StringBuilder script, String baseDirExpr, List<CustomAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return;
        }
        script.append("# Materialize custom attachments\n");
        script.append("decode_b64_to_file() {\n");
        script.append("  local b64=\"$1\"\n");
        script.append("  local dest=\"$2\"\n");
        script.append("  if command -v base64 >/dev/null 2>&1; then\n");
        script.append("    (printf '%s' \"$b64\" | base64 -d > \"$dest\" 2>/dev/null) || (printf '%s' \"$b64\" | base64 --decode > \"$dest\")\n");
        script.append("    return $?\n");
        script.append("  fi\n");
        script.append("  if command -v python3 >/dev/null 2>&1; then\n");
        script.append("    printf '%s' \"$b64\" | python3 - \"$dest\" <<'PY'\n");
        script.append("import sys, base64\n");
        script.append("dest = sys.argv[1]\n");
        script.append("data = sys.stdin.buffer.read()\n");
        script.append("open(dest, 'wb').write(base64.b64decode(data))\n");
        script.append("PY\n");
        script.append("    return $?\n");
        script.append("  fi\n");
        script.append("  if command -v python >/dev/null 2>&1; then\n");
        script.append("    printf '%s' \"$b64\" | python - \"$dest\" <<'PY'\n");
        script.append("import sys, base64\n");
        script.append("dest = sys.argv[1]\n");
        script.append("data = sys.stdin.buffer.read()\n");
        script.append("open(dest, 'wb').write(base64.b64decode(data))\n");
        script.append("PY\n");
        script.append("    return $?\n");
        script.append("  fi\n");
        script.append("  echo \"ERROR: No base64 decoder available\" >&2\n");
        script.append("  return 2\n");
        script.append("}\n");
        script.append("write_attachment() {\n");
        script.append("  local rel=\"$1\"\n");
        script.append("  local b64=\"$2\"\n");
        script.append("  case \"$rel\" in\n");
        script.append("    ''|/*|*\\\\*|*..*|*[$'\\n\\r\\t ']* )\n");
        script.append("      echo \"ERROR: Invalid attachment targetPath: $rel\" >&2\n");
        script.append("      return 2\n");
        script.append("      ;;\n");
        script.append("  esac\n");
        script.append("  local base=\"").append(baseDirExpr).append("\"\n");
        script.append("  local dest=\"$base/$rel\"\n");
        script.append("  mkdir -p \"$(dirname \"$dest\")\"\n");
        script.append("  decode_b64_to_file \"$b64\" \"$dest\"\n");
        script.append("}\n");
        for (CustomAttachment a : attachments) {
            if (a == null || !a.isValid()) {
                continue;
            }
            String rel = a.getTargetPath() == null ? "" : a.getTargetPath().trim().replace('\\', '/');
            String b64 = a.getContentBase64() == null ? "" : a.getContentBase64().trim();
            if (rel.isEmpty() || b64.isEmpty()) {
                continue;
            }
            // Paths are validated on the server; additionally we reject whitespace/.. at runtime in write_attachment.
            script.append("write_attachment '").append(rel).append("' '").append(b64).append("'\n");
        }
        script.append("\n");
    }

    private static void appendPreinstalledCubridEnv(StringBuilder script, String initPath, String ctpHome) {
        script.append("CUBRID_INSTALL_ROOT=\"/opt/cubrid\"\n");
        script.append("CUBRID_HOME=\"$HOME/CUBRID\"\n");
        // Make sure /root/CUBRID is a real directory so the bind mount succeeds
        script.append("if [ -L \"$CUBRID_HOME\" ]; then rm -f \"$CUBRID_HOME\"; fi\n");
        script.append("mkdir -p \"$CUBRID_HOME\"\n");
        script.append("# Prefer bind-mount to preserve /root/CUBRID as a real path (not a symlink)\n");
        script.append("if grep -qs \" $CUBRID_HOME \" /proc/mounts; then\n");
        script.append("  BIND_OK=1\n");
        script.append("else\n");
        script.append("  if mount --bind \"$CUBRID_INSTALL_ROOT\" \"$CUBRID_HOME\" 2>/dev/null; then\n");
        script.append("    BIND_OK=1\n");
        script.append("  else\n");
        script.append("    echo \"WARNING: bind /opt/cubrid -> /root/CUBRID failed; using symlink fallback\" >&2\n");
        script.append("    rmdir \"$CUBRID_HOME\" 2>/dev/null || true\n");
        script.append("    ln -s \"$CUBRID_INSTALL_ROOT\" \"$CUBRID_HOME\" 2>/dev/null || true\n");
        script.append("    BIND_OK=0\n");
        script.append("  fi\n");
        script.append("fi\n");
        script.append("export CUBRID=\"$CUBRID_HOME\"\n");
        script.append("export SHELL=/bin/bash\n");
        script.append("export PATH=\"$CUBRID/bin:").append(initPath).append(":").append(ctpHome).append("/bin:").append(ctpHome).append("/common/script:$PATH\"\n");
        script.append("export LD_LIBRARY_PATH=\"$CUBRID/lib:$CUBRID/cci/lib:$CUBRID/lib64:").append(ctpHome).append("/common/lib:$LD_LIBRARY_PATH\"\n");
        script.append("export CUBRID_LANG=en_US\n");
        script.append("export CUBRID_CHARSET=en_US\n");
        script.append("export CTP_HOME=\"").append(ctpHome).append("\"\n");
        script.append("export init_path=\"").append(initPath).append("\"\n");
        script.append("export WORKSPACE=\"/workspace\"\n\n");

    }
}
