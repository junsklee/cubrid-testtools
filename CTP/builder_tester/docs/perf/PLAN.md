# Builder-Tester performance plan, revision 3

**15 December 2026, afternoon; updated in the evening (18:20) with the first measurements of the write-path
switches on both machines (§4.1).** Revised after session 2's handoff of 14:1x and a second pass over
its run data on func45 (`/home/jun2/bt_perf/session2/shell-redesign/bench/`, findings 14–30).
Revision 2 is kept as [PLAN-v2.md](PLAN-v2.md), revision 1 as [PLAN-v1.md](PLAN-v1.md). The
scripts and outputs behind every number in §2–§4 are in
[session2-review-2026-12-15/](session2-review-2026-12-15/).

## 0. Merged into `builder_tester_refactor_tester` (17 December 2026, 01:30)

The perf branch (`builder_tester_perf_merged`, to `8f375bca`) was merged into
`builder_tester_refactor_tester` on top of the concurrent-requests and testcase-version commits
(`b25b7738..479afb11`, deployed on func45). Where both lines did the same thing, the shipped one stays:

- **Requests side by side:** the shipped design (`SlotArbiter`, `ClusterScheduler`, `BuildGate`,
  `docs/CONCURRENT_REQUESTS.md`; `max_concurrent_requests=4`) replaces this plan's
  `heavy_request_units` and `request_slot_sharing=fair` (`RequestSlotShare`), which are removed, as is
  the per-commit build lock (the shipped `findBuiltMeanwhile` after the build gate does its work).
  Rows 12 of §12 and the "Requests side by side" rows of §5 are done by that design.
- **Testcase version:** `tcSource=head|pin|commit` (`docs/TESTCASE_VERSIONS.md`) replaces
  `tc_revision_policy=engine_merge` (removed with `git/EngineMerge`): `pin` takes the testcases CI
  takes for the engine commit, from the TC pin table, instead of the commit at the engine's merge time.
- **Kept and joined to the shipped code:** exact slot accounting now credits returned tests'
  reservations in the shared node directory (each request's view hands its completions there),
  longest-first order runs inside a request's turn, shared read-only testcase checkouts live under
  `requests/.shared/`, and the SQL shard loop records shard peaks and case times while taking its
  slots from the ledger. Every other switch and default is as before the merge.

## 1. What changed since revision 2

1. **Taken from session 2 as measured:** exact slot accounting and longest-first are the base of
   every arm; container memory limits from observed peaks go on with them; the disk-pressure gate
   is dropped (it made runs slower in all three degraded pairs); their stricter run qualification
   is adopted for func45.
2. **Their four open questions are answered in §2.**
3. **New, from their own production-suite data: the full shell suite is bound by the disk, not by
   the scheduler (§3).** At production's 28 slots the host had 6 of 16 cores busy and 5 waiting on
   I/O, and the same cases took 1.5–1.8x as long as on the panels. The panels run 48 cases at 2–8
   slots and cannot show this. For suites this moves the storage path ahead of scheduling.
4. **Skip-disk-sync is measured for the first time (§4).** On this machine `bug_bts_5595`, the
   case that sets every degraded run time on func45, took 55 s with it against 118 s without,
   with the same verdicts.
5. **Two new switches, off by default:** the tester can admit by a test's observed peak memory
   instead of the mean (`admission_memory_source=peak`), and a run's scratch layer can be put on
   a chosen host directory (`shell_scratch_dir`), meant for a compressed RAM block device.
6. **Evening update: the RAM scratch is measured and is the write path to roll out (§4.1).** On
   func45 it cut `bug_bts_5595` from 69–72 s to 19–20 s and held the 48-case panel at 285–300 s
   while the same panel on disk took 312–682 s. The func45 session also found why the disk
   degrades: func45 shares a nearly saturated disk array with 22 other VMs.
7. **16 December 08:10: the first full shell suite on the RAM scratch ran clean (§4.1).** Arm W
   at 16 slots: 6,973 s against production's 8,258 s at 28–42 slots and 22,201 s for the disk
   arm at 16; 3,827 of 3,835 pass, two failures not seen elsewhere (timing races, §4.1). It is
   bound by the slot count, not the disk; the device used 21% of its limit.

## 2. Session 2's open questions

### Q1. Is the −3.0% for longest-first robust?

Not on four pairs. Computed from their elapsed times (t interval on the log ratios, 3 degrees of
freedom):

| Comparison | Ratio new/old, geometric mean | 95% interval | Reading |
|---|---|---|---|
| Reference → exact accounting, v2, 4 slots | 0.730 | 0.669 – 0.796 | Established: 1.26–1.49x. Passes their own gate (lower limit above 1.10x). |
| Exact → longest-first, v2, 4 slots | 0.970 | 0.934 – 1.007 | Includes 1. Four of four pairs agree in sign, which alone is p = 0.125. |
| Longest-first → memory limits, v1, 8 slots | 0.992 | 0.989 – 0.995 | No cost. |
| Longest-first → gate, v1, 8 slots | 1.001 | 0.981 – 1.022 | No cost on a healthy disk. |

What longest-first does show is less spread and no tail. Over all qualified 4-slot runs:
longest-first 311.4 s ± 2.6 (5 runs), exact accounting alone 324.0 s ± 9.0 (9 runs). Slot-seconds
left unused after the last launch: 0.5–2.3 against 3.4–23.9. It reaches the longest case at 5 slots
in three of three runs (249.5, 249.5, 250.0 s).

**Decision:** keep it on, because it costs nothing and removes the tail. Report it as "no slower,
less variable", not as a 3% gain. Proving 3% would take about twelve pairs and is not worth the
machine time.

### Q2. Is 5 slots the right production cap?

No, and the panel cannot answer the question. Five is the number of slots at which a 48-case
request with 1,200 s of work reaches its 248.5 s longest case. Production runs 28 slots (42 after
the heavy backlog) and a suite of 3,861 cases, where the longest case is irrelevant and total work
÷ slots is everything.

What their healthy runs say about capacity: at 8 slots the host is 14–19% busy on CPU and has
11–13 GiB free. Work grows slowly with concurrency on a healthy disk (v1, reference: 1,084 s at
1 slot, 1,108 s at 4, 1,172–1,190 s at 8, 1,248 s at 12). So nothing is exhausted at 8.

What the production suite says is in §3: at 23 concurrent containers the disk is the limit.

On degraded periods: session 2's finding 30 holds. The slowdown comes from outside (the VM's
storage), so lowering our own concurrency does not help the cases that wait on it. Across their
six degraded 8-slot runs the extra work (+2,112 s over a healthy 1,267 s) sits in the cases that
issue 2,000 or more synchronous writes; `bug_bts_5595` alone is 24% of it and the top five are
49%. Cases with few synchronous writes do not slow down. A lower cap does not protect against
this; removing the sync waits does (§4).

**Decision:** the production cap is chosen from a capacity curve at suite scale (§7), not from
the panel. Until that exists, production's cap stays where it is.

### Q3. Should admission use peak memory?

Yes, at 1.0 × peak, and the 2 × peak stays a container limit only. Replayed against the
production suite of 14 December (which containers ran together each second, with each case's
profile; tester memory capacity 24.9 GiB; a fifth of the container-seconds had no unique profile
match and were given the suite average):

| Reservation per test | Reserved, median / 90th pct | Time over budget | Containers that fit, of 23.4 run |
|---|---|---|---|
| Profile mean (today) | 12.4 / 21.6 GiB | 5% | 23.7 |
| Profile peak × 1.0 | 21.7 / 27.9 GiB | 24% | 23.2 |
| Profile peak × 1.1 | 23.9 / 30.7 GiB | 41% | 22.5 |
| Profile peak × 1.5 | 32.5 / 41.8 GiB | 85% | 18.4 |
| Profile peak × 2.0 | 43.4 / 55.7 GiB | 98% | 14.1 |

Reserving the peak costs about 1% of concurrency and holds back exactly where it matters: in the
51 seconds when the host had under 6 GiB available, the running tests' means added up to 20.1 GiB
(admission saw no problem) and their peaks to 32.2 GiB. That run exhausted swap and went down to
3.5 GiB available. Reserving 2 × peak would cut concurrency by 40%.

**Done:** `admission_memory_source=peak` with `admission_memory_peak_factor=1.0` in the tester.
It raises the reservation to the tester's own observed peak for the test, in the total and in
every phase; tests it has not measured keep the prediction; heavy/light classification is
unchanged. Off by default. Test: `PeakAdmissionTest`. Not yet benchmarked.

### Q4. What else can speed up the sync-write-bound case?

Mounting the run's scratch layer so that fsync returns at once. See §4: it is in our tree, the
kernel behaviour is confirmed, and it halves `bug_bts_5595` here. It needs no host change and
keeps the real disk's free space, so the case's verdict does not depend on it the way it does on
a 2 GiB RAM disk.

`bug_bts_6915`, the other case that pins the v2 panel, is different: 248.6 s at every cap with
3.4 s of CPU and 72 synchronous writes. It waits by design. That is a floor for any request that
contains it.

## 3. The production suite is bound by the disk

From session 2's baseline of the full shell suite on production (14 December, 3,861 cases,
`baseline-2026-12-14/shell`), re-read per second and per container:

| | Production suite, 28–42 slots | Panels on a healthy disk, 8 slots |
|---|---|---|
| Containers running, mean | 23.4 (peak 39) | 5–7.5 |
| Cores busy, of 16 | 6.4 | 2.2–3.0 |
| Cores waiting on I/O | 4.9 | 0.6–1.1 |
| Written to disk | 5.77 TB in 8,258 s = 698 MB/s, steady for the whole run | about 200 MB/s |
| Host memory available, minimum | 3.5 GiB, swap exhausted | 10.7–13 GiB |

The same cases, matched by name between the suite run and the panels:

| Cases | Work on the panel, 8 slots | Work inside the suite | Ratio | CPU-seconds |
|---|---|---|---|---|
| 43 of panel v2 | 1,064 s | 1,787 s | 1.68x | 381 → 393 |
| of those, 15 with ≥ 2,000 sync writes | 352 s | 865 s | 2.46x | |
| of those, 4 with < 500 sync writes | 339 s | 348 s | 1.03x | |
| 40 of panel v1 | 1,023 s | 1,522 s | 1.49x | 350 → 358 |

The cases use the same CPU and take 1.5–1.7x as long; the ones that sync wait 2.5x as long and
the ones that do not are unchanged (four cases only, so treat that last line as an indication).
Containers wrote 4.63 TB, 1.2 GB per case, which is what `cubrid createdb` writes for its default
data and log volumes.

What follows:

- **Exact accounting will give the suite less than the panel's 27%.** The reference scheduler
  loses about 5 s per case in refill gaps; with a mean case of 50 s that is roughly 10% of slot
  time, and filling it adds load to the resource that is already the limit. This is a prediction
  and the full-suite pair in §7 tests it.
- **The suite's 192,981 container-seconds would be about 115,000 at panel-level contention**, and
  its CPU need is 45,622 s. The distance between those is waiting on the disk.
- **For suites the lever is the bytes and sync waits per case**, which neither session has touched
  so far. RAM disk was the only storage alternative tried, and it is limited to one or two slots
  of 2 GiB.

### 3.1 The biggest bottleneck, quantified (report of 16 December)

From `~/bt_bench/dev/research/bottleneck/REPORT.md` (analysis of the production suite of
14 December, of tonight's disk run on func45 as it stood at 01:27 with 354 of 3,835 cases
finished, and of the 400-case curve; nothing was run for it). "Estimate" marks what is modelled.

- **The bottleneck is the shared array's write bandwidth against the bytes the suite writes**
  (5.77 TB per run). On 14 December the array gave func45 a steady 700 MB/s (72% of minutes at
  680 MB/s or more), and elapsed time was bytes divided by that rate.
- **Where production's 192,981 container-seconds went (estimate):** CPU 24% (measured, 45,622 s),
  idle inside the cases 28% (scripted sleeps, setup and teardown, engine start and stop), **disk
  wait 48%**, about 3,900 of the 8,258 s elapsed. Without the disk wait, at the same number of
  running cases, the run would take about 4,200–4,400 s.
- **It is not a few heavy writers.** The 93 cases that write 5 GiB or more are 29% of the bytes
  and about 18% of the disk wait. In production's last 2,250 s no heavy writer was running and
  the disk still wrote 750–790 MB/s with 7–9 cores waiting: the light cases saturate it by
  themselves. With the heavy writers' bytes gone and everything else on disk, production would
  take about 5,900–6,600 s (estimate).
- **Tonight's disk run at 16 slots is about 3 times slower than production, mostly because of
  the array:** 75% of the finished cases' container time is disk wait; the disk was at 90%
  utilisation or more for 98% of the time and delivered 183 MiB/s against 666; a write took
  11–26 ms (35–160 ms in the first 15 minutes) against 4.5–9 ms on 15 December evening. About
  2.4x comes from the array and about 1.2x from fewer slots (estimate). Projected total
  23,400–27,400 s. The array's share for func45 differs 3–4x between nights and is outside
  our control; the cause needs data from the hypervisor (yours to get).
- **What it means for the arms (estimates, `wmodel.py`):** RAM scratch for all but the heavy
  writers (arm W, the approved run) is the main gain and needs no new code: on a good night
  8,258 → 6,500–8,300 s at 16 slots, then bound by memory and slots (floor about 6,500 s at 16
  slots, 4,350 s at 24); on a night like this one about 25,000 → 11,300–16,500 s, then bound by
  the heavy writers kept on disk. Only then do the heavy writers become the bottleneck, and
  the levers are skip-sync for them (in W; its factor for streaming writers is what the
  heavy-16 measurement gives), a higher threshold with a larger device, and a limit on how
  many disk-kept cases run at once.
- **No help:** per-container write limits (`docker_io_write_limit_mbps=700` never binds over
  10 s; no container wrote more than 538 MiB/s), admission by predicted write rate (heavy
  writers do not write faster, they write longer), moving Docker's storage (one virtual disk),
  reordering alone with everything on disk.
- **Proposed by the report, not started:** (1) one experiment on func45, under an hour: every
  12th case by write volume (about 320 cases), arms W, P, W at 16 slots; it shows whether W's
  gain holds at the full suite's mix and whether the limit below is worth building. Needs your
  go-ahead. (2) A switch that limits the number of disk-kept cases running at once (for
  example `shell_scratch_max_disk_runs`, off by default); it needs the disk-or-RAM decision
  before admission and a wait queue that lets RAM cases pass a waiting disk case. **Not to be
  written before the approved W run and the heavy-16 result are in** (your instruction of
  16 December 01:40).
- **Read from the W full run, 16 December 08:55 (work list 2g(1);
  `~/bt_bench/dev/research/bottleneck/dkept/`):** the 480 disk-kept cases (threshold 1,900)
  were 25% of the run's container-seconds (26,456 of 104,831). Live at once: mean 4.45, max 14
  (none 15% of the time, 9 or more 10%); they ran early (longest-first), 5.5–7.8 live in the
  first 50 minutes, under 1 after 100 minutes. Their production write volume is 2,175 GiB;
  the host wrote 1,671 GiB in the whole run (mean 245 MiB/s; iowait 0.38 cores), so with
  skip-sync they wrote at most that. **D term**: 1,330–1,671 GiB at the array's good-night
  680 MiB/s is 2,000–2,500 s (at 300 MiB/s, a bad night, 4,500–5,700 s), against a **slot
  floor of 6,552 s** (container-seconds / 16; the run took 6,973 s). **So the cap on disk-kept
  runs (`shell_scratch_max_disk_runs`) is not worth building at 16 slots: the disk was not the
  bound.** It may become one at a higher slot count (idea 7's W2 run at cap 48 was the test;
  idea7.sh said no on 16 December 09:20 because of one flaky failure per pair, §5.3: re-read
  this only if you approve W2 anyway). *16 December ~10:45: you approved W2 (cap 48, capacity
  26,000, threshold 4,096); re-read this when it lands.* *16 December 12:15: W2 was cancelled
  by the 4 GiB memory floor after 1,779 s (~137 cases, §5.3), so it gives no suite-scale
  reading. In its 27 minutes the host disk wrote 477 GiB with 569 busy-seconds (about
  275 MiB/s, device busy 32%; W at 16 slots: 245 MiB/s, 34%): even at a live mean of 15 and
  peak of 21 the disk was not the bound. Memory binds first, so the cap on disk-kept runs
  stays unbuilt.* The 320-case W / P / W experiment
  (2g(2)) was **dropped by you on 16 December (~11:00)**.

### 3.2 The production suite accounted second by second; the ramp to 42 slots (report of 16 December)

From `~/bt_bench/dev/research/flaw/REPORT.md` (a search for a flaw in the builder-tester that
costs suite time, on the production shell suite of 14 December, request
`req_20261214_190534_af97`, from its logs and the session-2 copies; nothing was run for it).

