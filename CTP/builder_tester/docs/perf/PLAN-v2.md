# Builder-Tester performance plan, revision 2

**15 December 2026.** Revised after reviewing session 2's work on func45
(`/home/jun2/bt_perf/session2/`). Revision 1 is kept as [PLAN-v1.md](PLAN-v1.md); its baseline
tables (§3) still stand and are not repeated here.

## 1. What session 2 found, and what it does to our design

Session 2 did not argue with revision 1; it measured it. It built a fixed 48-case shell panel, ran
each change as a separate "arm" on private copies of the services, and accepted only paired runs on
a healthy disk. Its conclusion: **keep the existing profile-based distribution and repair its two
measured defects**, instead of replacing it with the stores, sandbox pool and lane budgets of
revision 1. The evidence supports that, and most of revision 1's suite design does not survive it.

| Revision 1 decision | What session 2 measured on func45 | Revision 2 |
|---|---|---|
| Replace the scheduler with longest-first queues of small units, admitted by cores and RAM budgets | 4 pairs at 4 slots: reference 449 / 447 / 438 / 472 s, same scheduler with exact slot accounting 337 / 319 / 339 / 323 s (**1.37x**). Longest-first on top: **1.03x** (4 pairs). The profiles, trained on other hardware, still rank durations correctly here (rank correlation 0.88–0.90). | **Withdrawn.** Keep the profile classes, predictions, placement scoring and the tester's admission lock. Adopt exact accounting and longest-first as options. |
| More parallelism is better; bound it by cores and RAM | From 5–6 slots up the panel sits on its longest case (248.5 s) in every arm; at 8 slots all arms are within 7%. The production suite at 23–39 containers showed 28–54% I/O wait. The VM's disk throttles for minutes at a time: the same arm and cap took 180 s and then 475 s. The host swapped at 8 slots. | **Withdrawn.** The cap is measured (lowest cap within 5% of the best). Add their device-pressure gate and peak-based memory limits. |
| RAM disk first, while a budget lasts | `bug_bts_5595` fails in 17 s on a 2 GiB RAM disk, twice: its verdict depends on free space. One case peaks at 7.5 GiB of process memory on a 31 GiB host. | **Reversed.** Disk is the default and the control. RAM disk only for cases shown to be eligible, one or two slots. The verdict rule you approved and both strict modes stay. |
| Harness overhead is 70% of a run, so pool containers and mount builds instead of images | The 70% is ad-hoc scripts only (their case directory is all of `shell/`). For suite cases, dispatch minus body is 5 s at the median; removing all of it would change mean dispatch time 1.19x. | **Dropped for suites.** Overhead work targets ad-hoc requests only. No sandbox pool, no build stores. |
| Parallel runs of one test (implemented) | Review of our patch: one reservation covered up to four containers, and the request field never reached the tester. | **Fixed** (§3): one reservation per run; the builder forwards the field; off by default. |
| Eight concurrent requests (implemented) | Each request plans tester capacity and SQL shards for itself; two suites would stack 4 GiB shards. | **Fixed** (§3): one heavy request at a time, light ones beside it; default stays 1. |
| Ad-hoc SQL in 2–3 s from a snapshot | Their snapshot ("seed") implementation: 57.1 s cold, 29.9 s warm, 26.6 s for a repository case through the pool. Single observations under a CPU limit. | **Projection withdrawn.** Adopt the seed; find out what the remaining ~30 s is before promising more. |
| Five repetitions, old vs new | Disk state alone moves a run 2.6x; scheduling depends on the profile state at start; testcases at branch tip, newer than the engine, produced 301 SQL failures. | **Replaced** by their protocol (§4). |

What survives from revision 1, with their confirmation:

- **Shared read-only checkout with a per-run overlay, and no `chown` through the tree.** Session 2
  took this code as its arm B and measured per-request setup 16.6 s → 1.1 s. It also fixed our
  fallback when the overlay cannot be mounted.
- **The ad-hoc shell result.** They re-checked our two production runs (346 + 112 s and 340 + 107 s
  queue + active) against the 12–14 s warm runs and called it promising but unpaired, which is fair.
- **The queue finding** (48% of user waiting). Session 2 confirmed the number and has not addressed
  it yet; cross-request scheduling is a later stage in its plan.
- **The lane verdict rule** and the SQL snapshot idea, both implemented by session 2 behind flags.

Neither session has measured: a full suite before and after (session 2's candidate suite runs were
stopped part-way), anything under concurrent requests, or the overlay `volatile` option.

## 2. Where the numbers stand

