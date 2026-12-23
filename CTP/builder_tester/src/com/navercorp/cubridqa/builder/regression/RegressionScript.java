package com.navercorp.cubridqa.builder.regression;

import java.util.Map;

/**
 * The part of a regression case's container script that runs the case the way CTP runs it
 * (shell/main/Test.java: runTestCase_linux, doFinalCheck). It follows the optimized executor's
 * set-up (EnvScriptFactory.optimizedSetup), which leaves the shell in the case's directory tree
 * with $TESTCASE_DIR, $CUBRID and $init_path set.
 *
 * <p>The case's console goes to the container's output between a start and an end marker with a
 * random token, so nothing the case prints can fake them. Everything else the tester needs is a
 * file in {@link #OUT}, which is in the tester's work directory: the case's .result after CTP's
 * after-case check, the output of that check, the container's own memory and process counters,
 * the case's pid (for a timeout) and its environment (for the commands of a timeout).
 */
public final class RegressionScript {
    /** The directory of the files below, inside the container; on the host it is work dir/regression. */
    public static final String OUT = "/workspace/regression";
    public static final String RESULT_FILE = "result";
    public static final String FINAL_CHECK_FILE = "final_check.txt";
    public static final String FINAL_CHECK_EXIT_FILE = "final_check.exit";
    public static final String COUNTERS_FILE = "counters.txt";
    public static final String CASE_PID_FILE = "case.pid";
    public static final String ENV_FILE = "env.sh";

    private RegressionScript() {}

    /**
     * The run part of the script.
     *
     * @param testScript the case's script in its directory (bug_1.sh)
     * @param token      the run's marker token (letters and digits)
     * @param caseEnv    what CTP's configuration sets for every case
     * @param sshHost    TEST_SSH_HOST of CTP's after-case check: the tester host QAHome logs in to
     * @param sshPort    TEST_SSH_PORT
     * @param sshUser    the account there (USER of the check)
     */
    public static String body(String testScript, String token, Map<String, String> caseEnv,
                              String sshHost, int sshPort, String sshUser) {
        requireSafe("testScript", testScript, "[A-Za-z0-9_.+-]+");
        requireSafe("token", token, "[A-Za-z0-9]{8,64}");
        String result = (testScript.endsWith(".sh") ? testScript.substring(0, testScript.length() - 3) : testScript) + ".result";
        StringBuilder s = new StringBuilder();
        s.append("# ---- regression case (docs/QAHOME_REGRESSION.md): run as CTP runs it\n");
        s.append("set +e\n");
        s.append("{ set +x; } 2>/dev/null\n");
        s.append("QDR_OUT=").append(OUT).append("\n");
        s.append("mkdir -p \"$QDR_OUT\"\n");
        if (caseEnv != null) {
            for (Map.Entry<String, String> e : new java.util.TreeMap<>(caseEnv).entrySet()) {
                requireSafe("caseEnv name", e.getKey(), "[A-Z][A-Z0-9_]{0,63}");
                s.append("export ").append(e.getKey()).append('=').append(quote(e.getValue())).append('\n');
            }
        }
        // CTP: ulimit -c unlimited; Docker's hard limit (--ulimit core) may stop that, then up to it
        s.append("ulimit -c unlimited 2>/dev/null || ulimit -S -c \"$(ulimit -H -c)\" 2>/dev/null\n");
        s.append("if [ \"$JAVA_HOME_64BITS\" ]; then\n");
        s.append("        export JAVA_HOME=$JAVA_HOME_64BITS\n");
        s.append("fi\n");
        s.append("export TEST_BIG_SPACE=$(echo $TEST_BIG_SPACE)\n");
        s.append("if [ \"$TEST_BIG_SPACE\" != '' ]; then mkdir -p $TEST_BIG_SPACE; rm -rf $TEST_BIG_SPACE/*; fi\n");
        // The checkout is the host user's: cases read their branch with git rev-parse
        s.append("git config --global --add safe.directory '*' >/dev/null 2>&1 || true\n");
        s.append("cd \"$TESTCASE_DIR\" || { echo \"regression: cannot enter $TESTCASE_DIR\"; exit 3; }\n");
        // A committed or left-over .result must never count; CTP empties it before the case
        s.append("rm -f '").append(result).append("' '/workspace/").append(result).append("'\n");
        s.append("echo > '").append(result).append("'\n");
        s.append("export -p > \"$QDR_OUT/").append(ENV_FILE).append("\"\n");
        s.append("printf '@@QDR-START %s@@\\n' '").append(token).append("'\n");
        // In the foreground, as CTP runs it (a background job would ignore SIGINT); exec keeps the pid
        s.append("sh -c 'echo $$ > \"$1\"; shift; exec sh \"$@\" 2>&1' regression-case \"$QDR_OUT/")
            .append(CASE_PID_FILE).append("\" '").append(testScript).append("'\n");
        s.append("QDR_EXIT=$?\n");
        s.append("printf '\\n@@QDR-END %s %s@@\\n' '").append(token).append("' \"$QDR_EXIT\"\n");

        // CTP's doFinalCheck: do_check_more_errors in the case's environment, from the home directory.
        // Its links name the tester host's account. cp and tar only back up $CUBRID, which goes with
        // the container (core archives: docs/QAHOME_REGRESSION.md, section 8).
        s.append("(\n");
        s.append("  cd\n");
        s.append("  source /dev/stdin <<EOF\n");
        s.append("`grep -E \"SKIP_CHECK_FATAL_ERROR\" \"$TESTCASE_DIR/").append(testScript).append("\"`\n");
        s.append("EOF\n");
        s.append("  export TEST_SSH_HOST=").append(quote(sshHost))
            .append(" TEST_SSH_PORT=").append(sshPort)
            .append(" TEST_SSH_USER=").append(quote(sshUser))
            .append(" USER=").append(quote(sshUser)).append("\n");
        s.append("  hostname() { if [ \"$1\" = \"-i\" ]; then echo \"$TEST_SSH_HOST\"; else command hostname \"$@\"; fi; }\n");
        s.append("  source $init_path/shell_utils.sh || { echo 'regression: CTP shell_utils.sh not found'; exit 9; }\n");
        s.append("  cp() { :; }\n");
        s.append("  tar() { :; }\n");
        s.append("  do_check_more_errors \"$TESTCASE_DIR\"\n");
        s.append(") > \"$QDR_OUT/").append(FINAL_CHECK_FILE).append("\" 2>&1\n");
        s.append("echo $? > \"$QDR_OUT/").append(FINAL_CHECK_EXIT_FILE).append("\"\n");
        s.append("if [ -f '").append(result).append("' ]; then cat '").append(result)
            .append("' > \"$QDR_OUT/").append(RESULT_FILE).append("\"; fi\n");
        // The container's own counters: cgroup v2, then v1
        s.append("{\n");
        s.append("  for f in /sys/fs/cgroup/memory.events /sys/fs/cgroup/memory/memory.oom_control; do\n");
        s.append("    [ -r \"$f\" ] && grep -h '^oom_kill ' \"$f\" | sed 's/^/memory /' && break\n");
        s.append("  done\n");
        s.append("  for f in /sys/fs/cgroup/pids.events /sys/fs/cgroup/pids/pids.events; do\n");
        s.append("    [ -r \"$f\" ] && grep -h '^max ' \"$f\" | sed 's/^/pids /' && break\n");
        s.append("  done\n");
        s.append("} > \"$QDR_OUT/").append(COUNTERS_FILE).append("\" 2>/dev/null\n");
        s.append("if [ \"$CHOWN_AFTER_CLEANUP\" != \"1\" ] && [ -n \"$HOST_UID\" ] && [ -n \"$HOST_GID\" ]; then\n");
        s.append("  chown -R \"$HOST_UID:$HOST_GID\" /workspace 2>/dev/null || true\n");
        s.append("elif [ -n \"$HOST_UID\" ] && [ -n \"$HOST_GID\" ]; then\n");
        s.append("  chown -R \"$HOST_UID:$HOST_GID\" \"$QDR_OUT\" 2>/dev/null || true\n");
        s.append("fi\n");
        s.append("printf '@@QDR-DONE %s@@\\n' '").append(token).append("'\n");
        s.append("exit 0\n");
        return s.toString();
    }

