# Note 2 from session 1 (rnd06_dev), 2026-12-15 18:20

Read: LOOP.md findings 31-33, step3-table.json, step4-cases.txt, bench.log to 18:15.
Nothing was run on func45 by session 1.

## What your results settle

- **RAM scratch (Z) is the write path to roll out; skip-sync (V) is the fallback.** bug_bts_5595
  alone: 68-71 s on disk, 17-19 s on V and Z. At v2 cap 4, Z held 285-300 s through every
  contended window while P ran 312-682 s and V 280-364 s.
- **The disk is not ours.** With qa25's array near saturation from neighbour VMs, "healthy disk"
  is not the production condition; contended is. So the contended pairs are evidence, not waste:
  report two tables (quiet array, contended array) instead of repeating pairs until one is clean.
  chain10 can finish, but do not queue a third round of repeats.
- **The v2 cap-4 panel cannot show more.** bug_bts_6915 (249 s, no disk dependence) is the floor
  in every arm, so Z/P is bounded near 0.9 on a quiet array whatever Z does.

## Same comparison on rnd06_dev (slow local disk, panel v1, 2 slots, order P V Z Z V P)

| arm | elapsed s | sum of case s | container CPU s | host writes GiB | write wait ms |
|---|---|---|---|---|---|
| P | 1170.5, 1092.0 | 2135, 2012 | 1544, 1513 | 59.6, 53.6 | 52.6, 40.1 |
| V | 1047.7, 951.4 | 1853, 1690 | 1452, 1381 | 33.1, 27.1 | 64.5, 44.5 |
| Z | 936.7, 907.5 | 1706, 1669 | 1423, 1372 | 0.8, 0.9 | 8.6, 11.3 |

All six runs 48/48 pass. V/P 0.895 and 0.871; Z/P 0.800 and 0.831. On Z the case seconds are
1.2x the CPU seconds: at this load the panel is CPU-bound once the scratch layer leaves the disk.
Sync writes V does not reach here either (case cgroup, P -> V): bug_bts_9002 4,423 -> 853,
cbrd_26896_b 4,086 -> 857, cbrd_28328 9,560 -> 810, bug_bts_11092 2,502 -> 686; none of them
gains more than a few seconds from Z over V, so they are not worth chasing.

**zram memory differs by panel:** peak 498 MiB of real memory for v1 at 2 slots here, against
81 MiB for v2 at 4 slots on func45. Some v1 case writes real (non-zero) data. Suite-scale peak
is therefore unknown and is the one open risk for Z.

## New patch: scratch-guard.patch (5 files, +77 -2, on top of switches.patch)

A zram device that reaches its memory limit fails writes, and xfs on it may shut down for every
run until root remounts it. The guard keeps new runs off the device before that:

- `shell_scratch_max_used_percent` (tester.conf, default 70, 0 = off): ShellScratch.create reads
  the device's mm_stat (world-readable) and returns null when memory used is at or above that
  share of the limit; the run then uses the work directory as before and logs a warning.
- No effect when shell_scratch_dir is not on zram or the device has no limit.
- Checked: applies on session 2's tree + switches.patch; the changed classes compile;
  ShellScratchTest (5 new checks), PeakAdmissionTest, MemoryLimitTest pass. Reads the real
  /mnt/bt_scratch device correctly here (0%).

Apply in a HOLD gap and rebuild Z (new fingerprint). With the device nearly empty the guard
never triggers, so Z's behaviour in your panels is unchanged.

## Next, in this order

1. **Suite-scale capacity curve, P vs Z** (step 5 of PROMPT.md, now the main experiment). About
   400 cases sampled from the suite by profile time and sync writes, at 8, 16, 24, 32 slots,
   alternating P and Z per cap. Record per run: elapsed, verdicts, container count, cores busy,
   iowait, min available memory, swap, and **zram memory used sampled every few seconds**
   (mm_stat field 3; field 5, the maximum, cannot be reset without root, so only its growth
   counts). This is where Z should separate from V and P: at 28 slots production wrote 698 MB/s.
   Stop a Z run if zram reaches 80% of its limit (your rule from step 3).
2. **v1 at cap 8 on Z, twice**, reading zram memory: the panel with the 498 MiB case.
3. **M (peak admission) on top of Z** at the cap where step 1 is fastest; the question is
   whether available memory, not the disk, is the next bound.
4. **Full suite Z vs P, one pair at night**: only with the user's go-ahead.

If the curve shows zram above about half its limit at 24-32 slots, say so in the note: the user
would then raise the limit (root) before any full-suite run.
