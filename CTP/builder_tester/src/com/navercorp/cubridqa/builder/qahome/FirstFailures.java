package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Cases that failed beside others and passed alone. QAHome shows them as passed, with their first run in shell_retry_log, and a real
 * race in the server looks the same as a busy disk. So the report names each of them with its history: how often that happened in the
 * runs before. The history is one line for each run in the runner's state directory.
 */
final class FirstFailures {
    static final String FILE = "first_failures.jsonl";
    /** These last runs of the same build type are compared with those before them, so many at most. */
    private static final int LATE = 5, BEFORE = 20;

    private FirstFailures() {
    }

    /** Lines for the report, those that came more often lately first; empty when there is no such case. */
    static String text(File stateRoot, String run, String buildType, Collection<String> cases) {
        if (cases.isEmpty()) return "";
        List<Set<String>> earlier = earlier(stateRoot, run, buildType);
        List<String> more = new ArrayList<>(), others = new ArrayList<>();
        for (String c : cases) {
            int late = 0, lateRuns = 1, before = 0, beforeRuns = 0;   // this run is one of the late ones
            for (int i = 0; i < earlier.size() && i < LATE - 1 + BEFORE; i++) {
                boolean had = earlier.get(i).contains(c);
                if (i < LATE - 1) {
                    lateRuns++;
                    if (had) late++;
                } else {
                    beforeRuns++;
                    if (had) before++;
                }
            }
            late++;
            boolean often = late >= 3 && beforeRuns >= LATE && (double) late / lateRuns >= 3.0 * before / beforeRuns;
            (often ? more : others).add("  " + c + ": in " + late + " of the last " + lateRuns + " run(s)" + (beforeRuns == 0 ? "" : ", " + before + " of the "
                + beforeRuns + " before") + (often ? "; MORE OFTEN THAN BEFORE: a race in the server looks like this" : ""));
        }
        more.addAll(others);
        return "Failed first, passed alone: " + cases.size() + " case(s)\n" + String.join("\n", more) + "\n";
    }

    /** The runs of the same build type, the last one first. */
    private static List<Set<String>> earlier(File stateRoot, String run, String buildType) {
        List<Set<String>> runs = new ArrayList<>();
        File file = new File(stateRoot, FILE);
        if (!file.isFile()) return runs;
        try {
            for (String line : new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).split("\n")) {
                try {
                    JSONObject o = new JSONObject(line);
                    if (!buildType.equals(o.getString("type")) || run.equals(o.getString("run"))) continue;
                    Set<String> cases = new HashSet<>();
                    for (Object c : o.getJSONArray("cases")) cases.add(String.valueOf(c));
                    runs.add(cases);
                } catch (RuntimeException broken) {
                    // a line that a full disk cut
                }
            }
        } catch (IOException e) {
            return new ArrayList<>();
        }
        Collections.reverse(runs);
        return runs;
    }

    /** Keeps the run's cases for the reports to come; once for each run. */
    static void keep(File stateRoot, String run, String buildType, String build, Collection<String> cases) throws IOException {
        File file = new File(stateRoot, FILE);
        String key = "\"run\":" + JSONObject.quote(run);
        String before = file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : "";
        if (before.contains(key)) return;
        JSONObject line = new JSONObject().put("run", run).put("type", buildType).put("build", build).put("cases", new JSONArray(cases));
        String cut = before.isEmpty() || before.endsWith("\n") ? "" : "\n";   // a line that a full disk cut must not take this one with it
        Files.write(file.toPath(), (cut + line + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