- **No new flaw costs more than about 1–2% of a production shell suite.** The 8,262 s run is
  accounted for. Per case, as shares of the 224,880 slot-seconds the builder held:

  | Step | Mean s | p90 s | Share |
  |---|---|---|---|
  | Case body (CTP's `time=`) | 49.4 | 86 | 84.4% |
  | `docker run` to container alive (create and start) | 4.95 | 10.6 | 8.0% |
  | Container gone to log saved (exit, removal) | 2.00 | 4.0 | 3.4% |
  | Inside the container before and after the body | 0.74 | 3.1 | 1.3% |
  | Builder send to tester reservation | 0.49 | 0.9 | 0.7% |
  | Tester staging (work directory, CTP copy, script) | 0.21 | 0.2 | 0.3% |

- **Idle slots:** before the ramp the builder used 2.8 fewer than its 28 permits on average,
  18,973 idle slot-seconds. No resource reservation was binding then (memory 10–13 of 25.5 GB
  reserved, CPU 5–8 of 24, write rate 0.4–0.7 of 2.0 GB/s), so this is the refill gap of the
  reference accounting, and exact accounting is the fix for it.
- **Clean:** no retry (3,861 cases, one run each), no re-send, no timeout (longest 1,497 s
  against 90 minutes), no tail (28 or more running until 59 s before the end). The per-case CTP
  copy is 1.2% of the bytes written. 94 cases waited 3–82 s for their work directory (the root
  filesystem stalling under the saturated disk): about 68 s of elapsed time.
- **The 4,415 s between submit and the first shell container was queueing, not suite time:** the
  full SQL suite was submitted 2 s earlier and the builder takes one request at a time (12,676 s
  from submit to callback, 8,262 s of run). The existing answer is `max_concurrent_requests`
  with `request_slot_sharing=fair` (§4.2). Whether two suites side by side finish sooner in
  total on this disk is not measured.
- **The ramp after the heavy cases, 28 to 42 slots (`max_concurrent_tests_post_heavy=42`), buys
  nothing on func45's disk.** The 1,500 s before it against the last 1,350 s:

  | | Before the ramp | In the ramp | Change |
  |---|---|---|---|
  | Slots held by the builder | 28.6 | 36.6 | +28% |
  | Containers alive | 25.2 | 27.9 | +11% |
  | Work completed per second (by each case's December 2025 duration) | 18.3 | 19.8 | +8%, inside the ±15% spread between 300 s windows |
  | Case time ÷ its usual time | 1.12 | 1.77 | 1.58x |
  | `docker run` to container alive | 3.5 s | 11.3 s | 3.2x |
  | Cores waiting on I/O / busy | 4.3 / 7.1 | 8.0 / 3.3 | |

  The light cases are disk-bound too, so the extra slots add disk waiters. 60% of the run's
  container-start seconds fall in the last 2,250 s, so production's 4.95 s mean is mostly the
  ramp; in the 28-slot phase a start took 2.4–3.7 s, which agrees with idea 8's figures (§5.1).
  The 825 cases started in the ramp also wrote 1.6–2.1 times their usual duration into the
  learned statistics, which feed longest-first and the write-volume estimate.
- **Fix, no code: `max_concurrent_tests_post_heavy=28` in production's `tester.conf` on func45.**
  Expected gain in suite time on disk: none; it gives shorter, truer per-case times and fewer
  container starts in flight. It is a rollout item and yours to apply (§8 step 10); we do not
  change production. Do not carry it to the RAM scratch without a measurement: there the CPU is
  half idle at 16 slots.
- **Consequence for the plan (estimate):** on disk, above about 28 slots, slot time does not
  limit the suite. So removing the refill gaps (18,973 slot-seconds, about 680 s if slots were
  the limit) and the container start and stop (idea 8, about 450 s) will return well under
  those figures on disk. They pay on the RAM scratch, where the disk wait is gone.
  **Prediction to check in a full-suite pair on disk, same slot count, same night: exact
  accounting lands within 0–5% of the reference.** Tonight's disk run at 16 slots on a slow
  array is not that pair.
- **Not proven:** the tester's two `docker stats` loops took 3.5–4.9 s per round at 28 slots and
  9.6–9.7 s in the ramp; they may add to container start time, but the effect could not be
  separated from the disk. With that sampling a median case (29 s) gets about 7 samples.

## 4. The write path: skip-disk-sync and the RAM scratch

### 4.1 Measured on 15 December, evening

**func45** (the func45 session's runs; its findings 32 and 33, in
`/home/jun2/bt_perf/session2/shell-redesign/bench/LOOP.md`). Arms: P = disk, V = skip-sync,
Z = scratch layer on the compressed RAM device. All verdicts pass in every run.

| Measurement | P (disk) | V (skip-sync) | Z (RAM scratch) |
|---|---|---|---|
| `bug_bts_5595` alone, quiet disk, seconds | 71.7, 68.6 | 33.7, 18.4 | 36.2, 19.6 |
| its synchronous writes to the disk | 61,799 / 60,526 | 67 / 58 | 240 / 43 |
| Panel v2 at 4 slots, quiet disk (one pair) | 312.4 | 280.6 | – |
| Panel v2 at 4 slots, contended disk | 410 – 682 (7 runs) | 280 – 364 (3 runs) | 285 – 300 (4 runs) |
| Panel totals: sync writes / MiB written to disk | 144,359 / 56,101 | 8,347 / 1,763 | 1,227 / 2 |

The first V and Z runs of `bug_bts_5595` include 16–17 s of one-time setup. The contended runs
fail the session's qualification rules and are reported separately for that reason.

- **Z does not follow the disk.** Its four panel runs stayed within 15 s of each other while the
  disk runs beside them doubled. V drifts with the disk, because its data is still written back.
- **The disk is shared.** func45 is one of 23 VMs on one hypervisor; the array under them wrote
  325–336 MiB/s at 97% utilisation while func45's own share was 58–146 MiB/s. Slow periods are
  neighbours pushing it over. A quiet disk is therefore not the normal production condition.
- **The 4-slot panel understates the gain.** `bug_bts_6915` (249 s, no disk dependence) is the
  floor in every arm. The suite-scale capacity curve (§7) is the measurement that counts.
- **RAM device memory:** 27 MiB for `bug_bts_5595`'s 6 GiB of writes; 81 MiB peak over the v2
  panel runs at 4 slots.

**This machine** (slow disk, panel v1, 2 slots, order P V Z Z V P, 48 of 48 pass in all six):

| Arm | Elapsed s | Sum of case s | Container CPU s | Host writes GiB | Write wait ms |
|---|---|---|---|---|---|
| P | 1,170.5 / 1,092.0 | 2,135 / 2,012 | 1,544 / 1,513 | 59.6 / 53.6 | 52.6 / 40.1 |
| V | 1,047.7 / 951.4 | 1,853 / 1,690 | 1,452 / 1,381 | 33.1 / 27.1 | 64.5 / 44.5 |
| Z | 936.7 / 907.5 | 1,706 / 1,669 | 1,423 / 1,372 | 0.8 / 0.9 | 8.6 / 11.3 |

V/P is 0.895 and 0.871; Z/P is 0.800 and 0.831. On Z the case seconds are 1.2 times the CPU
seconds, so at this load the panel is bound by CPU once the scratch layer leaves the disk. The
short scenarios (six rounds; medians): `bug_bts_5595` alone 132 s on disk, 48 s with skip-sync,
54 s on the RAM scratch; five sync-heavy cases 229 / 164 / 168 s.

- **Sync writes that skip-sync does not reach** exist on both panels (`bug_bts_9002` 4,423 →
  853, `cbrd_26896_b` 4,086 → 857 here; `cbrd_26446` and `delete01` on func45), but none of
  those cases gains more than a few seconds from Z over V. `bug_bts_9603` gains 3–6 s from
  either. Not worth chasing.
- **RAM device memory depends on the cases:** the v1 panel peaked at 498 MiB at 2 slots here,
  six times the v2 figure at 4 slots. The suite-scale peak is the open risk for Z; first
  figures are at the end of this section.
- **Reference against development, short benchmark, two rounds each** (A = what production
  runs, D = merged tree with requests side by side and parallel runs; disk in both): 12 short
  cases in one request 387 → 152 s; three one-case requests at once 594 → 23 s; one script run
  twice 438 → 38 s; `bug_bts_9603` alone 220 → 44 s. These ratios are
  for this machine's slow disk only; func45's are in §6.
- **Guard added for that risk:** `shell_scratch_max_used_percent` (default 70). A device at its
  memory limit fails writes for every run on it, so a run that starts while the device is at or
  above that share of its limit stays on the work directory.

**RAM device memory per case (added 15 December 20:12;
[zram_per_case.txt](session2-review-2026-12-15/zram_per_case.txt)).**

- *Panels v1 and v2, this machine, 1 slot, device counters sampled every second* (both runs 48
  of 48 pass): the median case holds 7 MiB of device memory, 31 of 96 more than 10 MiB, 5 of 96
  more than 50 MiB (`cbrd_28328` 475, `cbrd_27071_build` 361, `cbrd_22586` 126, `bug_bts_8065`
  80, `cbrd_25717_merge_stmt` 57). The device returns to its 8–13 MiB base after every case, so
  nothing accumulates. `bug_bts_5595` stores 2.4 GiB in 25 MiB.
- *The panels do not predict the suite.* On func45 the first Z run of the capacity curve (400
  cases, 8 slots, still running at 20:10) reached **3,683 MiB of device memory, 58% of the
  6,376 MiB limit**; the panel figures would have given 273 MiB typical and 1,197 MiB at worst
  for 8 slots. The peak was three cases alive together, `cbrd_23430`, `with_ddl_1` and
  `cbrd_27236_merge`: the device fell by 1.5–1.9 GiB as each container was removed, and at the
  peak 8,669 MiB stored took 3,644 MiB (ratio 2.4, against 20–100 for the usual case). Mean
  device memory over the first 885 s was 542 MiB, the median 390 MiB.
- *Consequences.* (1) No estimate for 28 or 42 slots is made from the panels; the curve's 16, 24
  and 32-slot runs measure it, and the harness cancels a run at 80% of the limit. (2) Device
  memory is host memory: in that run MemAvailable fell to 7.6 GiB (8.6 GiB in the disk run
  before it, with a dozen idle arm JVMs and 5 GiB of swap already in use on the host), so the
  limit cannot simply be raised to cover any slot count. (3) If the higher slot counts hit the
  limit, the candidate fix is to keep the few GiB-sized cases on disk (a per-case scratch
  footprint learned from earlier runs, as memory peaks are) instead of a larger device. Not
  built; decided after the curve.
- *Same run, host:* see the curve table below.

**Capacity curve, panel v3 (400 cases), func45 (15 December, to 21:50; runs in `runs-v3/`).**

| Slots | Arm | Elapsed s | Verdicts | Container-seconds | Cores busy | Cores in iowait | Process memory max, GiB | RAM device max, GiB | MemAvailable before / min, GiB | Disk writes, GiB |
|---|---|---|---|---|---|---|---|---|---|---|
| 8 | P (disk) | 1,324.6 | 400 pass | 10,188 | 4.29 | 1.18 | 10.1 | – | 18.9 / 8.4 | 472 |
| 8 | Z (RAM scratch) | 1,101.7 | 400 pass | 8,388 | 5.39 | 0.03 | 10.0 | 3.7 (58% of limit) | 18.5 / 7.4 | 15 |
| 16 | P | 832.4 | 400 pass | 12,728 | 5.99 | 3.10 | 14.8 | – | 20.1 / 6.3 | 471 |
| 24 | P | 707.9 | 400 pass | 16,284 | 6.60 | 4.88 | 19.1 | – | 23.9 / 5.9 | 469 |
| 16 | Z | cancelled at 46 s | – | – | – | – | 12.4 | 3.1 | 18.6 / 3.9 | – |
| 24 | Z | cancelled at 48 s | – | – | – | – | 17.2 | 3.7 | 24.8 / 4.1 | – |
| 32 | Z | cancelled at 20 s | – | – | – | – | 19.8 | 1.6 | 25.2 / 3.4 | – |
| 32 | P | cancelled at 93 s | – | – | – | – | 21.9 | – | 25.3 / 2.9 | – |
| 16 | Z, second run | **584.5** | 400 pass | 8,860 | 8.58 | 0.05 | 15.4 | 4.6 (74% of limit) | 25.7 / 8.7 | 15 |
| 16 | Y (Z + admission by peak) | 595.5 | 399 pass, 1 fail | 8,850 | 8.51 | 0.07 | 14.5 | 4.6 (74%) | 25.9 / 8.1 | 18 |
| 8 | Y | 1,088.5 | 400 pass | 8,333 | 5.36 | 0.17 | 9.7 | 3.7 (59%) | 26.2 / 14.9 | 15 |

Cores are of 16. Host columns come from the one-second samples (`hostsum.py`, `memsum.py`,
`cases.py`, `startup.py` in [session2-review-2026-12-15/](session2-review-2026-12-15/)); process
memory is the sum of the live containers' resident memory. The four finished runs of the first round
qualified under the func45 session's rules. All four cancellations were the harness's safety
rule (MemAvailable under 4 GiB), none the device limit. The first Z run at 16 slots had seven
idle arm JVMs still up (18.6 GiB available before the run); the second ran after they were
stopped.

- **Z at 16 slots: 584.5 s, 400 of 400 pass** (added 21:35). That is 0.70 of the disk arm at
  16 slots, 0.83 of the disk arm's best (707.9 s at 24) and 0.44 of the disk arm at 8. The
  container time hardly grew from 8 slots (8,388 → 8,860 container-seconds, against 10,188 →
  12,728 on disk), with 8.6 of 16 cores busy and none waiting on I/O. Both predictions made
  before the run held: 525–650 s, and a memory minimum of 6–8 GiB (measured 8.7).
- **The device reached 74% of its limit in that run** (4,730 MiB of 6,376), in the second
  minute, when the longest cases, which start first, were alive together (`cbrd_27236_merge`,
  `_04_volume_recovery`, `cbrd_23430`, `bug_bts_16030`, `with_ddl_1`; the device fell by about
  2 GiB as each group ended). **The guard worked:** one case that started at 21:09:20 with the
  device at 70% stayed on the work directory and passed. The func45 session's rules mark a run
  with such a case as unqualified, so the run is filed under `failed-005-Z-c16-curve1-unqualified`;
  the time is valid for the arm as designed. The statement further down that only memory, not the
  device limit, sets the slot count is therefore too simple: at 16 slots the device is 6
  points from the harness's 80% cancellation. After the first two minutes it stayed under
  1.2 GiB (mean over the run 865 MiB).
- **Arm Y at 16 slots equals Z, as predicted:** 595.5 s (+1.9%, one run each), 16 containers
  alive from the first seconds, nothing held back, same device peak (4,722 MiB), no case kept
  on disk.
- **One changed verdict in the Y run:** `_enhance_b2` (a broker log case, 11 s) failed; it
  passed in the other five runs of the curve. The difference is the order of five lines in
  the broker log (`P/E/C/T/Q` of one statement after the next one's), at 520 s into the run
  with 16 cases alive. It looks like a timing-dependent case and not an effect of the arm
  (Z at 16 slots passed it), but one run cannot tell; every further 16+ slot run is checked
  for it, and the case list of non-passes is kept per run.
- **Arm Y at 8 slots equals Z, as predicted** (added 21:55): 1,088.5 s against 1,101.7 s
  (−1.2%, one run each), 400 of 400 pass (`_enhance_b2` passed), qualified, 8 containers alive
  from the first seconds, no case kept on disk, device peak 3,773 MiB (3,683 in the Z run: the
  same three cases). Minimum available memory 14.9 GiB against 7.4 only because the idle arm
  JVMs were stopped before this run (26.2 GiB available before it, 18.5 before the Z run);
  process memory was the same (9.7 and 10.0 GiB). So admission by peak as configured costs
  nothing and changes nothing at 8 and 16 slots; its value is only above 16, which is arm Y2.
- **The host's swap has been full since the 16-slot disk run** (8 GiB swap file, under 0.5 GiB
  free at the low point of every run since, 0.46 GiB free with the host idle at 21:50, while
  25.4 GiB of memory is available). It is old pages of idle processes that nothing reads back;
  no run swapped measurably (33 MiB swapped out during Y at 8 slots). It means memory pressure
  has no swap left to go to, so the 4 GiB floor of the harness is the only margin.
- **Panel v1 at 8 slots on Z, twice:** 148.5 and 147.8 s, 48 of 48 pass, against 156.6–160.0 s
  in eight disk runs at 8 slots earlier the same day (−6%; this panel is bound by its longest
  case). Device peak 1,074 and 1,053 MiB, minimum available memory 18.8 GiB.

- **At 8 slots Z/P is 0.832** (223 s less), with 3% of the disk writes and no waiting on I/O.
- **The disk arm scales badly.** The same 400 cases took 10,188 container-seconds at 8 slots,
  12,728 at 16 and 16,284 at 24: from 16 to 24 slots the run got 15% shorter for 28% more
  container time, with 4.9 cores waiting on I/O. Z needed 8,388 at 8 slots. So the disk arm at
  24 slots (707.9 s) is what Z has to beat. If Z's container time stays as at 8 slots, Z at
  16 slots would take about 525 s (8,388 / 16); measured afterwards: 584.5 s.
- **Memory model, fits all eight runs within about 1 GiB:** MemAvailable = its value before the
  run − process memory − RAM-device memory. File cache does not count. Z is cancelled where P
  at the same slot count is not for two reasons: the device adds 3–4 GiB, and without disk
  waits the containers reach their memory within 20–40 s instead of 60–90 s.
- **Memory per case:** the median peak of process memory is 0.6 GiB (303 of 400 cases reach
  0.5 GiB), 34 cases reach 1 GiB and 6 reach 2 GiB (`bug_bts_5435` 4.3, `bug_bts_12516` 3.6,
  `cbrd_27299_cancel` 3.3, `bug_bts_17775` 2.8, `_12_shard_sample` 2.4, `bug_bts_8612` 2.3).
  The largest sum of peaks of cases live together was 18.0 GiB at 16 slots and 25.3 GiB at 24;
  the actual maximum was 14.8 and 19.1 GiB, about 80% of it.
- **Budget on func45:** 25.3 GiB available before a run, 21.3 GiB above the 4 GiB floor, up to
  4 GiB of that for the device: about 17 GiB for process memory. That is 16 slots without
  admission (expected minimum for the Z retry: 6–8 GiB available) and not 24. **Memory, not
  the device limit and not the CPU, sets Z's slot count on this host; the device limit stays.**
- **Admission by peak (arm Y) as configured is too loose for this host.** The tester admits
  against total memory × `scheduling_overcommit_mem` = 31.9 × 0.80 = 25.5 GiB and reserves
  peak × 1.2, so cases start while their peaks sum to under about 21 GiB; that leaves out the
  6.6 GiB the host uses when idle and the device. At 16 slots Y will hold back almost nothing.
  The fix needs no code: `node_mem_mb_capacity` (existing setting) replaces the detected
  total. **Arm Y2 = Y + `node_mem_mb_capacity=28000`** keeps the sum of peaks under 18.7 GiB
  (process memory near 15 GiB, plus at most 4 GiB of device), and moves the tester's own
  circuit breaker from 20.4 to 17.9 GiB of live container memory. Asked of the func45 session
  in note 3 ([NOTE3-for-func45.md](session2-review-2026-12-15/NOTE3-for-func45.md)): Y2 at 24,
  32 and 16 slots, then a reversed pair of the best two with the disk arm between them.
- **Open:** whether admission must also count what a case's scratch layer holds on the device
  (a learned per-case footprint). The second Z run makes this more likely: the device took
  4.6 GiB at 16 slots, above the 4 GiB allowed for it in the budget, and the heavy cases are
  the long ones that longest-first starts together. Three ways to handle it, to be chosen after
  Y2 at 24 slots: (a) leave it to the guard (cases starting above 70% run on disk; measured
  cost at 16 slots: one case); (b) raise the device limit, which is only safe while admission
  keeps process memory down, since device memory is host memory (minimum available was 8.7 GiB
  at 16 slots, so about 2 GiB could be given); (c) the learned footprint.
- **Full suite, first Z run at 16 slots: cancelled after 566 s by the device rule** (func45
  session, 22:30, with your go-ahead there; `runs-full/failed-001-Z-c16-fullpair1-...`, local
  copy `curve/f001-Z-c16-full`). Device 5,119 of 6,376 MiB (80%); memory was not the cause
  (minimum available 7.7 GiB, process memory at most 14.2 GiB). 29 cases had finished. The
  device held 3.2 GiB from 180 s to 500 s for the long cases started first, then rose 1.8 GiB
  in 45 s after both `bug_bts_8078` cases and `cbrd_25414` started. **The guard never acted:**
  it decides only when a run starts, and no run started between 523 s and the cancel; the
  growth came from runs already on the device. So option (a) above is ruled out for the full
  suite, and (b) alone is not safe (24.3 GiB available before the run − 14.2 GiB of processes
  − 80% of an 8 GiB limit is under the 4 GiB floor).
- **The cases that fill the device are known in advance by their write volume.** In the
  production suite of 14 December (session 2's `fullsuite/containers.json`) the two
  `bug_bts_8078` wrote 34.9 and 34.2 GiB each; four of the 16 cases started first wrote
  17–24 GiB. Whole suite, 3,861 containers, 4,310 GiB written: 15 cases of 20 GiB or more
  (509 GiB), 42 of 10 GiB or more (901 GiB, 21%), 93 of 5 GiB or more (1,251 GiB, 29%).
  Panel v3 has few of them, which is why the curve did not show this. **Next switch (not
  written yet):** a case whose known write volume is above a threshold keeps its scratch layer
  on the work directory. The tester already receives a predicted write rate and duration per
  test (`predicted.ioWriteBytesPerSec`, `durationMs`); whether those are filled for these cases
  is the first thing to check. The threshold is not known yet: three cases of 5.6–9.5 GiB
  written held 3.7 GiB together in the 8-slot run, so write volume is a rough measure.
  Without new code the only setting is a lower guard threshold (45%: the device stood at 50%
  when the three cases started); offered to the func45 session in note 4
  ([NOTE4-for-func45.md](session2-review-2026-12-15/NOTE4-for-func45.md)) as an option that
  needs your word. The disk run of the pair (P at 16 slots) started at 22:41.
- **The switch is written (15 December 23:15; source only, not compiled or tested yet):**
  `shell_scratch_max_case_write_mb` (tester, 0 = off). A run whose predicted write volume is
  above it keeps its scratch layer on the work directory. **The predictions are good enough to
  pick the cases:** the tester's `/score` gives one combined I/O rate, the builder sends half of
  it as the write rate, and that half times the predicted duration is the estimate. Against the
  measured writes of the 3,861 containers of the 14 December suite
  ([proxy.py](session2-review-2026-12-15/proxy.py),
  [result](session2-review-2026-12-15/proxy-2026-12-14-suite.txt)): for cases that wrote 1 GiB
  or more the estimate is 0.50 to 1.46 times the measured volume (10th to 90th percentile,
  median 1.05).

  | threshold on the estimate | cases kept on disk | of the 42 that wrote >= 10 GiB | of the 93 that wrote >= 5 GiB | written volume kept on disk |
  |---|---|---|---|---|
  | 2,048 MiB | 401 (10%) | 41 | 89 | 1,946 GiB (45%) |
  | 4,096 MiB | 144 (4%) | 41 | 80 | 1,340 GiB (31%) |
  | 8,192 MiB | 63 (2%) | 36 | 54 | 953 GiB (22%) |

  The one large case every threshold of 4 GiB or less misses is `bug_bts_14565` (65 GiB
  written, estimate 2.0 GiB). The cost is visible in the last column: the lower the threshold,
  the more of the suite's writing goes back to the shared disk. Which threshold keeps the
  device under its limit is not known from write volume alone (a rewritten or deleted file
  counts as written but holds no memory); it needs a run, first with 4,096. A test that comes
  without a prediction is not judged and uses the RAM scratch. The func45 harness files any run
  with the words "stays on the work directory" as unqualified; with this switch that line is
  expected.
- **Threshold for the one approved full-suite run: 1,900 MiB (16 December 00:10).** You ruled
  out a run with the guard at 45% and approved one full-suite run with the switch (func45
  session's record, 15 December 23:53). From the func45 session's `write-volume.csv` and the
  frozen statistics the arms use ([threshold.py](session2-review-2026-12-15/threshold.py),
  [counts](session2-review-2026-12-15/threshold-counts-2026-12-16.txt)):

  | threshold | cases on disk | of the 42 that wrote >= 10 GiB | of the 93 >= 5 GiB | written volume on disk | case-seconds on disk |
  |---|---|---|---|---|---|
  | 4,096 MiB | 142 | 41 | 80 | 31% | 17% |
  | 2,048 MiB | 399 | 41 | 89 | 45% | 27% |
  | 1,900 MiB | 454 | 42 | 91 | 49% | 30% |
  | 1,500 MiB | 721 | 42 | 91 | 57% | 38% |

  4,096 leaves `bug_bts_14565` on the device (63.7 GiB written in production, estimate
  2,038 MiB; never run on the RAM scratch). With one run approved, the value is the cautious
  one; the run's per-case device data is what a higher value will be chosen from. In the
  cancelled run the device was filled by cases that are all above 1,900
  ([f001time.py](session2-review-2026-12-15/f001time.py)): `bug_bts_4823` and `bug_bts_7197`
  from 80 s (0.6 to 3.8 GiB by 180 s), then both `bug_bts_8078`. The cases behind the peaks of
  the 400-case runs are above it too; the largest known holder left is about 650 MiB.
- **The switch was checked on a 48-case panel here, and the counts were corrected (16 December
  01:25).** Local arm W = RAM scratch + threshold 200 MiB, panel v1 at 2 slots: 48 of 48 pass;
  45 runs logged "stays on the work directory" and 3 used the RAM scratch, exactly the cases
  the formula puts above and below 200 MiB. All 45 logged volumes equal the code's formula to
  the MiB ([wcheck.py](session2-review-2026-12-15/wcheck.py)). That formula is the
  predictor's, not the plain mean used for the table above: the I/O rate is moved from the
  mean toward the maximum by (1 − confidence) × 0.5, and a case with fewer than 33 runs has
  rate and duration raised by up to 1.25 each. For a case with about 100 runs that is
  +0.1–0.5%; for a case with one run it is 1.53 times. With the code's formula
  ([counts2.py](session2-review-2026-12-15/counts2.py),
  [counts](session2-review-2026-12-15/counts2-2026-12-16.txt)):

  | threshold | cases on disk | of the 42 that wrote >= 10 GiB | of the 93 >= 5 GiB | written volume on disk | case-seconds on disk |
  |---|---|---|---|---|---|
  | 4,096 MiB | 150 | 41 | 86 | 32% | 18% |
  | 2,048 MiB | 425 | 42 | 90 | 48% | 29% |
  | 1,900 MiB | 480 | 42 | 91 | 51% | 31% |
  | 1,500 MiB | 754 | 42 | 91 | 59% | 39% |

  **1,900 stays.** The 26 added cases have 1–5 runs in the statistics (new cases, 2–4 GiB
  written each); none moves the other way. `bug_bts_14565` is at 2,061 MiB, 8.5% above the
  threshold. The panel's elapsed time (1,407.6 s) says nothing about the arm: with 45 of 48
  runs on disk it is the disk arm, and three analysis jobs were loading the machine.
- **The three settings of the approved run were run together here (16 December 01:39–01:55):**
  RAM scratch + threshold 200 MiB + `shell_overlay_volatile=true`, the 48-case panel at 2 slots:
  48 of 48 pass; the same 45 runs stayed on the work directory and the same 3 used the RAM
  scratch; all 48 case logs have the line `overlay: volatile` (none fell back to the plain
  mount); all 45 logged volumes again equal the formula. Elapsed 931.2 s, against 1,407.6 s for
  the same arm without skip-sync an hour earlier under other load: an indication only (same
  panel here: disk 1,092–1,171 s, skip-sync 951–1,048 s, RAM scratch 907–937 s). With that,
  note 5 went to the func45 session at 02:01
  ([NOTE5-for-func45.md](session2-review-2026-12-15/NOTE5-for-func45.md)).
- **Memory is the second risk of that run.** The disk run at 16 slots, first 83 minutes:
  process memory up to 17.7 GiB, minimum available 7.6 GiB, with no device memory. On the RAM
  scratch the device adds up to 4.4 GiB at the guard's 70%, which is at the 4 GiB floor. So
  note 5 asks for the run on arm W = Y2 (admission by peak, capacity 28,000) + the threshold
  when Y2 at 16 slots on the 400-case panel is clean, and W = Z + the threshold otherwise.
  The disk run is slower than assumed: about 100 cases finished in 83 minutes (the long ones
  first); its end is nearer 02:00–02:40 than 01:30.
- **Standing so far (16 December 05:30):** arm Y2 (RAM scratch, admission by peak, capacity
  28,000) beats Z at a fixed 16 slots (584.5 s) on the 400-case panel:

  | run (func45, v3) | elapsed | verdicts | live cases (median of 30 s samples / max) | min avail | device max | host swap out |
  |---|---|---|---|---|---|---|
  | Z 16 (005 retry) | 584.5 s | 400 pass | 16 / 16 | 8.7 GiB | 4,730 MiB | 272 MiB |
  | Y2 cap 24 (007) | 454.5 s (0.78) | 398 pass, 2 fail | about 20 / 24 | 4.8 GiB | 4,356 MiB | 2,064 MiB |
  | Y2 cap 32 (008) | **410.6 s (0.70)** | 400 pass | about 21 / 32 | 7.5 GiB | 4,509 MiB | 338 MiB |
  | Y2 16 (009) | 589.8 s (1.01) | 400 pass | 16 / 16 | 6.5 GiB | 4,499 MiB | 168 MiB |
  | Y2 cap 24 (010, reversed pair) | 440.4 s (0.75) | 399 pass, `_enhance_b2` | – / 24 | 5.4 GiB | 4,585 MiB | 113 MiB |
  | P 24 (011, reversed pair; disk) | 705.0 s (1.21) | 399 pass, `cbrd_26944_03` | – / 24 | 7.4 GiB | 26 MiB | 186 MiB |
  | Z 16 (012, reversed pair) | 584.2 s (1.00) | 400 pass (unqualified: 1 guard fallback) | – / 16 | 8.7 GiB | 4,720 MiB | 131 MiB |

  *Added 05:55:* Y2 at 16 equals Z at 16 (589.8 against 584.5 s): at 16 slots admission by
  peak does not bind, as expected. The Y2 cap-24 repeat is 440.4 s (first 454.5 s: 3% apart).
  P 24 repeats its curve run (705.0 against 707.9 s, 0.4%); it writes 467 GiB to the disk per
  400 cases, Y2 13–30 GiB. `cbrd_26944_03` failed once on Y2 and once on P, so it is not a RAM-
  scratch effect. *Added 06:10:* Z 16 (012) closed the reversed pair at 584.2 s, 400 pass
  (first run 584.5 s: 0.05% apart). The harness marked it unqualified only because the guard
  kept one case on disk (device at 72% of its limit at 05:52, threshold 70%); verdicts and
  timing are usable. Reversed-pair result: Y2 cap 24 is 0.75x Z 16 and 0.62x P 24.

  At cap 32 the memory budget, not the slot cap, set the number of live cases (18–24 most of
  the time, 32 only briefly), which is the idea-6 mechanism working. Cap 24 came within 0.8 GiB
  of the 4 GiB floor (67 s under 8 GiB) and had two failures (`_enhance_b2`, a known unstable
  case, and `cbrd_26944_03`); cap 32 had neither. Neither was cancelled; no guard fallback.
  410.6 s is 1.1–1.3x the panel's floor (320–375 s, below).
- **Full-suite disk reference (P, 16 slots, 15–16 December):** 22,201 s (6 h 10 min),
  3,818 pass / 15 fail / 2 execution_error of 3,835; unqualified by the harness because the
  disk was saturated 14,681 of 22,178 s (throttled 89 minutes). Production took 3.5 h on
  14 December at 28–42 slots.
- **Full suite on the RAM scratch, arm W, 16 slots (func45, 16 December 06:03–07:59):
  6,973 s (1 h 56 min), 3,827 pass / 6 fail / 2 execution_error of 3,835, qualified, no
  safety cancel** (`runs-full/001-W-c16-fullW1`; local copy `~/bt_bench/dev/curve/full-W-c16`).
  W = Y2 (admission by peak, `node_mem_mb_capacity=28000`) + RAM scratch +
  `shell_scratch_max_case_write_mb=1900` + `shell_overlay_volatile`. Against the same tests:
  0.84x production's 8,258 s (which used 28–42 slots) and 0.31x the disk arm's 22,201 s at
  16 slots (P on a saturated array).
  - *Verdicts against production of 14 December* (3,834 cases in both): 35 differ; 32 pass
    here and failed in production. 3 go the other way: `bug_bts_6279` (exit 137) also failed in
    the disk run P16, so it is not the RAM scratch; **`cbrd_25817` and `02_rebuild_lib` failed
    only here** (passed in production and in P16). Both look like timing races, not storage:
    `02_rebuild_lib` ran `restoredb` while the server of the previous step still held the
    volume ("is in use by user root on process 519", case took 11 s); `cbrd_25817` is an expect
    script whose CTRL+C test did not capture `DBMS_OUTPUT`. Neither has run on the RAM scratch
    before, so one run cannot tell flake from regression; the "re-run alone" switch (§5.2,
    item 1) is the production answer either way. The watched cases (§5.2, CUBRIDQA-1323) all
    pass: `bug_bts_8144` (on the RAM device), `bug_bts_6867` (kept on disk), all 22
    `itrack_10001`, and `_enhance_b2`.
  - *Storage:* 480 cases kept on disk by the write-volume switch (the counted 454 + cases
    without production data), 3,355 on the RAM scratch, no guard fallback, overlay volatile in
    all 3,835 logs. The **device peaked at 1,337 MiB, 21% of its 6,376 MiB limit** (the
    cancelled Z run reached 5,119 MiB). Storage saturated 79 s of 6,948; iowait 0.38 cores.
  - *Host:* 7.0 of 16 cores busy on average; MemAvailable minimum 7.9 GiB (3 s under 8 GiB;
    floor 4 GiB), process memory of live cases at most 16.2 GiB; swap already full before the
    run (production JVMs). The host wrote 1,671 GiB to `vda` (production's suite 4,297 GiB).
  - *What bounds it is the slot count:* 16 cases were live 42% of the time and 14–16 for 80%;
    the run used 102,029 of 111,776 slot-seconds (91%), and the tail after the last moment with
    16 live was 30 s (longest-first). Production spent 187,259 case-seconds on the same suite,
    so a case costs 0.54x of its production time here. More speed needs more slots, which is
    a memory question (Y2 at cap 32 held on the 400-case panel, §5.3); idea 7's W2 run at cap
    48 was the approved test of it; *16 December 09:20: idea7.sh said no (a flaky case failed
    once in each idea-6 pair; speed 0.78 and 0.76, §5.3), so W2 waits for your new go-ahead.*
  - *Threshold:* a replay with this run's device data
    ([threshold.py](session2-review-2026-12-15/threshold.py); output
    `~/bt_bench/dev/wvol/threshold-W16full-2026-12-16.txt`) predicted 2,384 MiB at 2,048
    (120 MiB per GiB written) where the run measured 1,337 MiB at 1,900: the model is
    pessimistic by about 1.8x. At 4,096 (142 cases on disk instead of 480, case-seconds on disk
    17% instead of 30%) it predicts 2,295–4,365 MiB, under the guard's 70% (4,463 MiB) even at
    the pessimistic rate; the one case of 8 GiB+ written that would move to the device is
    `bug_bts_14565` (63.7 GiB written in production, estimate 2,038 MiB). **Proposal: 4,096 for
    the next full-suite run on the RAM scratch, with the guard and the 80% rule unchanged**
    (your go-ahead; decision 11). **APPROVED by you on 16 December (~10:45): 4,096 MiB.** It is
    applied in W2 only (`shell_scratch_max_case_write_mb=4096`, NOTE6); arms W, Z, Y2 keep
    1,900. Rollout step 10 (§12) now recommends 4,096; W2's device peak and kept-on-disk count
    check the prediction above (142 cases, 2.3–4.4 GiB).
- **Floor for this panel on this host:** the longest case, `bug_bts_13355`, takes 316 s on Z
  (349 s on disk at 8 slots, 445 s at 24); the CPU the panel uses is about 6,000 core-seconds,
  375 s on 16 cores. No arm can go under about 320–375 s; the best measured is 584.5 s (Z at 16 slots).
- *Heaviest device users in the 8-slot run:* the peak of 3,683 MiB was `cbrd_23430`,
  `with_ddl_1` and `cbrd_27236_merge` together; the next was 1,570 MiB; outside those two
  periods the device stayed under about 730 MiB. 65 of 382 attributed cases released 100 MiB
  or more.

### 4.2 Ad-hoc requests, measured here on 15 December, night

Local benchmark (`~/bt_bench/dev/devbench.py`, 2 slots, rounds 016–021, order Q P R R P Q, then
022–024, order F Q F; the numbers compare arms on this machine only). P is the merged tree with
the adopted switches; R adds `attempt_parallelism=4`; Q adds `max_concurrent_requests=4`; F is Q
plus `request_slot_sharing=fair`. Seconds from submit to the last answer.

| Scenario | P | R (parallel runs) | Q (requests side by side) | F (Q + fair slot sharing) |
|---|---|---|---|---|
| Three one-case requests submitted together | 37.4, 36.0 | 41.4, 37.8 | 28.0, 23.5, 24.0 | 29.4, 21.1 |
| One case, two runs, one request | 48.1, 47.1 | **33.7, 41.2** | 49.9, 50.8 | not run |
| A 5-second case submitted 60 s after a 48-case request | 1,022.6, 1,041.7 | not run | 392.4; **601.2 and 601.2 with the answer "error"** | **54.2, 44.7** |
| The 48-case request in that scenario | 1,074.6, 1,093.3 | not run | 1,107.5, 1,090.5, 1,106.3 | 1,134.5, 1,104.2 |

- **Each switch helps its own scenario and leaves the other alone.** Requests side by side:
  1.43x on three small requests (medians 36.7 and 25.7 s). Parallel runs: 1.27x on a two-run
  request (47.6 and 37.4 s). Both together (arm D, earlier rounds): 23.2 and 37.5 s. All
  verdicts pass except the one below.
- **Requests side by side must not be switched on alone.** Behind a 48-case request on 2
  slots the short request got its first slot after 384 s in one round and none in the other:
  after 10 minutes the builder's stall rule (`smart_scheduling_stall_timeout_minutes`, meant
  for testers that are down) answered "Not run: no tester could take this test for 10
  minutes", status `error`. The case was never run. Cause: each request schedules for itself;
  the 48-case request refills a slot the instant its own test returns, the later request
  looks every 5 s and sees none free. On disk the short request is still better off than
  on P, where it waits for the whole suite (about 1,030 s), but a wrong `error` answer is not
  acceptable.
- **Fix: `request_slot_sharing=fair`** (off by default; §9). A request that holds its share of
  the slots leaves a freed slot to a request that holds less, and in this mode a request that
  waits while another request's tests run is not counted as stalled.
- **Measured, rounds 022–024 (16 December 00:00–00:50): with the fix the short request is
  answered in 54.2 and 44.7 s, with the right verdict, against 1,022.6 and 1,041.7 s on P
  (about 21x)** and against 392 s or a wrong `error` on Q alone (the Q round between the two F
  rounds gave the `error` again, so it is the rule and not an accident). The request logs show
  what was expected: the 48-case request logged "Leaving a free slot to a request that holds
  less than its share" once, at its next finished case, 46 s and 37 s after the short request
  arrived; the short case then ran for 8 s. Three small requests together: 29.4 and 21.1 s, the
  same as Q. All verdicts pass (48 + 1 in both rounds).
- The 48-case request took 1,134.5 and 1,104.2 s with fair sharing, against 1,074.6–1,107.5 s
  in the five rounds without it. It gives up one slot for one 8-second case, so no cost is
  expected beyond that; the 1,134.5 s round is 2.4% above the highest of the others and is one
  run. Not a measured cost, not excluded either.
- **Consequence for the rollout:** `max_concurrent_requests` above 1 goes on only together with
  `request_slot_sharing=fair`.

### 4.3 Compressed swap (research idea 1): without and with it, here, 16 December 01:15–02:27

RAM scratch (arm Z, build `90d822f38cbb`), panel v1 (48 cases), this machine (7 cores, 11.7 GiB,
swap on the disk only, `vm.swappiness` 30). The harness's memory floor was set to 1 GiB for these
runs (4 GiB would cancel them here). One run each; both qualified
([swapsum.py](session2-review-2026-12-15/swapsum.py),
[output](session2-review-2026-12-15/swapsum-swap0-2026-12-16.txt)).

| Slots | Compressed swap | Elapsed s | Verdicts | MemAvailable before / minimum, MiB | Swapped out / in, MiB | Highest rate over 10 s, pages/s out / in | Major faults | Process memory max, MiB | Seconds with all slots busy | Cores busy / in iowait |
|---|---|---|---|---|---|---|---|---|---|---|
| 8 | no | 329.6 | 48 pass | 8,912 / 2,698 | 274 / 99 | 1,429 / 1,265 | 13,961 | 5,366 | 196 | 5.51 / 0.13 |
| 10 | no | 366.8 | 48 pass | 8,934 / 1,921 | 789 / 394 | 3,159 / 3,280 | 42,017 | 6,244 | 135 | 5.15 / 0.18 |
| 8 | yes | 286.7 | 48 pass | 8,825 / 2,513 | 178 / 40 | 2,089 / 178 | 10,969 | 5,565 | 160 | 5.22 / 0.02 |
| 10 | yes | 312.0 | 48 pass | 9,184 / 2,525 | 502 / 219 | 3,104 / 2,119 | 51,443 | 5,988 | 118 | 4.54 / 0.03 |

- **10 slots was slower than 8 here (+11%)** with 2.9 times the swap traffic and 3 times the major
  faults, and fewer cores busy. Nothing was cancelled and no verdict changed. At 2 slots the same
  panel swapped out 68–86 MiB and kept 5.0–5.3 GiB available.
- The panel on this machine is also short of CPU at these slot counts (5.2–5.5 of 7 cores busy),
  and its last 50–110 s are the tail of the longest cases alone. So the comparison that counts
  is the same two runs with the compressed swap on, not 8 against 10.
- Conditions: load before the runs 3.0 and 2.7 (analysis jobs of the other session); the 8-slot
  run started 30 s after a disk-bound panel ended (start probe p90 86 ms, on the disk, which
  this arm barely uses); the loop's own reading scripts ran during both. The local sampler does
  not record the RAM device's memory.
- **With the compressed swap (16 December 02:15–02:27; `swap-apply` at 02:07: zram1 5.7 GiB,
  priority 100, `vm.swappiness` 100; same arm build; one run each, both qualified, nothing
  cancelled):** 286.7 s at 8 slots (−13%) and 312.0 s at 10 slots (−15%), the same 48 verdicts
  ([output of all four](session2-review-2026-12-15/swapsum-swap0-swap1-2026-12-16.txt)).
- **These two runs do not show that the compressed swap is the cause.** The baseline ran beside
  the other session's analysis jobs and the second half did not: CPU used outside the test
  containers was 587 and 690 core-seconds in the baseline against 425 and 328 with the swap
  ([swapcpu.py](session2-review-2026-12-15/swapcpu.py)), which on 7 cores that are already
  short is 7% and 14% of the machine, about the size of the difference in elapsed time. The
  gain criteria written before the run were not met either: 10 slots is still slower than 8
  (+9%; +11% before), and major faults at 10 slots went up (51,443 against 42,017), down at 8
  (10,969 against 13,961).
- What the runs do show: no harm (verdicts, nothing cancelled, minimum MemAvailable 2.5 GiB in
  both against 2.7 and 1.9); swap traffic lower (out 178 and 502 MiB against 274 and 789; in 40
  and 219 against 99 and 394); time in iowait near zero (0.02–0.03 of a core against
  0.13–0.18); the swapped pages compress 3.4 to 1 (448 MiB held in 131 MiB after the runs).
  Memory pressure on this machine at 8–10 slots is mild (under 0.8 GiB swapped), so it cannot
  show what func45 would gain at 24 or 32 slots, where the runs were cancelled at the 4 GiB
  MemAvailable floor.
- **Open:** a clean local answer needs the baseline again on a quiet machine: `swap-revert`
  (root), the two runs, `swap-apply`, the two runs (about 25 minutes of measuring). The func45
  question (RAM scratch at 24 and 32 slots with the compressed swap) needs root there and a
  go-ahead, and comes after the full-suite run on arm W and heavy-16.

### 4.4 Ad-hoc SQL: where the time goes (work list item 5; accounted 16 December 11:20, measured locally 16 December 16:38–16:53)

**Measured (16 December 16:38–16:53, dev arm D, `~/bt_bench/dev/sqlmeas.sh`, step table by
`dev/sqlsteps.py` from `docker logs -t`; local timing, relative only).** One custom SQL case (the
4-statement case, its real answer) per request, requests one after the other; P1 uses the
bench-only repository copy of the same case. **All 13 requests passed.**

| Round | Requests | Submit to callback |
|---|---|---|
| S0, seed off (production setting) | 5 | **median 86.1 s** (84.2–91.9); production median 86 s, one func45 log 102 s |
| S1, `sql_seed_enabled=true`, cold (req01: seed container 55.5 s, then the case) | 1 | 84.8 s: a cold seed costs nothing extra over seed off |
| S1, warm | 4 | **median 25.3 s** (25.0–25.6); session 2 on func45: 29.9 s |
| P1, `sql_exec_mode=pool`, 1 agent | 1, 5, 1 cases | 28.1 s, **36.0 s for 5 cases**, 26.6 s |

Where a warm seeded case's 25.3 s goes (S1 req02–05; every step varies by at most 0.2 s across
the four):

| Step (marker lines) | Seconds | What it is |
|---|---|---|
| submit → `Verifying` | 2.1–2.3 | builder dispatch, tester prepares the payload and the seed reflink, `docker run` |
| `start database` → `master start: success` | 2.1 | `cubrid service stop` + **`sleep 1`** (tester script) + master start (1.0 s) |
| master → broker start | 0.65 | first broker start (`cubrid service start`) |
| broker → `@ cubrid heartbeat start` | 1.07 | **`sleep 1`** (tester script) |
| heartbeat start → `server start: success` | 2.2 | the server boot |
| `applylogdb start` → `heartbeat start: success` | **10.0** | **CUBRID's own fixed wait**: `sleep (HB_START_WAITING_TIME_IN_SECS)` with the constant 10 (`src/connection/heartbeat.h:56`, `util_service.c` `us_hb_start`), after copylogdb/applylogdb start |
| `broker stop` → `broker start: success` | 1.9 | `cubrid broker restart` (stop 1.3 s) |
| → `SQL_ENV_READY` | 2.25 | **`sleep 2`** (tester script), then the first `changemode` check passes (0.25 s) |
| `SQL_ENV_READY` → `SQLCASE_RESULT` | 1.5–1.8 | ConsoleAgent JVM, connect, the case, the verdict |
| `SQLCASE_RESULT` → callback | 0.7–1.2 | container exit, log copy, callback |

With the seed off the same steps follow `make_locale.sh` **41–43 s** and `createdb` + `loadjava`
**10.5–20.7 s** (26.4 s on the arm's first SQL request), plus 4.4–5.6 s of setup checks; that is
the 61 s the seed removes. The pool (P1) does not skip the database start: **each request
provisions its own agent** (the full 22 s start above, then `AGENT_READY`), so a 1-case
request costs the same as per-case (26.6–28.1 s) and the gain is per extra case: 5 cases in 36.0
s, the first 4 s after `AGENT_READY` and about **2.4 s per further case** (instead of 25 s each).
Session 2's "26.6 s through the pool" was this agent launch, which settles the open point below.

**Conclusions.** (1) Of the warm 25.3 s, **10.0 s is the engine's fixed HA wait**, 2.2 s the
server boot, **4.1 s the tester script's plain sleeps** (1 + 1 + 2) and 1.3 s the broker stop
in `broker restart`; ConsoleAgent and the case 1.6 s. (2) `sql_fast_start` as proposed below
(sleeps, broker, poll every 0.2 s; HA kept) saves about **5–6 s → about 19–20 s** (-22%),
without changing what is tested. **Written 17:05 in its conservative form** (no `service stop`, no
fixed sleeps, readiness polled every 0.2 s and, in the HA branch, also the broker; the broker
restart is kept): expected about **4 s → about 21 s**. Compile check 47 of 48 (`ActualSamplerIoTest`,
a docker I/O timing test this change does not touch, failed once and passed 2 of 2 alone);
`SqlTestSupportTest.testFastStartScript`: switch off = the old script byte for byte, `bash -n`
on both. **Live:** one cold-seed request passed (17:16); its partial log shows master up 1.06 s
after `start database` (2.1 s before) and heartbeat 0.08 s after the broker (1.07 s before). The
A/B rounds (`dev/sqlmeas2.sh`: F1 fast / S1b plain / F2 fast / PF pool + fast) were stopped after
that request because the loop was put on hold (17:12); they are the next step. (3) The 10 s is the largest single item; it can be overlapped
(run `cubrid hb start` in the background, start the case once `changemode` says active, then
still require `hb start` to succeed before the verdict is reported), but whether the database is
active before the 10 s are over is not measured, and running the case while `hb start` is still
in its wait is a change to the start sequence that production's `run.sh` does not make: **your
decision** (NOTICES 17:15). With both, a warm fresh-container case would be about 9–10 s. (4) The
floor of a fresh container with HA kept as it is: dispatch 2.1 + master 1.0 + server 2.2 + HA
10.0 + broker 0.6 + readiness 0.25 + agent and case 1.6 + exit 0.8 = **about 18.6 s**; the pool's
marginal case is 2.4 s.

*Accounted from code before the measurement (16 December 11:20), kept for the record:* the source
was the generated scripts
(`SqlScriptFactory`, `SqlDockerExecutor`, `SqlSeedCache`) and one production ad-hoc request,
`req_20261215_181132_6686` on func45 (custom SQL case, two builds, seed off).

**Production, seed off (the 86 s median).** Build d0cfb4d: `docker run` 18:12:44, ConsoleAgent
prints the case at 18:14:20, log verified 18:14:26. **102 s, of which the case is under 1 s.**
The container log shows the order: `cubrid_rel`, `make_locale.sh` (compiles the all-locales
library), `createdb` 512 MB (1.5 GB on disk), `loadjava` (javac and 12 classes), then the start
in **HA mode** (`cubrid heartbeat start`: server boot with a recovery check, `copylogdb`,
`applylogdb`), broker stop/start, the readiness loop, ConsoleAgent. The log has no timestamps,
so the split between these steps is not in it. The second build of the same request (ce34603)
waited 49 s before its `docker run` (image not yet built for that commit): a two-build request
is at least the longer of its builds plus any image build.
**First local split (16 December 16:36, one custom SQL request, seed off, dev arm D,
`~/bt_bench/dev/sqlmeas/smoke`; `docker logs -t`):** 103.9 s from submit to callback (production
102 s). `docker run` at +3 s; setup checks 5.6 s; **`make_locale.sh` 42.9 s; `createdb` +
`loadjava` 26.4 s**; broker start 3 s; `cubrid heartbeat start` 12.3 s (of which the server
start 2.2 s, the rest the HA processes); broker stop + start 2 s; readiness 2.3 s; ConsoleAgent
and the case 2.6 s; container exit to callback 1.6 s. So 69 s of the 104 (two thirds) is the
database preparation the seed removes. Five-request rounds with the seed off, on, and through
the pool are measured next (`dev/sqlmeas.sh`).

**Seed on (session 2: 57.1 s cold, 29.9 s warm, 26.6 s through the pool; one observation each,
under a CPU limit).** The seed removes make_locale, createdb and loadjava (a reflink copy of the
seeded database, cp `--reflink=always`, metadata only). What is left in a warm per-case
container, in order, with what the code fixes and an estimate where it does not:

| Step | Fixed in the code | Estimate |
|---|---|---|
| Tester: image inspect, CTP payload copy (22 MB, 559 files), seed reflink copy, `docker run` | – | 1–3 s |
| `cubrid_rel`, `chown -R` of the seed, bind mount, conf copy | – | under 1 s |
| `cubrid service stop`, **`sleep 1`**, `service start` (master, broker), **`sleep 1`** | 2 s | 3–4 s |
| `cubrid hb start` (HA) or `server start`: server boot + HA processes | – | 5–10 s |
| `cubrid javasp start` when the build supports it (a JVM) | – | 2–4 s |
| `cubrid broker restart`, **`sleep 2`** | 2 s | 3–4 s |
| readiness loop (`changemode` or `server status`), **`sleep 2` per try** | 0–2 s per try | 0–6 s |
| ConsoleAgent JVM, connect, the case, verdict | – | 2–4 s (case about 1 s) |
| `chown -hR` of the workspace, container exit, `docker rm`, log copy | – | 1–2 s |
| **Sum** | **4 s of plain sleeps, 2 s poll granularity** | **18–38 s** (observed 29.9 s) |

What this says: about half of the warm 30 s is the database start in HA mode and the fixed
sleeps around it; most of the rest is three JVM/process starts (javasp, broker, ConsoleAgent) and
container setup and teardown. The 26.6 s "through the pool" does not fit that picture if the
agent was already provisioned (its DB is up, so only ConsoleAgent and `docker exec` are left); it
most likely included the agent's own launch (one observation, first case of the pool). This is
the open point the measurement below settles.

**Measurement (done 16 December 16:38–16:53, results at the top of this subsection; planned as):** one local arm
with `sql_seed_enabled=true`, one repository SQL case, five requests one after the other (first
= cold seed), and beside it `docker logs -t -f` on each `tester_*` container as it appears, which
timestamps every line of the script's output; the step boundaries are the existing lines
(`Verifying CUBRID installation`, `start database`, `@ cubrid heartbeat start`,
`++ cubrid server start: success`, `@ cubrid broker stop`, `SQL_ENV_READY`, ConsoleAgent's
`[hh:mm:ss] Testing`, `SQLCASE_RESULT`). The same with `sql_exec_mode=pool` (five cases into one
agent) answers the pool question.

**Switch (16 December 17:15: worth writing, about 4–6 s of the warm 25.3 s; written 17:05 as `sql_fast_start`, off by default, in `SqlScriptFactory`/`BuilderConfig`/`SqlDockerExecutor`, `conf/tester.conf`; HA overlap separate, your decision). As first proposed:** `sql_fast_start` (off by default), in
the tester's own generated script only: in a fresh container skip `cubrid service stop` and the
two `sleep 1`; `broker start` instead of `broker restart` plus `sleep 2`; poll readiness every
0.2 s instead of 2 s. HA mode, javasp and the database itself stay as they are (production runs SQL
in HA mode; changing that changes what is tested). Expected gain 4–8 s of the 30 (to about 22–26 s); the floor of a
fresh-container design is then server boot + broker + ConsoleAgent, about 10–15 s. Below that
only a ready database helps: the existing pool mode for ad-hoc requests, at about 3–5 s
(ConsoleAgent and the case), with the isolation question (one database across cases) that
session 2 left open. No proposal goes to func45 before the local measurement.

### 4.5 The full SQL suite: how its time is spent and a time-balanced distribution (16 December, evening)

**Data:** production's two full-suite runs of 14 December (`req_20261214_110602_63ac`, build
1a9d714, and `req_20261214_190532_1423`, build d0cfb4d; 18,182 and 18,189 cases, Docker, release,
`until-pass` x 2), their per-case times from the report (`durationMs` of every case a shard passed),
and three one-by-one requests of 16 December (400 and 2 x 1,000 cases, debug, pool mode).

**Where the time goes (run of 19:05, 73.6 min in all):**

| Phase | Wall | What it is |
|---|---|---|
| Listing and setup | about 0.5 min | |
| Shards, 10 at 2 at a time | 32.0 min | 38.7 min of case time (mean 128 ms, p99 1.6 s) plus 65–96 s fixed a shard (DB creation, CTP start and stop) |
| Re-run of the 301 shard failures | 41.5 min | each case: warm agent (2 s), then a fresh container because it failed (`sql_fresh_verify_on_fail`, ~86 s), then attempt 2 in another fresh container (~86 s); 88 agent launches; **0 of 301 passed** |

The morning run had 6 failures: 31.8 min of shards and 2.5 min of re-runs (37.6 min in all).

**Why the shard phase takes 32 min for 38.7 min of case time on 2 slots:** the shards are cut by
case count, so the one holding `sql/_36_guava` (488 cases, 9.9 min of case time) is the smallest
by count, starts last, and runs 13.4 min alone at the end. Ordering alone (longest first) brings
it to 26.0 min. And with today's whole top-level directories no slot count gets under 13.2 min,
because that one shard sets the floor.

**Per-directory times are stable:** the 475 directories one level below the top-level ones
(`sql/_36_guava/cbrd_27299`, the largest at 2.4 min) differed by at most about 7% between the two
runs, across two builds. So a plan trained on one run predicts the next.

**Simulated on the real times** (planned on the 11:06 run, scored on the 19:05 run; the model
reproduces today's shard phase at 31.4 min against 31.8 and 32.0 measured):

| Slots (shards at once) | Today (10 top-level shards, index order) | Today, longest first | Time-balanced, one shard a slot |
|---|---|---|---|
| 2 | 31.4 min | 26.0 | 20.7 |
| 4 | 13.2 | 13.2 | 11.0 |
| 6 | 13.2 | 13.2 | 7.9 |
| 8 | 13.2 | 13.2 | 6.2 |
| 10 | 13.2 | 13.2 | 5.3 |

More shards than slots is worse: each one adds its ~70 s fixed cost, and the history is accurate
enough that finer shards buy no balance.

**What was built (`sql_batch_plan=time`, the new default for Docker; `dirs` keeps the old cut):**
1. **Units and history:** a shard is made of second-level directories, weighted by each case's
   measured time. The builder keeps the times (`SqlCaseTimes`, `<work_dir>/sql_case_times.tsv`,
   a `_debug` file for debug builds). After every full suite it folds in what the shards
   measured, half old and half new. Without history every case weighs 130 ms (or the known
   mean), so the shards are balanced by case count at the same level.
2. **Plan:** LPT. The largest unit goes into the shard with the least time, one shard per slot
   (`sql_batch_shards=0`, auto). A top-level directory that lands whole in one shard is named
   whole.
3. **Dispatch:** the shards are labelled and queued longest first. Each request carries its
   predicted duration, so the tester's queue also takes the longest first.
4. **Staging a part of a top-level directory:** the tester copies the whole directory, so every
   support file a case reads is there. It then deletes the case files outside the shard's parts,
   and CTP runs what is left.
5. **Re-runs:** a case its shard failed runs once alone, in a fresh container, never on a warm
   agent (`sql_batch_rerun_runs=1`; 2 restores a second chance). The shard's run counts as the
   first. For the 301 failures of 19:05 that is one fresh container each instead of a warm run
   plus two fresh containers: about 301 x 75 s / 21 at a time = **about 18 min instead of 41.5**.
   With the SQL seed (if func45's work directory supports reflink) it would be about 4 min.

**Expected on func45, not yet measured:**
- Shard phase 20.7 min at today's 2 slots, 7.9 at 6, 6.2 at 8. More than 2 at once needs
  `sql_batch_per_tester` raised, after measuring a shard's memory and CPU. The 4 GiB container
  limit is the only figure today; no shard's actual use was recorded.
- Re-runs about 18 min (301 failures) or about 1 min (6 failures).
- So the 19:05 suite would take about 39 min at 2 slots and about 25 min at 8, against 73.6.
- The run with 6 failures would take about 22 and 8 min, against 37.6.

**How many shards, decided per suite (your decision, 16 December ~20:00):**
- **The idea:** a shard runs one case at a time, so it is one test on its tester. It takes one
  slot under `max_concurrent_tests_*`, like a shell case. The count is computed when the suite
  starts (`SqlShardCount`), with a maximum in builder.conf (`sql_batch_max_shards=16`).
- **The count** is the smallest of:
  - the testers' free slots;
  - the shards their free memory holds (MemAvailable less 2 GiB, divided by a shard's memory:
    the largest measured shard peak x 1.25, or the 4,096 MB limit before any shard was measured;
    the tester now samples each shard container and returns its peak, and the builder keeps it
    with the case times);
  - one shard per 3.5 min of predicted case time;
  - the number of units;
  - the maximum.
- **Why the work limit:** from 12 shards on, func45's suite takes 5.1 min whatever the slots (the
  largest unit sets it). Each extra shard only adds ~70 s of setup and a 768 MB `createdb`: 28
  shards would write about 21 GB at once on func45's busy disk, against about 8 GB for 11.
- **`sql_batch_per_tester`** now defaults to 0, meaning decided as above. A number caps it.
- **How SQL is used:** you put it at about 95% single cases, about 3% a few cases (usually under
  10, almost never over 50), and about 2% the full suite. Only the full suite uses shards; one or a
  few cases run alone each, in a fresh container or on a warm agent. So what matters for nearly
  every SQL request is one case's time: about 86 s today without the seed, about 25 s with the seed,
  and about 11 s expected with the Docker start of 16 December plus the seed. Enabling
  `sql_seed_enabled` on func45 needs a reflink-capable work directory (§4.4).

**Open:**
- A shard's peak memory and CPU, measured (the live test samples them), to check the memory
  limit on the shard count above.
- The verdict check: cutting top-level directories changes which cases run before a case in the
  same database, so a case that depends on an earlier case's leftovers could change verdict. The
  first time-planned full suite is compared, case by case, with a `dirs` run of the same build.
  Any difference is run alone on both.

**Measured on func45 (NOTE7 step 4, arm L = c179cadc, 16 December 21:21:48–21:38:07; copy in
`~/bt_bench/dev/f45-sqlL/`):**
- **978.9 s, 18,053 of 18,053 pass, done, no cancel; MemAvailable minimum 15,550 MiB; 0 agent
  launches.** Production's 19:05 suite on 14 December: 4,417 s, 301 failures (4.5x).
- **Not like for like:** the builder took testcases develop at `cff88996`, not production's
  `b6dbd878` (`fetchTestcaseRevision ... from b6dbd878`). 245 cases failed in production and pass
  here, and **all 245 had their files changed between the two commits** (`fail-pass-split.json`:
  245 changed, 0 unchanged); 137 cases exist only in production's run, 1 only here. No case
  passed in production and failed here. So most of production's 41.5 min of re-runs is gone
  because the newer testcases pass, not because of the plan.
- **Decision line:** 6 shards = 6 by free slots and memory (MemAvailable; 4,096 MiB a shard, no
  peak measured yet), 11 by work (38.0 min of cases), 475 units; 18,051 of 18,053 case times known;
  all 6 predicted at 7.5 min.
- **Shard phase:** shards 1–5 ended 7.5–8.2 min after the start (prediction 7.5: good). **Shard 6
  waited 7.5 min in the tester** (received 21:21:49, started 21:29:21, ended 21:37:22): the
  tester's own admission (`scheduling_overcommit_mem=0.80` of its memory capacity, each shard
  booked at its 4,096 MiB limit) fit only 5, while the builder's count (MemAvailable − 2 GiB over
  4,096) said 6. With 6 at once the suite would have taken about 9.5 min instead of 16.3.
  **Fix (written 16 December 22:10, see below):** the shard count must also take the testers' admission room (what their
  bookkeeping admits), not only MemAvailable; and a shard should be booked at its measured peak
  x 1.25 once known. Measured peaks: 1,989–3,693 MiB (CPU 200–320% each).
- **Why 5 and not 6 (the tester's arithmetic):** a newcomer must find its demand plus a margin
  free, `mem + max(mem x (0.20 + 0.5 x (1 - confidence)), 100)`; once admitted only `mem` is
  reserved. func45: 31,884 MiB x 0.80 = 25,507 MiB effective; a shard declares 4,096 MiB at
  confidence 0, so it needs 6,963 MiB free; after 5 shards 25,507 − 5 x 4,096 = 5,027 is left.
  CPU is not the bound (2 cores declared, 24,000 millicores effective: 11 would fit).
- **Fix written 16 December 22:10 (working tree, uncommitted; diff
  `~/bt_bench/dev/f45-sqlL/shard-admission.diff`):**
  1. The tester's admission arithmetic moved unchanged into `tester/AdmissionFit` (checked equal to
     the old inline code on 200,000 random rooms and demands). `/health?fitMemMb=M&fitCpuPct=C&
     fitConfidence=F&fitMax=N` answers `admission.fits`: how many more of that demand its
     bookkeeping takes now (a tripped circuit breaker counts 0), read exactly as a request's
     `predicted` is read.
  2. The builder asks each tester with the demand it will send the shards and takes the minimum
     of slots, MemAvailable and that answer (`SqlShardCount`; an older tester that does not answer
     is not limited by it). On func45 idle with today's demand: **5 shards, all running at once**
     (38.0 min / 5 + 70 s ≈ 8.8 min predicted a shard; suite about 10–10.5 min, against 16.3 with
     6 shards of which one waited).
  3. The measured peak counted for MemAvailable is capped at the shard container's hard limit
     (3,693 x 1.25 = 4,617 would have counted more than a 4,096 MiB container can use, and cut the
     next count to 5 by MemAvailable).
  4. **Switch `sql_batch_book_measured_peak` (builder.conf, off by default):** once a shard peak is
     measured, a shard declares that peak x 1.25 (at most the limit) at confidence 1, so the tester
     pads it by 20% instead of 70%. On func45: **6 shards fit and run at once** (the 6th needs
     4,915 MiB and finds 5,027), 7.5 min predicted a shard: the suite about 9.5 min, as estimated
     above. Not measured yet on func45.
  Tests: `SqlBatchTest.testShardAdmission`, new `AdmissionFitTest`, `HealthHandlerConcurrencyTest`
  (func45's capacity: fits 5 at confidence 0, 6 at confidence 1); full compile check 50 of 50.
- **Re-run:** 1 case nok in its shard (`_31_cherry/issue_22054_on_update/create_view_data_type`,
  shard 2) passed alone in a fresh container (reported pass, `flaky`, both logs kept), 42 s.
- Still open: a like-for-like comparison (same testcase commit as production) and the `dirs`
  check above.

## 5. Design

Principles are unchanged from revision 2: keep the existing distribution; every change is a
switch that is off by default; disk verdicts are the control; capacity is measured; overhead
removal is for ad-hoc requests. One is added: **for suites, measure at suite concurrency.**

| Piece | Switch | Source | Status |
|---|---|---|---|
| Exact slot accounting | `scheduling_slot_accounting=exact` | session 2 | Adopt. 1.26–1.49x at 4 slots. |
| Longest predicted case first | `scheduling_order=longest` | session 2 | Adopt. No slower, less variable. |
| Memory limit 2 × observed peak, floor 512 MiB | `docker_memory_limit_source=peak` | session 2 | Adopt. No cost in 8 pairs; held 944 case-runs. |
| Admission by observed peak memory | `admission_memory_source=peak` | ours, new | Implemented, off. To benchmark (arm M). |
| Scratch layer on a compressed RAM block device | `shell_scratch_dir=/mnt/bt_scratch`, `shell_scratch_max_used_percent=70` | ours, new | **First choice for the write path.** Off by default; needs the host setting. Arm Z. 3.6x on the critical case on func45; independent of the shared disk. Suite-scale memory still to measure. |
| Skip disk sync on the scratch layer | `shell_overlay_volatile=true` | ours | Fallback where the RAM device is not set up. Same gain on a quiet disk, drifts with a contended one. Arm V. |
| Disk-pressure gate | `admission_io_device=vda` | session 2 | **Dropped.** Slower in 3 of 3 degraded pairs. Code stays, off. |
| Testcases pinned at the engine's merge time | `tc_revision_policy=engine_merge` | session 2 | Removed at the merge: `tcSource=pin` (§0). |
| SQL seed | `sql_seed_enabled=true` | session 2 | Adopt; the remaining ~30 s is unexplained. |
| Shell storage modes Disk only / Auto / RAM disk only | `shellStorage`, `shell_ram_slots` | session 2 | Keep. RAM disk stays at 1–2 slots; `bug_bts_5595` is not eligible. |
| Shared checkout | `tc_checkout_mode=shared` | ours | Adopt. Setup 16.6 s → 1.1 s (their arm B). |
| Parallel runs of a fixed-runs test | `attempt_parallelism` | ours | Implemented, off. Arm R: 1.27x on a two-run request here (§4.2). |
| Requests side by side | `max_concurrent_requests`, `heavy_request_units` | ours | Removed at the merge: the shipped concurrent-requests design (§0). Arm Q: 1.43x on three small requests here (§4.2). |
| Slots shared between requests side by side | `request_slot_sharing=fair`, `request_slot_yield_seconds` | ours, new | Removed at the merge: the shipped `SlotArbiter` shares slots (§0). Arm F: a short request behind a 48-case request answered in 45–54 s instead of 1,030 s here, right verdicts (§4.2). |
| Heavy writers stay off the RAM scratch | `shell_scratch_max_case_write_mb` | ours, new | Implemented, off, unit-tested; checked on a 48-case panel here (§4.1). Needed for a full suite on the RAM scratch. One full-suite run on func45 approved (15 December 23:53). |

Session 2's code has not changed since our merge: all 33 of its changed files are identical to
the copies in this tree.

### 5.1 Research ideas 4 and 8 (reports of 16 December)

**Idea 4, skip-sync for the cases kept on disk**
(`~/bt_bench/dev/research/idea4/REPORT.md`): **keep `shell_overlay_volatile=true` together with
the RAM scratch and the write-volume threshold.** It costs one configuration line and no new code.

- The cases kept on disk are 17–27% of suite case-seconds and about half of the 40 longest cases.
- On the panels skip-sync gave them almost all of the RAM scratch's gain (within 2% on a quiet
  disk, 8% on a contended one) and halved the bytes that reach the host disk.
- The heavy writers are bound by disk bandwidth, not by sync latency: in the full-suite disk run
  at 16 slots the array was 96–100% busy for over two hours at 174 MiB/s, and the 63 finished
  cases of the 4,096 set took 2.50x their production time.
- Estimate, not measured: 10–25% of those cases' time (6–44% across the three models), which is
  1–13% of suite case-seconds, more when the array is slow.
- Open number: the elapsed ratio skip-sync / disk for heavy streaming writers on a saturated
  disk. Measurement on func45, **approved by you on 16 December 01:10** and handed to the func45
  session (its record, 01:13; `switches-2026-12-15/NOTE-idea4.md`): the 16 cases of
  `idea4/heavy16-candidates.txt` at 16 slots, order V P V P, about 15–25 minutes per run, after
  its queue and the approved full-suite run. A ratio of 0.75 or less confirms the
  middle-to-high estimates; 0.9 or more means the switch is kept only because it is free.
  **Result (func45, 16 December 08:01–08:36, `runs-full/002`–`005-*-solo-heavy16-p1/p2`,
  local copies `~/bt_bench/dev/curve/h16-*`): elapsed V/P = 409.6/543.3 = 0.754 and
  417.5/590.3 = 0.707, mean 0.73: the middle-to-high estimate holds; keep
  `shell_overlay_volatile=true` for the disk-kept cases.** Summed container-seconds of the 16
  cases V/P = 0.595; per case 0.33–0.81, except `itrack_10001` (0.99). Host disk writes
  241/257 GiB (V) against 396/421 GiB (P), −39%; iowait 2.3–2.7 cores against 5.4–5.6.
  Dirty peaked at 5.0–5.1 GiB in V (2.3–3.2 in P); MemAvailable min 13.0/14.7 GiB (V),
  12.3/10.6 (P); no memory problem. Verdicts: V 16/16 in both runs; P failed one case each run,
  a different one each time (`cbrd_26015`-1 in p1, `bug_xdbms913`-33 "check data count error" in
  p2), both pass in V and in the W and P16 full-suite runs: not attributable. Start probes were
  quiet for all four (p90 3.6–3.7 ms); the bench marked both V runs "storage saturated
  181/185 s" (unqualified by its rule), which is most likely V's own write-back bursts, not
  neighbours; P ran in the same 35-minute window with quiet probes.
- In the approved W run, watch `Dirty` and `MemAvailable`: 16 heavy writers without sync can
  fill the kernel's dirty limit, and MemAvailable counts dirty pages as available.

**Precondition for production: the learned write rate must not decay.** Checked in the code on
16 December 01:00. A case's write rate comes from `docker stats` BlockIO
(`DockerStatsCollector.applyTo`), and `TestStats.addObservation` keeps a plain mean over all
runs. On these hosts the container is charged only for its own sync writes, so a run with
skip-sync or on the RAM scratch records about 0. Every such run would lower the estimate of
the very cases the threshold keeps on disk, until they go to the RAM device and fill it (the
failure of the cancelled full-suite run). Benchmark arms restore frozen statistics before each
run and are not affected. **Fix written 16 December 01:03, compiled and unit-tested 01:33:** a run on
`shell_scratch_dir` or with `shell_overlay_volatile` reports its I/O rate and IOPS as unknown,
and the statistics already skip unknown values, so the learned rate stays as it was; duration,
CPU and memory are learned as before (`ShellScratch.hidesWrites`,
`TestExecutionMetrics.Builder.ioNotCounted`, one line in `OptimizedDockerExecutor`, six checks
added to `ShellScratchTest`). It acts only when one of the two switches is on. Two limits
remain and belong to the rollout (step 10 of §8):

- The rate is then learned only from runs on the work directory with sync kept. Production's
  existing statistics have it for every case; a new case has none and is never kept off the RAM
  device by the threshold (the 70% guard is its only protection) until it has run once that way.
- A case that grows heavier is not noticed while it runs on the RAM device.

**Idea 8, warm container pool** (`~/bt_bench/dev/research/idea8/REPORT.md`): **do not build a
pool of reused containers.**

- Measured on func45 from existing records: container create, start, exit and removal cost
  0.7–0.9 s per case on the RAM scratch at 8–16 slots, 1.75 s on disk at 16 slots and 3.3 s on
  disk at 24 slots. That is about 2–3% of full-suite slot-seconds on the RAM scratch and about
  5.5% (about 450 s) in today's production setup.
- A reused container needs a reset (estimated 0.2–0.5 s) that cannot be complete: 13% of the
  cases write the engine install beyond what CTP restores, 13% leave background processes, and
  fixed ports stay in TIME_WAIT. A verdict could change silently, depending on case order.
- The same seconds are available with one container per case: start the next single-use
  container ahead of time (0.59 s per case on the RAM scratch at 16 slots, 2.17 s on disk at
  24), and release the slot when the script ends instead of when the container is gone
  (0.34 / 1.13 s). **You decided on 16 December to build both** (§10): two tester switches,
  off by default, one container per case as today and no reuse. Not written yet; the work
  starts after the compressed-swap baseline and note 5. It is worth most if production stays on
  disk at 24 slots or more.
- How it will be measured here: the 48-case panel on the same arm without and with the
  switches, in alternating order: setup and teardown seconds per case, elapsed time, verdicts
  identical, no container left after the request. A measurement on func45 needs your go-ahead.
- Added 16 December 01:52, from §3.2: on disk the gain in suite time will be well under the
  450 s above, because slots do not bind there; the switches pay on the RAM scratch (0.59 +
  0.34 s per case at 16 slots, 2–3% of slot-seconds). So the local measurement is done on the
  RAM-scratch arm as well as on the disk arm.
- **Measured here, 16 December 08:22–12:21 (rounds pre3/pre4, 48-case panel, 2 slots, order
  base / pre-start / pre-start + slot release, twice, on disk P/B/C and on the RAM scratch
  Z/G/H; `~/bt_bench/dev/research/idea8/pre34/RESULT.md`):**
  - Verdicts identical: 48 of 48 pass in all 12 runs. No error in the tester logs, no container
    or `prestart_*` directory left after any request. 46 of 48 cases ran in a pre-started
    container (each slot's first case pays full price).
  - The first request on each new arm (B, C, G, H) spent 190–472 s building the shared testcase
    workspace before its first container. That is a one-time cost per arm and testcase revision,
    not the switch, so the times below are measured from the first container.
  - **Disk: no gain.** New/base ratio per triple: pre-start 1.030 and 0.991, plus slot release
    0.994 and 1.035. The case bodies ran about 5% longer with a waiting container beside them
    (sum of bodies 2,133 and 2,141 s against 2,035 s).
  - **RAM scratch: a small gain, size not settled.** Raw ratios: pre-start 0.963 and 0.962,
    plus slot release 0.902 and 0.934. The base always ran first in its triple, and the group
    drifted (the base itself went from 1,008 to 916 s). With a linear trend fitted, the gain is
    1.0% and 2.7%. The true effect lies between about 1–3% and 4–10%. func45's accounting
    predicts 2–3% of slot-seconds at 16 slots.
  - Conclusion: correct and clean, but not worth turning on for disk. On the RAM scratch it is
    worth at most a few percent. Only a func45 pair with the order alternated (Z16 against
    Z16 + both switches) can size it, and that needs your go-ahead. It is not on the critical
    path.

### 5.2 The GitHub Actions CI compared, and the safety gaps it shows (report of 16 December)

From `~/bt_bench/dev/research/gha/REPORT.md` (the CUBRID GHA workflows, the runner
configuration, three run records, GHA's per-case timing table and 40 JIRA issues, all read
only; nothing was run). Its hardware does not transfer: three workers of 192 vCPU and 503 GiB,
50 pods for the shell suite, each running about 79 cases one after another on up to 48 GiB of
RAM disk, about 37 minutes per pod.

- **On the RAM scratch a case takes as long here as in a GHA pod.** 343 cases of the 400-case
  panel matched by name, our case time ÷ GHA's (sum over the cases):

  | func45 run | Ours ÷ GHA | Median per case |
  |---|---|---|
  | Disk, 8 slots | 1.12 | 1.19 |
  | Disk, 16 slots | 1.39 | 1.41 |
  | Disk, 24 slots | 1.76 | 1.91 |
  | **RAM scratch, 8 slots** | **0.93** | 0.98 |
  | **RAM scratch, 16 slots** | **0.98** | 1.00 |
  | RAM scratch with admission by peak, 8 / 16 slots | 0.93 / 0.98 | 0.97 / 1.01 |

  The production suite of 14 December is also 1.76x GHA's (3,733 cases: 187,259 s against
  106,408 s). Caveat: GHA runs the debug build and we run release, so the equality may hide a
  build difference either way; the ratios between our own arms do not depend on it. What
  follows: per-case speed is no longer the lever on the RAM scratch; concurrency and safety
  are. GHA's table (`timings/shell.tsv` on the CI artifact server, 4,258 cases, refreshed by
  every run) is a reference for how long a case takes when nothing is overloaded.
