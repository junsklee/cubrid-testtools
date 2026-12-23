# Builder-Tester: plan for 100x faster, 10–50x more efficient test runs

Status: **plan only, nothing implemented.** Baseline measured on func45 (production) on 2026-12-14.
Raw data and the scripts that produced every number below: `docs/perf/baseline-2026-12-14/`.

## 1. The answer first

100x is reachable where the time is harness overhead. It is not reachable where the time is the
test itself, and for those cases the floor is measured and proven in §5.

| What a user waits for (func45) | Today, measured | After, projected | Gain | Hard floor |
|---|---|---|---|---|
| Ad-hoc SQL case, build available (201 requests) | 286 s p50 (typically 186 s queued + 86 s running) | 2–3 s with a standby worker; ~10 s from a snapshot | **~100x** / ~30x | ~1 s: one JVM start plus the case |
| Ad-hoc shell script, 2 runs (230 requests) | 176 s p50 | ~14 s | **~12x** | the script's own run time: 5.9 s for the simplest create/start/stop script, 16 s on disk for the median one |
| Time in queue, all requests | 415 s p90, 21 min worst | ~0 | — | none |
| Harness time around one shell run | 61 s mean (70% of the run) | ≤ 0.6 s | **~100x** | ~0.2 s: `docker exec` plus mounts |
| Harness time around one ad-hoc SQL case | ~82 s | ~1 s | **~80x** | — |
| Full SQL suite, tests only (18,182 cases) | 2,063 s | 180–230 s on func45 alone; 110–130 s using all three testers | **9–18x** | 103.5 s: the longest single case |
| Full shell suite (3,190 cases) | ~2.6 h (2025 log, stale) | set after the Phase 0 baseline; expected 2–3x | 2–3x | longest case, and total CPU ÷ 16 cores |
| Build of an uncached commit (8% of requests) | 132 s p50 | 45–60 s | ~2.5x | compile and link of what changed |

Replaying the last three weeks of real requests (478 with complete data) through the projected
numbers: users waited **36.8 hours; the same requests would take about 3.1 hours (12x)**. Without
VM-mode requests, which this plan does not speed up beyond removing their queue wait: 34.2 h → 1.8 h (19x).

Efficiency, per verdict:

| Measure | Today | After | Gain |
|---|---|---|---|
| CPU spent on setup per ad-hoc SQL case | ~60 core-s (54 of them compiling locales) | ~1.2 core-s | ~50x |
| Bytes written to disk per ad-hoc shell request (2 runs) | ~6 GB, deleted minutes later | ~0 (RAM), or lazily flushed spill | >100x |
| Requests served at once on a 16-core, 32 GB machine | 1 | bounded by cores and RAM | ≥ 50x verdicts per machine-hour for ad-hoc work; ~10x for the SQL suite (floor-bound) |

All "after" figures are projections from measured components. §8 is how they get measured.

## 2. How I read the task

- **"Tests"** are what the builder-tester executes for a request: shell cases from
  `cubrid-testcases-private-ex`, SQL cases from `cubrid-testcases`, and ad-hoc scripts from the dashboard.
- **Faster** is wall-clock from submit to verdict. **More efficient** is machine cost per verdict
  (core-seconds, bytes written, RAM) and verdicts per machine-hour at saturation.
- **(a) Floors**: §5. **(c) Timing**: §3 is "before"; §8 is the protocol for "after". Both on func45, inside test containers.
- **(b) "Don't touch the tests"**, read both ways and honoured both ways:
  - No test case, answer file or CTP script is edited. Every case runs the same commands, in the same
    base image, at the same paths, as root, with the same verdict rules.
  - The app's own tests (36 Java test classes, `tests/*.sh`, the report-server jest test) stay and
    must pass. They are only added to, or adapted where a design change removes the mechanism they assert on (§9).

## 3. Baseline, measured on func45

