package com.navercorp.cubridqa.builder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The SQL cases' times, as full-suite shards measured them (one file a build type: a debug build
 * runs the same case several times slower). A line is "repository path TAB milliseconds". After each
 * full suite the builder folds in the times its shards reported (half the old value, half the new),
 * and the next suite plans its shards by them (SqlFullSuite.planShardsByTime). On func45 the
 * times of one second-level directory differed by at most about 7% between two runs of 14 December.
 */
public final class SqlCaseTimes {
    private static final Object LOCK = new Object();
    /** The line holding the largest shard memory peak measured (MiB), for SqlShardCount. */
    static final String SHARD_PEAK_KEY = "#shard_peak_mem_mb";
    /** The line holding a typical shard's memory peak (MiB): the mean of a run's shard peaks, folded like a case time. */
    static final String SHARD_TYPICAL_KEY = "#shard_typical_mem_mb";

    private SqlCaseTimes() {}

    /** The file for a build type next to base (base itself names the release one). */
    public static Path fileFor(Path base, String buildType) {
        String type = buildType == null ? "release" : buildType.toLowerCase(java.util.Locale.ROOT);
        if (base == null || "release".equals(type) || !type.matches("[a-z0-9_]+")) {
            return base;
        }
        String name = base.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String renamed = dot > 0 ? name.substring(0, dot) + "_" + type + name.substring(dot) : name + "_" + type;
        return base.resolveSibling(renamed);
    }

    /** The times in file; empty when it does not exist. Lines that do not parse are skipped. */
    public static Map<String, Long> load(Path file) throws IOException {
        Map<String, Long> times = new HashMap<>();
        if (file == null || !Files.isRegularFile(file)) {
            return times;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            String path = line.substring(0, tab);
            if (!Builder.isAllowedSqlTestPath(path)) continue;
            try {
                long ms = Long.parseLong(line.substring(tab + 1).trim());
                if (ms >= 0 && ms <= 86_400_000L) times.put(path, ms);
            } catch (NumberFormatException ignore) {
                // skipped
            }
        }
        return times;
    }

    /** The shard memory peak kept in file (MiB), -1 when none. */
    public static long loadShardPeakMb(Path file) throws IOException {
        return loadKey(file, SHARD_PEAK_KEY);
    }

    /** The typical shard memory peak kept in file (MiB), -1 when none. */
    public static long loadShardTypicalMb(Path file) throws IOException {
        return loadKey(file, SHARD_TYPICAL_KEY);
    }

    private static long loadKey(Path file, String key) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return -1;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.startsWith(key + "\t")) {
                try {
                    return Long.parseLong(line.substring(key.length() + 1).trim());
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    public static int update(Path file, Map<String, Long> observed) throws IOException {
        return update(file, observed, -1);
    }

    /**
     * Folds observed into file: a known case becomes (old + new) / 2, a new one its observed time.
     * shardPeakMb (&gt; 0): the largest shard memory of this run; the kept value becomes the larger
     * of it and (old + it) / 2, so it never falls under what was just measured. Written to a
     * temporary file and moved into place, so a reader never sees half a file. Returns the number
     * of cases in the file afterwards.
     */
    public static int update(Path file, Map<String, Long> observed, long shardPeakMb) throws IOException {
        return update(file, observed, shardPeakMb, -1);
    }

    /**
     * As {@link #update(Path, Map, long)}; shardTypicalMb (&gt; 0): the mean of this run's shard
     * peaks, folded as (old + new) / 2.
     */
    public static int update(Path file, Map<String, Long> observed, long shardPeakMb, long shardTypicalMb) throws IOException {
        if (file == null || ((observed == null || observed.isEmpty()) && shardPeakMb <= 0 && shardTypicalMb <= 0)) {
            return 0;
        }
        synchronized (LOCK) {
            long peak = loadShardPeakMb(file);
            if (shardPeakMb > 0) {
                peak = peak > 0 ? Math.max(shardPeakMb, (peak + shardPeakMb + 1) / 2) : shardPeakMb;
            }
            long typical = loadShardTypicalMb(file);
            if (shardTypicalMb > 0) {
                typical = typical > 0 ? (typical + shardTypicalMb + 1) / 2 : shardTypicalMb;
            }
            Map<String, Long> times = new TreeMap<>(load(file));
            if (observed == null) observed = Collections.emptyMap();
            for (Map.Entry<String, Long> e : observed.entrySet()) {
                Long ms = e.getValue();
                if (ms == null || ms < 0 || !Builder.isAllowedSqlTestPath(e.getKey())) continue;
                Long old = times.get(e.getKey());
                times.put(e.getKey(), old == null ? ms : (old + ms + 1) / 2);
            }
            List<String> lines = new ArrayList<>(times.size() + 2);
            if (peak > 0) {
                lines.add(SHARD_PEAK_KEY + "\t" + peak);
            }
            if (typical > 0) {
                lines.add(SHARD_TYPICAL_KEY + "\t" + typical);
            }
            for (Map.Entry<String, Long> e : times.entrySet()) {
                lines.add(e.getKey() + "\t" + e.getValue());
            }
            Path dir = file.toAbsolutePath().getParent();
            if (dir != null) Files.createDirectories(dir);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return times.size();
        }
    }

    /** An unmodifiable empty map, for callers without history. */
    public static Map<String, Long> none() {
        return Collections.emptyMap();
    }
}