- **Safety gaps in the tester, found by reading our code against GHA's incidents:**
  1. **Core files in shell cases are not handled.** The run script sets no `ulimit -c` and
     shell results are never searched for cores (only the SQL paths do it). A crash can pass
     unseen when the output still matches; many crashes at once can swamp the host if it
     processes cores itself (CUBRIDQA-1301: the CI lost nodes that way). func45 was checked
     on 16 December 02:14: see "Core dumps on func45" below.
  2. **No process limit per container** (`--pids-limit` is not set). CUBRIDQA-1515: the CI's
     container runtime fell over when tasks ran out.
  3. **One timeout for every case, 90 minutes** (`test_read_timeout_minutes`). The longest
     case in production took 1,472 s; a hung case holds its slot, memory and scratch space
     for up to 90 minutes.
  4. **A failed shell case is retried at once, under the same load** (`run_mode=until-pass`).
     SQL batches re-run their failures alone afterwards; shell suites have no such step.
  5. **The tester's circuit breaker does not look at the host:** it refuses admission above
     95% CPU or 80% memory, where memory is the sum of container usage from `docker stats`,
     not MemAvailable, swap, the RAM device or free disk. The 4 GiB cancel exists only in the
     bench harness.
- **Already covered:** zombie reaping (`--init`), a hard memory limit per container, the log
  cap, stale-container cleanup, no network filesystem on the hot path, the RAM-scratch guards.
