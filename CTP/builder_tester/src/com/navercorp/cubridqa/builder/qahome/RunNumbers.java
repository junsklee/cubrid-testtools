package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a run took, for its report: per phase the time and how many cases ran at once; per tester its results, its
 * system faults, the least free disk space and the longest wait for the disk that a case saw; and why cases had
 * system faults. Counted from the ledger's entries, so a restarted runner reports the whole run.
 */
final class RunNumbers {
    private static final int MOST_REASONS = 10;

    private static final class Part {
        int results;
        long first = Long.MAX_VALUE;
        long last;
        long caseMs;
    }

    private static final class Tester {
        int results;
        int faults;
        int stopped;
        long freeMb = -1;
        long syncMs;
    }

    private final Map<Judge.Phase, Part> parts = new TreeMap<>();
    private final Map<String, Tester> testers = new TreeMap<>();
    private final Map<String, Integer> reasons = new LinkedHashMap<>();

    /** A journal entry; fault: why its result does not count, or null. */
    void add(Judge.Phase phase, JSONObject entry, String fault) {
        JSONObject result = entry.optJSONObject("result");
        JSONObject seen = result == null ? null : result.optJSONObject("regression");
        long ms = seen == null ? 0 : seen.optLong("elapseMs");
        long at = entry.optLong("at");
        if (phase != null && at > 0) {
            Part p = parts.computeIfAbsent(phase, k -> new Part());
            p.results++;
            p.first = Math.min(p.first, at - ms);
            p.last = Math.max(p.last, at);
            p.caseMs += ms;
        }
        Tester t = testers.computeIfAbsent(entry.optString("node", "?"), k -> new Tester());
        t.results++;
        if (result != null) t.stopped += result.optInt("memoryEvictions");
        JSONObject health = seen == null ? null : seen.optJSONObject("health");
        if (health != null) {
            long free = health.optLong("diskFreeMinMb", -1);
            if (free >= 0) t.freeMb = t.freeMb < 0 ? free : Math.min(t.freeMb, free);
            t.syncMs = Math.max(t.syncMs, health.optLong("diskSyncMaxMs"));
        }
        if (fault != null) {
            t.faults++;
            reasons.merge(fault.replaceAll("\\s+", " ").replaceAll("[0-9]+", "N"), 1, Integer::sum);
        }
    }

    String text() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Judge.Phase, Part> e : parts.entrySet()) {
            Part p = e.getValue();
            long took = Math.max(1, p.last - p.first);
            b.append(e.getKey() == Judge.Phase.ALONE ? "Alone: " : "Suite: ").append(p.results).append(" results in ")
                .append(BuilderRun.minutes(took)).append(" (").append(BuilderRun.stamp(p.first)).append(" to ").append(BuilderRun.stamp(p.last))
                .append("), ").append(String.format(Locale.ROOT, "%.1f", (double) p.caseMs / took)).append(" cases at once on average\n");
        }
        for (Map.Entry<String, Tester> e : testers.entrySet()) {
            Tester t = e.getValue();
            b.append("On ").append(e.getKey()).append(": ").append(t.results).append(" results, ").append(t.faults).append(" system faults");
            if (t.stopped > 0) b.append(", ").append(t.stopped).append(" case(s) stopped for memory and run again");
            if (t.freeMb >= 0) b.append("; least free disk ").append(t.freeMb).append(" MB");
            b.append("; longest wait for the disk ").append(t.syncMs).append(" ms\n");
        }
        List<Map.Entry<String, Integer>> why = new ArrayList<>(reasons.entrySet());
        why.sort((x, y) -> y.getValue() - x.getValue());
        for (int i = 0; i < why.size() && i < MOST_REASONS; i++) {
            b.append("System fault, ").append(why.get(i).getValue()).append("x: ").append(why.get(i).getKey()).append('\n');
        }
        if (why.size() > MOST_REASONS) b.append("System faults: ").append(why.size() - MOST_REASONS).append(" more reasons\n");
        return b.toString();
    }
}