Sources: the report server's request history (497 requests, 2026-11-25 → 12-14) and their builder and
tester logs; plus a measurement script run **inside a production test container** through the normal
ad-hoc request path (`req_20261214_163725_2e97`, debug build 11.5.0.3390-d0cfb4d).

### 3.1 Machine (as a test container sees it)

16 vCPU (Intel Xeon Icelake, KVM guest), 32.6 GB RAM, Rocky Linux 8.10, kernel 4.18.0-553.193.1.
One virtio disk, xfs, 799 GB; Docker (overlay2) and the tester work dir share it.
The tester advertises 24,000 millicores because of its 1.5 overcommit factor; there are 16 cores.

| Storage | Disk (xfs) | RAM disk (tmpfs) |
|---|---|---|
| 1,000 fsync'd 8 KB writes | 2.84 s (2.84 ms each) | 0.007 s |
| 512 MB sequential write + sync | 0.98 s | 0.15 s |

Overlay `volatile` (fsync becomes a no-op on the upper layer) is accepted by this kernel (tested with
a tmpfs upper; Phase 0 confirms it on the xfs disk). `metacopy` is off.

### 3.2 Traffic and end-to-end time

- 496 of 497 requests are single-test, ad-hoc: 230 shell/docker, 201 sql/docker, 64 shell/vm. One is a full SQL suite.
- 97% are fixed-runs. Shell requests: 74% ask for 2 runs, 11% for 3; 34% test two builds; 71% are debug builds.
- 405 requests used official builds, 35 compiled, the rest hit the build cache.

| Single-test requests | n | End-to-end p50 / p90 | Queue wait p50 / p90 | Run p50 |
|---|---|---|---|---|
| all | 482 | 190 s / 548 s | 1 s / 415 s | — |
| shell, docker | 217 | 176 s / 502 s | 0 s / 210 s | 166 s |
| sql, docker | 201 | 286 s / 583 s | 186 s / 492 s | 86 s |
| shell, vm | 64 | 80 s / 429 s | 0 s / 370 s | 59 s |

Of 37.2 hours users waited in total, **17.9 hours (48%) were spent queued**. 39% of requests waited
more than a minute. My own measurement request waited 363 s before running, while the tester
reported under 2 of its 16 cores busy.

### 3.3 One shell run (438 runs)

| Step | Time | Frequency |
|---|---|---|
| Check out the testcase repo for this request | 16 s p50 (14 s in my run) | once per request |
| `docker run` to first line of the case | ~3.3 s | every run |
| **The case itself** | **16 s p50, 27 s mean** | every run |
| `chown -R /workspace` after the case | 30 s on an idle machine | every run |
| Remove the container | ≤ 1 s | every run |

Mean run: 87 s, of which 27 s is the case. **70% is overhead.**

The `chown` is the surprise. It walks the case directory through an overlay, and a chown on an overlay
file copies the file up and fsyncs it. For ad-hoc scripts the case directory is the whole `shell/` tree:
my run copied **1,441 MB in 16,110 files, 29.97 s wall for 1.04 s of CPU**, all deleted a second later.
Done first by my script, it left the harness's own chown nothing to do, and the container was gone
within a second of the script ending.

### 3.4 The commands of a typical shell case, disk vs RAM disk (3 repetitions, spread < 2%)

| Command | Disk: wall / CPU | RAM disk: wall / CPU |
|---|---|---|
| `cubrid createdb` (default sizes; 1,027 MB allocated) | 4.40 s / 1.29 s | 1.10 s / 1.09 s |
| `cubrid server start` | 3.08 s / 0.73 s | 3.06 s / 0.70 s |
| csql: DDL + 2,000-row insert | 0.13 s / 0.12 s | 0.12 s / 0.13 s |
| csql × 5 | 0.08 s / 0.08 s | 0.08 s / 0.08 s |
| `cubrid server stop` | 1.04 s / 0.12 s | 1.04 s / 0.12 s |
| `cubrid service stop`, `cubrid deletedb` | 0.43 s / 0.43 s | 0.41 s / 0.43 s |
| **Total** | **9.23 s / 2.83 s** | **5.90 s / 2.59 s** |