    /**
     * What the tester runs in the container (docker exec ... bash -c) when the case's time is up:
     * CTP's way (Constants.LIN_KILL_PROCESS), with the case's own process tree first instead of every
     * "*.sh" of the user, which here would include this container's main script.
     */
    public static String timeoutScript() {
        StringBuilder s = new StringBuilder();
        s.append("OUT=").append(OUT).append("\n");
        s.append("[ -r $OUT/").append(ENV_FILE).append(" ] && . $OUT/").append(ENV_FILE).append(" >/dev/null 2>&1\n");
        s.append("P=$(cat $OUT/").append(CASE_PID_FILE).append(" 2>/dev/null)\n");
        s.append("tree() { local c; for c in $(ps -o pid= --ppid \"$1\" 2>/dev/null); do tree \"$c\"; echo \"$c\"; done; }\n");
        s.append("if [ -n \"$P\" ]; then\n");
        s.append("  kill -STOP $P 2>/dev/null\n");
        s.append("  T=$(tree $P)\n");
        s.append("  kill -9 $P $T 2>/dev/null\n");
        s.append("fi\n");
        s.append("timeout 60 cubrid service stop >/dev/null 2>&1\n");
        for (String name : new String[]{"cub_admin", "cub_master", "cub_auto", "cub_broker", "cub_server", "cub",
                "broker", "cm_admin", "csql", "loadjava", "make_locale", "migrate", "shard", "java", "sleep", "expect", "dos2unix"}) {
            s.append("ps -e -o pid=,comm= | grep -i '").append(name).append("' | awk '{print $1}' | xargs -r kill -9 2>/dev/null\n");
        }
        s.append("ipcs -m 2>/dev/null | awk '$1 ~ /^0x/ {print $2}' | xargs -r -n1 ipcrm -m 2>/dev/null\n");
        s.append("echo timeout-handled\n");
        return s.toString();
    }

    /** A value in single quotes. */
    static String quote(String value) {
        return "'" + (value == null ? "" : value).replace("'", "'\\''") + "'";
    }

    private static void requireSafe(String what, String value, String pattern) {
        if (value == null || !value.matches(pattern)) {
            throw new IllegalArgumentException("regression script: bad " + what + ": " + value);
        }
    }
}