- **Core dumps on func45 (read-only check, 16 December 02:14; nothing was changed).**
  - *What CTP expects.* Each case's `finish` (`CTP/shell/init_path/shell_utils.sh`) searches
    `$init_path`, `$CUBRID` and the case directory for files named `core*`. If it finds one it
    writes `: NOK found core file` into the result (the tester reads that as a failure), adds
    the call stacks through `analyzer.sh`, and packs `~/ERROR_BACKUP/AUTO_<build>_<time>.tar.gz`
    inside the container. A second check counts `FATAL ERROR` lines in `$CUBRID/log`; that one
    does not need a core file.
  - *What func45 does.* `kernel.core_pattern` is
    `|/usr/lib/systemd/systemd-coredump %P %u %g %s %t %c %h %e`, `core_pipe_limit` 16; docker
    and containerd run with `LimitCORE=infinity` and `TasksMax=infinity` and the tester sets no
    `--ulimit`, so a container inherits no core size limit (read from the service settings; not
    tried in a container there). The kernel hands every core to
    systemd-coredump on the host. No core file appears inside the container, so CTP's core
    check never fires. This machine has the same pattern.
  - *Crashes do happen in normal runs.* `/var/lib/systemd/coredump` on func45 holds 37 cores
    (596 MiB compressed, readable by root only): 27 of `csql` and 8 of `cub_server` on
    14 December between 16:11 and 19:53, and 2 of `cub_server` on 15 December at 08:38–08:39.
    Several come in groups (3 to 8 `csql` cores within a minute; pairs of `cub_server` cores of
    nearly the same size a minute apart), which looks like cases that crash a process on
    purpose or more than once. Which cases they were is in the journal: root can read it with
    `coredumpctl list --since 2026-12-14` and `coredumpctl info PID` (the working directory in
    it names the case).
  - *Do verdicts depend on it?* Yes, in one direction: on func45 today a crash that leaves the
    case's expected output intact passes (CUBRIDQA-1574 describes `bug_bts_4633` as such a
    case). A crash that changes the output or logs `FATAL ERROR` fails as it should.
  - *What it would take.* Host, root, host-wide (the pattern is not per container):
    `sysctl -w kernel.core_pattern=core` (with `core_uses_pid=1`, already set, the file is
    `core.PID` in the crashing process's working directory, inside the container). Container:
    a size cap, `--ulimit core=<bytes>` on `docker run` (GHA uses about 10 GiB), because the
    core of a `cub_server` is as large as its memory and would land in the run's scratch
    directory, which on the RAM scratch is device memory. No tester code is needed for the
    verdict itself.
  - *Two cautions.* (1) After the host change, cases that crash a process on purpose and pass
    today may turn to `NOK found core file`; that is CTP's rule, but it changes verdicts, so it
    has to be tried on a tester that is not production first, with the list of cases that
    change. (2) The host change affects every process on func45, not only test containers.
  - *The other risk, and a setting that needs no root.* Each crash is processed by a root
    process on the host outside the container's memory limit; many crashes at once is what
    took down GHA's nodes. `--ulimit core=0` on the test containers would stop cores from
    being produced at all; detection would stay as blind as it is today.
- **Decided on 16 December 02:00 (§10): items 1, 2 and 4 are to be built as switches that are
  off by default; item 3 was to be investigated and reported only (above); item 5 is a
  reference for analysis, no code.** They come after the pre-started container. The list as
  the report gave it:
- **Built 16 December 07:35–07:46 (user allowed coding during the local full3 run), compiled,
  47 of 47 test classes pass; NOT yet checked in a live run:**
  item 1 = builder switch `shell_rerun_failed_alone_max` (0 = off) and
  `shell_rerun_failed_alone_parallel` (2): `ShellRerun.java`, hook
  `BuilderTask.rerunFailedShellCasesAlone` (after the request's cases, before finalize; not for
  consumer VMs or the SQL batch suite). Re-runs plain `fail` shell cases run once; not cases
  whose suite-run logs say "found core file", not errors; none when more failed than the max.
  Suite-run logs move to `tests/suite-run/`, the first verdict stays in `suiteRun`; passed alone
  = `pass`, `flaky`, "failed in the suite, passed alone" (the SQL batch re-run's convention).
  "Low load" = after the request's other cases, at most 2 at a time; other requests on the
  same testers are not held back. Test `ShellRerunTest`.
  item 2 = tester gate `HostPressure` (`admission_mem_avail_floor_mb`,
  `admission_ram_device_max_pct`, `admission_disk_free_min_gb`, `admission_swap_free_min_mb`,
  all 0 = off; `admission_host_floor` 1; `admission_host_log_only`), checked beside the device
  gate in `waitForReservation`; hysteresis on resume; reported in `/health` as
  `concurrency.hostPressure`. It never holds below the floor of running cases, so the
  Builder's stall rule (nothing in flight) cannot fire and the tester's wait ends with the
  running cases. Test `HostPressureTest`. Slowdown trigger not built.
  item 4 (built 16 December 07:50–07:57; 48 of 48 test classes pass; no live run yet) = tester
  switches `shell_case_timeout_factor` (0 = off), `shell_case_timeout_min_minutes` (15),
  `shell_case_timeout_max_minutes` (90) and `shell_container_pids_limit` (0 = off):
  `exec/CaseTimeout`, `TestStats.getDurationMaxMs` (longest time in the persisted window; no
  snapshot format change), the orchestrator puts `caseTimeoutMinutes` on each attempt from its
  own statistics (as it does `observedPeakMemMb`), and the two shell Docker executors use it as
  the run's wall clock (never above `test_read_timeout_minutes`; a case without statistics keeps
  that) and add `--pids-limit`. SQL paths unchanged. Test `CaseTimeoutTest`.
  **Offline check against 14 December** (`~/bt_bench/dev/research/timeout/`: `check.py`,
  `prior.py`, outputs `*.out`): the frozen statistics cannot be used directly: 3,998 of their
  4,274 keys were last updated by that very run, and most windows hold one observation. So the
  check takes, for each case above 600 s that day, the EWMA before the run (reconstructed from
  the snapshot, alpha 0.3) as its earlier time. Times swing up to 7.5x between runs
  (`bug_bts_14982` 146 s before, 1,097 s on 14 December; `bug_bts_14565` 191 → 941 s;
  `bug_bts_8078` under `_35_cherry` 314 → 1,012 s). Factor 3 with the 15-minute floor would
  have stopped those 3 cases; factor 5 still stops `bug_bts_14982`; **a floor of 20 minutes
  stops none (smallest margin 9%), 30 minutes none with 20% margin over the longest case of the
  day (1,497 s).** Recommendation: factor 3, floor 30, cap 90 (the commented entries in
  `conf/tester.conf`); a hung case then holds its slot 30 minutes instead of 90 in about 98% of
  cases. GHA's table alone is no substitute for our times: 3 x GHA would have stopped 6 cases
  (GHA runs `bug_bts_12447` in 32 s, ours took 1,497 s).
  **pids value:** measured passively during full3 (every 5 s, `pids.current` of each test
  container, `pidsamp.py` → `pids-full3.tsv`). full3 was cancelled after 44 min, so only 15
  containers were sampled: 27–189 (max `_02_logic_03`, then `bug_bts_15300` 174). **Provisional
  value 1,024** (5x the maximum seen), to be checked against a larger sample before any
  production use; the code default stays 0 (off).
  **16 December 15:25, fullrun4 (101 containers, the longest-first head of the suite):
  maximum 705 (`cbrd_23389`; then 663, 635, 630).** 1,024 leaves only 1.45x margin; the
  proposal is now **4,096** (about 5.8x), still provisional; the code default stays 0.
  **Live checks, 16 December 15:37–15:59** (`~/bt_bench/dev/live2h.sh`, dev arm D built from
  the merged tree, 2 slots, runs `runs-full/005..007-D-c02-solo2h*`):
  R1 (rerun max 4 + item 2 log only, floor 65,536 MiB + timeout factor 3 / 30–90 + pids 1,024;
  4 cases): 4 pass, 680.6 s. One "pause 1 start (log only: admitting)" line and every case
  admitted; `docker run --pids-limit=1024` and "Per-case timeout: 30 min" on each case; no
  "fork: retry" or "Resource temporarily unavailable". **The rerun did not fire:**
  `cbrd_25369` passed this time (647 s; it failed in production on 14 December and in fullrun4,
  so it fails under load only).
  R2 (timeout min = max = 1 min, `cbrd_25369` alone): killed at 60 s, verdict
  `execution_error` "Docker test timeout after 1 minutes", container removed, none left over.
  R3 (item 2 acting, floor 65,536, host floor 1, 4 short cases at cap 2): the cases ran one at a
  time (3 pauses, 84–237 s each, each ending when the running case ended), 4 pass, 514.0 s,
  no builder `error` or "Not run". **Item 4 and item 2's pausing are confirmed.** Still open:
  the rerun firing, and a pause longer than the Builder's 10-minute stall time. By code, the
  held case is an open HTTP call to the tester (so the Builder counts it in flight), and the
  tester's wait is 24 h because the Builder sends no request timeout.
  **Live checks, second round, 16 December 16:03–16:23** (`~/bt_bench/dev/live2h2.sh`, same arm,
  runs `runs-full/008..009-D-c02-solo2h*`):
  R4 (rerun max 4 / parallel 2 + pids limit 120 + timeout 10 min; `bug_bts_5595` (peak 96) and
  three cases with peaks 136–162): 1 pass, 3 `fail` (not `execution_error`; the CUBRID
  processes died with "Resource temporarily unavailable"), 310.7 s. **The rerun fired:** at
  16:07:32, the moment the last suite case ended, the Builder logged "Re-running 3 failed shell
  case(s) alone, 2 at a time"; two started together, the third when the first ended; all
  three failed again (103 s for the three). Each case's entry in `results.json` and the
  callback has `"message": "failed in the suite and alone (alone: fail)"`, `rerunAlone: fail`
  and a `suiteRun` object with the first verdict and its log path; `tests/suite-run/` holds the
  first logs, scripts and results. The "passed alone" branch was not reached live (a pids limit
  fails every time); `ShellRerunTest` covers it.
  R5 (item 2 acting, floor 65,536, host floor 1; `cbrd_25369` + `bug_bts_5595` at cap 2):
  `bug_bts_5595` was sent at 16:10:50 and held **638.3 s** (pause 1, longer than the Builder's
  10-minute stall time) until `cbrd_25369` ended, then ran and passed; 2 pass, 753.5 s; no
  WARN or SEVERE line, "Not run" or `error` in the Builder's log; no container left over.
  **All four sub-items of 2h are now confirmed live** (rerun, pausing including a pause over
  10 minutes, per-case timeout, process limit).
  1. Re-run failed shell cases alone at low load at the end of the request, before reporting
     ("failed in the suite, passed alone"); a case with a core file is not re-run. The report
     ranks it first: it removes the main safety argument against more slots on the RAM scratch.
  2. Pause admissions, instead of cancelling, while host MemAvailable or free swap is under a
     floor or the RAM device is above its guard; optionally also on slowdown (running cases'
     elapsed ÷ reference time). First step: log the readings in a full-suite run without
     acting on them.
  3. Core-dump handling: read-only checks on func45 first (`core_pattern`, `ulimit -c` in the
     image, the process limit of docker and containerd), then `ulimit -c` in the run script
     behind a switch; the host half (`kernel.core_pattern=core`, systemd-coredump off) is a
     root command for you.
  4. Timeout per case from its observed time (the report proposes 3 × the larger of our
     maximum and GHA's time, between 15 and 90 minutes; check offline that no case of
     14 December would have hit it), and a `--pids-limit` switch.
  5. GHA's timing table as a reference: ordering for cases without statistics, input to 2
     and 4, a check on our learned statistics.
- **To watch in the first full-suite run on the RAM scratch** (CUBRIDQA-1323: verdicts that
  changed on GHA's RAM disk): `bug_bts_8144` failed because a delete finished too fast;
  `bug_bts_6867` filled an 8 GiB RAM disk; `itrack_10001` failed on a fast addvoldb (it is in
  our 400-case panel and passed every RAM-scratch run). With the threshold at 1,900 MiB
  `bug_bts_6867` stays on disk (estimate 31,378 MiB; 22.2 GiB written on 14 December) and
  `bug_bts_8144` runs on the RAM device (estimate 1,381 MiB).

### 5.3 Research idea 6: admission by measured memory instead of a slot count (report of 16 December)

Report: `~/bt_bench/dev/research/idea6/REPORT.md` (scripts and outputs beside it). **Everything
in this section is simulated**, not measured: a replay of one host from the per-case CPU and
memory curves of the four RAM-scratch runs of the 400-case panel. The simulator has one free
parameter (effective cores, 12) and reproduces the two measured elapsed times (8 and 16 slots)
within 10% in both directions and the process memory within about 10%.

**Verdict: worth one measurement, and it needs no new code.**

| Limit on process memory | Best fixed slot count | Admission by predicted peak | Gain (range) |
|---|---|---|---|
| 400-case panel, 17 GiB | 17 slots, 562.7 s | 494–496 s | 12% (8–20%) |
| 400-case panel, 21 GiB | 21 slots, 484.1 s | 422.8 s | 13% (8–15%) |
| 400-case panel, 25 GiB | 27 slots, 435.3 s | 411.9 s | 5% (4–6%) |
| Full suite, 17 GiB | 16 slots, 6,728 s | 4,759–4,914 s | 20–29% (17–32%) |
| Full suite, 21 GiB | 23 slots, 4,904 s | 4,155–4,377 s | 11–18% (6–30%) |
| Full suite, 25 GiB | 27 slots, 4,413 s | 4,034–4,125 s | 6–9% (4–18%) |

- Where the gain comes from: a fixed slot count is set by the worst moment of the run, which
  longest-first puts at the start (the long cases are the heavy ones). Admission by memory runs
  fewer cases then and 30–48 later, when the remaining cases are small.
- The best variant on the panel is the one the tester already has (only the head of the queue
  may start: `TestOrchestrator.waitForReservation`). Letting shorter cases pass, or adding a
  CPU check, is not worth code on this evidence.
- **Configuration, no code:** arm Y2 (`admission_memory_source=peak`,
  `admission_memory_peak_factor=1.0`) with `node_mem_mb_capacity` about 26,000 (a budget of
  X GiB for the sum of predicted peaks needs about 1,536 x X; Y2's 28,000 is 18.2 GiB) and
  `max_concurrent_tests`, `max_concurrent_tests_heavy_queue`, `max_concurrent_tests_post_heavy`
  at about 48, so that memory binds and slots do not.
- Prediction error: half of the cases exceed their predicted peak, 5% by more than 30%; in the
  simulation the budget was never exceeded, because cases are not at their peak together
  (stress test: at most 10.6% over).
- **Not in the simulation:** CPU above about 24 live cases (one calibration point); the
  tester's other admission checks (CPU, I/O figures learned on disk, the 100 MB minimum margin
  per case, the circuit breaker); **the RAM device's memory**. The device is not in the
  admission either: counting a learned device footprint per case would be the only new code,
  and is not started. The full-suite figures carry more uncertainty than the panel's (borrowed
  memory curves, one scale factor for every peak).
- **The measurement that decides it (not started, not yet asked for):** panel v3 on the RAM
  scratch, Y2 with capacity 26,000 and the three slot caps at 48, against a fixed 16 slots, as
  a reversed pair. Predicted: 495–520 s against 560–595 s, process memory under 17 GiB.
  **Under 8% faster: the idea is dropped.**
- **Read 16 December 05:30 (§4.1, "Standing so far"): Y2 at cap 32 410.6 s, 400 pass, 0.70 of
  Z at 16; cap 24 454.5 s. The mechanism holds (bar was 538 s).** The 48-cap pair (approved by
  you 02:30, `idea6.sh` on func45) now only refines the capacity and cap.
- **idea6.sh, pair 1, first half (16 December 08:46): Y3 (capacity 26,000, caps 48) 463.1 s,
  400/400, qualified, storage never saturated, no guard fallback.** Against Z at 16 (584.2 /
  584.5 s earlier; this pair's Z16 is running) 0.79: inside the "<= 0.92" bar of idea 7.
  Live containers at most 45; cores busy 10.5 (Y2 c32: 11.4, Z16: 8.6); process memory
  (rss) max 15.5 GiB, rss + device 17.6 GiB (inside the predicted "under 17 GiB" for rss);
  MemAvailable min 6.3 GiB, 40 s under 8 GiB, all in the first minute (the heavy start);
  device max 3.2 GiB. **It is 13% slower than Y2 at cap 32 with capacity 28,000 (410.6 s):
  the smaller budget binds, the higher cap does not help.** So for W2 the budget, not the
  cap, is the lever; the start-of-run memory dip (6.3 GiB) is the limit on raising it.
  Local copy `~/bt_bench/dev/curve/i6-012-Y3-c48-idea6p1`.
- **idea6.sh, pair 1, second half (16 December 08:58): Z at 16 slots 592.0 s, 399/400,
  qualified, storage never saturated, no guard fallback.** The one failure,
  `cbrd_26944_03`, also failed in Y2 c24 (05:50) and passed in Y3: flaky, not arm-related.
  **Pair 1: Y3 48 / Z16 = 463.1 / 592.0 = 0.78** (bar 0.92). Z16: cores busy 8.6, iowait 0.06,
  rss max 14.8 GiB, MemAvailable min 7.4 GiB (5 s under 8 GiB), device max 4.7 GiB (74% of
  the limit, as in the 21:27 Z16 run), host writes 13.6 GiB against Y3's 17.7. Y3 uses 22%
  more cores and a third less device, at 1.1 GiB less MemAvailable at its low point.
  Local copy `~/bt_bench/dev/curve/i6-013-Z-c16-idea6p1`. Pair 2 (Z16, then Y3 48) runs next.
- **idea6.sh, pair 2 (16 December 09:10 and 09:19): Z16 586.8 s, 400/400, but unqualified by
  bench's fallback rule (the guard sent 1 case to the work directory at 70% of the device;
  archived `failed-014-Z-c16-idea6p2-unqualified`); Y3 48 447.0 s, 399/400, qualified (the
  failure is `cbrd_26944_03` again). Pair 2: 447.0 / 586.8 = 0.76.** Both pairs: **0.78 and
  0.76, mean 0.77 (23% faster), far inside the 0.92 bar.** `cbrd_26944_03` has now failed in
  3 of the last 7 v3 runs on both arms (Y2 c24, Z16 p1, Y3 p2): flaky, not arm-related.
  Y3 p2: live max 41, cores busy 11.0, rss max 15.3 GiB, rss + device 18.8 GiB,
  **MemAvailable min 5.1 GiB (62 s under 8 GiB; 1.1 GiB above bench's 4 GiB floor)**, device
  max 4.5 GiB. Z16 p2: busy 8.7, MemAvailable min 6.7 GiB, device max 4.7 GiB.
  Local copies `~/bt_bench/dev/curve/i6-014-*`.
- **idea7.sh (09:20): "NO, no second full-suite run".** Condition (a) held; (b) failed only on
  its 400/400 clause, because the flaky case failed once in each pair (Z in pair 1, Y3 in
  pair 2); the speed clause held in both. W2 (cap 48) is therefore not run; a full-suite W2
  run now needs your new go-ahead (NOTICES 09:25). If it is run, the memory low point is the
  risk: Y3 reached 5.1 GiB MemAvailable on the panel, and the full suite's heavier start
  could reach the 4 GiB floor (the local full runs were all cancelled by their floor).
- **Conclusion for idea 6: adopt as a configuration (no code): admission by peak memory,
  factor 1.0, capacity 26,000, caps 48 is 23% faster than a fixed 16 slots on the RAM scratch
  on the 400-case panel, with the same verdicts.** Capacity 28,000 at cap 32 was faster still
  (410.6 s, one run) at MemAvailable min 7.5 GiB: the budget, not the cap, sets the speed.
- **W2, the full suite with this configuration (func45 finding 44; 16 December 11:35–12:02):
  CANCELLED by the 4 GiB MemAvailable floor after 1,779 s, about 137 of 3,835 cases started,
  no verdicts. Not repeated (NOTE6: one attempt).** Arm W2 = W's scratch settings with
  threshold 4,096 + admission by peak, factor 1.0, capacity 26,000, cap 48 (fp b0caf37b19fc).
  Up to the cancel: live mean 14.9, peak 21 (never near 48); device max 3,769 MiB (59%);
  sum of container rss max 15.2 GiB; max Dirty 3.07 GiB; 5.5 cores busy. **How it failed:**
  at 12:02:00 MemAvailable was 10.47 GiB with 17 live; in 12:02:03–12:02:30 admission
  started 9 more cases (`cbrd_25953`, `hide_cub_admin_killtran`, `bug_bts_6479`,
  `_04_volume_recovery`, `bug_bts_15991`, `cbrd_24483`, `cbrd_28142`, `_01_volume_basic_01`,
  `bug_bts_14303`), each +0.3–0.8 GiB within seconds, while three long cases held 1.2–1.9 GiB
  each; MemAvailable fell 10.47 → 5.90 → 3.33 GiB in about 30 s. **Reading:** a capacity of
  26,000 MB of reservations is more than func45 has free once the device (2–4 GiB), the scratch
  page cache and the host's own load are counted (idle MemAvailable 21–27 GiB); and a burst of
  admissions overshoots faster than learned peaks can catch, because a case's memory arrives
  seconds after its start. The 400-case panel (no case over 400 s) hid this: its low point was
  5.1 GiB. **So idea 6 is not yet a suite configuration.** What would make it one (each needs
  your choice; none is built or run): (a) a lower capacity (Y3L's 22,000 was prepared; about
  18,000 = Y2's measured budget is the cautious value); (b) the host-memory pause of §5.2 item
  (2) (`HostPressure`, built, off by default) with its floor well above the cancel floor, e.g.
  10 GiB, so a burst stops while 6 GiB of headroom is left; (c) pacing admissions (at most N
  starts per few seconds; not built). (b) alone would have stopped only the later part of
  this burst (the starts already admitted keep growing); (a)+(b) is the proposal.
- **(d) Memory eviction (your idea, 16 December ~17:10; built 17:35, off by default):**
  instead of the whole request being cancelled when memory runs out, the tester stops the one
  case that frees the most memory per minute of work lost, and runs it again later.
  `shell_evict_mem_avail_floor_mb` (0 = off), `shell_evict_max_per_case` (2),
  `shell_evict_gap_seconds` (10), `shell_evict_wait_max_minutes` (30), `shell_evict_log_only`;
  `exec/MemoryEviction.java`, wired in `TestOrchestrator.runTest` and
  `OptimizedDockerExecutor`; unit test `MemoryEvictionTest` (31 checks).
  - **Which case:** among the running Docker shell containers over 256 MiB, the largest
    memory / max(1, minutes running): W2's burst of 9 new cases at 0.3–0.8 GiB each would go
    first, the three long cases at 1.2–1.9 GiB last. It never stops the only running case. It
    stops at most one case every 10 s, except under half the floor.
  - **Running it again:** the stopped case keeps its slot, so one case fewer runs. It starts
    again when MemAvailable is at least the resume level (the larger of this floor and the
    pause floor of (b)) + its memory + 10%, or when nothing else runs in a container, or after
    30 minutes. Stopped cases restart one at a time, 15 s apart. So while the host stays
    loaded, a stopped case waits until the load drops or the request's last cases run.
  - **The stopped run is discarded:** its verdict and statistics are dropped. The tester's
    answer and the builder's result carry `memoryEvictions` and `memoryEvictionLog` (time,
    container, memory, MemAvailable, run and wait seconds). The builder's HTTP read timeout
    (160 min x (runs + 1)) covers two stops of a 90-minute case.
  - **Pausing (`docker pause`) was rejected:** a frozen container keeps all its memory, so it
    frees nothing, and on resume the case's timers (HA heartbeats, lock and wait timeouts) see
    the frozen minutes.
  - **Floors stack:** harness cancel < eviction < pause. For func45 that would be 4 GiB <
    about 6 GiB < about 10 GiB.
  - **Local check:** the live check R6 (forced eviction, 3 short cases at 2 slots), then work
    list 2i option (g) with it: 6 slots, pause at 3,072 MiB, eviction at 2,048 MiB, harness
    floor 1,024 MiB (`~/bt_bench/dev/evict-g.sh`).
  - **func45, NOTE7 (approved 16 December 20:45): full shell suite on arm L (c179cadc, W2's
    scratch settings, cap 28, no peak admission, pause 10,240 / eviction 6,144 / harness cancel
    4,096 MiB) CANCELLED by the harness floor at 21:20:34, after 26 min** (MemAvailable 3,951
    MiB; run kept as `runs-full/failed-006-L-c28-fullL-rc1`, copy in `~/bt_bench/dev/f45-fullL/`).
    127 cases had answered (`bug_bts_5342` with a fail). In those 26 min: 8 evictions, 7
    restarts (all by room), 33 pauses (870 s in all), running 14–28. Not the RAM device: zram
    used at most 3.7 GiB of 6.4. **The containers' own memory was:** process memory of all live
    containers 17–21.6 GiB, swap full (SwapFree 0) from minute 3, MemAvailable median 8–11 GiB
    and swinging by up to 5 GiB within 1–2 s (`bug_bts_15330_1` alone alternates 1.3 ↔ 2.6 GiB).
    **Production's own 14 December suite (disk, cap 28) had the same profile:** minimum 3,572
    MiB in its first 5 min, 5 one-second samples under 4 GiB and 51 under 6 GiB, median 10–11.5
    GiB in the first 25 min (`~/bt_bench/s2-review/data/fullsuite/samples.jsonl.gz`). So at cap
    28 the heavy first half hour of the suite reaches the 4 GiB level on func45 with or without
    the RAM scratch; the harness floor is stricter than what production itself does.
    **What the eviction did wrong (fixed 21:45, see below):** (1) restarts were judged on one
    MemAvailable reading: `cbrd_23389` and `02_logic_02` (stopped at 1.8 and 3.6 GiB) restarted
    16 s apart at 21:18:18/34 on peaks of 15.7 and 16.3 GiB in a minute whose low was 6.9 GiB,
    and were at 3.4 and 2.8 GiB when memory ran out two minutes later; (2) after the stop at
    21:20:25 (4,200 MiB) MemAvailable fell to 3,951 within the 10 s gap, and the gap's
    exception (under half the floor, 3,072) lies below the harness floor, so it could not act.
    **Fix (21:45, in the working tree, not committed; switch still off by default):** a restart
    needs room over the last 60 s (lowest reading of the window, `ROOM_WINDOW_MS`); the gap is
    lifted when, 3 s or more after a stop, MemAvailable is still under that stop's reading
    (`FALLING_AFTER_MS`). `MemoryEvictionTest` 31 -> 35 checks. With (1) neither large case
    would have restarted at 21:18. Whether (2) alone would have saved the run is doubtful: the
    last drop was 7,130 -> 3,951 MiB in 2 s.
    **Options for a second L run (your go-ahead needed):** (a) the fix plus eviction floor
    7,168 and pause floor 11,264 (harness 4 GiB kept); (b) the fix plus cap 24; (c) the fix and
    the harness floor at 3 GiB, i.e. at production's own minimum. Recommended: (a); the pause
    floor already held running at 14–24 for much of the run, so (b) costs little more.
- **Product defect shown by W2's cancel (func45 finding 44; not caused by our switches as far
  as known):** a request cancelled through the builder's `/queue/remove` had its log
  directory deleted and its containers removed by the builder at 12:02:33, but the tester was
  told only at 12:02:35 and in between launched 2 more containers; one (`bug_bts_6915`) ran
  orphaned until session 2 stopped it at about 12:07. The request's `tester.log` went with
  the directory (per-case switch counts after 11:38 lost). Fix direction: the builder tells
  the tester first and waits for its acknowledgement before removing containers and logs.
  **Deferred by you on 16 December; recorded as KD-1 in [KNOWN-DEFECTS.md](KNOWN-DEFECTS.md)**
  (timeline, cause from the code, workaround, fix outline).
- **First, chain15's Y2 runs on func45** (24, 32 and 16 slots at capacity 28,000; not run yet
  on 16 December 02:20: they follow the full-suite disk run). They test the same admission with
  lower slot caps and a budget of 18.2 GiB. To read from them: elapsed against 584.5 s (fixed
  16 slots), cases live over time and whether admission held cases back, process memory
  maximum, device maximum, cancelled or not. Only if they leave the question open is the pair
  above proposed to you; by your decision of 02:00 it would in any case run after the
  full-suite run on arm W and heavy-16.

