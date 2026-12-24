package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What a run took, for its report: per phase the time and how many cases ran at once; per tester its results, its
 * system faults, the least free disk space and the longest wait for the disk that a case saw, and whether the
 * testers' cases ran in the same test image (docker_test_image is a tag that moves); why cases had
 * system faults: reasons that differ in their numbers only count as one, in the words of the first; and which cases
 * passed without any check. Counted from the ledger's entries, so a restarted runner reports the whole run.
 */
final class RunNumbers {
    private static final int MOST_REASONS = 10;
    private static final int MOST_UNCHECKED = 50;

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
        /** The first digits of the ids of the test images its cases ran in. */
        final Set<String> images = new TreeSet<>();
    }

    private static final class Reason {
        final String first;
        int count;
        boolean differ;

        Reason(String first) {
            this.first = first;
        }
    }

    private final Map<Judge.Phase, Part> parts = new TreeMap<>();
    private final Map<String, Tester> testers = new TreeMap<>();
    private final Map<String, Reason> reasons = new LinkedHashMap<>();
    /** Cases whose last result has neither an OK nor a NOK. CTP counts that as passed, and QAHome shows a plain OK. */
    private final Set<String> unchecked = new TreeSet<>();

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
        String image = seen == null ? "" : seen.optString("image");
        if (!image.isEmpty()) t.images.add(image.replaceFirst(".*_", ""));
        if (fault != null) {
            t.faults++;
            String text = fault.replaceAll("\\s+", " ");
            Reason r = reasons.computeIfAbsent(text.replaceAll("[0-9]+", "N"), k -> new Reason(text));
            r.count++;
            r.differ |= !r.first.equals(text);
        } else if (result != null) {
            String test = result.optString("test", entry.optString("test"));
            if (result.optBoolean("passWithoutOk")) unchecked.add(test);
            else unchecked.remove(test);
        }
    }

    String text() {
        StringBuilder b = new StringBuilder();
        if (!unchecked.isEmpty()) {
            b.append("Passed without any check: ").append(unchecked.size()).append('\n');
            for (String t : new ArrayList<>(unchecked).subList(0, Math.min(MOST_UNCHECKED, unchecked.size()))) b.append("  ").append(t).append('\n');
            if (unchecked.size() > MOST_UNCHECKED) b.append("  and ").append(unchecked.size() - MOST_UNCHECKED).append(" more\n");
        }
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
        Set<String> images = new TreeSet<>();
        StringBuilder where = new StringBuilder();
        for (Map.Entry<String, Tester> e : testers.entrySet()) {
            if (e.getValue().images.isEmpty()) continue;
            images.addAll(e.getValue().images);
            where.append(where.length() == 0 ? "" : ", ").append(e.getKey()).append(' ').append(String.join(" and ", e.getValue().images));
        }
        if (images.size() > 1) {
            b.append("Configuration: the cases ran in different test images (docker_test_image of the testers): ").append(where).append('\n');
        }
        List<Reason> why = new ArrayList<>(reasons.values());
        why.sort((x, y) -> y.count - x.count);
        for (Reason r : why.subList(0, Math.min(MOST_REASONS, why.size()))) {
            b.append("System fault, ").append(r.count).append(r.differ ? "x, the first: " : "x: ").append(r.first).append('\n');
        }
        if (why.size() > MOST_REASONS) b.append("System faults: ").append(why.size() - MOST_REASONS).append(" more reasons\n");
        return b.toString();
    }
}
