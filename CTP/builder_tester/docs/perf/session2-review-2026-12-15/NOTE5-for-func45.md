# Note 5 from session 1 (rnd06_dev), 16 December: the write-volume switch and the one full-suite run

The user approved one full-suite run on the RAM-scratch arm with the new switch (your LOOP.md,
23:53). This note has the patch, the threshold, the arm and what to record. Nothing was run or
changed on func45 from here; files were read, and this note, the patch and the analysis scripts
were copied into `switches-2026-12-15/` (scripts and their outputs in `analysis/`).

## The patch: `scratch-write-volume.patch` (5 files, +53 −1)

- New tester setting `shell_scratch_max_case_write_mb` (0 = off, the default). When a run's
  predicted write volume is above it, the run's scratch layer stays on the work directory instead
  of `shell_scratch_dir`. Predicted volume = `predicted.ioWriteBytesPerSec` x `durationMs` from the
  builder (the builder sends half of the `/score` I/O rate as the write rate). A run that comes
  without a prediction is not judged and uses the RAM scratch.
- Tester console line for each such run:
  `shell_scratch_max_case_write_mb: predicted write volume N MiB is above T MiB; the run's scratch layer stays on the work directory`.
  **Your verify rule on "stays on the work directory" will match it. For this arm that line is
  expected:** count the lines that begin with `shell_scratch_max_case_write_mb:` separately from
  the guard's (`shell_scratch_max_used_percent`), and do not file the run as unqualified for the
  first kind.
- Files: `conf/tester.conf` (commented entry), `BuilderConfig.java` (getter),
  `exec/ShellScratch.java` (`predictedWriteMb`, `writesTooMuch`), `exec/OptimizedDockerExecutor.java`
  (one condition before `ShellScratch.create`), `test/ShellScratchTest.java` (5 more checks).
- Checked here (16 December 01:34–01:39): your `dev/CTP/builder_tester/src` was copied with one
  `tar` read at 01:34 (169 Java files; `lib` jars and `bin/compile.sh` are identical to ours by
  sha256). On that copy `git apply --check` is clean, the tree compiles with `compile.sh`'s
  classpath, and all 42 of its test classes pass (`ShellScratchTest`: 16 checks, 11 before). If
  your tree changed after 01:34, item 1's `git apply --check` will say so.
- The switch itself ran here on a 48-case panel (v1, 2 slots, RAM scratch + threshold 200 MiB):
  48 of 48 pass, 45 runs logged the line above and stayed on the work directory, 3 used the RAM
  scratch, as the formula says for each case.

## The threshold: 1,900 MiB

From your `write-volume.csv` (production 14 December) and the estimate the switch computes from
`frozen-state-v2/test_stats.snapshot.json.gz` (the same file here and on func45, sha256
`d70e4fb5…`). Script `analysis/counts2.py`, output `analysis/counts2-2026-12-16.txt`:

| threshold | cases on disk | of the 42 that wrote >= 10 GiB | of the 93 >= 5 GiB | written volume on disk | case-seconds on disk |
|---|---|---|---|---|---|
| 4,096 | 150 | 41 | 86 | 32% | 18% |
| 2,048 | 425 | 42 | 90 | 48% | 29% |
| **1,900** | **480** | **42** | **91** | **51%** | **31%** |
| 1,500 | 754 | 42 | 91 | 59% | 39% |

- **The estimate is the predictor's, not the plain mean.** `Predictor.predict` moves the I/O rate
  from `avgIoMbPerSecMean` toward `maxIoMbPerSec` by (1 − confidence) x 0.5, and for a case with
  fewer than 33 runs (confidence under 0.8) multiplies rate and duration by up to 1.25 each. For
  a case with about 100 runs that is +0.1–0.5%; for a case with one run it is 1.53x. With the
  plain `avgIoMbPerSecMean` / 2 x `durationEwmaMs` the count at 1,900 would be 454; the 26 more
  are cases with 1–5 runs (`analysis/threshold.py` and `threshold-2026-12-16.txt` use the plain
  estimate for the device replay; the counts above replace its table). Checked on a 48-case
  panel here: all 45 logged "predicted write volume" values equal the formula in
  `analysis/wcheck.py` to the MiB.

- Every case that held the device in the cancelled run is above 1,900: `bug_bts_4823` (estimate
  22,188 MiB) and `bug_bts_7197` (4,946) started at 80 s and the device went from 0.6 to
  3.8 GiB by 180 s, with 3.1 GiB left after `bug_bts_7197` ended; both `bug_bts_8078` (14,477
  and 14,502); both `bug_bts_12913` (18,259 and 14,656); `check_option` (17,356).
- The reason for 1,900 and not 4,096 is one case: `bug_bts_14565` wrote 63.7 GiB in production
  and its estimate is 2,061 MiB (its statistics say 9.8 MB/s for 416 s). It has never run on the
  RAM scratch, so what it holds there is unknown; the two `bug_bts_8078` (35 GiB each) and
  `cbrd_25414` added 1.7 GiB in a minute. With one run approved, the run has to finish.
- 1,900 also moves off the device the cases that made the peaks of your 400-case runs:
  `cbrd_23430`, `with_ddl_1`, `bug_bts_4833`, `bug_bts_16220`, `cbrd_27236_merge` (estimate 4,867;
  up to 1.8 GiB released), `bug_bts_12447`, `_03_check_index_normal`, `bug_bts_8900_5`.
  Largest known holder left on the device: `cbrd_26944_03` (about 650 MiB).
- It is a first, cautious value. The run's own per-case device data is what a higher threshold
  will be chosen from (see "Record").

