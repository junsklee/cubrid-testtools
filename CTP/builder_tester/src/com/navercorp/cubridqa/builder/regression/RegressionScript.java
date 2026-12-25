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
 *
 * <p>The after-case check is CTP's own, run by crash_check.sh, which CaseCrashes.install puts into OUT.
 */
public final class RegressionScript {
    /**
     * Where the container has the checkout: as on the CTP nodes, because the case's path is in its console and
     * its .result, and QAHome knows a testcase file by ".../cubrid-testcases-private-ex/" in front of it.
     */
    public static final String TESTCASE_MOUNT = "/home/shell/cubrid-testcases-private-ex";
    /** The directory of the files below, inside the container; on the host it is work dir/regression. */
    public static final String OUT = "/workspace/regression";
    public static final String RESULT_FILE = "result";
    public static final String FINAL_CHECK_FILE = "final_check.txt";
    public static final String FINAL_CHECK_EXIT_FILE = "final_check.exit";
    public static final String COUNTERS_FILE = "counters.txt";
    public static final String CASE_PID_FILE = "case.pid";
    public static final String ENV_FILE = "env.sh";
    /** How many core files the case left, written before the after-case check looks into them. */
    public static final String CORES_FILE = "cores.found";

    private static final String CTP = "/workspace/CTP";

    private RegressionScript() {}

    /**
     * The first lines of the container's script: from now on a line on the container's standard input ends everything in it at
     * once. That is how the tester stops a case when memory is short (MemoryEviction), for docker kill writes the container's
     * state to the disk before it kills, and a busy disk can take longer for that than the memory lasts. Nobody else has this
     * input, and it ends without a line when the tester dies. Outside of a container, which has no /.dockerenv, it does nothing.
     */
    public static String endsOnALine() {
        return "exec 3<&0 < /dev/null\n"
            + "[ ! -f /.dockerenv ] || ( (read -r line <&3 && kill -9 -1) & )\n"
            + "exec 3<&-\n";
    }

    /**
     * What comes before {@link #body} when the container's CTP is the one of all cases, read-only ({@link SharedCtp}): what this
     * case writes there stays with it. Its layer is on the same disk as the case's databases.
     */
    public static String ownCtp() {
        StringBuilder s = new StringBuilder();
        s.append("# ---- one CTP for all cases, and a layer of its own for this one\n");
        s.append("own_ctp() {\n");
        s.append("  local d=\"$TEST_RUNTIME_DIR/ctp\"\n");
        s.append("  mkdir -p \"$d/upper\" \"$d/work\" || return 1\n");
        s.append("  local o=\"lowerdir=").append(CTP).append(",upperdir=$d/upper,workdir=$d/work\"\n");
        s.append("  { [ \"$BT_OVERLAY_VOLATILE\" = 1 ] && mount -t overlay overlay -o \"volatile,$o\" ").append(CTP).append("; } && return 0\n");
        s.append("  mount -t overlay overlay -o \"$o\" ").append(CTP).append(" && return 0\n");
        s.append("  cp -a ").append(CTP).append(" \"$d/copy\" && mount --bind \"$d/copy\" ").append(CTP).append("\n");
        s.append("}\n");
        s.append("if ! OWN_CTP_ERROR=$(own_ctp 2>&1); then echo \"regression: the case cannot get a CTP of its own: $OWN_CTP_ERROR\"; exit 3; fi\n");
        s.append("trap '{ umount ").append(CTP).append(" || umount -l ").append(CTP).append("; } > /dev/null 2>&1; cleanup_runtime' EXIT\n");
        return s.toString();
    }

