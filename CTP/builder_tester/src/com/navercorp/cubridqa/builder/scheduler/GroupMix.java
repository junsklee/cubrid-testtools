package com.navercorp.cubridqa.builder.scheduler;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * Work groups of a request's tests (scheduling_groups_file) and the share each group should hold
 * of the request's running tests (scheduling_order=groups).
 *
 * <p>The file is a CSV whose header names the columns {@code case} (exact test path, as the
 * request lists it, e.g. {@code shell/_06_issues/.../cases/x.sh}) and {@code group}; other columns
 * are ignored. A test missing from the file is in group {@value #UNKNOWN}.</p>
 *
 * <p>Deficit of a group = (its remaining predicted test-seconds / all remaining predicted
 * test-seconds) x cap - its tests in flight. Remaining = predicted seconds of its pending tests plus,
 * for each of its tests in flight, predicted seconds less elapsed seconds (at least 0). Predicted
 * seconds are the scheduler's own prediction (TestInstance), the same input longest-first uses; the
 * file supplies only the group. Shares are work shares, never slot or memory reservations: every
 * fit check stays where it was.</p>
 *
 * <p>Thread-safety: the caller synchronizes (SchedulerService).</p>
 */
public final class GroupMix {

    public static final String UNKNOWN = "unknown";

    private final Map<String, String> groupOf;
    private final String source;
    private final LongSupplier clockMs;
    private final Map<String, Long> pendingMs = new TreeMap<>();
    private final Map<String, Integer> pendingCount = new TreeMap<>();
    private final IdentityHashMap<TestInstance, Long> inFlightSince = new IdentityHashMap<>();
    private final Map<String, Integer> inFlight = new TreeMap<>();

    public GroupMix(Map<String, String> groupOf, String source, LongSupplier clockMs) {
        this.groupOf = new HashMap<>(groupOf);
        this.source = source;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    /** Reads a groups CSV (header with {@code case} and {@code group}). */
    public static GroupMix load(String file) throws IOException {
        Path p = Paths.get(file);
        byte[] bytes = Files.readAllBytes(p);
        Map<String, String> map = new HashMap<>();
        try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            String header = r.readLine();
            if (header == null) {
                throw new IOException("empty groups file " + file);
            }
            String[] cols = header.trim().split(",", -1);
            int caseCol = -1;
            int groupCol = -1;
            for (int i = 0; i < cols.length; i++) {
                if ("case".equals(cols[i].trim())) {
                    caseCol = i;
                } else if ("group".equals(cols[i].trim())) {
                    groupCol = i;
                }
            }
            if (caseCol < 0 || groupCol < 0) {
                throw new IOException("groups file " + file + " needs the columns case and group");
            }
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split(",", -1);
                if (f.length <= Math.max(caseCol, groupCol)) {
                    continue;
                }
                String path = f[caseCol].trim();
                String group = f[groupCol].trim();
                if (path.isEmpty() || group.isEmpty()) {
                    continue;
                }
                String known = map.put(path, group);
                if (known != null && !known.equals(group)) {
                    map.put(path, UNKNOWN);  // conflicting rows: conservative
                }
            }
        }
        return new GroupMix(map, file + " sha256 " + sha256(bytes) + ", " + map.size() + " paths", null);
    }

    private static String sha256(byte[] bytes) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return "?";
        }
    }

    public String getSource() {
        return source;
    }

    public String groupOf(TestInstance t) {
        String g = groupOf.get(t.getTestKey());
        return g != null ? g : UNKNOWN;
    }

    /** A test joins the pending tests (offered, or offered back). */
    public void pending(TestInstance t) {
        if (inFlightSince.containsKey(t)) {
            finished(t);  // offered back after its placement was lost
        }
        String g = groupOf(t);
        pendingMs.merge(g, Math.max(0L, t.getPredictedDurationMs()), Long::sum);
        pendingCount.merge(g, 1, Integer::sum);
    }

    /** A pending test was assigned: it is in flight from now on. */
    public void dispatched(TestInstance t) {
        String g = groupOf(t);
        if (pendingCount.getOrDefault(g, 0) > 0) {
            pendingMs.merge(g, -Math.max(0L, t.getPredictedDurationMs()), Long::sum);
            pendingCount.merge(g, -1, Integer::sum);
        }
        if (inFlightSince.put(t, clockMs.getAsLong()) == null) {
            inFlight.merge(g, 1, Integer::sum);
        }
    }

    /** A test in flight ended (any outcome). Unknown or repeated calls are ignored. */
    public void finished(TestInstance t) {
        if (inFlightSince.remove(t) != null) {
            inFlight.merge(groupOf(t), -1, Integer::sum);
        }
    }

    /** Every pending test was removed (drain). */
    public void clearPending() {
        pendingMs.clear();
        pendingCount.clear();
    }

    public int pendingCount(String group) {
        return pendingCount.getOrDefault(group, 0);
    }

    public int inFlight(String group) {
        return inFlight.getOrDefault(group, 0);
    }

    /** Deficit per group (every group with pending or in-flight tests), by group name. */
    public Map<String, Double> deficits(int cap) {
        long now = clockMs.getAsLong();
        Map<String, Double> remaining = new TreeMap<>();
        for (Map.Entry<String, Long> e : pendingMs.entrySet()) {
            if (pendingCount.getOrDefault(e.getKey(), 0) > 0) {
                remaining.merge(e.getKey(), (double) Math.max(0L, e.getValue()), Double::sum);
            }
        }
        for (Map.Entry<TestInstance, Long> e : inFlightSince.entrySet()) {
            long left = Math.max(0L, e.getKey().getPredictedDurationMs() - (now - e.getValue()));
            remaining.merge(groupOf(e.getKey()), (double) left, Double::sum);
        }
        double total = 0.0;
        for (double v : remaining.values()) {
            total += v;
        }
        Map<String, Double> out = new TreeMap<>();
        for (Map.Entry<String, Double> e : remaining.entrySet()) {
            double share = total > 0.0 ? e.getValue() / total : 0.0;
            out.put(e.getKey(), share * Math.max(1, cap) - inFlight(e.getKey()));
        }
        for (Map.Entry<String, Integer> e : pendingCount.entrySet()) {
            if (e.getValue() > 0 && !out.containsKey(e.getKey())) {
                out.put(e.getKey(), -inFlight(e.getKey()) + 0.0);  // pending, all predicted 0 s
            }
        }
        return out;
    }

    /** Groups with pending tests, largest deficit first, ties by group name. */
    public List<String> order(Map<String, Double> deficits) {
        List<String> groups = new ArrayList<>();
        for (String g : deficits.keySet()) {
            if (pendingCount(g) > 0) {
                groups.add(g);
            }
        }
        Collections.sort(groups, (a, b) -> {
            int c = Double.compare(deficits.get(b), deficits.get(a));
            return c != 0 ? c : a.compareTo(b);
        });
        return groups;
    }

    /** "light=2.41 regular=-0.30 ..." */
    public static String format(Map<String, Double> deficits) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Double> e : deficits.entrySet()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(e.getKey()).append('=').append(String.format("%.2f", e.getValue()));
        }
        return sb.toString();
    }

    /** Pending tests and predicted test-seconds per group, with shares (request start). */
    public String summary() {
        long total = 0L;
        for (Map.Entry<String, Long> e : pendingMs.entrySet()) {
            total += Math.max(0L, e.getValue());
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : pendingCount.entrySet()) {
            if (e.getValue() <= 0) {
                continue;
            }
            long ms = Math.max(0L, pendingMs.getOrDefault(e.getKey(), 0L));
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(String.format("%s %d tests %.0f s (%.2f%%)", e.getKey(), e.getValue(), ms / 1000.0,
                total > 0 ? 100.0 * ms / total : 0.0));
        }
        return sb.toString();
    }
}
