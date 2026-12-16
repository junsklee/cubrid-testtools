package com.navercorp.cubridqa.builder;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Re-run of failed shell cases alone (switch {@code shell_rerun_failed_alone_max}, 0 = off).
 *
 * After every other case of a request has finished, the shell cases that failed are run once
 * more, at most {@code shell_rerun_failed_alone_parallel} at a time ("low load": the request's
 * own cases no longer compete; other requests on the same testers still may). The first failure
 * is never hidden: the suite run's logs move to {@code tests/suite-run/} and its status, message
 * and log stay in the result as {@code suiteRun}. A case that passes alone is reported as pass
 * with {@code flaky=true} and the message "failed in the suite, passed alone" (as the SQL batch
 * re-run reports its cases); a case that fails again stays a failure. Not re-run: a case whose
 * suite-run logs say "found core file", a case the tester already ran more than once (run modes
 * with several attempts), anything that is not a plain {@code fail} (errors, build failures).
 * When more cases failed than the limit, none is re-run (a broken build, not flaky cases).
 */
public final class ShellRerun {

    public static final String SUITE_RUN_DIR = "suite-run";
    public static final String CORE_MARK = "found core file";

    private ShellRerun() {
    }

    /** True when the result is a candidate before its logs are looked at. */
    public static boolean isCandidate(JSONObject r) {
        return "shell".equals(r.optString("testType"))
            && "fail".equals(r.optString("status"))
            && r.optString("test", "").endsWith(".sh")
            && r.optInt("attempts", 1) <= 1
            && !r.has("suiteRun")
            && !r.optString("message", "").contains(CORE_MARK);
    }

    /** The candidates among results, or none when there are more than max (max 0: none). */
    public static List<JSONObject> select(List<JSONObject> results, int max) {
        List<JSONObject> out = new ArrayList<>();
        if (max <= 0) {
            return out;
        }
        synchronized (results) {
            for (JSONObject r : results) {
                if (isCandidate(r)) {
                    out.add(r);
                }
            }
        }
        if (out.size() > max) {
            out.clear();
        }
        return out;
    }

    /**
     * True when fileName is one of the case's files in the request's tests dir:
     * {@code <prefix>_<commitShort>_<testName>[.<attempt>].<ext>} (docker_opt_, result_, test_,
     * docker_script_opt_ ...).
     */
    public static boolean isCaseFile(String fileName, String commitShort, String testName) {
        String key = "_" + commitShort + "_" + testName + ".";
        int at = fileName.indexOf(key);
        if (at <= 0) {
            return false;
        }
        String rest = fileName.substring(at + key.length());
        return REST.matcher(rest).matches();
    }

    private static final Pattern REST = Pattern.compile("([0-9]+\\.)?[A-Za-z]+");

    /** Moves the case's files from testsDir into testsDir/suite-run; returns the moved paths. */
    public static List<Path> moveSuiteRunFiles(Path testsDir, String commitShort, String testName) throws IOException {
        List<Path> moved = new ArrayList<>();
        if (testsDir == null || !Files.isDirectory(testsDir)) {
            return moved;
        }
        Path dest = testsDir.resolve(SUITE_RUN_DIR);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(testsDir)) {
            for (Path p : ds) {
                if (Files.isRegularFile(p) && isCaseFile(p.getFileName().toString(), commitShort, testName)) {
                    Files.createDirectories(dest);
                    Path to = dest.resolve(p.getFileName().toString());
                    Files.move(p, to, StandardCopyOption.REPLACE_EXISTING);
                    moved.add(to);
                }
            }
        }
        return moved;
    }

    /** True when one of the files (logs, .result) holds the core-file mark. */
    public static boolean mentionsCore(List<Path> files) {
        for (Path p : files) {
            String n = p.getFileName().toString();
            if (!(n.endsWith(".log") || n.endsWith(".result"))) {
                continue;
            }
            try {
                if (new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1).contains(CORE_MARK)) {
                    return true;
                }
            } catch (IOException ignore) {
            }
        }
        return false;
    }

    /** The suite run's record: status, message and its log under suite-run/. */
    public static JSONObject suiteRecord(JSONObject r, Path testsDir) {
        JSONObject s = new JSONObject().put("status", r.optString("status")).put("message", r.optString("message", ""));
        String logPath = r.optString("logPath", "");
        if (!logPath.isEmpty() && testsDir != null) {
            Path name = java.nio.file.Paths.get(logPath).getFileName();
            if (name != null) {
                s.put("logPath", testsDir.resolve(SUITE_RUN_DIR).resolve(name.toString()).toString());
            }
        }
        if (r.has("attemptLogMetadata")) {
            s.put("attemptLogMetadata", r.get("attemptLogMetadata"));
        }
        return s;
    }

    /**
     * Writes the alone-run's outcome into the suite result r (in place): r keeps commit and test;
     * status, message, logs come from the alone run; suiteRun holds the first run.
     */
    public static void merge(JSONObject r, JSONObject suiteRun, JSONObject alone) {
        String aloneStatus = alone.optString("status", "unknown");
        String aloneMsg = alone.optString("message", "");
        String suiteMsg = suiteRun.optString("message", "");
        r.put("suiteRun", suiteRun);
        r.put("rerunAlone", aloneStatus);
        r.remove("logPath");
        r.remove("attemptLogMetadata");
        for (String k : new String[] {"logPath", "attemptLogMetadata", "storageRuns", "shellStorage"}) {
            if (alone.has(k)) {
                r.put(k, alone.get(k));
            }
        }
        if ("pass".equals(aloneStatus)) {
            r.put("status", "pass");
            r.put("flaky", true);
            r.put("message", "failed in the suite, passed alone" + (suiteMsg.isEmpty() ? "" : " (suite: " + suiteMsg + ")"));
        } else {
            r.put("status", "fail");
            r.put("message", "failed in the suite and alone (alone: " + aloneStatus
                + (aloneMsg.isEmpty() ? "" : ", " + aloneMsg) + ")" + (suiteMsg.isEmpty() ? "" : "; suite: " + suiteMsg));
        }
    }
}