A RAM disk makes this body 1.57x faster. What remains is 2.6 s of CPU and **3.3 s of waiting inside
CUBRID's own utilities** (`server start` takes 3.06 s for 0.70 s of CPU; `server stop` 1.04 s for 0.12 s).

The table is the debug build. The release build of the same commit (`req_20261214_164817_d87a`,
2 repetitions) behaves the same way: 8.52 s / 2.14 s on disk, 5.30 s / 1.91 s on RAM disk (1.61x),
with `server start` still 3.05 s and `server stop` 1.03 s. In that run the harness's own `chown`
ran as usual: the container exited 30 s after the script ended.

### 3.5 One ad-hoc SQL case

83 s p50 per case (n = 201); the case itself runs for about 1 s. Every case gets a fresh container that
builds the whole environment. Measured pieces (debug build): `make_locale` for all locales
**54.2 s, all CPU** (20.8 s on the release build); `createdb` 4.4 s on disk; `service start` 3.0 s
and `broker restart` 3.4 s (0.25 s of CPU each: fixed waits); about 16 JVM launches for `ini.sh`; javac and loadjava of the stored
procedures; `sleep 1 + 1 + 2` and 2-second polling in our own setup script.
Everything except starting the processes depends only on the build and the CTP version.

### 3.6 Full SQL suite (`req_20261214_110602_63ac`, release build, 18,182 cases)

2,260 s = 14 s prelude + 180 s build + 1,910 s for 10 directory shards run two at a time + 153 s to
re-run 6 failed cases one by one.

- Each shard spends about 65 s on setup before its first case (10 × 65 s = 24% of all shard time).
- Sum of the cases' own times: **2,304 s**. Median case 35 ms, mean 127 ms, 99th percentile 1.5 s.
- Longest case: **103.5 s** (`sql/_36_guava/cbrd_27299/cases/cbrd_27299_scan.sql`). 27 cases take 10 s or more.
- Shards are whole top-level directories, so the run can never beat its biggest directory: 595 s (`_36_guava`).

### 3.7 Builds and first use of a build

37 builds: clone 2 s, submodules 1 s, seed 1 s, **build 117 s p50 (30–169 s)**, package 15 s (gzip;
`pigz` is missing from the image). A tester's first use of a build: 10 s download, 13–18 s to make the per-commit image.

### 3.8 Not measured yet

- A current full shell suite on func45. The only data is a 2025 log: 1,304 of 3,190 cases dispatched in 64.6 minutes.
- How run time scales with many containers at once, per storage choice. (Four bodies in *one* container
  serialise on their shared `cub_master`, so that probe is not a valid proxy.)
- Host-side CPU and bytes written per run. This needs a login on func45 (§11).
- How much of an SQL case's time is disk: the per-case times in §3.6 were taken on disk only.

## 4. Why it is slow, ranked by cost on func45

