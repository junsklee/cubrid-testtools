package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What one run of the runner works with: the controller's {@code conf/shell_docker.conf} and the queue
 * message, which CTP's {@code init.sh} has exported (BUILD_ID, BUILD_SCENARIOS, url, MSG_ID, TC_PIN_*).
 * Everything is checked here, before the runner does anything: a bad value stops the run before QAHome
 * gets a row.
 *
 * <p>The database keys are CTP's own ({@code feedback_db_*}, {@code feedback_notice_qahome_url}), so the
 * lines of the live shell template can be copied as they are. Never print the password.
 */
public final class RunnerConfig {
    /** The repository of the shell cases in CTP's TC pin variables (TC_PIN_CUBRID_TESTCASES_PRIVATE_EX). */
    public static final String TC_PIN_VAR = "TC_PIN_CUBRID_TESTCASES_PRIVATE_EX";

    /** CTP's keys for CUBRID's configuration files. */
    private static final String SETTING = "default\\.(cubrid|ha|cm|broker1|broker2|brokercommon)\\..*";

    /** The other keys of shell_docker.conf, those run_shell_docker.sh reads included. */
    public static final Set<String> KEYS = Collections.unmodifiableSet(new TreeSet<>(Arrays.asList(
        "builder_url", "testers", "runner_jar", "state_dir", "state_keep_days", "runner_restarts", "runner_restart_pause_seconds",
        "runner_heap", "feedback_db_host", "feedback_db_port", "feedback_db_name", "feedback_db_user", "feedback_db_pwd",
        "feedback_notice_qahome_url", "owner_email", "qahome_os", "qahome_version", "exclude_macro", "exclude_file",
        "extra_excludes", "infra_max_tries", "testcase_retry_num", "alone_timeouts", "alone_budget_minutes", "infra_wait_minutes", "import_min_percent",
        "tester_wait_minutes", "max_per_tester", "alone_max_per_tester", "alone_tester_max_tests", "alone_early_minutes", "rerun_max_per_tester",
        "case_timeout_minutes", "case_timeout_factor", "scratch", "lease_minutes", "crash_full_archives", "core_exclude_file")));

    // ------------------------------------------------------------------ the message
    /** 11.5.0.3390-d0cfb4d */
    public final String build;
    /** shell or shell_debug */
    public final String category;
    public final String packageUrl;
    public final String msgId;
    /** The testcase branch (TC_PIN_BRANCH) and the commit of cubrid-testcases-private-ex init.sh decided. */
    public final String tcBranch;
    public final String tcCommit;

    // ------------------------------------------------------------------ shell_docker.conf
    public final String builderUrl;
    public final List<String> testers;
    public final File stateRoot;
    public final String excludeMacro;
    public final String excludeFile;
    public final List<String> extraExcludes;
    public final int infraMaxTries;
    /** How often a failed case runs again, alone, until it passes. CTP's own name for it. */
    public final int repeats;
    public final boolean aloneTimeouts;
    public final int aloneBudgetMinutes;
    public final int infraWaitMinutes;
    /** With a smaller share of the planned cases tested, the run is not imported. */
    public final int importMinPercent;
    public final int maxPerTester;
    public final int aloneMaxPerTester;
    /** While failed cases run alone, tests at once on a tester, those of other requests included; 0: no limit. */
    public final int aloneTesterMaxTests;
    /** A failed case that took at least so many minutes runs again while the suite still runs, unless that run would be its last; 0: none. */
    public final int aloneEarlyMinutes;
    /** Re-runs from the failure page: cases at once on a tester, and never more than aloneTesterMaxTests. */
    public final int rerunMaxPerTester;
    /** How long the start waits for the testers that are not usable, when others are. */
    public final int testerWaitMinutes;
    /** The directories of older runs are deleted. */
    public final int stateKeepDays;
    public final int caseTimeoutMinutes;
    /** See RegressionOptions.caseTimeoutFactor. */
    public final int caseTimeoutFactor;
    public final String scratch;
    public final double leaseMinutes;
    public final int crashFullArchives;
    /** The patterns of core_exclude_file (CTP_CORE_EXCLUDE_FILE on the nodes); empty: none. */
    public final String coreExcludes;
    public final Map<String, String> caseEnv;
    /** CTP's keys default.GROUP.KEY for CUBRID's configuration files, by group; the testers write them as CTP does. */
    public final Map<String, Map<String, String>> cubridConf;
    /** shell_main.os and .version, as CTP's context gives them. */
    public final String os;
    public final String version;
    /** CTP's import URL (feedback_notice_qahome_url); main_id is appended. */
    public final String importUrl;
    /** What the owner should know about the configuration; for the log and the report. */
    public final List<String> notes;
    /** The whole file, for QahomeDatabase.of (feedback_db_*). */
    final Properties conf;

