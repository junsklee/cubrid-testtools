package com.navercorp.cubridqa.builder;

import com.navercorp.cubridqa.builder.exec.SqlBatch;
import java.nio.file.DirectoryStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * The full SQL suite of a request (sqlFullSuite: true): every case the SQL testcases repository has
 * under sql/ at the commit the request pinned (sql/**&#47;cases/&lt;name&gt;.sql, about 17,700 on develop),
 * as a regression SQL run takes the whole scenario directory. Listed from git, not a checkout, so
 * the list is the pinned commit's whatever the working tree holds.
 */
public final class SqlFullSuite {
    /** Request field: true runs every SQL case of the SQL testcases branch; 'tests' is then not needed. */
    public static final String REQUEST_FIELD = "sqlFullSuite";
    /** Optional request field: the top-level sql/ directories the suite is limited to. */
    public static final String DIRS_FIELD = "sqlSuiteDirs";
    /** The test path BuilderTask gives a shard ("sqlbatch:03"): not a case, never in results. */
    public static final String BATCH_TEST_PREFIX = "sqlbatch:";

    /** A top-level directory of sql/, as a request may name one in sqlSuiteDirs. */
    public static boolean isTopLevelDir(String dir) {
        return dir != null && dir.matches("sql/_[A-Za-z0-9_.-]+") && !dir.contains("..");
    }

    /** The top-level sql/ directory a case is in: sql/_01_object for sql/_01_object/.../cases/x.sql. */
    public static String topLevelDir(String casePath) {
        int second = casePath.indexOf('/', 4);
        return second < 0 ? casePath : casePath.substring(0, second);
    }

    /**
     * The unit a time-planned shard is made of: the case's first directory below its top-level one,
     * sql/_36_guava/cbrd_27299 for sql/_36_guava/cbrd_27299/cases/x.sql (sql/_01_x/cases for a case
     * right under a top-level directory). On func45's suite the largest unit is 2.4 min of case
     * time, against 9.9 min for the largest top-level directory.
     */
    public static String unitOf(String casePath) {
        String[] p = casePath.split("/");
        if (p.length < 4) {
            return topLevelDir(casePath);
        }
        return p[0] + "/" + p[1] + "/" + p[2];
    }

    /** One shard: whole top-level directories (or, time-planned, units below them), run as one CTP SQL run. */
    public static final class Shard {
        public final int index;          // 1-based
        public final int of;
        public final List<String> dirs;  // sorted: sql/_x, or sql/_x/y when only part of sql/_x is in this shard
        public final List<String> cases; // sorted
        /** Predicted wall time of the shard (case times + fixed cost), -1 when not planned by time. */
        public final long predictedMs;

        Shard(int index, int of, List<String> dirs, List<String> cases) {
            this(index, of, dirs, cases, -1);
        }

        Shard(int index, int of, List<String> dirs, List<String> cases, long predictedMs) {
            this.index = index;
            this.of = of;
            this.dirs = Collections.unmodifiableList(dirs);
            this.cases = Collections.unmodifiableList(cases);
            this.predictedMs = predictedMs;
        }

        /** "03of10": names its test, logs and container. */
        public String label() {
            int width = String.valueOf(of).length();
            return String.format("%0" + width + "dof%d", index, of);
        }
    }

    /**
     * cases split into at most shards shards of whole top-level directories, the largest directory
     * first into the shard with the fewest cases (gha-ci splits by directory as well, in name order;
     * by size the longest shard is shorter). Empty shards are dropped.
     */
    public static List<Shard> planShards(Collection<String> cases, int shards) {
        Map<String, List<String>> byDir = new TreeMap<>();
        for (String c : cases) {
            byDir.computeIfAbsent(topLevelDir(c), k -> new ArrayList<>()).add(c);
        }
        List<Map.Entry<String, List<String>>> units = new ArrayList<>(byDir.entrySet());
        units.sort(Comparator.<Map.Entry<String, List<String>>>comparingInt(e -> e.getValue().size()).reversed()
            .thenComparing(Map.Entry::getKey));
        int n = Math.max(1, Math.min(shards, units.size()));
        List<List<String>> dirs = new ArrayList<>();
        List<List<String>> members = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            dirs.add(new ArrayList<>());
            members.add(new ArrayList<>());
        }
        for (Map.Entry<String, List<String>> unit : units) {
            int best = 0;
            for (int i = 1; i < n; i++) {
                if (members.get(i).size() < members.get(best).size()) {
                    best = i;
                }
            }
            dirs.get(best).add(unit.getKey());
            members.get(best).addAll(unit.getValue());
        }
        List<Shard> plan = new ArrayList<>();
        int count = 0;
        for (List<String> m : members) {
            if (!m.isEmpty()) {
                count++;
            }
        }
        int index = 0;
        for (int i = 0; i < n; i++) {
            if (members.get(i).isEmpty()) {
                continue;
            }
            Collections.sort(dirs.get(i));
            Collections.sort(members.get(i));
            plan.add(new Shard(++index, count, dirs.get(i), members.get(i)));
        }
        return plan;
    }

    /** A shard's fixed cost besides its cases (DB creation, CTP start and stop): 65-96 s on func45, 14 December. */
    public static final long SHARD_FIXED_MS = 70_000;
    /** A case's time when no run has timed it and nothing else is known (func45's mean, 14 December: 128 ms). */
    public static final long DEFAULT_CASE_MS = 130;

    /**
     * sql_batch_plan=time: the cases' units (unitOf) into at most shards shards by predicted time,
     * the longest unit first into the shard with the least time so far (LPT). A case's time is its
     * time in caseMs, else the mean of caseMs, else DEFAULT_CASE_MS. A top-level directory whose
     * units all fall into one shard is named whole. The shards come longest first, labelled in that
     * order, each with its predicted wall time (case times + SHARD_FIXED_MS): run in label order,
     * the longest start first. One shard per slot is the best count: on func45's suite each extra
     * shard costs its fixed time and the history predicts unit times within about 7%.
     */
    public static List<Shard> planShardsByTime(Collection<String> cases, int shards, Map<String, Long> caseMs) {
        Map<String, Long> known = caseMs == null ? Collections.<String, Long>emptyMap() : caseMs;
        long fallback = DEFAULT_CASE_MS;
        if (!known.isEmpty()) {
            long sum = 0;
            for (long v : known.values()) sum += v;
            fallback = Math.max(1, sum / known.size());
        }
        Map<String, List<String>> byUnit = new TreeMap<>();
        Map<String, Long> unitMs = new HashMap<>();
        Map<String, Integer> unitsPerTop = new HashMap<>();
        for (String c : cases) {
            String u = unitOf(c);
            if (!byUnit.containsKey(u)) {
                unitsPerTop.merge(topLevelDir(c), 1, Integer::sum);
            }
            byUnit.computeIfAbsent(u, k -> new ArrayList<>()).add(c);
            Long t = known.get(c);
            unitMs.merge(u, t != null && t >= 0 ? t : fallback, Long::sum);
        }
        List<String> units = new ArrayList<>(byUnit.keySet());
        units.sort(Comparator.comparingLong((String u) -> unitMs.get(u)).reversed().thenComparing(u -> u));
        int n = Math.max(1, Math.min(shards, units.size()));
        long[] load = new long[n];
        List<List<String>> unitBins = new ArrayList<>();
        for (int i = 0; i < n; i++) unitBins.add(new ArrayList<>());
        for (String u : units) {
            int best = 0;
            for (int i = 1; i < n; i++) {
                if (load[i] < load[best]) best = i;
            }
            load[best] += unitMs.get(u);
            unitBins.get(best).add(u);
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!unitBins.get(i).isEmpty()) order.add(i);
        }
        order.sort(Comparator.comparingLong((Integer i) -> load[i]).reversed());
        List<Shard> plan = new ArrayList<>();
        int index = 0;
        for (int i : order) {
            Map<String, Integer> perTop = new HashMap<>();
            for (String u : unitBins.get(i)) perTop.merge(topLevelDir(u), 1, Integer::sum);
            java.util.TreeSet<String> dirs = new java.util.TreeSet<>();
            List<String> members = new ArrayList<>();
            for (String u : unitBins.get(i)) {
                String top = topLevelDir(u);
                dirs.add(perTop.get(top).equals(unitsPerTop.get(top)) ? top : u);
                members.addAll(byUnit.get(u));
            }
            Collections.sort(members);
            plan.add(new Shard(++index, order.size(), new ArrayList<>(dirs), members, load[i] + SHARD_FIXED_MS));
        }
        return plan;
    }

    /**
     * Read one prior run's batch artifacts. Change dispatch order only, preserving shard labels,
     * membership, order within a shard, and the mapping used for reruns. Estimate new cases with
     * the global mean. Ambiguous profiles (e.g. two builds) leave the existing plan intact.
     */
    public static int orderByHistory(List<Shard> plan, Path directory) throws IOException {
        Map<String, Long> times = new HashMap<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + SqlBatch.VERDICTS_SUFFIX)) {
            for (Path file : files) {
                String data = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                for (SqlBatch.Verdict v : SqlBatch.fromTsv(data).values()) {
                    if (v.ms < 0 || v.ms > TimeUnit.DAYS.toMillis(1) || times.put(v.path, v.ms) != null) {
                        throw new IllegalArgumentException("Invalid or repeated timing for " + v.path);
                    }
                }
            }
        }
        int matched = 0;
        long sum = 0;
        for (Shard shard : plan) {
            for (String path : shard.cases) {
                Long ms = times.get(path);
                if (ms != null) {
                    matched++;
                    sum += ms;
                }
            }
        }
        if (matched == 0 || sum == 0) return matched;
        long estimate = sum / matched;
        Map<Shard, Long> costs = new HashMap<>();
        for (Shard shard : plan) {
            long cost = 0;
            for (String path : shard.cases) cost += times.getOrDefault(path, estimate);
            costs.put(shard, cost);
        }
        plan.sort(Comparator.comparingLong((Shard shard) -> costs.get(shard)).reversed());
        return matched;
    }

    /** cases limited to the top-level directories dirs (all of them when dirs is empty). */
    public static List<String> limitTo(List<String> cases, Collection<String> dirs) {
        if (dirs == null || dirs.isEmpty()) {
            return cases;
        }
        List<String> kept = new ArrayList<>();
        for (String c : cases) {
            if (dirs.contains(topLevelDir(c))) {
                kept.add(c);
            }
        }
        return kept;
    }

    private SqlFullSuite() {}

    /** The SQL cases of repo at commit, sorted. Throws when git cannot list them or there are none. */
    public static List<String> listCases(File repo, String commit) throws IOException, InterruptedException {
        if (commit == null || !commit.matches("[0-9a-fA-F]{7,40}")) {
            throw new IllegalArgumentException("Not a commit: " + commit);
        }
        // To a file, not a pipe: reading the pipe to its end would wait for git however long it
        // hangs (a lock, a slow disk), and the request holds the Builder's only slot meanwhile
        File listing = File.createTempFile("sql_full_suite_", ".lst");
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "ls-tree", "-r", "-z", "--name-only", commit, "--", "sql/");
            pb.directory(repo);
            pb.redirectOutput(listing);
            pb.redirectError(ProcessBuilder.Redirect.appendTo(new File("/dev/null")));
            Process p = pb.start();
            if (!p.waitFor(2, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new IOException("git ls-tree timed out in " + repo);
            }
            if (p.exitValue() != 0) {
                throw new IOException("git ls-tree " + commit + " failed in " + repo + " (exit " + p.exitValue() + ")");
            }
            List<String> cases = casesOf(new String(Files.readAllBytes(listing.toPath()), StandardCharsets.UTF_8));
            if (cases.isEmpty()) {
                throw new IOException("No SQL cases (sql/**/cases/*.sql) at " + commit + " in " + repo);
            }
            return cases;
        } finally {
            Files.deleteIfExists(listing.toPath());
        }
    }

    /** The case paths among NUL-separated repository paths, sorted. */
    static List<String> casesOf(String nulSeparatedPaths) {
        List<String> cases = new ArrayList<>();
        for (String path : nulSeparatedPaths.split("\0")) {
            if (!path.isEmpty() && Builder.isAllowedSqlTestPath(path) && path.indexOf('\n') < 0) {
                cases.add(path);
            }
        }
        Collections.sort(cases);
        return cases;
    }
}