| # | Cause | Cost | Where |
|---|---|---|---|
| 1 | One request runs at a time, for its whole life, even with no build to do. `max_concurrent_builds` is read by nothing. | 17.9 h of 37.2 h; p90 wait 415 s | `Builder.java:36` (`MAX_CONCURRENT_REQUESTS = 1`), `:81`, `:495` |
| 2 | Every ad-hoc SQL case provisions a whole environment. The warm pool is bypassed for custom cases and retries, and its key includes the request id. | ~82 s per 1 s case | `SqlDockerExecutor.java:179`; `SqlAgentPool.poolKey` |
| 3 | `chown -R /workspace` after every shell case copies the case directory through the overlay, one fsync per file. | 30 s and 1.4 GB per ad-hoc run | `EnvScriptFactory.java:669-673` |
| 4 | A full checkout of the testcase repo per request, under a lock shared by all requests, deleted at the end. | 14–17 s and ≥ 1.4 GB per request | `TcRepoSync.java:190`, `:479-523` |
| 5 | Runs of one test are strictly sequential. | ×2–3 for 85% of shell requests | `TestOrchestrator.java:172-324` |
| 6 | Per run: `docker run` with a bridge network, a login shell, rsync of `databases`, two `cubrid_rel`, an 18 MB CTP copy, ~13 host process spawns (`docker version`, two image inspects, `findmnt`, `lsblk`, `id` twice, five git). | ~3.3 s | `OptimizedDockerExecutor.java`, `EnvScriptFactory.java:89-101`, `DockerUtils.java:23` |
| 7 | SQL suite: shards are whole top-level directories, two at a time, each paying full setup. Re-runs wait for every shard, and each still-failing case costs a fresh ~80 s container. | 1,910 s for 2,304 s of case time on 16 cores | `SqlFullSuite.java:67-109`, `BuilderConfig.java:737`, `BuilderTask.java:3624`, `:3638-3697` |
| 8 | Database files sit on the real disk. | createdb 4.40 s vs 1.10 s | container layer / `/workspace/runtime` |
| 9 | A freed tester slot is refilled only after a 5 s health poll, a 10 s dispatch grace, and a 5 s sleep after ten misses. | 5–15 s per slot, felt in suites | `NodeDirectory.java:43`, `BuilderTask.java:4290` |
| 10 | Builds: clean workspace every time, gzip packaging, `git fetch --all` before the cache is consulted, one build at a time. | 132 s per uncached commit | `DockerBuildManager.java:149`, `build-accel.sh`, `BuilderTask.java:2816` |
| 11 | Two permanent `docker stats` polling loops keep the Docker daemon busy. | constant | `DockerStatsCollector.java:464`, `ActualSampler.java:254` |

## 5. Floors: what cannot go faster, and why

**5.1 Ad-hoc shell request: the floor is the script.** A shell case creates a database, starts a
server, works, stops it. On an idle func45, on a RAM disk, that cycle takes 5.90 s for the simplest
realistic script (§3.4; 5.30 s on a release build). 2.6 s is CPU. 3.3 s is waiting inside
`cubrid server start` and `cubrid server stop`, which no harness can remove.

- 100x on today's 176 s means 1.76 s. One `server start` plus one `server stop` is already 4.1 s. **So 100x is impossible for this class.**
- Best possible: 176 ÷ 5.9 ≈ 30x for the simplest script, 12–14x for the median one (16 s on disk).
- Out of bounds by condition (b): editing the scripts or CTP's helpers, shortening CUBRID's waits, speeding up the clock.

**5.2 Full SQL suite: the floor is the longest case.** With W workers the test phase takes at least
max(longest case, total ÷ W). From the measured per-case times:

| Smallest unit handed to a worker | 10 workers | 16 | 24 | 48 |
|---|---|---|---|---|
| Top-level directory (today) | 595 s | 595 s | 595 s | 595 s |
| Second-level directory | 237 s | 237 s | 237 s | 237 s |
| Single case | 230 s | 144 s | 103 s | 103 s |

- No amount of hardware gets below **103.5 s**: at most 2,063 ÷ 103.5 = **19.9x**.
- func45 has 16 cores. A worker (CTP, broker, server, HA processes) uses about one, so func45 alone lands near 180–230 s (9–11x).
- The other two testers (192.168.1.5 has 7 cores; 192.168.1.15 was not inspected) would bring it toward the 103.5 s floor.
- Caveat: those case times were taken on disk. A RAM disk may shorten them; Phase 0 re-measures, and the floor moves with it.

**5.3 Full shell suite.** Same two bounds. Their values on func45 are unknown until the Phase 0 baseline run.

**5.4 Ad-hoc SQL case.** No such floor: about 1 s. This is where 100x is real.