    private RunnerConfig(Properties p, Map<String, String> env) {
        conf = p;
        build = need(env, "BUILD_ID", "[0-9]+(\\.[0-9]+){3}-[0-9a-f]{7,40}");
        category = need(env, "BUILD_SCENARIOS", "shell|shell_debug");
        String url = env.getOrDefault("url", "").trim();
        if (url.isEmpty()) url = env.getOrDefault("BUILD_URLS", "").trim();
        // The daily messages name the installer (.sh); the store has the same build beside it as .tar.gz, which testers take
        packageUrl = check("url (BUILD_URLS)", url, "https?://[^\\s'\"\\\\$`]+\\.(sh|tar\\.gz)").replaceFirst("\\.sh$", ".tar.gz");
        msgId = need(env, "MSG_ID", "[A-Za-z0-9][A-Za-z0-9_.-]{0,99}");
        if (!env.getOrDefault("TC_PIN_ERROR", "").trim().isEmpty()) {
            throw new IllegalArgumentException("TC_PIN_ERROR is set: init.sh could not decide the testcase commits (consumer log)");
        }
        tcBranch = need(env, "TC_PIN_BRANCH", "[A-Za-z0-9._/-]+");
        tcCommit = need(env, TC_PIN_VAR, "[0-9a-f]{40}");

        builderUrl = builderUrl(p);
        testers = new ArrayList<>();
        for (String t : get(p, "testers", "").split("[,\\s]+")) {
            if (t.isEmpty()) continue;
            testers.add(check("testers", t, "[A-Za-z0-9.-]+:\\d{1,5}"));
        }
        if (testers.isEmpty()) throw new IllegalArgumentException("testers names no tester (host:port, ...)");
        stateRoot = stateRoot(p, env);
        excludeMacro = get(p, "exclude_macro", "LINUX_NOT_SUPPORTED");
        excludeFile = get(p, "exclude_file", "shell/config/daily_regression_test_excluded_list_linux.conf");
        List<String> extra = new ArrayList<>();
        for (String x : get(p, "extra_excludes", "shell/_25_unstable").split("[,\\s]+")) {
            if (!x.isEmpty() && !"none".equals(x)) extra.add(x);   // an empty value means the default
        }
        extraExcludes = Collections.unmodifiableList(extra);
        infraMaxTries = num(p, "infra_max_tries", 4, 1, 20);
        repeats = num(p, "testcase_retry_num", 2, 0, 10);
        aloneTimeouts = yes(p, "alone_timeouts", false);
        aloneBudgetMinutes = num(p, "alone_budget_minutes", 240, 0, 24 * 60);
        infraWaitMinutes = num(p, "infra_wait_minutes", 120, 1, 24 * 60);
        importMinPercent = num(p, "import_min_percent", 50, 0, 100);
        maxPerTester = num(p, "max_per_tester", 0, 0, 1000);
        aloneMaxPerTester = num(p, "alone_max_per_tester", 1, 1, 1000);
        aloneTesterMaxTests = num(p, "alone_tester_max_tests", 4, 0, 1000);
        aloneEarlyMinutes = num(p, "alone_early_minutes", 2, 0, 24 * 60);
        rerunMaxPerTester = num(p, "rerun_max_per_tester", 4, 1, 1000);
        testerWaitMinutes = num(p, "tester_wait_minutes", 10, 0, 24 * 60);
        stateKeepDays = num(p, "state_keep_days", 14, 1, 3650);
        caseTimeoutMinutes = num(p, "case_timeout_minutes", 60, 1, 24 * 60);
        caseTimeoutFactor = num(p, "case_timeout_factor", 3, 0, 100);
        scratch = check("scratch", get(p, "scratch", "disk"), "disk|tester");
        leaseMinutes = num(p, "lease_minutes", 30, 1, 24 * 60);
        crashFullArchives = num(p, "crash_full_archives", 3, 1, 1000);
        List<String> n = new ArrayList<>();
        coreExcludes = coreExcludes(get(p, "core_exclude_file", ""), n);
        unknownKeys(p, n);
        notes = Collections.unmodifiableList(n);
        Map<String, String> ce = new TreeMap<>();
        Map<String, Map<String, String>> settings = new TreeMap<>();
        for (String k : p.stringPropertyNames()) {
            String value = p.getProperty(k).trim();
            if (k.matches(SETTING) && !value.isEmpty()) {   // CTP skips empty ones
                String[] w = k.split("\\.", 3);
                settings.computeIfAbsent(w[1], x -> new TreeMap<>()).put(check(k, w[2], "[A-Za-z][A-Za-z0-9_]{0,63}"),
                    check(k, value, "[A-Za-z0-9_.,:/%@+*() -]{1,200}"));
            }
            if (k.startsWith("case_env.")) {
                String name = check(k, k.substring("case_env.".length()), "[A-Z][A-Z0-9_]{0,63}");
                ce.put(name, check(k, p.getProperty(k).trim(), "[\\x20-\\x7e]{0,1000}"));
            }
        }
        caseEnv = Collections.unmodifiableMap(ce);
        cubridConf = Collections.unmodifiableMap(settings);
        os = get(p, "qahome_os", "linux");
        version = get(p, "qahome_version", "64bits");
        importUrl = get(p, "feedback_notice_qahome_url", "");
        for (String k : new String[]{"feedback_db_host", "feedback_db_port", "feedback_db_name", "feedback_db_user"}) {
            if (get(p, k, "").isEmpty()) throw new IllegalArgumentException(k + " is not set");
        }
    }

