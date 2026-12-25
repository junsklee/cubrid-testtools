package com.navercorp.cubridqa.builder.regression;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The "regression" object of a request: a regression run whose results a runner collects one by one
 * (docs/QAHOME_REGRESSION.md, section 6). A request without it behaves as ever.
 */
public final class RegressionOptions {
    /** Request field, and the field of a tester's answer that holds what it saw. */
    public static final String FIELD = "regression";

    /**
     * In the object a tester gets: it starts the case within so many ms or refuses it, for the Builder has a place for it elsewhere.
     * A refusal has {@link #NO_ROOM}: what kept the case from starting. A tester of an older version lets the case wait.
     */
    public static final String START_WITHIN = "startWithinMs";
    public static final String NO_ROOM = "noRoom";

    private static final Pattern RUN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}");
    private static final Pattern PACKAGE = Pattern.compile("https?://[^\\s'\"\\\\$`]+\\.tar\\.gz");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final long MINUTE = 60_000L;

    /** The run the results belong to; crash archives of one run share it. */
    public final String run;
    /**
     * The runner's name for this submission, or empty: a second request with the same run and key is the
     * first one sent again, because its answer got lost (RegressionRequests.take).
     */
    public final String key;
    /** The build under test, as the message names it (11.5.0.2856-1b26459). */
    public final String build;
    /** Where testers download the package. */
    public final String packageUrl;
    /** The commit of CTP the cases run with, as /shell-plan named it; empty: its branch's head when the request starts. */
    public final String ctpCommit;
    /** At most this many cases of the request at once on one tester; 0: as many as the tester takes. */
    public final int maxPerTester;
    /** While the request runs, its testers run at most this many tests at once, whoever sent them; 0: no limit of its own. */
    public final int testerMaxTests;
    /** The disks count as for cases that run alone: a tester gets none while one with a quicker disk takes tests ({@link RegressionRequest#leftToQuicker}). */
    public final boolean quickDiskFirst;
    /** A case that runs longer is ended as CTP ends it. */
    public final int caseTimeoutMinutes;
    /** The case's scratch layer stays in the tester's work directory, whatever shell_scratch_dir says. */
    public final boolean scratchOnDisk;
    /** The request ends when nobody asked for its results for this long. */
    public final long leaseMs;
    /** Crashes with one SUMMARY that are kept as full archives. */
    public final int crashFullArchives;
    /** What CTP's configuration sets for every case (TEST_BIG_SPACE and the like). */
    public final Map<String, String> caseEnv;
    /** Settings that CTP writes into CUBRID's configuration files ({@link CubridConf}); empty: the build's own files. */
    public final JSONObject cubridConf;
    /** The text of CTP's CTP_CORE_EXCLUDE_FILE: crashes whose stack matches it are not reported; empty: none. */
    public final String coreExcludes;
    /** Written over the testcase commit's files in every container of the request. */
    public final CaseFiles files;
    /** What to keep of the files a case writes, or null. */
    public final Capture capture;
    /** A case that took long before may take so many times as long, but no more than twice caseTimeoutMinutes; 0: all have the one limit. */
    public final int caseTimeoutFactor;
    /** How long the cases took before, in ms, as far as the runner knows: for their order ({@link #expectedMs}) and {@link #timeoutMinutes}. */
    private final Map<String, Long> caseMs = new HashMap<>();

    /**
     * CTP's log capture of a re-run (rerun_common.sh: rerun_capture_script): the first line of the case's script
     * sources {@code $HOME/<dir>/capture.sh}, which copies text files the case writes to {@code $HOME/<dir>/capture}.
     */
    public static final class Capture {
        private static final Pattern DIR = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}(/[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}){0,3}");

        public final String dir;
        public final String script;

        private Capture(JSONObject o) {
            dir = o.optString("dir", "");
            require(DIR.matcher(dir).matches(), "capture.dir must be a directory below $HOME");
            script = o.optString("script", "");
            require(!script.trim().isEmpty() && script.length() <= 64 * 1024, "capture.script must have 1 to 64 K characters");
        }

        public static Capture of(JSONObject regression) {
            JSONObject o = regression.optJSONObject("capture");
            return o == null ? null : new Capture(o);
        }

        JSONObject toJson() {
            return new JSONObject().put("dir", dir).put("script", script);
        }
    }

    /** Whether a text can be a run or a key. */
    static boolean isId(String s) {
        return s != null && RUN.matcher(s).matches();
    }

    private RegressionOptions(JSONObject o, JSONArray builds) {
        run = o.optString("run", "").trim();
        require(RUN.matcher(run).matches(), "run must be an id of letters, digits, '_', '.', '-'");
        key = o.optString("key", "").trim();
        require(key.isEmpty() || RUN.matcher(key).matches(), "key must be an id of letters, digits, '_', '.', '-'");
        require(builds != null && builds.length() == 1, "a regression request tests exactly one official build");
        build = String.valueOf(builds.get(0)).trim();
        packageUrl = o.optString("packageUrl", "").trim();
        require(PACKAGE.matcher(packageUrl).matches(), "packageUrl must be the http address of a .tar.gz package");
        ctpCommit = o.optString("ctpCommit", "").trim();
        require(ctpCommit.isEmpty() || ctpCommit.matches("[0-9a-f]{40}"), "ctpCommit must be 40 hex digits");
        maxPerTester = intIn(o, "maxPerTester", 0, 0, 1000);
        testerMaxTests = intIn(o, "testerMaxTests", 0, 0, 1000);
        quickDiskFirst = o.optBoolean("quickDiskFirst");
        caseTimeoutMinutes = intIn(o, "caseTimeoutMinutes", 60, 1, 24 * 60);
        caseTimeoutFactor = intIn(o, "caseTimeoutFactor", 0, 0, 100);
        String scratch = o.optString("scratch", "disk");
        require("disk".equals(scratch) || "tester".equals(scratch), "scratch must be disk or tester");
        scratchOnDisk = "disk".equals(scratch);
        double lease = o.optDouble("leaseMinutes", 30);
        require(lease > 0 && lease <= 24 * 60, "leaseMinutes must be above 0 and at most 1440");
        leaseMs = Math.max(1_000L, (long) (lease * MINUTE));
        crashFullArchives = intIn(o, "crashFullArchives", 3, 1, 1000);
        coreExcludes = o.optString("coreExcludes", "");
        require(coreExcludes.length() <= 64 * 1024, "coreExcludes is longer than 64 KB");
        cubridConf = o.has(CubridConf.FIELD) ? o.optJSONObject(CubridConf.FIELD) : new JSONObject();
        require(cubridConf != null, CubridConf.FIELD + " must be an object");
        CubridConf.check(cubridConf);
        files = CaseFiles.of(o.optJSONArray("files"));
        capture = Capture.of(o);
        caseEnv = new TreeMap<>();
        JSONObject env = o.optJSONObject("caseEnv");
        if (env != null) {
            for (String name : env.keySet()) {
                require(ENV_NAME.matcher(name).matches(), "caseEnv has a bad name: " + name);
                String value = String.valueOf(env.get(name));
                require(value.length() <= 1000 && value.matches("[\\x20-\\x7e]*"), "caseEnv." + name + " is not printable ASCII");
                caseEnv.put(name, value);
            }
        }
        JSONObject took = o.optJSONObject("caseMs");
        if (took != null) {
            for (String test : took.keySet()) caseMs.put(test, took.optLong(test));   // no reason to refuse a run
        }
    }

    /** The options of request, or null when it is not a regression request. */
    public static RegressionOptions of(JSONObject request) {
        if (request == null || !request.has(FIELD)) {
            return null;
        }
        JSONObject o = request.optJSONObject(FIELD);
        require(o != null, "must be an object");
        return new RegressionOptions(o, request.optJSONArray("officialBuilds"));
    }

    /**
     * How long a case will take: what the testers say, unless none of them has run it (confidence 0: they say 30 s for each
     * such case, and the longest would start wherever their names put them). Then it is the runner's time; 0: nobody knows.
     */
    public long expectedMs(String test, long testersMs, double confidence) {
        long known = caseMs.getOrDefault(test, 0L);
        return known > 0 && confidence <= 0 ? known : Math.max(0, testersMs);
    }

    /** How long a case took before, in ms, as far as the runner knows; 0: it does not. */
    public long knownMs(String test) {
        return caseMs.getOrDefault(test, 0L);
    }

    /**
     * How long this case may take. The limit is that of the nodes, where a case has the machine to itself. One that needs half an
     * hour there came to it here beside eight others on a busy disk, and passed on the nodes. A case that reached the limit
     * the last time says nothing about how long it takes: it has the limit.
     */
    public int timeoutMinutes(String test) {
        long known = caseMs.getOrDefault(test, 0L);
        if (known <= 0 || known >= caseTimeoutMinutes * MINUTE) return caseTimeoutMinutes;
        long minutes = (known * caseTimeoutFactor + MINUTE - 1) / MINUTE;
        return (int) Math.max(caseTimeoutMinutes, Math.min(2L * caseTimeoutMinutes, minutes));
    }

    /** Whether the cases are failed ones that run once more on testers kept quiet for them. */
    public boolean alone() {
        return testerMaxTests > 0;
    }

    /**
     * How long the Builder waits for a tester's answer to one case at most: the longest limit of a case, and five hours. A tester
     * whose disk is slow may take that: two hours for a slot (QueueToken.LONG_WAIT_NANOS), 20 minutes for the set-up, 30 until
     * Docker ends a case whose time is over, 30 until it has ended, 60 for the check beside a core, 10 for the container.
     */
    public long readTimeoutMs() {
        return ((caseTimeoutFactor > 1 ? 2L : 1L) * caseTimeoutMinutes + 300) * MINUTE;
    }

    /**
     * The testers keep the times and the memory of regression runs apart from those of other requests, per build
     * type: a debug build on disk says little about a release build in RAM. This goes in front of the test's key.
     */
    public static String statsSeries(String buildType) {
        return "regression-" + ("debug".equalsIgnoreCase(buildType) ? "debug" : "release") + ":";
    }

    /** Whether a key of the testers' statistics is in one of those series. */
    public static boolean inStatsSeries(String key) {
        return key.startsWith(statsSeries("debug")) || key.startsWith(statsSeries("release"));
    }

    /** What a tester needs to know, sent with every case. */
    public JSONObject forTester(String test) {
        JSONObject o = new JSONObject()
            .put("run", run)
            .put("build", build)
            .put("caseTimeoutMinutes", timeoutMinutes(test))
            .put("scratch", scratchOnDisk ? "disk" : "tester")
            .put("alone", alone())
            .put("crashFullArchives", crashFullArchives)
            .put("coreExcludes", coreExcludes)
            .put("caseEnv", new JSONObject(caseEnv));
        if (cubridConf.length() > 0) o.put(CubridConf.FIELD, cubridConf);
        if (!files.isEmpty()) o.put("files", files.toJson());
        if (capture != null) o.put("capture", capture.toJson());
        return o;
    }

    private static int intIn(JSONObject o, String name, int byDefault, int min, int max) {
        if (!o.has(name)) {
            return byDefault;
        }
        Object raw = o.get(name);
        require(raw instanceof Integer, name + " must be a whole number");
        int value = (Integer) raw;
        require(value >= min && value <= max, name + " must be between " + min + " and " + max);
        return value;
    }

    private static void require(boolean ok, String problem) {
        if (!ok) {
            throw new IllegalArgumentException("'" + FIELD + "': " + problem);
        }
    }
}