| Workload | Before, measured | After, measured so far | Still possible | Floor |
|---|---|---|---|---|
| Ad-hoc shell script, 2 runs | 107–112 s active (+340 s queue), production, same script twice | 13–15 s warm, our code, 3 unpaired observations | — | the script: 5.9 s on RAM disk, 9.2 s on disk for the simplest one |
| Shell panel, 48 cases, 4 slots | 438–472 s | 308–314 s (session 2, exact accounting + longest-first, paired) | small | work ÷ slots |
| Shell panel, 8 slots | 265 s | 250 s | none | 248.5 s, the longest case |
| Full shell suite, 3,861 cases | **8,262 s (2 h 17 m)**, production, 14 Dec | none | unknown | ≥ 2,851 s on 16 cores: 45,622 sampled CPU-seconds, a lower estimate. So at most ~2.9x on this host. |
| Full SQL suite | 2,260 s (4 failures), 4,417 s (301 failures), 4,018 s (session 2's pinned reference) | none | unknown | 103.5 s scheduling bound; re-runs dominate when many cases fail |
| Ad-hoc SQL case | 86 s active | 29.9 s warm (session 2's seed, one observation) | unknown | ~1 s for the case itself |

**No workload has reached 100x, and the 12x overall projection of revision 1 is withdrawn.** What
is measured is about 8x on an ad-hoc shell request (unpaired) and 1.37–1.45x on a suite-like panel
at 4 slots. For suites the evidence now points at a floor close to where the system already is:
with enough slots the unchanged scheduler reaches the longest case. Exact accounting reaches it
with fewer slots, which means less memory and less load on the disk, not a lower floor.

## 3. Design

Principles:

1. **Keep the distribution that exists.** Change it only where a paired measurement shows a loss.
2. **Every change is a switch that is off by default.** One switch per benchmark arm, so each can be measured and rolled back alone.
3. **Disk is the control.** A storage alternative must give the same verdicts on the panel and the guards before any case may use it.
4. **Capacity is measured.** Cap rule, device-pressure gate, memory limits from observed peaks.
5. **Overhead removal is for ad-hoc requests**, where it is most of the wait.

### 3.1 Adopted from session 2

Their implementation is taken as it is, not rebuilt. It lives in
`/home/jun2/bt_perf/session2/dev/CTP/builder_tester/` on func45 (24 files changed against `23cafd76c`).

| Piece | Switch | Their evidence |
|---|---|---|
| Exact slot accounting: a returned test frees its slot at once and wakes the scheduler, instead of a 5 s poll and a 10 s grace | `scheduling_slot_accounting=exact` | 1.37x at 4 slots, refill gap 5.4 s → 0.5 s |
| Longest predicted feasible case first | `scheduling_order=longest` | 1.03x at 4 slots; reaches the floor at 5 slots instead of 6 |
| Device-pressure gate: above a floor of 4, admit only while the disk is not saturated | `admission_io_device=vda` | no cost on a healthy disk (4 pairs); benefit on a degraded disk not yet measured |
| Memory limit from the observed peak (2.0 × peak, floor 512 MiB) | `docker_memory_limit_source=peak` | would have held all 944 observed case-runs; the predicted value is a mean and would kill most cases |
| Testcases pinned at the engine's merge time | `tc_revision_policy=engine_merge` | removes the 301 spurious SQL failures |
| SQL seed: provision once per image and CTP version, copy-on-write clone per container | `sql_seed_enabled=true` | 86 s → 29.9 s, one observation |
| Shell storage modes Disk only / Auto / RAM disk only, in the request, report and dashboard | `shellStorage`, `shell_ram_slots` | routing verified with diagnostic scripts |

### 3.2 Ours, kept and corrected

All three are in this checkout (branch `builder_tester_perf`), off by default, and covered by tests.

- **Shared checkout** (`tc_checkout_mode=shared`). Same code session 2 measured. Default is now `per_request`.
- **Parallel runs of a fixed-runs test** (`attempt_parallelism`, request field `attemptParallelism`).
  Corrected: run 1 uses the test's reservation; every further run takes its own through the same
  admission queue, so it starts only when the node admits it. The builder now forwards the request
  field. The runners are joined before the test's slot is released. Default 1.
- **Requests side by side** (`max_concurrent_requests`, `heavy_request_units`). Corrected: only one
  heavy request (a full suite, or 20 or more build × test units) runs at a time; light requests run
  beside it and pass a heavy one that has to wait; a waiting suite that could start keeps one slot.
  Default 1, which is exactly the old rule. This rests on session 2's observation that the tester's
  reservations are already shared by all requests in one tester process.

### 3.3 One new hypothesis: overlay `volatile`

Session 2 found the panel's critical case bound by synchronous-write latency: 58,320 write
operations at 5.6–13 ms each; 66 s alone on disk, 326 s at 8 slots, 763 s when the disk was
throttled. A RAM disk removes that latency but changes free space, which is why that same case
fails on it. Mounting the per-run overlay with `volatile` makes fsync a no-op while the files stay
on the real disk with its real free space. Nobody has run it. It goes through the benchmark as its
own arm, on disk-eligible cases, with the guards, and stays off unless verdicts match and the pairs
show a gain. Risk to watch: dirty pages building up; the device-pressure gate and a dirty-page
threshold bound it.

### 3.4 Dropped or deferred

Sandbox pool; builds mounted instead of per-commit images; slot-freed events between builder and
tester (exact accounting gives the effect inside the builder); admission by core and RAM budgets;
RAM-first storage; standby SQL workers (until the 30 s is explained); SQL work units below a
directory (session 2's cheaper first step, starting the slowest shard first, saves 343 s in
simulation and comes first).

## 4. How we measure now

We use session 2's harness rather than a second one: `/home/jun2/bt_perf/session2/shell-redesign/bench/`.

- **Workload:** the frozen 48-case panels (v1, v2) for timing, 8 guard cases for qualification, the full 3,835-case suite only to confirm a direction.
- **Inputs frozen per run:** engine `11.5.0.3390-d0cfb4d`, testcases at the engine-merge commit, CTP `5c24f9a`, image ID, and the trained scheduler profiles restored before every run.
- **A run counts only if qualified:** 48 of 48 verdicts, expected revisions, a healthy storage probe before the run (p90 ≤ 20 ms), no throttled minutes, production idle.
- **Comparisons are pairs** in the order BA, BA, AB, AB. A change is a win when the lower 95% limit of the elapsed-time ratio exceeds 1.10 with no unexplained verdict difference; CPU or write increases above 5% are investigated.
- **What is reported:** elapsed, span over the critical path, unused slot-seconds before the last launch, refill gap, setup, write latency, swap.
- **Arms to add for our pieces:** R (parallel runs, on ad-hoc requests), Q (a short request submitted behind a running suite), V (`volatile`).
- **One benchmark at a time on func45.** Their queue is running now and checks our shadow's port before each run, so we run nothing there until it is idle.

`bench/run_request.py` stays for single ad-hoc requests but its numbers count only as pairs with a storage probe.

## 5. Floors

- **A panel or suite:** the larger of its longest case and total work ÷ slots. Measured: v2 panel 248.5 s (`bug_bts_6915`, the same 248.5 s at 4 and 8 slots, so intrinsic); v1 panel about 152 s.
- **Full shell suite on func45:** CPU alone gives ≥ 2,851 s against 8,262 s measured. No change to scheduling or storage can beat that on 16 cores; only cases that use less CPU could.
- **Ad-hoc shell request:** the script. Unchanged from revision 1: `cubrid server start` and `stop` cost 4.1 s on any storage.
- **SQL suite:** 103.5 s as a scheduling bound for per-case units, unchanged, but the practical cost is set by how many cases fail and are re-run one by one.
- Session 2 is careful to call these empirical bounds, not proofs. To turn one into a proof, the fixed waits have to be checked against CUBRID's source and the measurements repeated.

## 6. Order of work

1. **One code base.** Take session 2's tree as the base and put our parallel-run and request-admission changes (§3.2) on top; their checkout code already contains ours. Run all Java tests, the shell harness and the report-server tests on the result.
2. **Arms R and Q** on ad-hoc requests, as pairs. This is where the 48% queue time and the 2–3 sequential runs are.
3. **Arm V** (`volatile`), panel v2 at 4 and 8 slots, then the guards.
4. **One full shell suite pair**, reference against the best combination, at night, then repeated in the opposite order.
5. **SQL:** where the remaining ~30 s of an ad-hoc case goes; slowest-shard-first; then the suite.
6. **Rollout** one switch at a time.

## 7. State of this checkout

Decided 15 December: merge the two lines; develop and benchmark on this machine (rnd06_dev) with
session 2's benchmark suite, judging changes by their difference relative to the reference arm
on the same machine; final numbers come from func45; `volatile` gets a benchmark arm.

- **Merged branch `builder_tester_perf_merged`** (not committed): session 2's tree as fetched from
  func45 on 15 December, plus our parallel runs, request admission and the `shell_overlay_volatile`
  switch. 41 of 41 Java test classes pass. Every switch is off by default. The pre-merge branch
  `builder_tester_perf` still exists; its changes are saved in `docs/perf/session1-changes.diff`.
- **Local benchmark** in `/home/qahome/bt_bench/`: session 2's harness (`shell-redesign/bench/`,
  the original runner kept as `bench.py.func45`), panels, frozen profiles, the same test image
  (identical image ID) and testcase commit, and three arms built by `local-arms.sh`:
  A = commit `23cafd76c` unchanged; P = merged tree with shared checkout, exact slot accounting and
  longest-first; V = P + `shell_overlay_volatile=true`.
- This machine has 7 cores, 11 GB and a slow, noisy disk (storage probe p90 about 30 ms against
  3–4 ms on func45), so only ratios between arms measured here mean anything.
- The shadow on func45 still has the build of 14 December and is idle.

## 8. Decisions needed

Still open from revision 1: VM-mode scope, use of the other two testers, host settings.
