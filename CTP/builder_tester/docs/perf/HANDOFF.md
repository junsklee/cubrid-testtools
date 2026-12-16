# Handoff: builder-tester performance work (session 1 → competing session)

Written 2026-12-14 by session 1 (which ran on the workstation rnd06_dev, 192.168.1.5, user qahome).
You are a separate session, **running on func45 (192.168.2.154) as user jun2**, that will compete with
session 1 on the same goal by a different approach, and review session 1's work and methods.
This file is meant to be enough on its own. Read it, then `PLAN.md`, then decide.

**Everything session 1 produced is on this host under `/home/jun2/bt_perf/`:**

| Path | What |
|---|---|
| `/home/jun2/bt_perf/docs/HANDOFF.md` | this file |
| `/home/jun2/bt_perf/docs/PLAN.md` | session 1's full plan, baseline tables, floors, phases |
| `/home/jun2/bt_perf/docs/session1-changes.diff` | session 1's code changes, as a patch against commit `23cafd76c` (what production runs) |
| `/home/jun2/bt_perf/session1-src/CTP/builder_tester/` | the same changes as a tree: `src/ bin/ conf/ lib/ tests/ bench/ README.md` (git-tracked files plus session 1's new ones) |
| `/home/jun2/bt_perf/docs/baseline-2026-12-14/data/` | baseline data (§5) |
| `/home/jun2/bt_perf/docs/baseline-2026-12-14/tools/` | the scripts that produced it |
| `/home/jun2/bt_perf/bench/` | benchmark tools (§8) |
| `/home/jun2/bt_shadow/` | session 1's shadow instance (§8), running |

Production's own checkout is `/home/jun2/cubrid-testtools` — **do not edit it**; it is the live service.
No credentials are written here.

---

## 1. The task, in the user's words, and what they decided

Original request (verbatim; the path in it is on rnd06_dev — on this host the app is
`/home/jun2/cubrid-testtools/CTP/builder_tester`):

> For the builder-tester in '/home/qahome/cubrid-testtools/CTP/builder_tester' (everything related
> to the app lives inside this folder), Improve it to make tests run 100x faster, and 10x~50x more
> efficient, with 3 conditions, a. if it's impossible, prove the floor, b. don't touch the tests
> (but you may add tests or edit to fit new design), c. time it before and after. You own the code,
> you may completely rehaul the design (e.g., our gha ci uses ramdisk to run test cases, we may use
> that instead, or as accompanied by disk runs). Challenge yourself and be creative. The machine
> that runs the production builder-tester is func45 (user: jun2@func45), you may log into it, see
> its specs, and run tests there and/or fetch files from there. You can run on this machine to
> test (note: will be slower compared to production). You may download any tools needed for this.
> Write up with a full plan for this, but don't start it.

Mid-task correction (verbatim):

> Note: all the timing tests should be done on the production machine (func45) (ideally in the
> test containers) because the hardware specs here is different from there.

Then, after reading the plan (verbatim):

> Proceed with these decisions:
> 1. added key
> 2. The baseline should be able to run at around 8~9pm.
> 3. yes. But there should be a 'ramdisk only' or 'disk only' modes in the advanced configurations.
> 4. yes

Meaning (decisions refer to PLAN.md §11):
1. Access to func45: they added a `jun2` login (see §3; it is a password in `~/.netrc`, not a key file).
2. Heavy baseline runs (full shell suite, full SQL suite) on production func45 may start around 20:00–21:00 KST.
3. Lane policy accepted: a PASS from RAM disk is final; any non-pass is re-run on disk and **both
   results are shown**. Plus: advanced configuration must offer **"ramdisk only"** and **"disk only"** modes.
4. SQL suite work units may be smaller than a top-level `sql/_xx` directory.
5–7 (VM-mode scope, use of other testers, host sysctl settings) were **not answered**. Session 1
   treats them as: VM mode gets only the queue fix; func45 only; no host settings.

Condition (b) as session 1 reads it: no edits to testcases (`cubrid-testcases-private-ex`,
`cubrid-testcases`), answers, or CTP scripts; cases run the same commands in the same base image at
the same in-container paths as root. The app's own tests (36 Java test classes under
`src/.../builder/test/`, `tests/*.sh`, report-server jest) must keep passing; new tests may be added,
existing ones adapted only where a mechanism they assert on is deliberately removed.

User preferences from memory (apply to you too):
- **Never** add AI attribution (`Co-Authored-By: Claude`, "Generated with Claude Code") to commits, PRs, comments, JIRA.
- Never include the user's email or personal details in requests to external services.