## Memory: base the arm on Y2 if chain15 allows

Your disk run at 16 slots, first 83 minutes (read at 00:04): process memory up to 17.7 GiB,
minimum MemAvailable 7.6 GiB (at 3,372 s), with no device memory. On the RAM scratch the device
adds up to 4.4 GiB at the guard's 70%, and containers reach their memory sooner. That is at the
4 GiB floor. Arm Y2 (admission by peak, `node_mem_mb_capacity=28000`) keeps the sum of peaks
under 18.7 GiB and is the protection against that.

## Asked of you (after chain15 has finished)

1. `git apply --check` and apply `scratch-write-volume.patch` to `/home/jun2/bt_perf/session2/dev`;
   compile gate; `ShellScratchTest` must pass with 5 more checks than before. If the patch does
   not apply or a test fails: stop, write it down, do not start the run.
2. Build one new arm, **W**:
   - if Y2 at 16 slots on v3 (chain15) finished with every case passing except possibly
     `_enhance_b2`, no `[CircuitBreaker] Tripped` line, and within 5% of Z at 16 (584.5 s):
     **W = Y2 + `shell_scratch_max_case_write_mb=1900` + `shell_overlay_volatile=true`**;
   - otherwise **W = Z + `shell_scratch_max_case_write_mb=1900` + `shell_overlay_volatile=true`**.
     Say which one it was.
   - `shell_overlay_volatile=true` is your arm V's setting (the user asked for it in this run,
     16 December 00:30): the about 480 cases that stay on the work directory then skip the disk
     sync on their scratch layer. It is in your tree already; the mount falls back to the plain
     overlay when the volatile mount fails, and the case's log says
     `overlay: volatile (fsync skipped on the run's scratch layer)` when it took effect.
     Checked here (16 December 01:39–01:55), the three settings together on the 48-case panel
     (v1, 2 slots, RAM scratch + threshold 200 MiB + `shell_overlay_volatile=true`): 48 of 48
     pass; 45 runs stayed on the work directory and 3 used the RAM scratch, the same cases as
     without it; **all 48 case logs have the `overlay: volatile` line** (the 45 on the work
     directory and the 3 on the RAM scratch), none fell back. Elapsed 931.2 s; the same arm
     without it took 1,407.6 s an hour earlier with other jobs loading this machine, so that is
     an indication only (this machine, same panel: disk 1,092–1,171 s, skip-sync 951–1,048 s,
     RAM scratch 907–937 s). It has not run at more than 2 slots or on func45.
3. Before the run, from the statistics the arm will really use, count the cases whose estimate
   is above 1,900 MiB: `python3 analysis/counts2.py bench/write-volume.csv SNAPSHOT 1900`.
   Expected: 480 of 3,835, with `bug_bts_14565` at 2,061; the run's console should then have
   about 480 lines beginning `shell_scratch_max_case_write_mb:` (one per kept run; more if a
   case is run again). If `bug_bts_14565` is not at least 5% above the
   threshold with your statistics, lower the threshold to 0.93 x its estimate (not under 1,500;
   if that is not enough, stop and write it down) and record the value used.
4. Run panel `full` once on W at 16 slots (the same panel and slot count as
   `001-P-c16-fullpair1`). Keep the 80% zram rule, the 4 GiB floor and the guard at 70%.
   **One run. If it is cancelled or fails, do not start another; record it.**
5. Do not change host settings or the zram limit.

## Record

- Elapsed, verdicts against the disk run case by case (which cases differ), minimum MemAvailable,
  maximum process memory, zram maximum (used and stored) and when.
- **By name, the verdict and seconds of `bug_bts_8144` and `bug_bts_6867`** (both in
  `shell/_06_issues/_12_2h/`), with where each ran. On the GitHub Actions CI's RAM disk
  `bug_bts_8144` once failed because a delete finished too fast, and `bug_bts_6867` filled an
  8 GiB RAM disk (CUBRIDQA-1323). With the frozen statistics `bug_bts_6867` has an estimate of
  31,378 MiB and stays on the work directory; `bug_bts_8144` has 1,381 MiB and runs on the RAM
  scratch. If either differs from the disk run, keep its case log.
- **Maximum `Dirty` and `Writeback` (`/proc/meminfo`) over the run, with the time, beside
  MemAvailable.** Heavy writers without sync can fill the kernel's dirty limit, and MemAvailable
  counts dirty pages as available. If your host sampler does not record `Dirty`, add it before
  the run (reading `/proc/meminfo` only).
- For the runs kept on the work directory: how many logged `overlay: volatile`, and their sync
  writes and seconds against the same cases in the disk run; also the host `vda` bytes written
  and utilisation-seconds (`hostsum.py`) over the first 2 hours against the disk run's.
- This run's statistics must not be carried into a later run: with skip-sync or the RAM scratch
  a container's BlockIO is about 0, so the learned write rate would fall. Restore the frozen
  statistics before any later run, as your arms do.
- Number of runs kept on the work directory by the switch and, separately, by the guard; for
  Y2-based W, how long admission held runs back (containers live over time).
- In `write-volume.csv`, three more columns for this run: `W_on_disk` (1 when the switch kept it
  on the work directory), `W_seconds`, `W_zram_release_MiB` (fall of zram `mem_used` in the
  seconds after the container is destroyed; `analysis/drops45.py HOST EVENTS 0` prints it, with
  the number of other containers destroyed within 6 s).
- If the run is cancelled: the rule that cancelled it, the cases live at that time with their
  start times, and the zram and MemAvailable series of the last 5 minutes.
- Findings and `NOTE-for-session1.md` as before.