**5.5 Build.** Compile and link of what a commit changed, plus every file that embeds the version
string (`deterministic_build_version=false`). Measured in Phase 5 with ninja and ccache statistics.

**5.6 How the proof is delivered.** For each class the final report shows *achieved ÷ floor*, with the
floor re-measured by running only the case body, alone, on an idle machine. Target: within 10%.

## 6. Design

Principles:

1. Nothing that depends only on (build, CTP version, testcase commit) is done per run. It is done once, kept read-only, and shared.
2. Everything a run writes goes to a scratch layer that dies with the run: RAM first, disk as spill. Shared trees are never written, so nothing needs `chown` or host cleanup.
3. No request waits for a resource it does not use.
4. Inside the container nothing changes: image, paths, user, environment, CTP, commands.
5. Every speed-up ships with a before/after measured on func45 and a verdict-parity check.

This is the pattern `gha-ci` already uses (read-only seeds mounted as overlay lowers, writable `/rw`,
shards balanced by recorded times). The builder-tester adopts it per run instead of per shard.

**6.1 Read-only stores on each tester** (`work_dir/store/`), each entry created once under its own
lock, leased while in use, evicted least-recently-used:

- `builds/<id>/CUBRID`: the installed tree. A local build is used in place, with no tar.gz and no
  per-commit Docker image. Official and remote builds are downloaded and extracted once.
- `tc/<repo>/<commit>@<branch>`: one checkout per testcase commit, shared by every request.
- `ctp/<sha>`: the existing payload cache, mounted instead of copied.
- `sqlenv/<build>-<ctp>-<conf>`: a provisioned SQL environment: locale library, conf, the `basic`
  database with stored procedures loaded, CTP's SQL configuration.

**6.2 Sandbox.** One container per run, from the base test image, taken from a small pool of
pre-created idle containers. Inside, the runner mounts overlays (CUBRID, testcases, CTP) whose lower
layers are store entries and whose upper layers are the run's scratch, then runs the case as today.
Verdict and logs go to a small `/out` directory, the only thing the host sees. The container is
killed after the verdict is returned, off the critical path.

**6.3 Lanes: where the scratch lives.**

- `ram`: tmpfs, while a RAM budget lasts. A default database is 1.03 GB.
- `spill`: host disk with overlay `volatile`. fsync is a no-op and the page cache absorbs the
  writes; no hard RAM commitment.
- `disk`: host disk with normal durability, which is today's behaviour.

Verdict rule: a PASS from `ram` or `spill` is final. Any non-pass is re-run once on `disk` before it
is reported. Failing on both is a failure. Failing off-disk but passing on `disk` is reported with
both results (flaky, by the existing rule) and flagged as lane-divergent; a case that keeps diverging
is pinned to `disk`. A share of passes is re-run on `disk` in idle time to watch for false passes.
A request can force a lane.

**6.4 Request pipeline (builder).** Stages resolve → build → test → report, each with its own limit;
the single request slot goes. Requests needing the same build share one build. One process-wide
dispatcher owns tester capacity, with a reserved share for ad-hoc requests so a suite cannot starve
them. Branch and CTP refs are cached for a minute instead of resolved per request.

**6.5 SQL.**

- The environment snapshot is built once per build, in the background as soon as the build is first
  seen, and proactively for new official builds.
- *Standby workers*: pristine containers started from the snapshot, one per recently used build. An
  ad-hoc case takes one (~1 s to verdict); the worker is then discarded and replaced in the
  background. Each case gets a pristine database, which is stricter isolation than today's pool.
- Our own setup script loses its fixed sleeps, its 2-second polls and the second broker start.

**6.6 Suites.** SQL: workers pull small, ordered chunks from a queue sorted longest-first by recorded
case time; a failed case goes straight back to a pristine worker instead of waiting for every shard.
Shell: longest-first using body-only times, admission by cores and lane budget rather than fixed slot counts.

