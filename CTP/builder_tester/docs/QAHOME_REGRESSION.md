# QAHome's daily shell regression through builder-tester

QAHome's daily categories `shell` (release build) and `shell_debug` (debug build) run in Docker on
builder-tester's testers instead of the regression VMs. In QAHome nothing changes: same rows, same
import, same case pages, same crash links, same re-run button, same cancel.

This document is the design. How to deploy and operate it is in `QAHOME_REGRESSION_RUNBOOK.md`.

## 1. Priorities

1. **No failure caused by the system.** A case fails in QAHome only because of the product or the
   test case.
2. **Nothing goes missing.** Every planned case has a result or is named as "not tested", and no
   crash is lost.
3. **Speed.**

When two of them conflict, the lower number wins.

## 2. Overview

```
producer ──message──▶ QUEUE_CUBRID_QA_SHELL_LINUX
                              │
controller (one account)      ▼
  start_consumer.sh ── init.sh (testcase commit) ── run_shell_docker.sh
                                                        │
                                              the runner (Java, package builder.qahome)
                                              │  plan, submit, follow, decide, record, import
                   ┌──────────────────────────┼───────────────────────┐
                   ▼                          ▼                       ▼
             Builder :8089              QAHome's database      import URL (once)
             plan / build / results     shell_main, shell_items,
                   │                    shell_retry_log, shell_last_pass
                   ▼
             testers :8090  ── one container per case
             evidence of host health, crash archives in ~/ERROR_BACKUP
```

| Part | Job | Code |
|---|---|---|
| CTP on the controller | Takes the message, writes `STATUS.TXT` and `msg_sended`, decides the testcase commits, polls re-runs. As today. | CTP `develop` plus two small changes (section 11) |
| Runner | Owns the run: what is planned, what is finished, what each result means, what QAHome gets. The only part that knows QAHome. | `qahome/*.java`, `common/ext/run_shell_docker.sh` |
| Builder | Runs a list of cases on testers and keeps a journal of results. | `BuilderTask`, `Builder`, `regression/*.java` |
| Tester | Runs one case as CTP would, says what it saw of its own health, keeps crash archives. | `EnvScriptFactory`, `OptimizedDockerExecutor`, `regression/*.java` |

The Builder and testers get no QAHome knowledge, and the runner needs no Docker. A request without the
new `regression` object behaves exactly as before.

## 3. One run, step by step

1. **Message.** `start_consumer.sh` takes it and calls `run_shell_docker.sh`. `init.sh` has exported the
   message's keys and the testcase commits (`TC_PIN_*`). The script checks the category (`shell` or
   `shell_debug`) and starts the runner.
2. **State.** The runner keeps one directory per message, `result/shell_docker/<message id>/`. A lock
   lets one runner work at a time.
