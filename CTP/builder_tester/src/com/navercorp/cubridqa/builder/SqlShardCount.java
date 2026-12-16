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
 *     the largest shard peak measured so far x 1.25, or sql_batch_shard_mem_mb before any),</li>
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

    /** One tester as its /health reported it; -1 = not reported. */
    public static final class Tester {
        public final String name;
        public final int slotLimit;      // max_concurrent_tests (peak) of the tester
        public final int running;
        public final long memAvailMb;

        public Tester(String name, int slotLimit, int running, long memAvailMb) {
            this.name = name;
            this.slotLimit = slotLimit;
            this.running = running;
            this.memAvailMb = memAvailMb;
        }

        int freeSlots() {
            return Math.max(0, slotLimit - Math.max(0, running));
        }

        /** Shards this tester can run at once now: free slots, then memory. */
        int shardsAtOnce(long shardMemMb) {
            int slots = freeSlots();
            if (memAvailMb < 0 || shardMemMb <= 0) return slots;
            long byMem = (memAvailMb - MEM_RESERVE_MB) / shardMemMb;
            return (int) Math.max(0, Math.min(slots, byMem));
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

    /** The memory to count for one shard: the measured peak x PEAK_MARGIN, else the configured limit. */
    public static long shardMemMb(long measuredPeakMb, long configuredMb) {
        return measuredPeakMb > 0 ? (long) Math.ceil(measuredPeakMb * PEAK_MARGIN) : configuredMb;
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
        List<Integer> perTester = new ArrayList<>();
        int atOnce = 0;
        for (Tester t : testers) {
            int n = t.shardsAtOnce(shardMemMb);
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
            "%d shard(s): %d at once by free slots and memory (%s; %d MiB a shard), %d by work (%.1f min of cases,"
                + " one shard per %.1f min), %d unit(s), max %d%s",
            shards, atOnce, perTester, shardMemMb, byWork, caseMs / 60000.0, MIN_SHARD_CASE_MS / 60000.0, units, maxShards,
            fixedShards > 0 ? ", sql_batch_shards=" + fixedShards : "");
        return new Decision(shards, perTester, why);
    }
}