---

## 2. Machines

| | func45 (production; you are here) | rnd06_dev (session 1's workstation) |
|---|---|---|
| Address | 192.168.2.154 (name `func45` does not resolve; use the IP) | 192.168.1.5 |
| CPU | 16 vCPU Intel Xeon Icelake, KVM | 7 vCPU Skylake, KVM |
| RAM | 32.6 GB | 11.5 GB |
| Disk | one virtio disk, xfs, 799 GB, ~300 GB free; `/` holds Docker (`~/docker-work`) and tester work dirs | xfs; `/home` 2.9 TB |
| OS | Rocky 8.10, kernel 4.18.0-553.193.1 | Rocky 8.9 kernel 4.18.0-553.58.1 |
| Docker | overlay2; jun2 is in the `docker` group (and `wheel`, `root` groups) | 26.1.3, root dir `/home/qahome/docker-work` |
| Overlay | `metacopy=N`; `volatile` mount option accepted (tested with a tmpfs upper) | same |

**All timing numbers that get reported must come from func45, ideally inside its test containers**
(user's instruction). rnd06_dev was only used by session 1 to check scripts.

---

## 3. Access and layout on func45

You run as `jun2` on func45 itself, so no SSH is needed. jun2 is in the `docker`, `wheel` and
`root` groups. (Session 1 reached this host from rnd06_dev with SSH as jun2; a root login was
blocked by the permission system because the user named jun2 — do not use root.)

Services (all on this host):
- builder `:8089` (`/status[?taskId=]`, `/health`, `POST /build`)
- Docker tester `:8090` (`/health`)
- VM-mode tester `:18090`
- report server / dashboard `:8091`:
  `GET /api/reports?page=N&pageSize=25`,
  `GET /api/log-root/<req>/{builder.log,tester.log,request.json}`,
  `GET /api/logs/<req>/tests`, `GET /api/log/<req>/tests/<file>`,
  `POST /api/builder/build` (proxied to the builder; this is how the dashboard submits).
- Request logs on disk: `/home/jun2/cubrid-testtools/CTP/builder_tester/log/requests/req_*/`
  (`builder.log`, `tester.log`, `request.json`, `callback.json`, `tests/`).

Production layout:
- checkout `/home/jun2/cubrid-testtools`, branch `builder_tester_refactor_tester` at `23cafd76c`, with
  a local modification to `CTP/builder_tester/conf/builder.conf` (build image pinned by digest; keep it).
- processes: Builder and Tester `:8090` (from `/home/jun2/cubrid-testtools/CTP/builder_tester`),
  a VM-mode tester (`-Dtester.project.root=/home/shell/builder_tester`, `:18090`),
  the report server (`node src/server.js 8091`, started by `bin/start_report_server_persistent.sh`),
  an ActiveMQ broker. `ps -eo pid,args | grep cubridqa.builder` shows them.
- work dirs `/home/jun2/tmp/builder_work`, `/home/jun2/tmp/tester_work`; Docker root `/home/jun2/docker-work`.
- testcase base repos `/home/jun2/cubrid-testcases-private-ex` (shell; 3.0 GB `.git`, working tree
  ~2.2 GB `shell/` + `shell_perf` + `shell_heavy`) and `/home/jun2/cubrid-testcases` (sql).
- prod `conf/tester.conf` essentials: `max_concurrent_tests=28`, `_heavy_queue=28`, `_post_heavy=42`,
  `docker_io_read/write_limit_mbps=800/700`, `stats_enabled=true`, `optimized_docker_enabled=true`,
  `build_cache_size=10`, `work_dir=~/tmp/tester_work`, `docker_test_image=cubridci/cubridci:test_rl8.10`.
- prod `conf/builder.conf`: `smart_scheduling_enabled=true`, testers `192.168.1.5:8090,192.168.1.15:8090,192.168.2.154:8090`
  (only 2.154 is used in practice), `official_build_store_url=http://192.168.1.91:8080/REPO_ROOT/store_01/`.

**Etiquette:** production runs one request at a time (§5 cause 1), so any request you submit to
production delays real users by its run time. Check `GET :8089/status` first. The shadow instance
(§8) does not block production's queue but shares the machine's CPU/disk.

---

## 4. What the app is (short)

Java 8, no framework. Source as production runs it:
`/home/jun2/cubrid-testtools/CTP/builder_tester/src/com/navercorp/cubridqa/builder/` (~53k lines incl.
tests); session 1's modified copy: `/home/jun2/bt_perf/session1-src/CTP/builder_tester/src/...`.
Compiled by `bin/compile.sh` into `build/` + `lib/builder-tester.jar`. Class paths below are relative to that package directory. Two services:

- **Builder** (`Builder.java`, `BuilderTask.java` 4.5k lines): accepts `POST /build`
  `{commits[]|officialBuilds[]|prNumber, tests[], testType shell|sql, executionMode docker|vm|consumer,
  runMode until-pass|until-fail|fixed-runs, minRuns, maxRuns, customShellScript|customSqlScript,
  customAttachments, sqlFullSuite, ...}`, builds each commit in a Docker build container
  (`DockerBuildManager.java`, `build-accel.sh`, ccache), packages `_install/CUBRID` as tar.gz,
  dispatches each (commit × test) to a tester with a blocking `POST /test`, fetches logs, posts a
  callback to the report server.
- **Tester** (`Tester.java`, `tester/TestOrchestrator.java`): admission control
  (`waitForReservation`), then for each run ("attempt") an executor:
  - shell in Docker: `exec/OptimizedDockerExecutor.java` + generated script from `exec/EnvScriptFactory.java`,
    run in a per-commit image `cubrid-test:<commit>_<variant>_<baseid>` (`docker/DockerImageBuilder.java`:
    `docker run` setup.sh + `docker commit`, CUBRID in `/opt/cubrid`) built on `cubridci/cubridci:test_rl8.10`;
    fallback `StandardDockerExecutor` (extracts tar.gz per run).
  - SQL in Docker: `exec/SqlDockerExecutor.java` + `exec/SqlScriptFactory.java` (per-case container
    that provisions a full environment), `exec/SqlAgentPool.java` (warm agents, bypassed for custom
    SQL and retries; key includes requestId), full suite: `SqlFullSuite.java`, `exec/SqlBatch*.java`.
  - VM / consumer modes: `exec/Vm*.java`, `consumer/*.java` (tester runs on a QA VM; ActiveMQ for consumer).
  - testcase checkout: `git/TcRepoSync.java` (base repo + per-request `git clone --shared` + full checkout).
  - CTP payload: `ctp/CtpProvisioner.java` (worktree of cubrid-testtools at a pinned SHA, cached as `payload_<sha7>`).
  - stats: `exec/DockerStatsCollector.java`, `tester/ActualSampler.java` (two `docker stats` loops), WAL under `tester/stats/`.
- **Report server**: Node, `report-server/` (dashboard, reports, proxies to builder).

Three detailed code maps (timelines, every sleep/poll, every lock, file:line evidence) were produced
by sub-agents; their key findings are folded into PLAN.md §4. If you want them in full, re-derive
from the code — they are not saved as files.

---

## 5. Baseline measured by session 1 (details and tables: PLAN.md §3–§5)

Data and the scripts that produced it: `/home/jun2/bt_perf/docs/baseline-2026-12-14/`
(`data/phases.json`, `data/attempts.json`, `data/rows.json`, per-case SQL timings
`data/sql_full_suite_req_20261214_110602_63ac.cases.tsv.gz`, in-container probe outputs
`data/probe_func45_{debug,release}_*.txt`; `tools/phases.py`, `tools/attempts.py`, `tools/probe_case.sh`,
`tools/probe_case_light.sh`). `phases.py`/`attempts.py` take a directory holding `rows.json` and
`logs/<req>.{builder,tester}.log` (session 1 downloaded those logs through the report API; on this host
they are already in `/home/jun2/cubrid-testtools/CTP/builder_tester/log/requests/`).

Method:
- Request history: all 497 requests 2026-11-25..12-14 from `:8091/api/reports`, plus each request's
  `builder.log`/`tester.log` via `:8091/api/log-root/...`; phases parsed from log timestamps.
- In-container probe: `probe_case.sh` submitted to **production** as an ad-hoc `customShellScript`
  request on official build 11.5.0.3390-d0cfb4d (debug: `req_20261214_163725_2e97`; release, lighter
  variant: `req_20261214_164817_d87a`). It prints `PROBE|...` lines: hardware, fsync/sequential
  storage latency on the case dir / workspace / tmpfs, and wall/CPU of createdb, server start, csql,
  stop, deletedb on disk vs a tmpfs mounted inside the container, make_locale, SQL-env service
  steps, and the harness's `chown -R` (measured by doing it first).

Headline numbers (func45):
- 482 single-test requests: end-to-end p50 190 s / p90 548 s. 48% of all user waiting (17.9 h of 37.2 h) was queueing.
- Shell run (438 runs): mean 87 s, of which the case itself 27 s (p50 16 s); 70% overhead.
  Per-request testcase checkout 14–17 s; container start ~3.3 s; **`chown -R /workspace` ~30 s**
  (copies the whole `shell/` tree, 1,441 MB / 16,110 files, through the overlay with an fsync per
  file; 29.97 s wall for 1.04 s CPU).
- Body commands (debug build), disk vs RAM disk: createdb 4.40 vs 1.10 s; server start 3.08 vs 3.06 s;
  server stop 1.04 s both; total 9.23 vs 5.90 s (release: 8.52 vs 5.30 s). Remaining 3.3 s is
  waiting inside CUBRID utilities → floor for a shell request.
- fsync 8 KB ×1000: disk 2.84 s, tmpfs 0.007 s.
- Ad-hoc SQL case: ~83 s per case for ~1 s of case; `make_locale` all locales 54.2 s CPU (debug), 20.8 s (release).
- Full SQL suite (req_20261214_110602_63ac, release, 18,182 cases): 2,260 s; per-case times sum 2,304 s;
  longest case 103.5 s (`sql/_36_guava/cbrd_27299/cases/cbrd_27299_scan.sql`); top-level-dir sharding
  can't beat 595 s; single-case units on 24+ workers → 103 s floor.
- Builds: compile 117 s p50, package (gzip) 15 s; tester first use of a build: 10 s download + 13–18 s image.
- Not measured yet: a current full shell suite (2025 log: 1,304 of 3,190 dispatched in 64.6 min),
  concurrency scaling per lane, host-side CPU/bytes.

Floors argued (PLAN.md §5): ad-hoc shell cannot reach 100x (floor = the script, ≥ ~4.1 s just for
server start+stop); SQL suite floor 103.5 s (≤ 19.9x); ad-hoc SQL has no such floor (~1 s → ~100x).

---

## 6. Session 1's plan (summary; full text PLAN.md)

Stores (read-only, shared, built once per build/commit) + per-run scratch (RAM lane / spill lane
with overlay `volatile` / disk lane) + pipelined builder (no single request slot) + SQL environment
snapshots and standby workers + suites as longest-first queues of small units + parallel runs of one
test. Phases 0–6; Phases 1 and 2 are where most user-visible gain is.

---

## 7. What session 1 has implemented so far (uncommitted)

Session 1 works on branch `builder_tester_perf` (from `builder_tester_refactor_tester` at `23cafd76c`)
in rnd06_dev's checkout; nothing is committed or pushed. On this host the changes are in
`/home/jun2/bt_perf/docs/session1-changes.diff` (applies to `23cafd76c`, e.g.
`git -C <your clone> apply /home/jun2/bt_perf/docs/session1-changes.diff`) and as a tree in
`/home/jun2/bt_perf/session1-src/CTP/builder_tester/`. It compiles.

1. **Shared read-only testcase checkout** — `git/TcRepoSync.java`: `prepareSharedCheckout(log,
   requestId, branch, commit)` creates `shell_tc_requests/shared_<sha>_<localbranch>/repo` once (same
   clone+checkout as before, HEAD a named branch as cases expect), marks it `.ready`, leases it per
   request; `cleanupRequestWorkspace` drops the request's leases and deletes unleased shared checkouts
   beyond the newest `bt.tc.shared.keep` (system property, default 3). Config `tc_checkout_mode=shared|per_request`
   (`BuilderConfig.isTcCheckoutShared`, default shared). Used by `OptimizedDockerExecutor` (shell),
   `SqlDockerExecutor`, `SqlBatchDockerExecutor`. VM/direct paths unchanged (they run in place).
2. **Script change** — `exec/EnvScriptFactory.java`: new overload `createDockerOptimizedScript(...,
   boolean sharedCheckout)`. With it, the testcase tree is mounted `:ro`
   (`addTestcaseVolumes(cmd, root, readOnly)`), the per-run overlay covers the **whole tree**
   (`WRITABLE_DIR=$TESTCASE_ROOT`) instead of only the case dir, and the old `chown -R /workspace`
   is replaced by a chown run in the EXIT trap after the runtime dir is removed:
   `find /workspace -path /workspace/testcases -prune -o \( ! -user UID -o ! -group GID \) -exec chown -h ...`.
   The old signature produces byte-identical old behaviour.
3. **Parallel runs** — `tester/TestOrchestrator.java`: for `fixed-runs` (no time budget, Docker, not
   VM, not keepAlive, not sqlBatch), all runs are started at once on a small pool
   (`attempt_parallelism`, default 4, request field `attemptParallelism` can lower it); verdicts are
   then consumed in run order by the unchanged loop. Container names get `_a<n>` for attempt > 1
   (Optimized, Standard, SQL executors) so parallel runs don't collide.
4. **Concurrent requests** — `Builder.java`: `MAX_CONCURRENT_REQUESTS = 1` → `max_concurrent_requests`
   (default 8). `BuilderTask.java`: static locks around the CUBRID checkout (`setupCubridRepository`,
   `resolvePullRequest`) and each testcase repo's FETCH_HEAD (`resolveShellTcReference`,
   `resolveSqlTcReference`); a per-(commit,type,baseline) build lock so two requests never build the
   same commit and the second finds it in the cache; packages are added to `packagesInUse` as soon as
   they are ready. `DockerBuildManager` builds remain serialized (synchronized, one workspace).
   `Tester.java`: HTTP pool `max_concurrent_tests*3+32`.
   **Known gaps:** per-request tester capacity accounting (each BuilderTask thinks it owns all tester
   slots; tester-side admission still enforces limits, but a 409 "rejected" is not re-dispatched);
   `CtpProvisioner` ls-remote per request; not yet stress-tested with concurrent requests.
5. **New test** `test/SharedCheckoutTest.java` (in `/home/jun2/bt_perf/session1-src/...`; passes): shared checkout identity per commit/branch,
   named-branch HEAD, rebuild of unfinished checkouts, leases + LRU eviction, script shape, `bash -n` validity, volume modes.
6. **Not yet done:** storage lanes (ramdisk/disk/auto + "ramdisk only"/"disk only" config — decision 3),
   SQL snapshot/standby workers, suite chunking, build path, slot-freed events, stats loops.

App tests: before any change, all 36 Java test classes passed (`java -cp build:lib/json.jar:lib/jsch-0.1.55.jar:../common/sched/lib/activemq-client-5.8.0.jar:../common/sched/lib/geronimo-jms_1.1_spec-1.1.1.jar com.navercorp.cubridqa.builder.test.<Class>`,
235 s total). After the changes: **37 of 37 pass** (the 36 plus `SharedCheckoutTest`). Caveat: that
run started at 17:39 and `bin/compile.sh` replaced `build/` with the §7.4 concurrency changes while
it was running, so some classes ran against the earlier build; re-run once to be sure. `tests/run_tests.sh`
(shell suites) and the jest test were not run.

---

## 8. Shadow instance on func45 (for before/after on the same machine)

`/home/jun2/bt_perf/bench/shadow.sh deploy|start|stop|status`. It runs its host-side steps through
`$BT_SSH`; session 1 used `BT_SSH="ssh ... func45"` from rnd06_dev. On this host use
`BT_SSH="bash -c"`. `deploy` compiles and ships the checkout the script sits in (two directories up
from `bench/`), so to deploy session 1's tree run `/home/jun2/bt_perf/session1-src/CTP/builder_tester/bench/shadow.sh`. It deploys a checkout's `bin build lib conf bench` to `/home/jun2/bt_shadow/cubrid-testtools/CTP/builder_tester`
and runs Builder **:28089** and Tester **:28090** with `-Duser.home=/home/jun2/bt_shadow`, so all
logs/work dirs/testcase clones live under `~/bt_shadow` (production's are untouched). Confs are
copied from production with ports changed, consumer queue disabled, testers = `127.0.0.1:28090`,
`build_cache_size=40`. Testcase base repos are local clones of production's.
**It is running now** (deployed fingerprint `b1c07ab2b3aa`, i.e. before the concurrency changes of
§7.4; the deployed build has §7.1–7.3). The shadow tester sees the same Docker daemon and image
names as production (images are shared; it built its own `cubrid-test:d0cfb4d_store_debug_de3c567712fd`).
Stop it with `bench/shadow.sh stop` if you need a quiet machine.

Benchmark runner: `/home/jun2/bt_perf/bench/run_request.py --builder URL --tester host:port
--script /home/jun2/bt_perf/bench/cases/adhoc_shell.sh --runs 2 --reps N` (prints submit→done
seconds per repetition). Examples on this host:
- shadow (new code): `python3 /home/jun2/bt_perf/bench/run_request.py --builder http://127.0.0.1:28089 --tester 127.0.0.1:28090 --script /home/jun2/bt_perf/bench/cases/adhoc_shell.sh --runs 2 --reps 3`
- production (old code): `python3 /home/jun2/bt_perf/bench/run_request.py --builder http://127.0.0.1:8091/api/builder --callback http://192.168.2.154:8091/callback --tester 192.168.2.154:8090 --script /home/jun2/bt_perf/bench/cases/adhoc_shell.sh --runs 2 --reps 2`
Shadow ports 28089/28090 are reachable only from this host (firewalled from other machines).
Shadow request logs: `/home/jun2/bt_shadow/cubrid-testtools/CTP/builder_tester/log/requests/`.

First results (B1 = ad-hoc shell script, official d0cfb4d debug, fixed-runs 2):

| | submit → done |
|---|---|
| Production, history p50 for this kind of request | 176 s (166 s run + queue) |
| Shadow, 1st request (cold: CTP payload build, 326 MB package download, image build, shared checkout 12.9 s) | 91.3 s |
| Shadow, warm, 3 reps | 28.2 s / 12.9 s / 14.9 s |
| Production, same script, 17:37 (`req_20261214_173729_d4c6`) | 457.6 s = 345.6 s queued + 112.0 s running |

Warm shadow request breakdown: two runs in parallel, each ~14 s container (body ~6–10 s +
start), verdicts pass/pass identical to production's. The production row is the same script and build through
the old code. Its second repetition, `req_20261214_174507_5021`, was still queued in production when
this file was written; the runner gave up on it after one failed status poll (fixed since in
`/home/jun2/bt_perf/bench/run_request.py`), so read its outcome from the reports API or
`/home/jun2/cubrid-testtools/CTP/builder_tester/log/requests/req_20261214_174507_5021/`.

---

## 9. Scheduled / pending items you must know about

- **Baseline at ~20:00–21:00 KST tonight (user decision 2) is NOT yet scheduled.** Session 1 had
  intended: full SQL suite (`sqlFullSuite: true`, `testType: sql`, official 11.5.0.3390-d0cfb4d
  release) then a full shell suite on production (old code) as "before". There is **no
  `shellFullSuite` request field**; the 2025 run sent an explicit `tests[]` of 3,190 shell paths
  (validation: paths under `shell/`, `shell_heavy/`, `shell_perf/` ending `.sh`). gha-ci excludes
  `_25_unstable` for shell. Coordinate with the user on who runs it, so both sessions don't run it.
- Session 1 sent two `bench/cases/adhoc_shell.sh` requests (fixed-runs 2, official d0cfb4d debug) to
  production at ~17:40 for a same-day old-vs-new comparison; find them as the newest
  `custom_script_test` reports from that time in `:8091/api/reports`.

---

## 10. Things learned the hard way (pitfalls)

- `chown -R` through an overlay copies files up (metacopy off) — that was the single largest per-run cost.
- Four CUBRID bodies inside *one* container serialise on a shared `cub_master`; concurrency probes need separate containers.
- `cubrid server start` costs ~3 s regardless of storage; `server stop` ~1 s — irreducible from outside.
- The tester advertises 24,000 millicores (overcommit 1.5) on 16 cores.
- Prod tester `/health` lists cached images; image cache cap = `build_cache_size` (10).
- Python one-off edit scripts: open files with `encoding='utf-8'` (a latin-1 default truncated a file once).
- Session 1's permission system blocked `rm -rf` inside `sh -c` scripts; yours may too.
- Production `/status` returns `not_found` once a request has finished (its record ages out); use the reports API for results.
- Submit to production either at `:8089/build` or through the report server's `:8091/api/builder/build`
  (the dashboard's path).

---

## 11. Suggestions for a reviewer of session 1

Places where session 1 is weakest or made calls you may disagree with:
- Projected numbers (12x overall, ~100x ad-hoc SQL) are from measured components, not end-to-end runs yet.
- The "after" design keeps Docker per run; an alternative is long-lived per-build worker containers
  with `docker exec` (or no Docker at all for the run, using namespaces/overlay directly), which
  would remove the ~3 s start entirely.
- SQL: session 1 proposes snapshotting the provisioned environment per build; an alternative is
  baking `make_locale` + `createdb` + JSP loading into the per-commit image at image-build time.
- Suites: session 1 proposes many small work units; the per-unit environment setup (~65 s per SQL
  shard today) then dominates unless workers are long-lived and reused across units.
- Concurrency in the builder was done with coarse static locks; a redesign as an explicit pipeline
  (resolve → build → test → report) may be cleaner.