3. **Earlier runs.** In a normal start, unfinished Builder requests of earlier runs are cancelled
   first (QAHome's cancel kills the runner with SIGKILL, so it cannot clean up after itself).
4. **Checks.** Builder reachable, each named tester healthy (Docker, free disk, disk speed, core
   setting), package present, testcase commit known. A tester that fails is left out and named; with
   none left the runner waits and asks again. Nothing is written to QAHome yet.
5. **Plan.** The Builder lists the cases at exactly the run's testcase commit, by CTP's rules
   (section 9). The plan is saved.
6. **`shell_main`** gets its row and totals, and the skipped cases get theirs.
7. **Suite.** The runner submits the cases that still need a result as one request and follows the
   journal. Every result is judged (section 4) and recorded at once, so QAHome shows progress live.
8. **Again, until nothing is open.** Cases that a system fault hit are submitted again, on another
   tester when there is one.
9. **Alone.** When the suite is through, failed cases run once more, one or two at a time per tester.
10. **Accounting.** Planned = passed + failed + not tested, counted in the database, not in memory.
11. **Import.** The import URL is called once.
12. The runner returns, and only now: `start_consumer.sh` marks the message `FINISHED` when it does.

### The runner as built

| Part | What it is |
|---|---|
| `common/ext/run_shell_docker.sh` | Called like `run_shell.sh` (`YES` in continue mode; both modes do the same). Starts `qahome_runner.jar` with `conf/shell_docker.conf`, logs to `result/shell_docker/current_runtime_logs/runtime.log`, mails the report to `owner_email` through CTP's `run_mail_send` when the run did not end clean |
| `qahome/build_runner.sh` | Builds `qahome_runner.jar`: package `builder.qahome` and org.json, nothing else. The controller's CTP (`develop`) has no `builder_tester` |
| `qahome/conf/shell_docker.conf` | The settings: Builder, testers, CTP's `feedback_db_*` and import URL, the case set, the rules of section 4, what each request says |
| `QahomeRunner` | The run. `RunnerConfig` (configuration and message), `BuilderClient` (the Builder's calls), `Judge`, `RunState`, `RunLedger` (section 4 and the ledger), `QahomeWriter`, `WriteQueue` (section 7) |

The run's directory holds `run.jsonl` (the ledger), `lock` and `report.txt`. Every fact goes to the ledger
before the runner acts on it, so a runner killed at any moment and started again for the same message goes
on with the same `shell_main` and the same Builder requests. The rules it adds:

- **One request per phase at a time.** Cases that a fault reopened wait until the suite request ends;
  the alone request starts when no case is left in the suite.
- **Progress** is a result, an accepted request, or the Builder holding a request (running or queued).
  Without any for `infra_wait_minutes` the open cases are "not tested" (section 5). A case that a request
  ends without a result (not placed, refused, cut short) counts no try, but after `3 x infra_max_tries`
  such requests it is "not tested" too.
- **Budget.** When the alone time is up, the alone request is cancelled; its cases are recorded from their
  first run (`shell_retry_log` keeps that run as well, D16).
- **Exit status** of the script: 0 imported, 1 not started (nothing in QAHome), 2 nothing tested (no
  import), 3 stopped with work left (database away, another runner; run again), 4 import not through.
- A crash between the Builder taking a request and the ledger noting it leaves that request without a
  follower: the lease ends it after `lease_minutes` (D18).

## 4. What a result means

The tester never says "failed because of the system" by guessing from text. It reports facts, and the
runner applies one table.

| What came back | Meaning | What happens |
|---|---|---|
| `.result` without `NOK` and not blank | Passed | `OK` row |
| `NOK` or blank result, no core, healthy host | Failed once | `shell_retry_log` row, then alone |
| The same when run alone | Failed | `NOK` row, `retry_count` 1 |
| Passed when run alone | Passed | `OK` row, `retry_count` 1 |
| Case timeout | Failed once, `is_timeout=Y` | As a failure: once more alone |
| Core file or fatal error, healthy host | Crash | `NOK` row, `has_core=Y`. Never run again |
| Anything while the host was not healthy | System fault | Run again; a crash archive is kept and named in the report |
| No result: container killed, `docker run` failed, tester or Builder gone, image or checkout failed | System fault | Run again |
| System fault again and again (`infra_max_tries`, default 4, on at least two testers when there are two) | Not tested | No row; the run says so (section 5) |

**Pass or fail is CTP's rule**, applied to the text of the case's `.result`: any line with `NOK` fails,
and so does a blank result.

**Host health** is measured on the tester while the case runs, every 2 s:

- free space of the filesystems the case writes to fell below 1 GB;
- the kernel killed a process for memory (`oom_kill` in `/proc/vmstat` or the container's cgroup);
- the container hit its process limit.

**A crash on an unhealthy host** is run again, although cases with cores are otherwise never re-run: a
full disk makes the server abort, and that is not a product failure. The archive is kept and the run's
report names it.

**Many failures.** Alone re-runs have a time budget (`alone_budget_minutes`, default 240). A broken
build fails hundreds of cases; what is left when the budget ends is recorded from its first run, as CTP
does today without a retry, and the report says how many.

## 5. Cases that could not be tested

They are never recorded as failures. QAHome shows such a run as incomplete, by its own rules:

- The case has **no row**, and `executed_scenario` still counts it. So `test_rate` stays below 100: the
  Function tab shows for example `99.97%`, and the mail report shows it in red.
- `shell_main.comment` names the cases and why. The runner's report and a mail to the test's owner say
  the same.

A row with an empty verdict was the alternative. QAHome would list it as `[SKIP]`, but its
regression-window search takes every row that is not `OK` for a failure, and would then name this build
as the first bad one.

Before giving up the runner waits for testers to come back (`infra_wait_minutes`, default 120). After
the import a run cannot be completed any more: QAHome refuses a second import.

If nothing could be tested at all, there is no import. QAHome then shows `START FAILED` or
`NO RESULT (ENDED)`, as for a VM run that could not start.

## 6. Builder and tester additions

A request carries an object `regression`:

```json
{
  "officialBuilds": ["11.5.0.3390-d0cfb4d"], "buildType": "debug", "testType": "shell",
  "tcSource": "commit", "tcCommit": "<40 hex>", "shellTcBranch": "develop",
  "tests": ["shell/_06_issues/_10_1h/bug_bts_4633/cases/bug_bts_4633.sh"],
  "workerIps": ["192.168.2.154:8090"],
  "regression": {
    "run": "261223-193000-012-000001",
    "packageUrl": "http://.../CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64-debug.tar.gz",
    "maxPerTester": 12,
    "caseTimeoutMinutes": 90,
    "scratch": "disk",
    "leaseMinutes": 30,
    "crashFullArchives": 3,
    "caseEnv": {"TEST_BIG_SPACE": "/home/qa/big_space"}
  }
}
```

Exactly one official build; no `callbackUrl` (the runner reads the journal); every case runs once
(the Builder sets `fixed-runs`, one run, and does not run failed cases again by itself).

### Builder

| Addition | What it does |
|---|---|
| `POST /shell-plan` | Lists the cases of a testcase commit: `run`, `skippedByMacro`, `skippedByList` (section 9) |
| `GET /results?taskId=&after=&waitMs=` | The journal's entries after number `after` (a page of at most a few MB, `more` when there is more), waiting up to `waitMs` for one. `state`: `queued`, `running`, or how it ended: `done`, `error`, `cancelled`, `interrupted`. Its **last entry is the end** (`{"end": state, "message": ...}`), not a result. While the Builder holds the request, `testers` counts results, faults and rest per tester; afterwards the runner counts from the entries' `node`. An unknown request: `not_found` |
| `GET /testers?ips=a,b` | Each tester's `/health`, or `error` for one that does not answer |
| Journal | `log/regression/<request>.jsonl`, one line per finished case (`test`, `node`, `at`, the tester's whole `result`), written to disk before the result counts anywhere. Its own directory: a tester on the Builder's host deletes the request's log directory at a cancel. Compressed after 3 days, deleted after 14. It survives a Builder restart |
| `maxPerTester` | At most this many cases of the request at once on one tester |
| Lease | A request whose results nobody asked for in `leaseMinutes` is cancelled at its testers (checked every 5 s); its journal stays |
| Rest | A tester with three system faults in a row gets no new case of the request for 5 minutes, then one to try. A broken tester otherwise swallows the suite in minutes |
| After a Builder restart | Requests that ran end `interrupted`; their cases are stopped at the testers first, so nothing runs twice |
| Cases without a result | A case the scheduler could not place, or that a tester refused (`rejected`), has no entry: the runner submits it again |

### Tester

A case with `regression` set runs in `RegressionExecutor`, never in another executor: whatever fails
on the tester's side (image, checkout, `docker run`, a container that dies or hangs) is a **system
fault** in the answer, and the runner sends the case elsewhere.

- **Container.** The optimized executor's image, checkout, set-up script and process and I/O limits,
  plus `--ulimit core` (`regression_core_limit_mb`, 10 GB) and a label naming the tester instance; a
  tester that starts removes the containers with its own label left behind (instances share Docker).
  **No CPU or memory limit from predictions** (D14): CTP gives a case none, and a 512 MB limit had the
  kernel kill `cub_server` in two of three real cases. `regression_memory_limit_mb` sets one explicitly.
  `scratch: disk` keeps the case's scratch layer in the work directory.
- **The case as CTP runs it** (`RegressionScript`, after CTP's `Test.runTestCase_linux`): `caseEnv`,
  `ulimit -c`, `JAVA_HOME_64BITS`, `TEST_BIG_SPACE` emptied, `.result` emptied, then `sh <case>.sh 2>&1`
  in the foreground between a start and an end marker with a random token, so the console text is
  exactly what CTP would have read and nothing a case prints can fake a marker.
- **CTP's after-case check** (`do_check_more_errors`) runs after the case, from the home directory, with
  `TEST_SSH_HOST`, `TEST_SSH_PORT`, `USER` and `hostname -i` naming the tester's account
  (`regression_ssh_host`, `regression_ssh_port`, `regression_ssh_user`), so its links point to the tester
  host. (Its archive: section 8.)
- **Timeout** (`caseTimeoutMinutes`, from the start marker): the tester ends the case's processes inside
  the container the way CTP does (the case's own process tree, `cubrid service stop`, CUBRID's processes
  by name, shared memory), and the script goes on with the after-case check. The container is removed by
  force only when that does not end within `regression_finish_minutes` (10).
- **Health** while the case runs, every 2 s: free space of the work directory, the scratch directory and
  Docker's root (under `regression_disk_free_min_mb`, 1 GB, is a fault); processes the kernel killed for
  memory on the host (`/proc/vmstat`) or in the container (its cgroup); hits of the container's process
  limit. Any of them makes the answer a fault, whatever the verdict.
- **Console** read with bounded memory: the first and last 2 MB are kept, the bytes in between counted.

The answer, in the field `regression` of the tester's result:

| Field | Meaning |
|---|---|
| `caseRan` | The case ran to its end and the after-case check after it |
| `result` | The case's `.result` after the check (CTP's verdict text) |
| `console`, `consoleBytes`, `consoleBytesLeftOut` | The case's console, as CTP reads it |
| `timedOut`, `elapseMs`, `exitCode` | The timeout; the case's own duration, start marker to end marker |
| `health` | `diskFreeMinMb`, `diskFreeMinPath`, `oomKills`, `pidsLimitHits` |
| `address`, `tester` | The account QAHome's links name (`host`, `port`, `user`); the tester instance |
| `fault` | Empty, or why the result says nothing about the product |
| `finalCheck`, `afterText`, `container` | For the report when something went wrong |

`/health` of a tester has an object `regression`: the account, whether `kernel.core_pattern` leaves core
files where CTP's check finds them (`cores.ok`, `cores.problem`), and the free space of its work directory.

Checks: `qahome/tests/check_tester.sh` runs cases through the real executor in real containers (stand-ins
for a fatal error and a hang past its timeout, or real cases); `qahome/tests/check_builder.sh` runs a real
Builder against fake testers over HTTP.

## 7. The QAHome writer

`FeedbackDB` cannot be used as it is: it swallows database errors, counts in memory and cannot tell
whether a row is already there. The writer (`QahomeWriter`) writes the same rows, and:

- **One transaction per case**: the item, the counters of `shell_main`, `shell_last_pass` and
  `shell_last_pass_snapshot` appear together or not at all.
- **Counters come from the rows**, so they cannot drift.
- **Every write can be repeated.** Before a case is written the writer knows which cases of the run
  have a row. After a lost connection it asks the database whether the commit got through.
- **A database outage stops nothing.** Results wait in the runner's state and are written when the
  database is back.
- **The import is called once.** Before a call, and after one without a clear answer, the runner looks
  for the run in `verify_main`.

How equality with CTP is checked:

1. CTP's own `FeedbackDB` and the writer get the same results on a local database, and every column of
   every table is compared.
2. Finished CTP runs are replayed from their real rows and compared field by field.

## 8. Core files

**Getting them.** `kernel.core_pattern=core` and `kernel.core_uses_pid=1` on every tester (root,
host-wide), and `--ulimit core=<10 GB>` on `docker run`. A tester whose setting hides cores reports it in
`/health`, and the runner writes that into its report: such a run finds crashes only through
`FATAL ERROR` lines.

**CTP's check, unchanged.** `do_check_more_errors` runs in the container after every case. Only its
surroundings differ:

- `HOME`, `USER`, `hostname -i` and `TEST_SSH_PORT` name the tester's account, so the text and the link
  point to the tester host. QAHome's analysis logs in there.
- `~/ERROR_BACKUP` in the container is a directory of the run's own on the host. The tester moves a
  finished archive to the account's real `~/ERROR_BACKUP` under CTP's name.

**Many crashes.** Before CTP copies anything, the check claims a place for the crash's SUMMARY in a
directory that all containers of the run on that tester share (`mkdir` is atomic). The first
`crash_full_archives` (default 3) crashes with a SUMMARY are kept in full. Later ones keep their stacks
only, and their link gets the first archive's name *and* its core name, because
`analyze_failure.sh` looks the core up by name.

**Analysis on the tester host** uses CTP's `analyze_failure.sh`. It needs no gdb there: the full stacks
were written in the container with the image's own libraries and are in the archive.

**Retention.** Archives older than `crash_keep_days` (15, as CTP's old cleanup) go. When free disk falls
below `crash_disk_free_min_gb`, the oldest go first, but never one of a run that is still going.

## 9. The case set

The plan uses CTP's rules (`Dispatch`), at the testcase commit of the run:

1. Every `<name>/cases/<name>.sh` under `shell/`.
2. Minus cases with a line that starts with `LINUX_NOT_SUPPORTED` (`skipped_macro`).
3. Minus paths in `shell/config/daily_regression_test_excluded_list_linux.conf` (`skipped_temp`).
4. Minus `shell/_25_unstable/`, treated as one more entry of that list.

At testcases e027a9fb (11 December 2026): 3,953 cases, 21 skipped by macro, 9 by the list. The VM run
tests 3,923. Without `_25_unstable` (88 cases) the Docker run tests 3,835. Nothing joins.

## 10. Who notices what

| Event | Noticed by | What happens |
|---|---|---|
| Container killed, `docker run` fails | Tester: no result | System fault, run again |
| Tester process restarts | Builder: connection lost | The cases in flight are system faults. The restarted tester removes the containers it left behind |
| Tester host dies | Builder: no answer | Its cases are system faults, new ones go to the other testers |
| Tester broken but answering | Builder: three faults in a row | Quarantine |
| Builder restarts | Runner: request `interrupted` | The journal is read to its end and the rest submitted again |
| Runner or controller restarts | `start_consumer.sh`: continue mode | The runner reads its state and the database, and goes on with the same request if the lease still holds |
| QAHome's cancel | Builder: lease ends; or the next run | The request is cancelled |
| Database down | Runner | Results wait; the run goes on |
| Disk of a tester fills up | Tester: health facts, free-disk floor | No new cases there; cases hit by it are system faults |
| Disk of a tester gets slow | Tester: disk probe | No new cases while it is slow; running ones go on |
| Accounting does not add up | Runner | Report, `shell_main.comment`, mail |

## 11. Re-runs from QAHome's failure page

QAHome sends them to `RERUN_<queue>`; `start_consumer.sh` polls it and calls `run_rerun.sh`, which knows
one runner per family. Two small changes in CTP make them work for this queue:

- `start_consumer.sh`, `isRerunQueue`: `run_shell_docker` is an exec name with re-runs.
- `run_rerun.sh`: exec `run_shell_docker` uses `common/ext/rerun/rerun_shell_docker.sh`.

That script gives the cases to the same runner in `rerun` mode: one Builder request at the commit QAHome
names, a verdict and a log per case, no database rows and no import. A system fault is run again; if it
stays, QAHome gets `ERROR` with the reason, never `FAIL`.

## 12. Tests

| Level | What | Needs |
|---|---|---|
| Unit tests (`*Test.java`) | Rules of sections 4, 5, 8 and 9, result text, writer against a fake connection, journal, lease, quarantine | Nothing |
| Writer against CTP (`qahome/tests`) | Section 7 | A local CUBRID and, for the replay, real rows (not in this repository) |
| Builder over HTTP (`check_builder.sh`) | Section 6: plan, journal, maxPerTester, rest, lease, restart | Nothing |
| Tester in containers (`check_tester.sh`) | Section 6: real cases through the tester's executor, stand-ins for faults | Docker, an image |
| Runner (`QahomeRunnerTest`, `check_runner.sh`) | Sections 3 to 5: a crash before every ledger event; the script, a real Builder, fake testers, SIGKILL and continue mode, QAHome's import and failure page | `check_runner.sh`: a local CUBRID and QAHome |
| End to end | A message in a local broker to imported results in a local QAHome, through `start_consumer.sh` | Docker, broker, QAHome |
| Faults | Every line of section 10 | The same, two testers |