    /**
     * The run part of the script.
     *
     * @param testScript the case's script in its directory (bug_1.sh)
     * @param token      the run's marker token (letters and digits)
     * @param caseEnv    what CTP's configuration sets for every case
     */
    public static String body(String testScript, String token, Map<String, String> caseEnv) {
        // What a file name can have and CTP's shell commands leave alone, for they don't quote it
        requireSafe("testScript", testScript, "[A-Za-z0-9_.+,=@~%:#^-]+");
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
        s.append("[ ! -f \"$QDR_OUT/").append(RerunCase.SCRIPT).append("\" ] || bash \"$QDR_OUT/").append(RerunCase.SCRIPT)
            .append("\" before \"$TESTCASE_ROOT\" '").append(testScript).append("' || exit 3\n");
        // A committed or left-over .result must never count; CTP empties it before the case
        s.append("rm -f '").append(result).append("' '/workspace/").append(result).append("'\n");
        s.append("echo > '").append(result).append("'\n");
        // CUBRID's installer makes demodb (share/scripts/setup.sh), and CTP puts it back before each case. Few cases use it: it
        // is made for those that name it, which takes seconds and 200 MB
        s.append("if [ -x \"$CUBRID/demo/make_cubrid_demo.sh\" ] && grep -rqsw --include='*.sh' --include='*.sql' --include='*.java' --include='*.c' demodb .; then\n");
        s.append("  (mkdir -p \"$CUBRID/databases/demodb\" && cd \"$CUBRID/databases/demodb\" && \"$CUBRID/demo/make_cubrid_demo.sh\") < /dev/null > /dev/null 2>&1\n");
        s.append("fi\n");
        // Before each case CTP puts its configuration files in place and empties var and log (Test.resetCUBRID_linux). The
        // .org files are not on a CTP node: change_db_parameter and its like make them at their first use in a case
        s.append("rm -f \"$CUBRID\"/conf/{cubrid,cubrid_broker,cubrid_gateway,cubrid_ha}.conf.org\n");
        s.append("[ ! -d \"$QDR_OUT/").append(CubridConf.DIR).append("\" ] || cp -f \"$QDR_OUT\"/").append(CubridConf.DIR)
            .append("/* \"$CUBRID/conf/\" || { echo \"regression: cannot write the configuration files\"; exit 3; }\n");
        s.append("rm -rf \"${CUBRID:?}\"/var/*\n");
        s.append("find \"$CUBRID/log\" -type f -delete\n");
        s.append("umask 0002\n");   // that of an account of its own, as on the nodes; root has 0022
        s.append("export -p > \"$QDR_OUT/").append(ENV_FILE).append("\"\n");
        // CTP's case has a standard input that stays open and empty: a command that asks for something waits there until the
        // case's time is over, and does not go on as with /dev/null. Open for reading and writing, a pipe never ends
        s.append("{ mkfifo \"$QDR_OUT/stdin\" && exec 8<> \"$QDR_OUT/stdin\" && rm -f \"$QDR_OUT/stdin\"; } 2>/dev/null || exec 8< /dev/null\n");
        // An old util-linux has no such option, and every case would fail without a word of its own
        s.append("setsid -w true || { echo \"regression: this image's setsid cannot wait (-w)\"; exit 3; }\n");
        // A newline first: a line that something before left without an end would hide the marker, and the case as "did not start"
        s.append("printf '\\n@@QDR-START %s@@\\n' '").append(token).append("'\n");
        // In the foreground, as CTP runs it (a background job would ignore SIGINT); exec keeps the pid. When the case's shell is
        // killed, as after a timeout, this one says so on its stderr: not a word of the case. The case gets a shell and a session
        // around it as from sshd: "kill 0" in a case ends its process group, which must not be this script's. A case that ignores
        // the signal goes on, and so must that shell, or the case counts as over: its traps do nothing, and no program inherits them
        s.append("{ setsid -w bash -c 'trap : HUP INT QUIT USR1 USR2 PIPE ALRM TERM; ")
            .append("sh -c '\\''echo $$ > \"$1\"; shift; exec sh \"$@\" 2>&1'\\'' regression-case \"$@\"; exit $?' regression-session \"$QDR_OUT/")
            .append(CASE_PID_FILE).append("\" '").append(testScript).append("' <&8 8>&-; QDR_EXIT=$?; } 2>/dev/null\n");
        s.append("exec 8>&-\n");
        s.append("printf '\\n@@QDR-END %s %s@@\\n' '").append(token).append("' \"$QDR_EXIT\"\n");
        // First of all: a case with a core gets more time for what follows
        s.append("find $init_path $CUBRID \"${TESTCASE_DIR%/cases*}\" -name 'core*' -type f 2>/dev/null | wc -l > \"$QDR_OUT/")
            .append(CORES_FILE).append("\"\n");

        // The text so far; crash_check.sh puts the whole one there when the after-case check is through. In one step: a
        // crash may be in the one before
        s.append("if [ -f '").append(result).append("' ]; then cat '").append(result).append("' > \"$QDR_OUT/").append(RESULT_FILE)
            .append(".new\" && mv -f \"$QDR_OUT/").append(RESULT_FILE).append(".new\" \"$QDR_OUT/").append(RESULT_FILE)
            .append("\"; else rm -f \"$QDR_OUT/").append(RESULT_FILE).append("\"; fi\n");
        // What the servers say of a full disk, for the tester, which reads this output (RegressionConsole)
        s.append("grep -arsE -m 1 '").append(RegressionHealth.DISK_FULL).append("' \"$CUBRID/log\" 2>/dev/null | head -c 1000\n");
        // CTP's doFinalCheck: do_check_more_errors in the case's environment, from the home directory of the
        // account its text and links name (docs/QAHOME_REGRESSION.md, section 8)
        s.append("(\n");
        s.append("  [ ! -d \"$QDR_OUT/crash.1\" ] || bash \"$QDR_OUT/").append(CaseCrashes.SCRIPT).append("\" qdr_tidy\n");
        s.append("  source /dev/stdin <<EOF\n");
        s.append("`grep -E \"SKIP_CHECK_FATAL_ERROR\" \"$TESTCASE_DIR/").append(testScript).append("\"`\n");
        s.append("EOF\n");
        s.append("  export SKIP_CHECK_FATAL_ERROR\n");
        s.append("  HOME=$(. \"$QDR_OUT/crash.env\" && echo \"$HOME\")\n");
        s.append("  mkdir -p \"$HOME\" && cd\n");
        s.append("  bash \"$QDR_OUT/").append(CaseCrashes.SCRIPT).append("\" do_check_more_errors \"$TESTCASE_DIR\"\n");
        s.append(") > \"$QDR_OUT/").append(FINAL_CHECK_FILE).append("\" 2>&1\n");
        s.append("echo $? > \"$QDR_OUT/").append(FINAL_CHECK_EXIT_FILE).append("\"\n");
        // CTP reads a blank .result up to six times, a second apart (Test.collectGeneralResult): something that the case left
        // running may still write it. What crash_check.sh has put there stays: it may name a crash that the case's file does not
        s.append("qdr_blank() { ! LC_ALL=C grep -qs '[^[:cntrl:][:space:]]' \"$@\"; }\n");
        s.append("for i in 1 2 3 4 5; do qdr_blank \"$QDR_OUT/").append(RESULT_FILE).append("\" '").append(result).append("' || break; sleep 1; done\n");
        s.append("! qdr_blank \"$QDR_OUT/").append(RESULT_FILE).append("\" || qdr_blank '").append(result).append("' || { cat '").append(result)
            .append("' > \"$QDR_OUT/").append(RESULT_FILE).append(".new\" && mv -f \"$QDR_OUT/").append(RESULT_FILE).append(".new\" \"$QDR_OUT/")
            .append(RESULT_FILE).append("\"; }\n");
        s.append("[ ! -f \"$QDR_OUT/").append(RerunCase.SCRIPT).append("\" ] || bash \"$QDR_OUT/").append(RerunCase.SCRIPT)
            .append("\" after\n");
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
        // not with -R: that would copy every file of CTP into the case's layer
        s.append("  find /workspace \\( ! -user \"$HOST_UID\" -o ! -group \"$HOST_GID\" \\) -exec chown -h \"$HOST_UID:$HOST_GID\" {} + 2>/dev/null || true\n");
        s.append("elif [ -n \"$HOST_UID\" ] && [ -n \"$HOST_GID\" ]; then\n");
        s.append("  chown -R \"$HOST_UID:$HOST_GID\" \"$QDR_OUT\" 2>/dev/null || true\n");
        s.append("fi\n");
        // A process the case left behind may have printed half a line
        s.append("printf '\\n@@QDR-DONE %s@@\\n' '").append(token).append("'\n");
        s.append("exit 0\n");
        return s.toString();
    }