## 6. Where the numbers stand, and floors

| Workload | Before | After, measured | Floor |
|---|---|---|---|
| Ad-hoc shell script, 2 runs | 107–112 s active + 340 s queued (production) | 13–15 s warm, unpaired | the script: 5.9–9.2 s |
| Shell panel v2, 4 slots, quiet disk | 438–472 s | 308–314 s on disk (paired); 285–300 s on the RAM scratch | work ÷ slots, about 270 s on the RAM scratch |
| Shell panel v2, 4 slots, contended disk | 410–682 s (arm P) | 285–300 s on the RAM scratch | as above |
| Shell panel v3 (400 cases) | disk: 1,324.6 s at 8 slots, 832.4 at 16, 707.9 / 705.0 at 24 | RAM scratch: 1,101.7 s at 8 slots, **584.5 / 584.2 s at 16** (one case kept on disk by the guard); 24 and 32 cancelled without admission (host memory, §4.1); **with admission by peak (Y2): 454.5 / 440.4 s at cap 24, 410.6 s at cap 32 (400 pass), 589.8 s at 16** | 320–375 s: longest case 316 s, 6,000 core-seconds on 16 cores |
| Shell panel v2, 5+ slots | 265 s at 8 | 250 s | 248.5 s: `bug_bts_6915` waits by design |
| `bug_bts_5595` alone, func45 | 69–72 s | 18–20 s with skip-sync or the RAM scratch | 13 s of CPU |
| Full shell suite | 8,258 s, production (28–42 slots, 14 December); the disk arm at 16 slots on 16 December: projected 23,400–27,400 s on a slow array | **RAM scratch, arm W, 16 slots: 6,973 s**, 3,827 pass, qualified (16 December, §4.1; estimate was 6,500–8,300 s); slot-bound (91% of slot-seconds used, 30 s tail) | 2,851 s: 45,622 CPU-seconds on 16 cores. Before that: about 4,200–4,400 s with no disk wait at production's concurrency (estimate); with the RAM scratch and today's memory about 6,500 s at 16 slots, 4,350 s at 24 (estimates) |
| Shell case time against the GHA CI's pod (343 cases, §5.2) | disk: 1.12x at 8 slots, 1.39x at 16, 1.76x at 24 and in production | RAM scratch: 0.93x at 8 slots, 0.98x at 16 | 1.0x is an uncontended case (GHA runs the debug build) |
| Full SQL suite | 2,260–4,417 s (production 14 December 19:05: 4,417 s, 301 failures) | **978.9 s on func45, arm L, 18,053 pass (16 December 21:38; newer testcases `cff88996`, so not like for like, §4.5)**; one of 6 shards waited 7.5 min for tester admission: about 570 s without that | shard phase 7.5 min at 6 shards (planner); 5.1 min from 12 shards (largest unit) |
| Ad-hoc SQL case | 86 s (local seed off: 86.1 s median of 5) | 29.9 s warm (session 2, one run); locally 25.3 s warm (median of 4, seed on), pool 2.4 s per extra case (§4.4) | 18.6 s for a fresh container with HA as today (10 s of it CUBRID's fixed HA wait); 2.4 s marginal in the pool; the case itself about 1 s |

No workload has reached 100x. For the full shell suite the most that this host allows is 2.9x,
and §3 says where the first 1.7x of it is: in waiting on the disk. On efficiency, the suite's
5.77 TB of writes per run is the figure with room for a large factor.
*16 December, W full run:* 1.18x faster than production with 16 slots instead of 28–42, at
0.54x production's case-seconds and with 1.67 TB written to the host disk instead of about
4.3 TB; it is slot-bound, so the next step is more slots within memory (idea 7, W2 at cap 48),
toward the 2,851 s floor. *Idea 6's pairs put admission by memory at 0.77 of 16 slots on the
panel; idea7.sh did not start W2 (400/400 clause, flaky case), so W2 needs your go-ahead.*
*16 December 12:15: W2 (approved ~10:45) was cancelled by the 4 GiB memory floor after 27
minutes (§5.3): capacity 26,000 is too much for func45 at suite scale. Arm W at 16 slots
(6,973 s) stays the measured suite result.*
*16 December 21:20: NOTE7's arm L (cap 28, pause and eviction floors, no peak admission) was
cancelled the same way after 26 min (MemAvailable 3,951 MiB; §5.3 (d)). Production's own
14 December suite went to 3,572 MiB at cap 28, so the harness floor, not the configuration,
is what a cap-28 suite on func45 cannot keep. Still 6,973 s at 16 slots.*

## 7. How we measure

Session 2's protocol stays: pinned inputs, paired runs in the order BA, BA, AB, AB, a run counts
only if qualified, a change wins when the lower 95% limit of the ratio exceeds 1.10. From their
handoff we add their third rule set (probe p90 at most 20 ms; disk saturated for at most 10% of
container time) for func45 runs.

Three additions:

- **A capacity curve at suite scale.** A fixed sample of about 400 cases at 8, 16, 24 and 32
  slots, with and without skip-sync, reporting cases per minute, cores busy, cores waiting and
  minimum memory. This picks the production cap and replaces the panel's "5".
- **Per-case synchronous writes** are compared between arms P and V, to find sync writes that
  skip-sync does not reach.
- **Arms:** V (skip-sync), Z (scratch on the compressed RAM device), M (admission by peak),
  R (parallel runs), Q (short request behind a suite). On v2, V is measured at 4 slots, because from 5 slots up the panel is pinned to
  `bug_bts_6915` and no arm can differ.

**This machine** (7 cores, 11 GB, slow disk) is used for development and for relative
differences only. The short benchmark is `/home/qahome/bt_bench/dev/devbench.py`: a warm-up
request, then `mini`, `burst3`, `adhoc2`, `sync1`, and on request `sync5595` and `syncset`; about
5 minutes a round. All reported timing comes from func45.

## 8. Order of work

**16 December 03:18 (user request of 02:35): a full shell-suite run on rnd06_dev is running
first, before anything else local.** Arm W (RAM scratch + `shell_scratch_max_case_write_mb=1024`
+ `shell_overlay_volatile`, base Z, compressed swap on) at 10 slots, all 3,835 cases of the
`full` panel, record `runs-full/001-W-c10-full1`, estimate about 14 h. Threshold 1,024 rather
than func45's 1,900 because the local device is 2,345 MiB: a 10-slot longest-first replay puts
1,900 at the 80% stop and 1,024 at 64% (`~/bt_bench/dev/fulllocal/thr10-2026-12-16.txt`). Its
purpose is verdicts against production of 14 December, device and memory over time and the
cases kept on disk; its timing is not a result. The pre-start comparison (§5.1, idea 8) was
stopped after one run and is repeated in full after it.

**16 December 06:50: both local full-suite attempts were cancelled by the 1 GiB memory floor;
the next step is the user's choice.** full1 (10 slots) ran 97 min, about 65 cases finished.
`runs-full/002-W-c08-full2` (8 slots, otherwise the same) ran 99 min (05:02–06:41): 88 cases
started, 80 finished, the 72 with a verdict line all OK. MemAvailable minimum 0.61 GiB at
5,959 s (84 of 5,939 samples under 1.5 GiB). At that minimum the 8 containers held 9.5 GB; the
largest was `_02_logic_02` again (3.4 GB; 4.67 GB in full1). The RAM device was not the
bound: zram0 used at most 99 MiB of memory. Swap was not the bound either: SwapFree never fell
below 12.7 GiB. The bound on this 11 GB host is the cases' own process memory. Production
14 December case-seconds put the 88 started cases at 16% or more of the suite (189,732 s;
20 names not matched). At that pace a complete pass at 8 slots would take roughly 10 h.

**16 December 08:14: the third attempt, at 6 slots (the user's option (a)), was cancelled by
the same floor after 44 min.** `runs-full/003-W-c06-full3` (07:30:52–08:14:36): 46 containers
started, 23 cases reported, all pass (`partial-verdicts.txt`). MemAvailable minimum 0.64 GiB at
2,645 s (58 samples under 1.5 GiB); at that moment the 6 containers held 9.3 GB, and
`_02_logic_02` alone held 5.0 GB (3.4 GB in full2, 4.67 GB in full1). zram0 at most 88 MiB of
memory, SwapFree at least 13.0 GiB. Conclusion: on this 11 GB host one `_02_logic_02` run plus
five ordinary cases reaches the floor at any slot count from 6 to 10; fewer slots only make it
later. A complete local pass needs either that case kept apart or a lower floor; the user
decides (NOTICES 16 December 08:25). func45's W full run (§4.1) already gives the full-suite
verdicts of this configuration.

**16 December ~10:45: the user chose option (e).** The fourth attempt runs the full suite at 6
slots without `_02_logic_02` (3,834 cases, `bench.py solo --panel full`, tag `solofull4x`), then
`_02_logic_02` alone at 1 slot (`solofull4l02`); arm W unchanged (threshold 1,024), floor 1 GiB,
80% device stop, 20 GiB disk stop, compressed swap on. Script `~/bt_bench/dev/fullrun4.sh`; it
waits for the pre-start rounds (about 12:50) and then starts by itself; estimate 12–14 h. The
2h live checks are not folded in: they need the merged tree's new code, which arm W's pinned
build does not have, so adding them would change the measured arm (only the passive pids
sampler runs beside it). If the floor cancels part 1: no restart, no part 2.

**16 December 15:25: the fourth attempt was cancelled by the same floor after 3 h 03 min;
not restarted, part 2 not run.** `runs-full/004-W-c06-solofull4x` (12:22:03–15:25:38): 101
containers started, 95 cases reported, **93 pass, 2 fail** (`partial-verdicts.txt`, from the
builder console). `cbrd_25369` failed in production on 14 December too (passed in func45's W
run). **`bug_xdbms913` differs from production** (pass there and in func45's W run): two `NOK
check data count error` (sub-cases 23 and 29) in a 3,237 s run; one run on a loaded slow host,
not attributable. MemAvailable minimum 0.97 GiB at 11,031 s (147 of 11,022 samples under
1.5 GiB, 469 under 2 GiB); at that moment the 6 containers held 7.1 GB, the largest
`cbrd_23389` 2.87 GB and `bug_bts_8351` 1.51 GB. Over the run 46 of the 101 containers went
above 1 GB (cgroup memory, page cache included); largest `cbrd_23389` 2.89, `cbrd_24436` 2.21,
`01_basic` 1.86 GB. zram0 at most 112 MiB of memory (3.3 GiB data); swap used at most 1.15 GiB
on zram1, SwapFree at least 8.8 GiB; `/home` at least 637 GiB free. Conclusion: without
`_02_logic_02` the floor came 4x later, but the longest-first head of the suite is itself
memory-heavy, so six cases still reach 1 GiB on this 11 GB host. pids: 101 containers sampled,
maximum 705 (`cbrd_23389`), so the provisional 1,024 of §5.2 is too tight (below). The harness
crashed in its cleanup (hostmon took over 20 s to stop) before writing `verify.json`; the
console slices were saved by hand and the wait is now 120 s then kill (`bench.py`, backup
`bench.py.bak-1545`). The next step is the user's choice (NOTICES 16 December 15:55).

As of 15 December 18:20. The func45 session has the write-path arms built and is running them:

1. **Done here:** short-benchmark rounds, six rounds disk / skip-sync / RAM scratch, and two
   48-case triples on v1 at 2 slots (§4.1).
2. **Done on func45:** `bug_bts_5595` alone in order P V Z Z V P, and v2 pairs at 4 slots P/V
   and P/Z (§4.1). The func45 session is repeating the pairs that fell in contended periods.
3. **func45, next:** apply the guard patch, then the capacity curve for P and Z at 8, 16, 24 and
   32 slots on about 400 cases, with the RAM device's memory sampled during every Z run.
4. **func45:** v1 at 8 slots on Z twice (the panel with the 498 MiB case).
5. **func45:** Z again at 16 slots (done: 584.5 s), arm Y (Z with admission by peak memory)
   at 16 (done: 595.5 s) and 8 (done: 1,088.5 s), then arm Y2 (Y with `node_mem_mb_capacity=28000`) at 24, 32 and 16 (note 3, §4.1). Memory sets
   the slot count for Z on func45; the disk arm ran to 24 slots and was cancelled at 32.
6. **func45, at night:** one full shell suite pair. Started 22:30 on 15 December at 16 slots:
   the Z run was cancelled at 566 s (device memory, §4.1), the disk run is going. Z needs the
   write-volume switch (compiled and unit-tested 23:40; §4.1) before it can finish the full
   suite; the guard at 45% is ruled out (your decision, 15 December 23:45). The func45 session
   has queued arm Y2 at 24, 32 and 16 slots on the 400-case panel for after the disk run
   (note 3 was pasted). **After that queue: one full-suite run on arm W** (Y2 or Z, plus
   `shell_scratch_max_case_write_mb=1900`), approved by you on 15 December 23:53; it starts
   when `PROMPT5.md` is in the drop directory. Note 5 and the prompt are drafted
   (`~/bt_loop/out/`). The local 48-case check of the switch, the compile of the patch
   against a copy of the func45 tree and a 48-case round here with RAM scratch, threshold and
   skip-sync together (§4.1) are done. **Note 5, the patch, the scripts and the prompt were
   written to func45 on 16 December at 02:01**; the run starts there when its queue reaches
   it (the disk run is projected to end about 05:45, then about an hour of 400-case runs).
7. **Ad-hoc requests:** arms R, Q and F measured (§4.2). **SQL:** ad-hoc SQL measured step by step
   locally (§4.4, 16 December 16:53); `sql_fast_start` next (5–6 s of 25.3 s); HA overlap your decision.
   *Floors per workload, with their proofs: §11 (draft 16 December 09:35; ad-hoc SQL row measured 17:15; full SQL suite open).*
8. **Added 16 December 00:30 (from [RESEARCH-2026-12-16.md](RESEARCH-2026-12-16.md)), after
   note 5:** (a) compressed swap in RAM: here, RAM scratch on the 48-case panel at 8 and 10
   slots without it (**recorded 01:29, §4.3**) and with it (you ran `swap-apply` at 02:07;
   **recorded 02:27, §4.3: 13% and 15% faster, but the baseline ran on a busier machine, so
   the cause is not shown; no harm seen**); (b) engine parameters for the test container:
   **cancelled by your decision of 16 December** (§10), the switch was removed without being
   compiled or measured; (c) the approved full-suite run on func45 also turns on
   `shell_overlay_volatile` for the cases that stay on disk (research idea 4: kept, §5.1; before
   production the learned write rate must be protected, fix written, §5.1). Idea 8, a warm
   container pool: not to be built; **(d) the pre-started single-use container with slot
   release at script end is to be built** (your decision of 16 December, §5.1), after (a)'s
   baseline and note 5, then measured here on the 48-case panel (code and unit tests written
   on 16 December 02:13, checked by hand and in a smoke round at 02:40, §9; the 48-case
   comparison measured 08:22–12:21: no gain on disk, 1–10% on the RAM scratch, §5.1); (e) the heavy-16 measurement for idea 4 on func45,
   approved 16 December 01:10, **done 08:36: skip-sync / disk 0.754 and 0.707, kept
   (§5.1)**. Idea 6, admission
   by memory with a high slot cap: reported 16 December 02:20 (§5.3), simulated gain 12% on
   the 400-case panel at 17 GiB, configuration only; **(f)** read chain15's Y2 runs against
   it when they land, and only if they leave it open ask you for the reversed pair of §5.3
   (after the full-suite run on arm W and heavy-16).
9. **From the bottleneck report (§3.1), 16 December 01:40:** after the approved W run and the
   heavy-16 result are in, decide on (a) the 320-case W / P / W experiment on func45 (your
   go-ahead) and (b) the limit on disk-kept cases running at once (code; not started).
   *Both inputs are in since 16 December 08:36. (1) done 08:55 (§3.1): D term 2,000–2,500 s
   against a slot floor of 6,552 s; the cap is not built for now; re-read after idea 7.*
   *09:25: idea 7 did not run W2 (§5.3); the re-read waits for a W2 run, if you approve one.*
   *16 December ~11:00: (a) DROPPED by you. W2 approved (~10:45): (b) is re-read when it lands.*
   *12:15: W2 cancelled on memory after 27 min (§5.3); its disk ran 32% busy: (b) stays unbuilt.*
10. **Rollout** one switch at a time. One item needs no code and no new build: on disk,
    `max_concurrent_tests_post_heavy=28` in production's `tester.conf` (§3.2). Yours to apply;
    no gain in suite time is expected from it, only truer per-case times. It goes into the
    rollout proposal as the value for disk; for the RAM scratch the value is measured first
    (your instruction of 16 December 02:00).
    *The full proposal, 15 steps with a check and an undo for each: §12 (draft 16 December 09:50).*
11. **From the GHA report (§5.2), decided by you on 16 December 02:00:** after the
    pre-started container, build as switches that are off by default, with unit tests and a
    local check each: (a) a failed shell case is run again alone at low load before the request
    is reported, and the report says "failed in the suite, passed alone" (the first failure
    stays visible); (b) admissions pause, not cancel, while host memory is under a configurable
    floor (suggested for func45: 6 GiB) and resume when it recovers; (c) a per-case timeout of
    3 times the longest observed time, kept within 15–90 minutes, and a process limit per
    container. Core dumps were investigated only (§5.2). GHA's timing table is used as a
    reference only. In the first full-suite run on the RAM scratch the verdicts of
    `bug_bts_8144` and `bug_bts_6867` are checked.

Steps 3–6 run on the func45 session's harness. The second note, the guard patch and the prompt
for it are `NOTE2.md`, `scratch-guard.patch` and `PROMPT2.md` in the same directory on func45
(copies of the first two in [session2-review-2026-12-15/](session2-review-2026-12-15/)). What
the first round needed is in
`/home/jun2/bt_perf/switches-2026-12-15/` on func45 (copy of the note and patch:
[NOTE-for-func45.md](session2-review-2026-12-15/NOTE-for-func45.md)): a patch with the three
switches against its exact tree (applies cleanly; compiles and its tests pass on a copy here),
the host-settings script, the analysis, and the arms to add.

## 9. State of this checkout

- **Branch `builder_tester_perf_merged`, not committed.** Session 2's tree plus ours: parallel
  runs, request admission, `shell_overlay_volatile`, `admission_memory_source`,
  `shell_scratch_dir` and its guard `shell_scratch_max_used_percent`. Every switch is off by
  default. A fresh compile of the tree with the project's classpath, into a scratch directory,
  passes all 44 Java test classes (16 December, 01:33; it includes the three items below and
  confirms the removal of the engine-parameter switch). The guard was exercised on this machine's real device: with
  60 MB of incompressible data on it and the threshold at 1%, a new run was refused with the
  warning; at 70%, at 0 (off) and after the data was removed it was accepted. The local arm Z
  is rebuilt with the guard; one round after the rebuild passed on the scratch (`bug_bts_9603`
  42 s, `bug_bts_5595` 48 s).
- **`request_slot_sharing=fair`** with `request_slot_yield_seconds` (default 20): class
  `scheduler/RequestSlotShare`, test `RequestSlotShareTest` (5 groups of checks), hooks in
  `BuilderTask`'s scheduling loop (join, yield before taking a slot, wake when another
  request's test returns, and no stall count while another request's tests run). Compiled and
  unit-tested on 15 December 23:40; measured locally as arm F (§4.2).
- **`shell_scratch_max_case_write_mb`** (`BuilderConfig`, `ShellScratch.predictedWriteMb` and
  `writesTooMuch`, one condition in `OptimizedDockerExecutor`, five checks added to
  `ShellScratchTest`, a commented entry in `conf/tester.conf`). Compiled and unit-tested on
  15 December 23:40; §4.1 has the reason. A patch against the func45 session's tree is made
  (`~/bt_bench/dev/wvol/f45tree/scratch-write-volume.patch`, 5 files, +53 −1). Checked on
  16 December 01:34–01:39 against a copy of its whole source tree taken at 01:34: applies
  cleanly, compiles, all 42 of its test classes pass. The local check on arm W (RAM scratch +
  threshold 200) has run (§4.1). Threshold for func45: 1,900 MiB (§4.1).
- **Learned write rate kept when a run hides its writes** (16 December 01:03, §5.1):
  `ShellScratch.hidesWrites`, `TestExecutionMetrics.Builder.ioNotCounted`, one line in
  `OptimizedDockerExecutor`, six checks added to `ShellScratchTest`, a comment in
  `conf/tester.conf`. Compiled and unit-tested on 16 December 01:33 (44 of 44). Not measured
  in a run yet. Not in the patch for func45: its arms restore frozen statistics.
- **`shell_container_prestart` and `shell_release_slot_at_script_end`** (16 December 02:13,
  §5.1; both off by default): new classes `exec/ShellPrestart` (the container command, the
  template of a `docker run`, the output markers, the bookkeeping of waiting containers) and
  `exec/SlotRelease` (teardown in the background), changes in `OptimizedDockerExecutor`,
  one line in `TestOrchestrator`, two getters in `BuilderConfig`, two commented entries in
  `conf/tester.conf`, new test class `ShellPrestartTest` (45 test classes now). **State, 16 December 02:55: 45 of 45
  test classes pass; checked by hand in Docker; a 15-case smoke round with both switches on
  passed; the 48-case comparison is running here (below).**
  With the first switch a waiting container is started from the same arguments as the run
  that just started, in a shell that is not a login shell; when a run takes it, it becomes
  the same `bash -lc /workspace/run_test.sh` a plain run starts, so the script's process
  tree, environment and shell level are unchanged. With the second switch the script has one
  more parent process, the shell that reports its end.
  - *Hand check, 16 December 02:36–02:41* (the test image; a script that prints its process
    list, environment, open files, memory limit, and exits 5; a plain `docker run` against a
    waiting container taken over with `docker update` and `docker attach`): exit code 5 in
    every variant, the memory limit set by `docker update` is the one the script sees, a
    container that is never used exits by itself with code 97, no container is left. The
    first check found two differences, both removed in the code and checked again: the
    waiting script's text was the command line of the container's process 1 (cases search
    the process list for words such as `sleep`; it is now passed in a variable that is unset
    before the run), and `OLDPWD` was in the case's environment. **What still differs from a
    plain run:** process 1's command line (`docker-init -- bash -c eval "$BT_PRESTART_SCRIPT"`
    instead of `... bash -lc /workspace/run_test.sh`), and with the second switch the extra
    parent shell, whose command line contains the end markers and the words `echo` and
    `exit`. For a script that only prints, from the tester's `docker update` to the end of
    the container took 0.7 s against 1.3 s for a plain `docker run` (idle machine).
  - *Smoke round, 02:39 (development arm, both switches, 2 slots):* 12 short cases in one
    request 130.8 s, 12 pass, 10 of the 12 ran in a pre-started container; three one-case
    requests together 35.2 s, 3 pass (no gain expected: a request's first case starts its own
    container). No error in the tester log, no container or directory left.
  - *Measured 16 December 08:22–12:21 (rounds pre3/pre4; the 02:52 round was stopped for the
    full run):* the 48-case panel at 2 slots, twice each, on disk (P, P + pre-start, P +
    pre-start + slot release) and on the RAM scratch (the same three on Z). Verdicts
    identical, nothing left behind. No gain on disk; 1–10% on the RAM scratch, not settled
    because of the fixed order and drift (§5.1).
- **`sql_fast_start`** (16 December 17:05, §4.4; off by default; Docker SQL only): the tester's
  generated SQL start script skips `cubrid service stop` and its three fixed sleeps in a fresh
  container and polls readiness (and, under HA, the broker) every 0.2 s; HA, javasp and the
  broker restart unchanged; the seed key is unaffected (the start is not in the seed script).
  Unit test `SqlTestSupportTest.testFastStartScript`; one live request passed, A/B pending.
- **`shell_engine_conf_append` is gone** (removed 16 December 00:51 on your decision; it was
  never compiled, built into an arm or run). The tree is back to 44 test classes, confirmed by
  the compile of 16 December 01:33.
- **`bench/host-settings.sh`** (root): creates or removes the compressed RAM scratch on
  `/mnt/bt_scratch`, optionally changes the dirty-page settings, prints status. Nothing in it
  survives a reboot. You ran `zram-apply` on both machines on 15 December (this machine: 34.4 GiB
  presented, 2,345 MiB limit; func45: 93.4 GiB, 6,376 MiB).
- **Local benchmark** in `/home/qahome/bt_bench/`: arms A (commit `23cafd76c`), P (exact +
  longest-first + shared checkout), V (P + skip-sync), Z (P + RAM scratch), D (development: P +
  requests side by side + parallel runs). 48-case runs on v1 at 2 slots: A 1,693.5 s (started
  on a degraded disk) and P 1,324.6 s unpaired, then the two P/V/Z triples of §4.1.
- **Session 2's run data** as fetched on 15 December is in `/home/qahome/bt_bench/s2-review/data/`.
- The shadow on func45 still has the build of 14 December and is idle. Nothing was run on func45
  for this revision; files were read, and the note, patch and script were copied there.

## 10. Decisions

Taken on 15 December:

1. **Host settings:** you apply them yourself, as root, on both machines, with
   `bench/host-settings.sh`.
2. **Arms on func45:** you run or relay them yourself; the material is in
   `/home/jun2/bt_perf/switches-2026-12-15/`.

Taken on 16 December (on [RESEARCH-2026-12-16.md](RESEARCH-2026-12-16.md)'s ideas):

3. **Idea 1, compressed swap: yes.** You run `host-settings.sh swap-apply` after the baseline
   without it is recorded here.
4. **Idea 2, the other two testers: no.**
5. **Idea 3, small volumes through an engine-parameter switch: no.** Not implemented, not
   measured; the code written for it was removed.
6. **Idea 5: no** (last resort). **Idea 7: no.**
7. **Ideas 4, 6 and 8** (skip-sync for the cases kept on disk, admission by CPU and memory,
   warm container pool): reports in `~/bt_bench/dev/research/idea4|6|8/`. Ideas 4 and 8 are
   reported (§5.1): idea 4 recommends keeping skip-sync on, idea 8 recommends against a reused
   pool. Idea 6 is reported (§5.3, simulated): admission by memory with a slot cap of about 48
   beats the best fixed slot count by about 12% on the 400-case panel, with configuration
   only; no decision asked yet (chain15's Y2 runs are read first). The heavy-16
   measurement on func45 for idea 4: **yes** (16 December 01:10; §5.1), after the approved
   full-suite run.
8. **Pre-started single-use container (idea 8, options B and C of its report): yes.** Two
   switches, off by default; unit tests; a local measurement on the 48-case panel against the
   same arm without them. No container reuse. After the swap baseline and note 5. A func45
   measurement needs your go-ahead.

Taken on 16 December at 02:00 ("do as recommended for all tasks"):

9. **The five items of §5.2:** build 1 (re-run of failed shell cases alone, first failure kept
   visible), 2 (pause of admissions under a host-memory floor) and 4 (per-case timeout,
   process limit) as switches that are off by default, with unit tests and local checks;
   3 (core dumps): investigate and report only, no change on any host (done, §5.2);
   5 (GHA's timing table): reference in analysis only. Order: after the swap measurement and
   the pre-started container.
10. **`max_concurrent_tests_post_heavy=28`:** production's configuration is yours to change;
    the value goes into the rollout proposal for disk. On the RAM scratch: measure first.
11. **No new func45 experiment** (the 320-case W / P / W one of §3.1 included) until the
    approved full-suite run on arm W and the heavy-16 result are in; the limit on disk-kept
    cases is decided then. *16 December: the 320-case W / P / W experiment is dropped (~11:00);
    W2 (cap 48, capacity 26,000) and the write threshold 4,096 are approved (~10:45).*
12. **Rollout (16 December ~11:00):** step 0 approved (production `tester.conf` already says
    `max_concurrent_tests_post_heavy=28`; the func45 session restarts only the production tester
    while it is idle). The order of §12 is accepted as a draft. *Applied 16 December 11:32 (§12 step 0); W2 started 11:34.*

Still open from revision 1: VM-mode scope.

## 11. Floors and their proofs (work list item 6; draft of 16 December 09:35)

A floor here is the lowest elapsed time that no scheduling or storage change can beat on the
named host, with the tests unchanged. The method is revision 2's (§5 there): **a panel or suite
cannot finish before its longest case, nor before its total CPU work ÷ cores (or work ÷ slots,
when the slot count is fixed); a single case cannot finish before its own fixed waits and CPU.**
These are empirical bounds from measured inputs, not proofs from CUBRID's source: each one
names the measurement it rests on, and the one change that would lower it.

| Workload | Best measured (func45 unless noted) | Floor | Why it is a floor | Distance |
|---|---|---|---|---|
| Ad-hoc shell script, 2 runs | 13–15 s warm, unpaired (§6) | 5.9 s (RAM disk) – 9.2 s (disk), the simplest script | `cubrid server start` + `stop` cost 4.1 s on any storage (revision 1); the rest is the script's own work. The 340 s of queueing before was a separate cost, removed by request admission (§4.2: a short request behind a suite answered in 45–54 s) | 1.4–2.5x; the remainder is container setup, which idea 8 (work list 2f) measures |
| Shell panel v2, 4 slots | 285–300 s, RAM scratch | about 270 s | total work ÷ 4 slots at the RAM scratch's case times (the slot count is fixed by the panel's definition) | 1.06–1.11x: at the floor |
| Shell panel v2, 5+ slots | 250 s | 248.5 s | `bug_bts_6915` takes 248.5–248.6 s at every slot count with 3.4 s of CPU and 72 synchronous writes: it waits by design (§2) | 1.006x: at the floor |
| `bug_bts_5595` alone | 18–20 s (skip-sync or RAM scratch) | 13 s | its own CPU time; with fsync removed nothing else in it waits on a device | 1.4–1.5x |
| Shell panel v3, 400 cases | 410.6 s (Y2, cap 32, 400 pass); 447.0 / 463.1 s (Y3, cap 48, budget-bound) | 320–375 s | the longest case, `bug_bts_13355`, takes 316 s on Z; the panel's CPU is about 6,000 core-seconds = 375 s on 16 cores (§4.1) | 1.1–1.3x |
| Full shell suite | 6,973 s (arm W, 16 slots, §4.1); production 8,258 s | **2,851 s** | 45,622 CPU-seconds measured in production's run ÷ 16 cores; no scheduling or storage change gives more cores. The W run itself was slot-bound: its container-seconds ÷ 16 = 6,552 s (§3.1), so at 16 slots its own floor was 6,552 s and it reached 1.06x of it | 2.45x; the step toward it is more slots within memory (idea 6/7: 0.77 of 16 slots on the panel; W2 at cap 48 and capacity 26,000 was cancelled on host memory after 27 min, §5.3: a lower capacity plus the host-memory pause is the next candidate, your call) |
| Shell case time against GHA's pod | 0.93–0.98x (RAM scratch, 8–16 slots) | 1.0x | an uncontended case on GHA's pod (a debug build, so a release build may go below 1.0x) | at the floor |
| Full SQL suite | 2,260–4,417 s, not measured again | 103.5 s scheduling bound (revision 2) | per-case units on the slots; the practical cost is the one-by-one re-run of failed cases | unknown: not part of this revision's measurements |
| Ad-hoc SQL case | 29.9 s warm (session 2, one run); 25.3 s warm locally (seed on, median of 4; 86.1 s seed off) | **18.6 s** for a fresh container with the HA start unchanged; about 9 s if the HA wait is overlapped (your decision); 2.4 s per further case in a ready agent (pool); the case about 1 s | measured step by step (§4.4): 10.0 s is CUBRID's fixed `sleep (HB_START_WAITING_TIME_IN_SECS)` in `cubrid hb start`, 2.2 s the server boot, 1.0 s master start, 2.1 s dispatch and `docker run`, 1.6 s ConsoleAgent and the case, 0.8 s exit; the other 4.1 s plain sleeps + 1.3 s broker stop are the tester script's and `sql_fast_start` removes them | 1.36x from 25.3 s (`sql_fast_start`); 2.7x with the HA overlap; 86 → 25.3 s (3.4x) is the seed, already in the code |

**What follows for the 100x goal.** Every shell workload that was measured is now within
1.0–2.5x of its floor, except the full shell suite (2.45x, which is the CPU floor on 16 cores).
So 100x on elapsed time is impossible on func45 for any shell workload: the largest
remaining factor (full suite, 6,973 → 2,851 s) is 2.45x, and production → floor is
8,258 / 2,851 = 2.9x. Below the CPU floor only less work per case helps (fewer server starts,
smaller data), and that means changing the tests, which this plan does not do.
**Efficiency** has a larger factor than time: the suite wrote about 4.3 TB to the host disk in
production and 1.67 TB with the W configuration (2.6x less), and 5.77 TB of writes are issued
(§3); the RAM scratch keeps most of them off the disk. The ad-hoc SQL case was the one workload where a large factor seemed to remain; measured (§4.4,
16 December 17:15), it is 1.4x from its fresh-container floor (18.6 s), because 10 s of that
floor is CUBRID's own fixed wait in the HA start; only a ready database (pool: 2.4 s per further
case) or not waiting out the HA start goes lower.

*Open in this section:* the full SQL suite (not measured in this
revision). The pre-started container (item 2f, measured locally 16 December 12:21, §5.1) moves
only setup seconds: none on disk, at most a few percent on the RAM scratch. It does not change
any floor.

## 12. Rollout proposal (work list item 7; draft of 16 December 09:50; order accepted as draft by you ~11:00)

**Nothing here is applied by us.** Production's configuration and its host are yours to change
(§10, decisions 1 and 10). This is the proposed order, with what to check after each step and
how to undo it. Every switch named below is off by default in the merged tree (§9), so a step
is a configuration line plus a tester restart, and undoing it means commenting the line out
and restarting again.

**Production changed under this proposal (16 December 16:03, by another session; func45 LOOP.md):**
production now runs the branch `builder_tester_concurrent_requests` (8f0a78868, fingerprint
c4716c3826ee) with `max_concurrent_requests=4`; `max_concurrent_tests_post_heavy=28` (step 0) is
kept. That branch has its own fair turns (`scheduler/SlotArbiter.java`) and treats waiting for
another request as not stalled (its `docs/CONCURRENT_REQUESTS.md` rules 5 and 10), which is what
step 12 below guards against with `request_slot_sharing=fair`. So step 12 is in effect done by
that branch, and every later step needs this merged tree brought onto that branch first (two
slot-sharing mechanisms must not both be on). Not done; the user's decision.

**Rules for every step.**
- Only one step at a time. Give each step at least one nightly full shell suite (and the SQL
  suite where the step touches it) before the next.
- **Verdicts:** compare with the night before. List every case that differs. A case that
  fails in only one of the two nights is run again alone before it is blamed on the step.
  `cbrd_26944_03` is a known flaky case: it failed in 3 of the last 7 400-case runs on func45,
  on every arm.
- **Numbers to record:** suite elapsed time, case-seconds, the minimum MemAvailable, the
  peak use of the RAM device (from the step that turns it on), host disk writes, and leftover
  containers or directories after the request (there must be none).
- **Stop rule:** if a verdict changes for a reason that the step explains, or MemAvailable falls
  under 4 GiB, undo the step that night. A slower run alone is not a reason to undo, because
  func45 shares its disk array with 22 VMs (§4.1). Undo only if the next night is also slower
  by more than 15%.

| # | Step | Configuration | Needs first | Check after it (besides the rules above) | Expected |
|---|---|---|---|---|---|
| 0 | Ramp off on disk (no build). **APPROVED 16 December ~11:00; on disk already; applied when the production tester restarts (func45 session, PROMPT6 step 1). Before: health 10:50 `maxAfterHeavy` 42, tester started 11 December; **APPLIED 16 December 11:32** (func45 session: `stop_tester.sh`/`start_tester.sh` rc 0, builder and report server untouched; health after: `maxAfterHeavy` 28, `max`/`activeLimit`/`maxPeak` 28, fingerprint a2376bbccea0 unchanged, `startedAt` 2026-12-16T02:32:32Z). Left: the checks on the next production nightly** | `max_concurrent_tests_post_heavy=28` in `tester.conf` (was 42) | nothing | case time ÷ usual time in the last 1,350 s (1.77 on 14 December); `docker run` to alive time in that phase (11.3 s) | no change in suite time; per-case times and learned statistics come out truer (§3.2) |
| 1 | Deploy the merged build with everything off | the build of branch `builder_tester_perf_merged` | it is committed and reviewed (you; we commit nothing); 45 of 45 test classes pass | elapsed and verdicts the same as the last nights on the old build | no change: this proves that the switches are off by default |
| 2 | Shared testcase checkout | `tc_checkout_mode=shared` | 1 | request setup time per request | setup 16.6 s → 1.1 s (session 2's arm B) |
| 3 | Testcases pinned at the engine's merge time (removed at the merge: `tcSource=pin`, §0) | `tc_revision_policy=engine_merge` | 1 | the testcase revision each request logs is the one at the engine commit's merge time | verdicts are reproducible for an engine commit; no time effect |
| 4 | SQL seed | `sql_seed_enabled=true` | 1 | SQL suite verdicts; ad-hoc SQL time per case | ad-hoc SQL 86 s → about 30 s (session 2, one run); locally 86.1 → 25.3 s (§4.4) |
| 5 | Exact slot accounting, **as the like-for-like disk pair** | `scheduling_slot_accounting=exact` | 1; your go-ahead for one full-suite pair on the shadow (same night, same slot count, on disk, reference and then exact, or the other way round) | **the prediction of §3.2: exact lands within 0–5% of the reference on disk**; idle slot-seconds before the ramp (18,973 on 14 December) | 0–5% on disk (the disk is the limit); 1.26–1.49x on the panels. Its value shows on the RAM scratch (step 10) |
| 6 | Longest predicted case first | `scheduling_order=longest` | 5 | the tail: how long fewer than all slots are busy at the end | no slower and less variable (session 2: −3.0% on the panels) |
| 7 | Memory limit per container from the observed peak | `docker_memory_limit_source=peak` (2 × peak, floor 512 MiB) | 1 | containers killed by the memory limit: there must be none (check `docker inspect` OOMKilled in the logs of failed cases) | no time change. It is the safety for the steps that admit by memory (11) |
| 8 | Safety switches of §5.2: (a) admissions pause, log only, then active; (b) per-case timeout; (c) process limit; (d) a failed shell case is run again alone | (a) `admission_mem_avail_floor_mb=6144` with `admission_host_log_only=true` for one night, then `=false`; (b) `shell_case_timeout_factor=3`, `shell_case_timeout_min_minutes=30`, `shell_case_timeout_max_minutes=90`; (c) `shell_container_pids_limit=4096` (provisional, §5.2; 705 seen in one container on 16 December); (d) `shell_rerun_failed_alone_max` (e.g. 20; parallel 2 by default) | the local live checks of work list 2h: (a) pausing and (b) timeout confirmed 16 December 15:59 (§5.2); (c) 1,024 ran clean (the value for production is 4,096); (d) the rerun fired and a 638 s pause passed without a builder `error`, both confirmed 16 December 16:23 (§5.2); each sub-step on its own night | (a) the pauses it logs, and the builder must not call a paused tester stalled or answer `error`; (b) no case stopped by its timeout that passed the night before; (c) no case fails with "fork: retry" or "Resource temporarily unavailable"; (d) the report shows "failed in the suite, passed alone" and keeps both logs | no gain. These make steps 10–11 safe to run unattended |
| 9 | Skip disk sync on disk | `shell_overlay_volatile=true` | 1; the learned-write-rate fix (work list 2e) is in the build (it is in the merged tree) | `bug_bts_5595` (69–72 s before); host writes; **the learned write rates must stay as they were** (a run that hides its writes must not lower them) | heavy cases 0.73 of disk at 16 slots (heavy16, §5.1); the suite gains little while the disk array is contended |
| 10 | **RAM scratch: the write path** | root, once, and again after every reboot: `host-settings.sh zram-apply` (6,376 MiB limit on func45); then `shell_scratch_dir=/mnt/bt_scratch`, `shell_scratch_max_used_percent=70`, `shell_scratch_max_case_write_mb=4096` (approved 16 December; W ran at 1,900, W2 runs at 4,096), keeping step 9 for the cases that stay on disk; **`max_concurrent_tests=16`**, with heavy queue and post-heavy at 16 too | 7, 8, 9; learned write rates from disk runs (step 9 keeps them); a way to make the device come back after a reboot (today nothing in `host-settings.sh` survives one: a startup unit is yours to choose) | device peak (21% of the limit in the W run at 1,900; predicted 2.3–4.4 GiB at 4,096, W2 measures it); cases the threshold kept on disk (480 at 1,900; predicted 142 at 4,096); guard fallbacks; `bug_bts_8144` and `bug_bts_6867` | **the configuration that was measured: arm W, 6,973 s vs 8,258 s**, 3,827 of 3,835 pass, 2.6x fewer bytes written to the host disk (§4.1). 16 slots is the measured value; 28 is not carried over from disk (decision 10): at 24 and 32 fixed slots the RAM-scratch runs were cancelled on host memory (§4.1) |
| 11 | Admission by peak memory with a higher cap | `admission_memory_source=peak`, `admission_memory_peak_factor=1.0`, `node_mem_mb_capacity=26000`, `max_concurrent_tests=32` (later 48) | 10 and 8(a) active; **one full-suite run of this configuration on the shadow (W2): approved 16 December ~10:45 (cap 48, capacity 26,000, threshold 4,096); CANCELLED 12:02 by the 4 GiB MemAvailable floor after 27 min (§5.3): not ready for rollout at 26,000**; candidate: capacity about 18,000–22,000 with step 8(a)'s pause floor at about 10 GiB and the memory eviction of §5.3 (d) at about 6 GiB, measured on the shadow first (your go-ahead); the panel already reached 5.1 GiB MemAvailable at cap 48. **16 December 21:20: arm L (cap 28, pause 10 GiB, eviction 6 GiB, no peak admission) also cancelled by the 4 GiB floor after 26 min; eviction restart rule fixed 21:45; a second L run waits for your go-ahead (§5.3 (d))** | MemAvailable minimum (it must stay above 4 GiB, and the pause floor of 8(a) should rarely act); live containers over time; whether admission held cases back | 0.77 of 16 slots on the 400-case panel (§5.3). For the suite this is not measured; its floor is 2,851 s (§11) |
| 12 | Ad-hoc requests next to a suite (done by the shipped concurrent-requests design, §0) | `max_concurrent_requests` with `heavy_request_units`, **only together with** `request_slot_sharing=fair` (`request_slot_yield_seconds=20`) | 1; never `max_concurrent_requests` alone (it answered `error` twice here, §4.2) | wait of a short request submitted behind a suite; the suite's own elapsed with and without one | a short request behind a 48-case request: 45–54 s instead of 1,030 s (here); the 4,415 s of queueing before the 14 December shell suite goes away (§3.2) |
| 13 | Parallel runs of a fixed-runs test | `attempt_parallelism` | 12 | verdicts of multi-run requests | 1.27x on a two-run request (here) |
| 14 | Pre-started container and slot release at script end | `shell_container_prestart=true`, then `shell_release_slot_at_script_end=true` | local comparison done 12:21 (§5.1): verdicts identical, no gain on disk, 1–10% on the RAM scratch (not settled). So only on the RAM scratch, and only after a func45 Z16 pair with alternated order (your go-ahead) | setup seconds per case; no leftover waiting containers; verdicts of cases that read the process list | up to about 450 s of container start and stop in a suite (§3.2), mostly on the RAM scratch; on disk less |

**Not rolled out:** the disk-pressure gate (`admission_io_device`, dropped, §5); engine
parameters (cancelled); a reused container pool (idea 8, advised against); a limit on disk-kept
runs (not built: its D term is 2,000–2,500 s against a slot floor of 6,552 s, §3.1; read
again after W2). The RAM disk storage modes (`shellStorage`, `shell_ram_slots`) stay as they
are today.

**Why this order.** Steps 0–7 are cheap, show no harm on disk, and make the logs and the learned
statistics accurate. The later steps rely on those statistics: longest-first, the write threshold
and admission by peak all read them. Step 8 comes before the RAM scratch and the higher
concurrency, because those are the steps that can run the host short of memory unattended.
Step 9 comes before 10 for two reasons: it is the fallback where the device is not set up, and
it is the setting for the cases that 10 keeps on disk. Step 11 changes the most and is measured
least at suite scale, so it is last of the suite steps. Steps 12–14 are for ad-hoc requests
and are independent of 9–11. They can go earlier if ad-hoc waits matter more to you than
suite time.

**What the whole sequence is expected to give** (§6, §11): full shell suite 8,258 s → about
6,973 s at step 10 (measured) and toward the 2,851 s CPU floor with step 11 (not measured at
suite scale); host disk writes 2.6x less; a short request no longer waits behind a suite.
Open before the proposal is final: step 11's configuration (W2 at capacity 26,000 was cancelled
on memory, 16 December 12:02; a lower capacity needs your go-ahead for another shadow run),
the 2f result (step 14), and the ad-hoc SQL item (work list 5). The 2h live checks (step 8)
are complete (16 December 16:23, §5.2).
Decided 16 December: threshold 4,096 (step 10), step 0 approved, order accepted as draft, the
320-case W / P / W experiment dropped.