    /** A key nobody reads is most likely a spelling mistake, and its default would hold without a word. Names only, no values. */
    private static void unknownKeys(Properties p, List<String> notes) {
        List<String> unknown = new ArrayList<>();
        for (String k : p.stringPropertyNames()) {
            if (!KEYS.contains(k) && !k.startsWith("case_env.") && !k.matches(SETTING)) unknown.add(k);
        }
        Collections.sort(unknown);
        int more = unknown.size() - 20;
        if (more > 0) unknown = unknown.subList(0, 20);
        if (!unknown.isEmpty()) {
            notes.add("not a key of shell_docker.conf, without effect: " + String.join(", ", unknown) + (more > 0 ? " and " + more + " more" : ""));
        }
    }

    /**
     * CTP gives the file to grep -E -f, where an empty line matches everything: every crash of the run would be
     * left out. Such lines are dropped, with a note.
     */
    private static String coreExcludes(String file, List<String> notes) {
        if (file.isEmpty()) return "";
        List<String> lines;
        try {
            lines = Files.readAllLines(new File(file).toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("core_exclude_file cannot be read: " + e);
        }
        StringBuilder b = new StringBuilder();
        int blank = 0;
        for (String l : lines) {
            if (l.trim().isEmpty()) blank++;
            else b.append(l).append('\n');
        }
        if (blank > 0) {
            notes.add(blank + " blank line(s) of " + file + " left out: as patterns they would hide every crash");
        }
        if (b.length() > 64 * 1024) {
            throw new IllegalArgumentException("core_exclude_file is longer than 64 KB: " + file);
        }
        return b.toString();
    }

    /** Reads the file and the environment of the message. */
    public static RunnerConfig load(File conf, Map<String, String> env) throws IOException {
        return new RunnerConfig(read(conf), env);
    }

    private static Properties read(File conf) throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(conf.toPath())) {
            p.load(in);
        }
        return p;
    }

    /** builder_url alone, for a command without a message. */
    static String builderUrl(File conf) throws IOException {
        return builderUrl(read(conf));
    }

    /** state_dir alone. */
    static File stateRoot(File conf, Map<String, String> env) throws IOException {
        return stateRoot(read(conf), env);
    }

    private static String builderUrl(Properties p) {
        return check("builder_url", get(p, "builder_url", ""), "https?://[A-Za-z0-9.:_-]+/?");
    }

    private static File stateRoot(Properties p, Map<String, String> env) {
        return new File(get(p, "state_dir", env.getOrDefault("CTP_HOME", ".") + "/result/shell_docker"));
    }

    public static RunnerConfig of(Properties p, Map<String, String> env) {
        return new RunnerConfig(p, env);
    }

    /** debug for shell_debug, else release. */
    public String buildType() {
        return category.endsWith("_debug") ? "debug" : "release";
    }

    /** The run's directory: ledger, lock, report. One per message. */
    public File runDir() {
        return new File(stateRoot, msgId);
    }

    /**
     * The Builder request for these cases. Alone runs take at most aloneMaxPerTester per tester, and keep the
     * testers at aloneTesterMaxTests for everybody.
     *
     * @param key names the submission: the Builder takes a second request of the run with the same key for the first
     */
    public JSONObject request(String key, List<String> tests, List<String> onTesters, boolean alone) {
        return request(key, tests, onTesters, alone ? aloneMaxPerTester : maxPerTester, alone ? aloneTesterMaxTests : 0);
    }

    /** The request of a re-run: its testers take as few tests as while failed cases run alone. */
    JSONObject rerunRequest(String key, List<String> tests, List<String> onTesters) {
        return request(key, tests, onTesters, rerunMaxPerTester, aloneTesterMaxTests);
    }

    /** The limits: cases of this request at once on a tester, and tests of anybody there meanwhile; 0: none. */
    private JSONObject request(String key, List<String> tests, List<String> onTesters, int maxPer, int testerMax) {
        JSONObject regression = new JSONObject().put("run", msgId).put("key", key).put("packageUrl", packageUrl)
            .put("caseTimeoutMinutes", caseTimeoutMinutes).put("caseTimeoutFactor", caseTimeoutFactor).put("scratch", scratch).put("leaseMinutes", leaseMinutes)
            .put("crashFullArchives", crashFullArchives).put("caseEnv", new JSONObject(caseEnv));
        if (!cubridConf.isEmpty()) regression.put("cubridConf", new JSONObject(cubridConf));
        if (!coreExcludes.isEmpty()) regression.put("coreExcludes", coreExcludes);
        if (maxPer > 0) regression.put("maxPerTester", maxPer);
        if (testerMax > 0) regression.put("testerMaxTests", testerMax);
        return new JSONObject()
            .put("officialBuilds", new JSONArray().put(build)).put("buildType", buildType()).put("testType", "shell")
            .put("tcSource", "commit").put("tcCommit", tcCommit).put("shellTcBranch", tcBranch)
            .put("tests", new JSONArray(tests)).put("workerIps", new JSONArray(onTesters))
            .put("regression", regression);
    }

    public Judge.Rules rules() {
        return new Judge.Rules(infraMaxTries, repeats, aloneTimeouts);
    }

    /** CUBRID cuts a value that is too long for its column without a word, and the run's row would not be found again. */
    void checkColumns() {
        if (build.length() > 40) throw new IllegalArgumentException("BUILD_ID has more than 40 characters (shell_main.test_build): " + build);
        if (msgId.length() > 30) throw new IllegalArgumentException("MSG_ID has more than 30 characters (shell_main.msg_id): " + msgId);
    }

    public QahomeWriter.Run qahomeRun(long startTime) {
        return new QahomeWriter.Run(build, category, os, version, msgId, startTime);
    }

    /** CTP's configuration key, for QahomeDatabase.of. */
    public Properties ctpConf() {
        return conf;
    }

    @Override
    public String toString() {
        return "build " + build + " (" + category + ", " + buildType() + "), message " + msgId + ", testcases " + tcBranch + "@"
            + tcCommit.substring(0, 10) + ", Builder " + builderUrl + ", testers " + testers + ", a failed case again " + repeats
            + " time(s), a timeout " + (aloneTimeouts ? "once" : "never") + ", " + caseTimeoutMinutes + " minutes for a case"
            + (caseTimeoutFactor > 1 ? " (" + caseTimeoutFactor + " times what it usually takes, if that is more, " + 2 * caseTimeoutMinutes + " at most)" : "") + ", at once on a tester "
            + (maxPerTester == 0 ? "as many as it takes" : "" + maxPerTester) + ", CUBRID's settings " + cubridConf;
    }

    // ------------------------------------------------------------------ plumbing

    private static String get(Properties p, String key, String byDefault) {
        String v = p.getProperty(key);
        return v == null || v.trim().isEmpty() ? byDefault : v.trim();
    }

    private static String need(Map<String, String> env, String name, String pattern) {
        return check(name, env.getOrDefault(name, "").trim(), pattern);
    }

    private static String check(String name, String value, String pattern) {
        if (!value.matches(pattern)) {
            throw new IllegalArgumentException(name + " is " + (value.isEmpty() ? "not set" : "not valid: '" + value + "'"));
        }
        return value;
    }

    private static int num(Properties p, String key, int byDefault, int min, int max) {
        String v = get(p, key, "");
        if (v.isEmpty()) return byDefault;
        int n;
        try {
            n = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be a whole number: " + v);
        }
        if (n < min || n > max) throw new IllegalArgumentException(key + " must be between " + min + " and " + max + ": " + n);
        return n;
    }

    private static boolean yes(Properties p, String key, boolean byDefault) {
        String v = get(p, key, "").toLowerCase();
        if (v.isEmpty()) return byDefault;
        if (v.matches("y|yes|true|on")) return true;
        if (v.matches("n|no|false|off")) return false;
        throw new IllegalArgumentException(key + " must be yes or no: " + v);
    }
}