    /**
     * What the tester runs in the container (docker exec ... bash -c) when the case's time is up: CTP's way
     * (Constants.LIN_KILL_PROCESS). CTP ends every "*.sh" of the user last; here that is the case's own process tree,
     * because the container's main script is one too. The main script goes on with the after-case check as soon as
     * the case's shell is gone, and what a server leaves when it is stopped must be there by then: so the shell is
     * held first and ended last.
     */
    public static String timeoutScript() {
        StringBuilder s = new StringBuilder();
        // the case's environment first: it may have variables of any name
        s.append("[ -r ").append(OUT).append('/').append(ENV_FILE).append(" ] && . ").append(OUT).append('/').append(ENV_FILE).append(" >/dev/null 2>&1\n");
        s.append("P=$(cat ").append(OUT).append('/').append(CASE_PID_FILE).append(" 2>/dev/null)\n");
        s.append("tree() { local c; for c in $(ps -o pid= --ppid \"$1\" 2>/dev/null); do tree \"$c\"; echo \"$c\"; done; }\n");
        // Docker can be late with it, or run it more than once at a time: one after the other, and when the case is over its
        // check must not be disturbed
        s.append("{ exec 9< ").append(OUT).append('/').append(CASE_PID_FILE).append(" && flock -w 70 9; } 2>/dev/null\n");
        s.append("[ -z \"$P\" ] || kill -STOP $P 2>/dev/null || { echo timeout-handled; exit 0; }\n");
        s.append("timeout -k 5 60 cubrid service stop >/dev/null 2>&1 9<&-\n");
        for (String name : new String[]{"cub_admin", "cub_master", "cub_auto", "cub_broker", "cub_server", "cub",
                "broker", "cm_admin", "csql", "loadjava", "make_locale", "migrate", "shard", "java", "sleep", "expect", "dos2unix"}) {
            s.append("ps -e -o pid=,comm= | grep -i '").append(name).append("' | awk '{print $1}' | xargs -r kill -9 2>/dev/null\n");
        }
        s.append("ipcs -m 2>/dev/null | awk '$1 ~ /^0x/ {print $2}' | xargs -r -n1 ipcrm -m 2>/dev/null\n");
        s.append("[ -z \"$P\" ] || kill -9 $(tree $P) $P 2>/dev/null\n");
        // the lock is held until it is gone: the next one would find a dying case and end what runs after it
        s.append("[ -z \"$P\" ] || for i in {1..50}; do kill -0 $P 2>/dev/null || break; command sleep 0.1; done\n");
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
