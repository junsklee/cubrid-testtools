package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The crashes of a run, by SUMMARY, for its report: how often, in which cases, and where the full archives are.
 * QAHome shows the crashes of the cases that count. The report also has those it cannot show: of a case whose
 * result did not count because its tester was not healthy, and those whose archive could not be kept.
 */
final class CrashReport {
    private static final int MOST_LISTED = 10;

    private static final class Group {
        int count;
        final Set<String> cases = new LinkedHashSet<>();
        final Set<String> archives = new LinkedHashSet<>();
    }

    private final Map<String, Group> bySummary = new LinkedHashMap<>();
    private final List<String> inFaults = new ArrayList<>();
    private final List<String> withoutArchive = new ArrayList<>();
    private int count;

    /** A journal entry; counts: whether the case's result counts, false after a system fault. */
    void add(JSONObject entry, boolean counts) {
        JSONObject result = entry.optJSONObject("result");
        JSONObject seen = result == null ? null : result.optJSONObject("regression");
        JSONArray crashes = seen == null ? null : seen.optJSONArray("crashes");
        String test = entry.optString("test");
        for (int i = 0; crashes != null && i < crashes.length(); i++) {
            JSONObject c = crashes.getJSONObject(i);
            String archive = c.optString("archive");
            String kept = c.optString("kept", "none");
            JSONArray keys = c.optJSONArray("keys");
            String what = keys == null || keys.length() == 0 ? "a crash without a SUMMARY" : keys.join("; ").replace("\"", "");
            count++;
            if ("none".equals(kept)) {
                withoutArchive.add(test + ": " + what + (c.optString("reason").isEmpty() ? "" : " (" + c.optString("reason") + ")"));
            }
            if (!counts) {
                inFaults.add(test + ": " + what + ("none".equals(kept) ? "" : ", " + where(seen, archive)));
            }
            Group g = bySummary.computeIfAbsent(what, k -> new Group());
            g.count++;
            g.cases.add(test + stall(seen));
            if ("full".equals(kept)) {
                g.archives.add(where(seen, archive));
            }
        }
    }

    /** Debug servers give up on waits of their own (a minute, five minutes): whoever looks at the crash should know of such a disk. */
    private static String stall(JSONObject seen) {
        JSONObject health = seen.optJSONObject("health");
        long limitMs = health == null ? 0 : health.optLong("diskStallMs");
        long ms = health == null ? 0 : health.optLong("diskSyncMaxMs");
        return limitMs > 0 && ms >= limitMs ? " (the disk stood still for " + ms / 1000 + " s while it ran)" : "";
    }

    private static String where(JSONObject seen, String archive) {
        JSONObject a = seen.optJSONObject("address");
        String host = a == null ? "" : a.optString("user") + "@" + a.optString("host") + ":" + a.optInt("port", 22) + " ";
        return host + "~/ERROR_BACKUP/" + archive + ".tar.gz";
    }

    int count() {
        return count;
    }

    /** Lines for the report. The ones that start with "Crash" need a look (run_shell_docker.sh mails the report). */
    String text() {
        StringBuilder b = new StringBuilder("Crashes found: ").append(count);
        if (count > 0) {
            b.append(", ").append(bySummary.size()).append(" different");
        }
        b.append('\n');
        for (Map.Entry<String, Group> e : bySummary.entrySet()) {
            Group g = e.getValue();
            b.append("  ").append(g.count).append("x ").append(e.getKey()).append('\n');
            list(b, "     full: ", g.archives);
            list(b, "     case: ", g.cases);
        }
        for (String s : inFaults) {
            b.append("Crash on a tester that was not healthy, not in QAHome: ").append(s).append('\n');
        }
        for (String s : withoutArchive) {
            b.append("Crash without an archive: ").append(s).append('\n');
        }
        return b.toString();
    }

    private static void list(StringBuilder b, String head, Set<String> all) {
        int n = 0;
        for (String s : all) {
            if (n++ == MOST_LISTED) {
                b.append("     ... and ").append(all.size() - MOST_LISTED).append(" more\n");
                return;
            }
            b.append(head).append(s).append('\n');
        }
    }
}