**6.7 Shell runs in parallel.** fixed-runs: all runs at once. until-pass and until-fail: a small
speculative window, cancelled when the outcome is decided, reported in run order.

**6.8 Smaller pieces.** Slot-freed events instead of health polling. Statistics read from cgroup files
at the end of a run instead of `docker stats` loops. Builds: keep the configured tree (incremental
ninja), two workspaces, zstd for remote testers, fetch only when a commit is missing.

**6.9 What does not change.** REST APIs and payloads, so the dashboard is untouched; report format;
verdict rules; the base test image; in-container paths (`/workspace/testcases/...`, `$HOME/CUBRID`,
`/workspace/CTP`); root and capabilities; the testcase repos and CTP; VM and consumer modes, which
gain only from the pipeline change.

## 7. Phases

Each phase ends with three gates: the app's own tests pass, verdict parity holds (§9), and a
before/after table measured on func45 is added to this folder.

| Phase | What | Expected on func45 | Size |
|---|---|---|---|
| **0. Baseline and harness** | Millisecond phase timings in responses and logs. A `bench/` runner for the benchmark set (§8). A shadow instance on func45 (own ports and work dir) so old and new code are timed side by side. Fresh shell-suite baseline. Verdict baselines for both suites, twice. Scaling curve per lane. | No behaviour change | S |
| **1. Remove waste in the run path** | Shared read-only testcase checkout with a per-run overlay. No `chown` beyond `/out`. CTP mounted, not copied. Static probes cached. Parallel runs. Ad-hoc SQL uses a pool keyed by build across requests (interim). | Shell run 87 s → case + ~4 s. Shell request 166 s → ~20 s. Warm SQL case 86 s → ~3 s. | M |
| **2. Pipeline** | No single slot. Shared builds. One dispatcher. Slot-freed events. Admission work off the request path. Ref caches. | Queue wait → ~0. SQL end-to-end 286 s → 3–5 s. Shell 176 s → ~20 s. | M |
| **3. Stores, sandbox pool, lanes, SQL snapshots** | §6.1–6.3 and §6.5 in full; cgroup statistics. | Start 3.3 s → ≤ 0.3 s. Shell body −20% to −36%. Cold SQL 82 s → 8–10 s. No per-commit images. | L |
| **4. Suites** | §6.6. Other testers used by default. | SQL suite 2,063 s → 180–230 s on func45 alone. Shell suite: toward the floor found in Phase 0. | M |
| **5. Build path** | §6.8 build items. | 132 s → 45–60 s. | S |
| **6. Rollout** | Shadow → per-request flag → default → remove the old executors after a bake period. Docs. | — | S |

Phases 1 and 2 deliver most of what users feel and are independent of each other. Rough total: five weeks of focused work.

## 8. Timing protocol: before and after, on func45, in test containers

1. **In-container probe** (`tools/probe_case.sh`, submitted as an ad-hoc request, exactly as for this
   baseline): hardware, storage latency, the body commands per lane. Re-run after any phase that touches lanes.
2. **Request replay.** Benchmark set, five repetitions each, old code and new code back to back on the same machine through the shadow instance:
   - B1 ad-hoc shell script, official build, fixed-runs 2
   - B2 ad-hoc SQL case, official build
   - B3 the busiest recorded day (2026-12-01, 145 requests) replayed at its real arrival times
   - B4 full SQL suite
   - B5 full shell suite
   - B6 one uncached commit, from submit to first test start
3. **Saturation.** 1, 4, 16 and 64 identical requests at once: verdicts per hour, core-seconds and bytes written per verdict (cgroup counters), peak RAM.
4. **Floor check** (§5.6).

Rules: check `/status` first and run only when nothing else is running; same builds
(11.5.0.3390-d0cfb4d, debug and release) and pinned testcase and CTP commits; no outliers dropped; raw
JSON published next to every table.

## 9. Tests

