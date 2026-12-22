package com.navercorp.cubridqa.builder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * How many shards a full SQL suite is cut into, and how many each tester runs at once, decided when
 * the suite starts (sql_batch_plan=time, sql_batch_shards=0). A shard runs one case at a time, so it
 * is one test to its tester: it takes one of the tester's slots, and its memory is the shard's
 * (one CUBRID server, a broker and CTP for the shard's whole run). The count is the smallest of:
 * <ul>
 * <li>the slots the testers have free (max_concurrent_tests_* minus what runs),</li>
 * <li>the shards their free memory holds (MemAvailable less a 2 GiB reserve, over a shard's memory:
 *     the largest shard peak measured so far x 1.25, at most sql_batch_shard_mem_mb (the shard
 *     container's hard limit), or that limit before any peak was measured; with
 *     sql_batch_count_typical_peak=true and a typical peak measured, one shard at that and every
 *     other at the typical peak x 1.10, see {@link #typicalMemMb}),</li>
 * <li>the shards their admission bookkeeping takes (/health?fitMemMb=...: the tester books each
 *     shard at the demand the builder sends, see {@link #shardDemand}, and a newcomer must find it
 *     plus a margin free; on func45 on 16 December that took 5 shards of 4,096 MiB at confidence 0
 *     while MemAvailable held 6, and the 6th waited 7.5 min); a tester that does not answer it
 *     (older code) is not limited by it,</li>
 * <li>the shards the work is worth: one per MIN_SHARD_CASE_MS of predicted case time. Each shard
 *     costs about 70 s of setup and writes a new database (768 MB with sql.conf's createdb options);
 *     on func45's suite of 14 December more than about 11 shards bring nothing (5.1 min whatever
 *     the slots: the largest directory unit sets it), only more setup and disk writes,</li>
 * <li>the number of units (SqlFullSuite.unitOf) and sql_batch_max_shards.</li>
 * </ul>
 * At least one shard always runs: a tester with no free slot or memory still queues it.
 */
public final class SqlShardCount {
    /** A shard is worth its fixed cost from three times that much case time on. */
    public static final long MIN_SHARD_CASE_MS = 3 * SqlFullSuite.SHARD_FIXED_MS;
    /** Memory left to the host and the tester's other work when counting shards. */
    public static final long MEM_RESERVE_MB = 2048;
    /** Margin on the largest shard peak measured so far. */
    public static final double PEAK_MARGIN = 1.25;
    /** Margin on the typical shard peak (sql_batch_count_typical_peak). */
    public static final double TYPICAL_MARGIN = 1.10;

    /** One tester as its /health reported it; -1 = not reported. */
    public static final class Tester {
        public final String name;
        public final int slotLimit;      // max_concurrent_tests (peak) of the tester
        public final int running;
        public final long memAvailMb;
        /** Shards the tester's admission would take now (/health admission.fits); -1 = not reported. */
        public final int admitFits;

        public Tester(String name, int slotLimit, int running, long memAvailMb) {
            this(name, slotLimit, running, memAvailMb, -1);
        }

        public Tester(String name, int slotLimit, int running, long memAvailMb, int admitFits) {
            this.name = name;
            this.slotLimit = slotLimit;
            this.running = running;
            this.memAvailMb = memAvailMb;
            this.admitFits = admitFits;
        }

        int freeSlots() {
            return Math.max(0, slotLimit - Math.max(0, running));
        }

        /** Shards this tester can run at once now: free slots, then memory, then its admission. */
        int shardsAtOnce(long shardMemMb) {
            return shardsAtOnce(shardMemMb, shardMemMb);
        }

        /** As {@link #shardsAtOnce(long)}, the first shard counted at firstMb and every other at restMb. */
        int shardsAtOnce(long firstMb, long restMb) {
            int n = freeSlots();
            if (memAvailMb >= 0 && firstMb > 0 && restMb > 0) {
                long budget = memAvailMb - MEM_RESERVE_MB;
                long byMem = budget < firstMb ? 0 : 1 + (budget - firstMb) / restMb;
                n = (int) Math.max(0, Math.min(n, byMem));
            }
            if (admitFits >= 0) n = Math.min(n, admitFits);
            return n;
        }
    }

    /** The decision and why, for the log. */
    public static final class Decision {
        public final int shards;
        public final List<Integer> perTester;   // shards at once, in tester order
        public final String why;

        Decision(int shards, List<Integer> perTester, String why) {
            this.shards = shards;
            this.perTester = Collections.unmodifiableList(perTester);
            this.why = why;
        }
    }

    private SqlShardCount() {}

    private static String admissionNote(List<Tester> testers) {
        List<String> fits = new ArrayList<>();
        for (Tester t : testers) fits.add(t.admitFits >= 0 ? Integer.toString(t.admitFits) : "?");
        return "; admission takes " + fits;
    }

    /**
     * The memory to count for one shard: the measured peak x PEAK_MARGIN, else the configured limit;
     * never more than the configured limit, which is the shard container's hard memory limit (a
     * 3,693 MiB peak x 1.25 = 4,617 would otherwise count more than a 4,096 MiB container can use).
     */
    public static long shardMemMb(long measuredPeakMb, long configuredMb) {
        if (measuredPeakMb <= 0) return configuredMb;
        return Math.min(configuredMb, (long) Math.ceil(measuredPeakMb * PEAK_MARGIN));
    }

    /**
     * sql_batch_count_typical_peak: the memory to count for every shard but one, the typical
     * (mean) shard peak x TYPICAL_MARGIN, at most shardMemMb; shardMemMb when no typical peak is
     * known. The shards do not peak at the same time: on func45 (17 December, M1 and M2) the
     * five shards peaked at 2,459-3,672 MiB (mean about 2,935) at different minutes, while each was
     * counted at the 4,096 MiB limit (the largest peak x 1.25 is over it), so the count stayed at 5
     * where the memory held 6.
     */
    public static long typicalMemMb(long typicalPeakMb, long shardMemMb) {
        if (typicalPeakMb <= 0) return shardMemMb;
        return Math.min(shardMemMb, (long) Math.ceil(typicalPeakMb * TYPICAL_MARGIN));
    }

    /** What a shard declares to the tester's admission ("predicted" of its test request). */
    public static final class ShardDemand {
        public final long memMb;
        public final double cpuPct;
        public final double confidence;

        ShardDemand(long memMb, double cpuPct, double confidence) {
            this.memMb = memMb;
            this.cpuPct = cpuPct;
            this.confidence = confidence;
        }

        /** The /health query that asks a tester how many of these it would admit now. */
        public String fitQuery(int max) {
            return String.format(java.util.Locale.ROOT, "fitMemMb=%d&fitCpuPct=%.1f&fitConfidence=%.2f&fitMax=%d",
                memMb, cpuPct, confidence, Math.max(1, max));
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.ROOT, "%d MiB at confidence %.2f", memMb, confidence);
        }
    }

    /** CPU a shard declares: two cores (measured on func45: 200-320% each). */
    public static final double SHARD_CPU_PCT = 200.0;

    /**
     * A shard's declared demand. By default (bookMeasuredPeak false) as before: the container limit at
     * confidence 0, which the tester's admission pads by 70% for a newcomer. With
     * sql_batch_book_measured_peak=true and a measured peak: the peak x PEAK_MARGIN, at most the
     * limit, at confidence 1 (the margin is in the figure already, and the container cannot go over
     * the limit), which the tester pads by its base 20% only.
     */
    public static ShardDemand shardDemand(long measuredPeakMb, long limitMb, boolean bookMeasuredPeak) {
        if (bookMeasuredPeak && measuredPeakMb > 0) {
            return new ShardDemand(shardMemMb(measuredPeakMb, limitMb), SHARD_CPU_PCT, 1.0);
        }
        return new ShardDemand(limitMb, SHARD_CPU_PCT, 0.0);
    }

    /**
     * @param testers       the testers, as /health reported them
     * @param shardMemMb    one shard's memory (shardMemMb)
     * @param caseMs        the suite's predicted case time
     * @param units         how many units the suite has (the most shards possible)
     * @param maxShards     sql_batch_max_shards
     * @param fixedShards   sql_batch_shards when set (&gt; 0): that many shards, the testers' limits still decide how many run at once
     * @param perTesterCap  sql_batch_per_tester when set (&gt; 0): no tester runs more than that at once
     */
    public static Decision decide(List<Tester> testers, long shardMemMb, long caseMs, int units, int maxShards,
                                  int fixedShards, int perTesterCap) {
        return decide(testers, shardMemMb, shardMemMb, caseMs, units, maxShards, fixedShards, perTesterCap);
    }

    /**
     * As above; restMemMb: the memory counted for each shard of a tester after its first
     * ({@link #typicalMemMb}; equal to shardMemMb counts every shard alike, as before).
     */
    public static Decision decide(List<Tester> testers, long shardMemMb, long restMemMb, long caseMs, int units, int maxShards,
                                  int fixedShards, int perTesterCap) {
        List<Integer> perTester = new ArrayList<>();
        int atOnce = 0;
        for (Tester t : testers) {
            int n = t.shardsAtOnce(shardMemMb, restMemMb);
            if (perTesterCap > 0) n = Math.min(n, perTesterCap);
            perTester.add(n);
            atOnce += n;
        }
        int byWork = (int) Math.max(1, (caseMs + MIN_SHARD_CASE_MS - 1) / MIN_SHARD_CASE_MS);
        int shards;
        if (fixedShards > 0) {
            shards = fixedShards;
        } else {
            shards = Math.min(Math.max(1, atOnce), byWork);
        }
        shards = Math.max(1, Math.min(shards, Math.min(Math.max(1, units), Math.max(1, maxShards))));
        if (atOnce == 0 && !perTester.isEmpty()) {
            perTester.set(0, 1);   // nothing free now: the first tester queues the shards one at a time
        }
        String why = String.format(java.util.Locale.ROOT,
            "%d shard(s): %d at once by free slots, memory and admission (%s; %d MiB a shard%s%s), %d by work (%.1f min of cases,"
                + " one shard per %.1f min), %d unit(s), max %d%s",
            shards, atOnce, perTester, shardMemMb,
            restMemMb != shardMemMb ? String.format(java.util.Locale.ROOT, ", %d MiB each after the first (typical peak)", restMemMb) : "",
            admissionNote(testers), byWork, caseMs / 60000.0, MIN_SHARD_CASE_MS / 60000.0, units, maxShards,
            fixedShards > 0 ? ", sql_batch_shards=" + fixedShards : "");
        return new Decision(shards, perTester, why);
    }
}