- **Untouched:** both testcase repos, answers, CTP (`init.sh`, ConsoleAgent and the rest), and every
  existing assertion about behaviour that stays: request validation, run modes, flaky detection, result parsing, scoring, queue status.
- **Adapted, only where the asserted mechanism is removed:** assertions on per-request checkout paths,
  on the generated script's `chown`, on per-commit image names (`TestcaseCheckoutTest`, parts of
  `SqlTestSupportTest` and `tests/unit/docker/docker_utils_test.sh` are the likely ones). The exact
  list comes from running the suite against each change; each adaptation is called out on its own.
- **Added:** store leases, eviction and build-once behaviour; lane budget and the disk re-run rule;
  parallel-run semantics per run mode; two concurrent requests sharing one build; dispatcher fairness;
  snapshot keys and invalidation; chunk planner (longest-first, order kept inside a chunk); cgroup parser.
- **Verdict parity gate:** the full SQL suite and the full shell suite, same build and testcase
  commit, old path vs new path, compared case by case. Cases that already flip between two old-path
  runs are excluded. Any other difference blocks the phase.

## 10. Risks

| Risk | Mitigation |
|---|---|
| RAM pressure on a 32 GB machine (1.03 GB per default database) | Hard lane budgets; `spill` lane; admission by budget |
| Cases that behave differently off a real disk (out-of-space checks, timing) | Non-pass confirmed on `disk`; pinning; background sampling of passes |
| SQL cases that depend on what ran before them in their directory | Order kept inside a chunk; parity gate; such directories stay whole |
| Races in the builder's shared git state once requests overlap | Per-repository locks; explicit refs instead of `FETCH_HEAD`; leases on packages; a concurrent-request stress test on the shadow instance |
| A case that relied on a sibling's leftovers in the shared checkout | Caught by the parity gate; that case can be given a private checkout |
| Standby SQL workers holding RAM | Cap and idle timeout |
| Disturbing production during rollout | Shadow instance; per-request flag; the old executors stay until the bake period ends |
| `volatile` missing on another tester's kernel | Feature-detected; falls back to plain disk |

## 11. Decisions needed before starting

1. **Access.** From this workstation there is no key for `jun2@func45`; everything above came through
   the builder, tester and report-server HTTP APIs. Deploying a shadow instance and host-side
   measurements need a login. A key for jun2, or you deploy and I drive it over HTTP?
2. **Heavy baseline runs.** One full shell suite (~2.6 h) and a few full SQL suites on func45, off-hours. When?
3. **Lane policy.** Is "a PASS from RAM is final; a non-pass is always re-run on disk and both results are shown" acceptable as the default?
4. **SQL suite units.** May a worker's unit be smaller than a top-level directory? Without it the suite cannot go below 595 s.
5. **Scope.** VM and consumer modes: only the queue fix, or more?
6. **Other testers.** May 192.168.1.5 and 192.168.1.15 be used automatically for suites?
7. **Host settings.** None are required. Optional later: `vm.dirty_*` tuning for the `spill` lane. Allowed?

## Appendix: evidence

- `baseline-2026-12-14/data/phases.json`: per request: queue, build, test and end-to-end seconds (from 496 builder logs).
- `.../data/attempts.json`: per shell run: preparation, container time, case time.
- `.../data/sql_full_suite_req_20261214_110602_63ac.cases.tsv.gz`: per-case SQL timings.
- `.../data/probe_func45_debug_req_20261214_163725_2e97.txt` and
  `.../data/probe_func45_release_req_20261214_164817_d87a.txt`: the in-container measurements.
- `.../tools/`: `phases.py`, `attempts.py` (log extraction), `probe_case.sh`, `probe_case_light.sh`.
- What I did on func45 on 2026-12-14: read reports and logs over HTTP, and submitted two ad-hoc
  measurement requests (`req_20261214_163725_2e97`, `req_20261214_164817_d87a`) that queued like any
  other request. Nothing else was changed.
