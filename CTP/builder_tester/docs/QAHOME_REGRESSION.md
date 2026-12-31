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
3. **Earlier runs.** Open Builder requests of earlier runs are cancelled first (QAHome's cancel kills the
   runner with SIGKILL, so it cannot clean up after itself). Directories older than `state_keep_days` go.
4. **Checks.** Builder reachable, each named tester healthy (Docker, free disk, core setting), package
   present (messages name the `.sh` installer; the runner takes the `.tar.gz` beside it), testcase commit
   known. A tester that cannot take cases is left out and named. The start waits
   `tester_wait_minutes` (10) for such testers while others are there, and `infra_wait_minutes` when none
   is. Nothing is written to QAHome yet.
5. **Plan.** The Builder lists the cases at exactly the run's testcase commit, by CTP's rules
   (section 9). The plan is saved.
6. **`shell_main`** gets its row and totals, and the skipped cases get theirs.
7. **Suite.** The runner submits the cases that still need a result as one request and follows the
   journal. Every result is judged (section 4) and recorded at once, so QAHome shows progress live.
8. **Again, until nothing is open.** Cases that a system fault hit are submitted again, only to testers
   where they have not met one yet while there are such testers. While the disks of all those are slow, a tester
   with a quick one can have a case again whose only fault there was the disk's.
9. **Alone.** When the suite is through, or on testers that have nothing left of it (section "The runner as
   built"), failed cases run again, up to `testcase_retry_num` (2) times until they pass, `alone_max_per_tester`
   (1) at a time per tester, and at most `alone_tester_max_tests` (4) tests of anybody
   run on that tester meanwhile. The plan keeps this rule, so a setting changed between two starts of a run does not
   change its rows.
10. **Accounting.** Planned = passed + failed + not tested, counted in the database, not in memory. When rows
    are missing, the run stops and its next start writes them; an import now would be for good. Only when two
    starts did not help it is imported with the gap, and says so (section 10).
11. **Import.** One import, by calling the import URL until `verify_main` has the run (section 7).
12. The runner returns, and only now: `start_consumer.sh` marks the message `FINISHED` when it does.

### The runner as built

| Part | What it is |
|---|---|
| `common/ext/run_shell_docker.sh` | Called like `run_shell.sh` (`YES` in continue mode; both modes do the same). After a stop it finds its message also when the consumer has other queues before this one, and writes `STATUS.TXT` again, which QAHome's Test Machines page and cancel read: CTP empties the one and removes the other at each queue's turn. Starts `qahome_runner.jar` with `conf/shell_docker.conf`, starts it again when it stopped with work left, keeps the run's log (`runner.log`; the newest run's is also `result/shell_docker/current_runtime_logs/runtime.log`), mails the report to `owner_email` through CTP's `run_mail_send` when the run needs a look or could not start |
| `qahome/build_runner.sh` | Builds `qahome_runner.jar`: package `builder.qahome` and org.json, nothing else. The controller's CTP (`develop`) has no `builder_tester` |
| `qahome/conf/shell_docker.conf` | The settings: Builder, testers, CTP's `feedback_db_*` and import URL, the case set, the rules of section 4, what each request says |
| `BuilderRun` | What a daily run and a re-run (section 11) share: following requests, submissions, the ledger, giving up. `RunnerConfig` (configuration and message), `BuilderClient` (the Builder's calls), `Judge`, `RunState`, `RunLedger` (section 4 and the ledger), `Patience` (when to give up) |
| `QahomeRunner` | The daily run. `CrashReport` (section 8), `QahomeWriter`, `WriteQueue` (section 7) |
| `QahomeRerun` | A re-run (section 11): verdicts and files instead of rows |

A run's directory (`result/shell_docker/<message id>`) holds `run.jsonl` (the ledger), `lock`, `report.txt`,
`runner.log`, `message.env` (what `--resume` needs) and `no_open_requests` (a mark: nothing of the run is left at
the Builder). Every fact goes to the ledger
before the runner acts on it, so a runner killed at any moment and started again for the same message goes
on with the same `shell_main` and the same Builder requests. The rules it adds:

- **One Builder request at a time**, but for free testers (next rule). It carries all open cases of a phase. Cases
  that a fault reopened make requests of their own, one per group of testers that are left for them. A case
  that met a fault on every usable tester goes to all of them again. While the disks of all testers that can take
  its cases are slow, such a request waits like the failed cases (section 6): on a bad disk they would use up their
  tries within minutes. Cases that two requests brought nothing for let the others go first.
- **Free testers.** The Builder sends a case of a request to a tester once. So when none of a request's cases waits
  there any more (`waiting` 0 in `/results`), a tester without one (`running` 0) gets none from it either: it is free
  for good. Free testers get further requests at once, beside the open ones: first the cases of the suite that came
  back with a system fault from another tester, as many as start there at once (`concurrency.max` in the tester's
  `/health`), then failed cases, one per tester while the suite has open cases, afterwards the free testers' part of
  all. A request beside others names free testers only, also when it is sent again because its answer got lost; so a
  failed case is alone there. Every open request has to say so: before its first answer, while it waits in the
  Builder's queue, or from an older Builder that does not know `waiting`, no tester is free, and all goes one after
  the other. So it is with one tester, always. A tester that gave no answer to a case is not free either, for it may
  have the case still. Nor is one whose disk is too slow for a run alone; the runner does not wait for a quiet one
  while the suite goes on. What failed cases take or lose beside the suite's request counts neither for
  `alone_budget_minutes` nor for the patience. The run may have as many requests at the Builder as testers, and one
  more. The Builder runs `max_concurrent_requests` of the regression's at once, and what is over that waits in its
  queue.
- **Back into the queue.** Where the Builder has one queue for its testers (`oneQueue` in `/testers`, `regression_scheduling=fleet`), the
  cases that a system fault sent back go there at once, in a request beside the suite's (at most two such at a time), without the tester
  that had the fault, those with a slow disk and those where a failed case runs alone. They get their place among the cases that still wait,
  the long ones first. Once for each case, and not after a timeout: the load that brought the fault is still there, and the other tries are for
  the time after the suite, when a slow disk is waited for. A request that brought nothing is followed by the next one after a minute at the
  earliest. Without that queue they would wait at one tester while others are free, so they wait for a free tester or the suite's end. A run has
  up to five requests at the Builder then, so `max_concurrent_requests` should be five for each run at a time.
- **A tester that spoils cases** (section "Rest" of the Builder) gets no further request as long as the Builder says so, or, when the suite is
  through, to the run's end: a failed case that ran on it three times would be recorded as a failure. When the Builder was restarted, what it said
  is forgotten. The last usable tester is never left out. The
  report names it with the numbers.
- **The suite first.** On testers that are not free, failed cases run alone when no case of the suite is left.
  One exception: a failed case that took `alone_early_minutes` (2) or longer runs again while the suite does, one such case
  at a time (two from eight usable testers on, each on a tester of its own), on the tester that is the first to drain to
  `alone_tester_max_tests`, and rather not where it failed. Else the run waits
  for the longest one at its end (15 to 17 of 74 to 82 minutes in two runs of 25 December). Only a case with another run left goes
  early: the run that can make it a failure waits for the suite's end, when nothing else loads a storage that the testers share.
  Not with one tester, and not on a slow disk.
  Only when its rest cannot run (request after request brought nothing, until the pause between them is
  5 minutes), a few failed cases at a time go in between. When half of their patience is gone, they all go first: the suite's last case may take the
  only tester away for an hour at every try, and they would be given up although a tester was there in between.
  While all disks are slow, as after an outage, they go first only when three quarters are gone.
- **One CTP.** The plan names the CTP commit, and every request of the run asks for it: a merge into CTP's
  `develop` during the night changes nothing half-way.
- **The longest first.** Before its first request the runner reads how long each case took in the last two complete runs of
  the category (`CaseTimes`; those of the same version first, the longer time counts) and sends that with the request
  (`caseMs`, section 6). New testers know nothing: without it the first run on six VMs started its longest cases after 34
  minutes of 49. Three small reads by key; when they fail, the run goes on in the Builder's own order.
- **A submission runs once.** The ledger has it, with a key (`s1`, `s2`, ...), before the Builder gets it.
  Until the Builder's answer is known the runner sends it again under the same key, also after a restart.
  The Builder starts a key once and answers with the first request's id.
- **Patience** (`infra_wait_minutes`, 120). Time counts as lost while the Builder does nothing for the run.
  The time of a running request counts when a case comes back with a system fault (at most a quarter of the
  limit), or when the request ends (at most half of it), before any case got its result. The suite and the failed
  cases have a count each: what a request loses is lost for its own phase, so the suite's last cases can fill disks
  for hours, and the failed ones still run alone afterwards. A result sets both counts to zero. At the limit the
  open cases of that phase are given up (section 5). Waiting in the Builder's queue has a limit of its own, 12 times
  as long (24 hours): a queue that hangs must not block the controller for ever. Until then only the log and QAHome's
  page show that nothing goes on.
- **A refused submission** makes the runner look at the testers at once: the Builder refuses a request when one
  of its testers does not answer, and without that one the others can go on.
- **The package.** The message comes after the upload, so a store that says for 10 minutes that it does not have the
  package (HTTP 4xx) is believed; one that is away is asked for `infra_wait_minutes`.
- **Code coverage.** Those messages (`BUILD_TYPE=coverage`) come through the same queue. They are refused with a
  mail: as a normal run they would hide the day's results, and coverage needs CTP's own runner on a VM.
- **Pauses.** After a request that brought nothing the next one of that phase waits 5 s, then 10 s, and so
  on up to 5 minutes. A request that is silent for the longest limit of a case
  (twice `case_timeout_minutes`) + 360 minutes is cancelled.
- **A case no request places** is given up after `3 x infra_max_tries` requests that ended `done` without
  a result for it. Requests that were cut short do not count.
- **Budget.** `alone_budget_minutes` counts the time that alone requests run, also over restarts. It stands still when the
  disks of all testers of the request are too slow for a run alone, but only for 30 minutes in all, as long as a tester holds
  such a case back (section 6): on a disk that is slow all night the cases do run, and hundreds of failures must have an end. When it is up,
  the alone request is cancelled, again and again until the Builder answers; its cases are recorded from their last run (`shell_retry_log` keeps that run
  as well, D16).
- **An answer nobody can read** is no answer: the runner asks again. An entry of the journal that makes no sense
  is a system fault of its case.
- **Memory.** The ledger is read line by line, and a row's texts are read back from it when they are
  written, so neither the number of cases nor a database outage fills the memory.
- **Restarts.** On exit 3 or 5, or when the runner is killed, the script starts it again: `runner_restarts`
  (10) times, after 1 to 10 minutes. `run_shell_docker.sh --resume <message id>` goes on by hand after that.
- **Exit status** of the script: 0 imported, 1 not started (nothing in QAHome: the message, the package or the
  configuration is wrong), 2 nothing or too little tested (no import), 3 stopped with work left (no tester,
  package store or database away, rows missing, disk full, another runner), 4 import not through, 5 the runner
  itself failed.
- **Mail** goes out after the first restart, when a run cannot start, and at the end when the run was not
  imported, was started again, or its report has not tested cases, cases not run alone, crashes without an
  archive or on an unhealthy tester, testers left out or with hidden cores, or an accounting problem. The
  report's line `Why:` says why a run ended without an import. A mail takes at most 80 KB of the report.

Two limits. A tester that was away when a request was sent takes part from the next request on. And a
request that somebody cancels on the Builder's page is sent again: a run is cancelled in QAHome.

## 4. What a result means

The tester never says "failed because of the system" by guessing from text. It reports facts, and the
runner applies one table.

| What came back | Meaning | What happens |
|---|---|---|
| `.result` without `NOK` and not blank | Passed | `OK` row |
| `NOK` or blank result, no core, healthy host | Failed once | `shell_retry_log` row, then alone |
| The same when run alone | Failed twice | A second `shell_retry_log` row, then alone once more |
| The same in the third run | Failed | `NOK` row, `retry_count` 2 |
| Passed when run alone | Passed | `OK` row, `retry_count` 1 or 2 |
| Case timeout, in the suite or alone | Failed, `is_timeout=Y` | `NOK` row at once, as with CTP. With `alone_timeouts=yes` a timeout in the suite runs once more alone |
| Case timeout while the disk hung, or was slow in half of the time | System fault, but only the first of a case | Run again. The second timeout of a case is its result, whatever the disk did |
| Core file or fatal error, healthy host | Crash | `NOK` row, `has_core=Y`. Never run again |
| Anything while the host was not healthy | System fault | Run again; a crash archive is kept and named in the report |
| No result: container killed, `docker run` failed, tester or Builder gone, image or checkout failed | System fault | Run again, on a tester where the case met no fault yet |
| System fault again and again (`infra_max_tries`, default 4, on at least two testers when there are two) | Not tested | No row; the run says so (section 5). If it happens to a run alone: the row of the failed run before |

**Pass or fail is CTP's rule**, applied to the text of the case's `.result`: any line with `NOK` fails,
and so does a blank result. Nothing else does, a line like `x-1 : FAIL` neither. A result with neither `OK` nor `NOK`
passes, although nothing was tested; the report names these cases.

**How often a failure runs again is CTP's rule too** (`Dispatch.complete`), with the value of the daily runs on the VMs, 2:
of their 187 runs from September to December 2026, 436 cases passed only in the third run. A crash or a timeout on a healthy
host never runs again. The time limit of a case is the VMs' as well, 60 minutes, except for a case that took more
than 20 minutes in QAHome's last two runs: it may take three times as long, at most 120 minutes (`case_timeout_factor`). On the VMs it had the machine to itself.

**Host health** is measured on the tester while the case runs, every half second:

- free space of the filesystems the case writes to fell below 1 GB;
- the kernel killed a process for memory (`oom_kill` in `/proc/vmstat` or the container's cgroup);
- the container hit its process limit;
- the disk hung: a synced 4 KB write waited `regression_disk_stall_ms` (60 s) or longer. This one excuses only a
  failure or timeout without a crash; a pass stays a pass. For a case that failed while it ran alone,
  `regression_disk_alone_stall_ms` (10 s) is enough: that failure would be final;
- the disk was slow in half of the time or more (`regression_disk_alone_slow_ms`, 0.5 s, section 6), and the case timed out.
  Many waits of some seconds take the hour as well as a long one. But a case that really hangs would cost an hour at
  every try, so the disk excuses only the first timeout of a case.

**A crash on an unhealthy host** is run again, although cases with cores are otherwise never re-run: a
full disk makes the server abort, and that is not a product failure. The archive is kept and the run's
report names it. A crash while the disk hung is final like any other. But a debug server gives up on waits of its own
(a minute for a thread that has to end, five minutes for a page), so the report says beside such a case for how long the
disk stood still.

**Many failures.** Alone re-runs have a time budget (`alone_budget_minutes`, default 240). A broken
build fails hundreds of cases; what is left when the budget ends is recorded from its last run, as CTP
does without a retry, and the report says how many.

**Failed first, passed alone.** Such a case counts as passed in QAHome, as with CTP. A race in the server and a busy disk look the same there, so
the report names each one with its history from `first_failures.jsonl` in `state_dir` (one line per imported run): in how many of the last 5 runs
of the same build type it happened and in how many of the 20 before. `MORE OFTEN THAN BEFORE` stands beside a case with at least 3 of the last 5 and
three times its earlier rate: that one needs a look, though its row says OK.

## 5. Cases that could not be tested

They are never recorded as failures. QAHome shows such a run as incomplete, by its own rules:

- The case has **no row**, and `executed_scenario` still counts it. So `test_rate` stays below 100: the
  Function tab shows for example `99.97%`, and the mail report shows it in red.
- `shell_main.comment` names the cases and why. The runner's report and a mail to the test's owner say
  the same.

A row with an empty verdict was the alternative. QAHome would list it as `[SKIP]`, but its
regression-window search takes every row that is not `OK` for a failure, and would then name this build
as the first bad one.

Before giving up the runner waits for testers to come back (`infra_wait_minutes`, default 120; section 3, Patience).
When it gives up, cases that never ran on a healthy tester are "not tested". A case that already failed in the
suite is never one of them: when it cannot run alone, for whatever reason, it is recorded from that first
run, and the comment says how many there are and why. After the import a run cannot be completed any more: QAHome refuses a second import.

If nothing could be tested, or less than `import_min_percent` (50) of the cases, there is no import. QAHome then
shows `START FAILED` or `NO RESULT (ENDED)`, as for a VM run that could not start. The import would make this
run the build's newest and hide an earlier one, and a list of a few failures out of a few cases says little. The
rows are there: the report has the URL to import the run all the same.

## 6. Builder and tester additions

A request carries an object `regression`:

```json
{
  "officialBuilds": ["11.5.0.3390-d0cfb4d"], "buildType": "debug", "testType": "shell",
  "tcSource": "commit", "tcCommit": "<40 hex>", "shellTcBranch": "develop",
  "tests": ["shell/_06_issues/_10_1h/bug_bts_4633/cases/bug_bts_4633.sh"],
  "workerIps": ["192.168.2.154:8090"],
  "regression": {
    "run": "261223-193000-012-000001", "key": "s1",
    "packageUrl": "http://.../CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64-debug.tar.gz",
    "maxPerTester": 12, "testerMaxTests": 0, "quickDiskFirst": false,
    "caseTimeoutMinutes": 60,
    "scratch": "disk",
    "leaseMinutes": 30,
    "crashFullArchives": 3, "coreExcludes": "",
    "caseEnv": {"TEST_BIG_SPACE": "/home/qa/big_space"},
    "cubridConf": {"cubrid": {"cubrid_port_id": "1568"}, "ha": {"ha_port_id": "19909"}, "broker1": {...}, ...}
  }
}
```

Exactly one official build; no `callbackUrl` (the runner reads the journal); every case runs once
(the Builder sets `fixed-runs`, one run, and does not run failed cases again by itself). A re-run adds
`files` (`[{path, sha256, data}]`, a fix's files) and `capture` (`{dir, script}`, CTP's log capture):
section 11.

### Builder

| Addition | What it does |
|---|---|
| `POST /shell-plan` | Lists the cases of a testcase commit: `run`, `skippedByMacro`, `skippedByList` (section 9), and names `ctpCommit`, the head of CTP's branch now (or the Builder's `ctp_sql_pin`). HTTP 503: a commit cannot be fetched at the moment, or another fetch in the testcase repository takes over a minute; ask again. HTTP 400: the remotes do not have it. With `files` it checks a fix as well: HTTP 400 when it does not fit this commit |
| `ctpCommit` | Every request of a run names the commit of its plan, so all cases of a run get the same CTP, whatever is merged meanwhile. A request without one gets the head when it starts; when that cannot be found out, no case runs |
| `GET /results?taskId=&after=&waitMs=` | The journal's entries after number `after` (a page of at most a few MB, `more` when there is more), waiting up to `waitMs` for one. `waiting`: cases that no tester has got yet (missing until the request's cases are ready to go). `state`: `queued`, `running`, or how it ended: `done`, `error`, `cancelled`, `interrupted`. Its **last entry is the end** (`{"end": state, "message": ...}`), not a result. While the Builder holds the request, `testers` counts results, faults, rest and the cases it has now (`running`) per tester; afterwards the runner counts from the entries' `node`. An unknown request: `not_found` |
| `GET /testers?ips=a,b` | Each tester's `/health`, or `error` for one that does not answer. `quickDiskFirst`: requests may ask this Builder for it |
| Journal | `log/regression/<request>.jsonl`, one line per finished case (`test`, `node`, `at`, the tester's whole `result`), written to disk before the result counts anywhere; results that come while the disk is still at the ones before are written together, with one sync. Its own directory: a tester on the Builder's host deletes the request's log directory at a cancel. Compressed after 3 days, and still read when a runner asks; deleted after 14. It survives a Builder restart |
| `key` | A second request with the same `run` and `key` starts nothing: the answer is `accepted` with the first one's `taskId`, also after a Builder restart (`log/regression/keys/`, kept 14 days). `/queue/remove` takes `run` and `key` too. A request cancelled that way before it is queued does not start |
| `maxPerTester` | At most this many cases of the request at once on one tester |
| `caseMs` | How long the cases took before, in ms by case, as far as the runner knows. The Builder starts the longest cases first and asks every tester of the request how long each one takes; a case that none of them has run it takes for 30 s, and the longest would start wherever its name puts it. For such a case the runner's time counts. It is for the order only: the memory a case needs is known to the testers that have run it, and to the others through the Builder |
| `testerMaxTests` | While the request runs, its testers take at most this many tests at once, whoever sent them. A busy tester drains to that number first. For alone runs: a developer's 40 tests beside a failed case would make its second run no better than its first. The limit holds from the moment the request is sent, also while it waits for its first place: a full run that another sender has on the same tester drains too, and stands until the request's cases are through (F216). One consumer never has a re-run and a daily run at once. `/status` shows it as `quietLimit` |
| `quickDiskFirst` | A tester gets no case of the request while one with a quicker disk takes tests and does not rest, be it full of somebody else's: its next free place is for the case. First come those whose disk is not too slow for a run alone, then those that would let such a case wait for it, then those whose disk has been slow for so long that they would not (`slowForAlone` and `holdsAlone` in `/health`, asked every 5 s). So a request can name every tester, and when their disks change places its cases follow. Always so with `testerMaxTests`; the runner asks for it, too, for cases that all met a system fault. To an older Builder, whose `/testers` does not name it, the runner names only testers whose disk is quick. In the other requests a slow disk is the last choice while there are places elsewhere, and takes no place away |
| Lease | A request whose results nobody asked for in `leaseMinutes` is cancelled at its testers (checked every 5 s); its journal stays |
| Rest | A tester with three system faults in a row gets no new case of the request for 5 minutes (`regression_tester_rest_seconds`), then up to three at a time to try; the first result that is no fault brings it back. What hits all its cases at the same time is one fault: a fault counts only when its case was sent after the last one that counted. A broken tester otherwise swallows the suite in minutes |
| A tester that spoils cases | A tester can be ill without a system fault: its cases run, and fail. It rests in the same way when at least 8 of its cases failed, at four times the rate of the other testers' cases (30 or more of them), and chance does that less than once in ten million times. It is back when the first three cases after its rest pass; one that fails sends it to rest again. No more than a rest, for the build may be the reason: when it breaks what the long cases use, and one tester gets most of them, that tester is as good as the others. `spoils` in the `testers` of `/results` has the numbers. Not in requests of failed cases |
| Vanished testers (`TesterWatch`) | A host that loses its power, is reset or freezes closes no connection; the Builder would wait for its cases' answers for hours. A tester is asked since when its process runs before every case that goes there, and every 15 s while it has cases of the request (`/alive`, which needs neither disk nor Docker; an older tester has it in `/health`). When it takes no connection for 5 minutes (`regression_tester_lost_seconds`), or when another process answers than the one that took the case, those cases are system faults. A tester that takes the connection and gives no answer, or says there that its disk hangs (`diskHangs`: a write waits for `regression_disk_stall_ms`), stands still; it goes on later, and its cases' results are good. They are system faults only after 30 minutes (`regression_tester_silent_seconds`). A tester that refuses connections gets the same time to come back (a restart takes seconds), then its waiting cases are system faults. A case is sent to a tester once: Java's own second try after a broken connection is off for regression cases |
| Signs of life (`AnswerBeat`) | The answer to a case comes on the connection that brought it, after up to an hour and more without a byte, and a router between two networks forgets such a connection: the answer goes nowhere, while the tester is well and says so. So a tester sends the status line and a blank after 60 s, and a blank every 60 s from then on (`regression_beat_seconds` of the Builder, which asks for it in every regression case; 0: never). When nothing has come for ten times that long, although the tester answered `/alive` all that time, the connection is dead and its case a system fault. An older tester sends none, and is given the time it takes |
| Places | A regression request is not counted among the `max_concurrent_requests`: it runs for hours, and the developers keep all their places beside it (in the first full runs it took one of four, and two of their requests waited for over two minutes). It does count as a bulk request, so a developer's full suite and the regression wait for each other |
| Order in a tester | Tests that wait for their place in a tester go by their expected time, the longest first. The cases of a suite come after all others, however long they are: with 24 at once long cases always wait there, and a developer's test stood almost four minutes behind them. A failed case that runs alone keeps its place, for its time is limited. A case of a suite that has waited two hours goes first, the longest waiting one before the others: the Builder takes a case without an answer for a system fault after 5 hours and the case's own limit, for a tester on a slow disk may need up to 3 around a case |
| After a Builder restart | Requests that ran end `interrupted`; their cases are stopped at the testers first, so nothing runs twice |
| For every request, developers' too | A connection to a tester is closed in a thread of its own: a tester that stops in the middle of an answer no longer holds up a cancel or the watch over the others. CTP's commit is looked up (`git ls-remote`) without a prompt for a password, and given up when the connection hangs |
| Cases without a result | A case the scheduler could not place has no entry: the runner submits it again. One that a tester refused (`rejected`) has an entry, which counts as a system fault |

### Who gets which case

With `regression_scheduling=fleet` in the Builder's configuration the cases of a request wait in one queue (`scheduler/fleet`),
and a case goes to a tester only when it can start there now. `scheduling_order` (default) leaves everything as it was: the Builder
scores testers like for any other request, sends cases until the slots are taken, and up to a quarter of them wait inside a tester
that has no room for them while another one is idle.

- **Which case.** The longest first, by its time on the tester where it ends soonest. A tester gets a case only when the case ends
  there before the suite is expected to end, with a reserve for a slower tester, or when no other tester would end it earlier; one that is
  full, or has no memory for it, counts from the end of its next case on, one that rests or is not healthy not at all. So a slow tester gets what it finishes in time, the longest cases go to the fast ones, and nobody
  waits for a slow tester at the end. Of cases about equally long a tester gets the one it loses least with. The expected end is
  computed again for every choice: the work that waits (also in other regression requests) over the places, over the CPUs and over the storage, the
  longest waiting case, and the running ones. A single tester gets the longest first, as far as its CPUs and its memory allow.
- **How many at once.** Not a count but three budgets: the CPUs that the cases keep busy on average; the memory, as the sum of the
  averages and 1.5 times the root of the sum of the squares of what each may need above it (all of them never peak together);
  and, with `regression_storage_work=NAME:N`, the work of one storage, which several testers may share (`storage_name=NAME` in each
  tester's configuration). N is a fixed number, a little above what the storage serves at once: 45 for one that serves about 40.
  Each storage has its own limit; `*:N` is the one of every `storage_name` that is not listed. The time of a small synced write is no guide to it: over 16 full runs it did not go with how slow the cases were. `maxPerTester` and the tester's slots stay upper limits. When the case that decides the end needs more
  memory than any tester has free, one tester keeps the room for it.
- **A quiet place for the case the suite ends with** (`regression_long_case_quiet=true`, off by default). A case whose figures are in
  the profile and whose expected time is at least `regression_long_case_share` (0.6) of the time the suite has left when it starts goes,
  if there is one, to a tester where only small cases run or none. While it runs, that tester gets only small cases: under 60 s, keeping
  less than one CPU busy, from any request. The rule holds a bigger case back from it only while another tester would end that case before the
  long one ends, and only while the other testers can do the rest of the request's work by then; otherwise the suite would wait for what
  was held back. The Builder's log names such a case: "... the suite is expected to end with it: only small cases beside it". Why: in the
  debug suite of December 2026 the longest case (33 to 36 min on one CPU) decided the end, and it took 1 to 2.5 min longer with big cases
  beside it; a CPU weight for it did not help (step 5b of the scheduling plan).
- **Start at once or refuse.** A case comes to the tester with `startWithinMs` (2,000). When it cannot start in that time, because
  the disk is busy or the memory guard holds new cases, the tester answers `rejected` with `noRoom`, what kept it. The case waits again and goes to
  another tester; this one is asked again when one of its cases has ended, or after 10 s. A refusal is no fault and no result. Because the last
  case can come back, too, `/results` says for five seconds after it went out that one still waits. While only
  cases run that came this way, the tester does not count reservations of its own, for the Builder has counted; its circuit breaker, its
  memory guard and its look at the disk hold as ever. The Builder's books for other requests (`scheduling_slot_accounting`) have no part in it. A tester of an older version lets the case wait.
- **Learning.** During a run the Builder compares what cases took with what it expected, per tester, apart for cases that compute and cases that wait. A
  tester that is slower than its kind gets less from then on. One of a kind nobody has measured gets only cases it has time for even
  if it were four times slower, until it has run cases for three minutes; when nobody is known, all begin with the shortest cases.
- **When the rule itself fails** (an error in it, or no case started for three minutes although a tester takes some and none of the request runs), the
  request's other cases go to the testers one after the other, and the Builder's log has a `SEVERE` line that begins with "The rule for who gets which case".
- **In the log:** `Assignment ...: expected 220 s, the suite's end in 31.5 min, 812 wait`, one line per refusal, and their number per tester at the end.

**The profile** (`regression_profile_file`, one compressed JSON file of the Builder, about 0.4 MB) has for each build type, case and kind of
tester how long the case took, its CPU time and its memory. A kind is the CPU's name, the number of CPUs and the memory (`host.kind` in `/health`), so
a new tester of a known kind is known at once. The newest run counts a third; a repeat that had its tester nearly to itself does not count, and a failed run only until
one has passed. The testers say what a case took in their answer (`executionMetrics`, `used` in `/results`). A case that a kind never had is converted from another one's figures by the median of the cases both had, apart for computing and
waiting; a case nobody had counts as a long one. The Builder writes it in both settings, so it is there on the day the new one is switched on.

#### Adding testers or a storage

Nothing is compiled in; the Builder takes from each tester's `/health` how fast its kind is, how many CPUs and how much memory it has, and on which
storage it works.

1. **A tester** on a machine like the others: install it (section 13), give it the same `storage_name` as the machines whose storage it uses, and add it to
   `testers=` in the runner's `shell_docker.conf`. The next run uses it. A kind of machine that is new is tried carefully first (*Learning*).
2. **A storage** that shares no disks with the others: give it a new name and put that into `storage_name` of every tester that works on it. With
   `regression_storage_work=*:N` it has a limit at once; when it is much quicker or slower than the others, give it its own, `NAME:N`.
   Two virtual disks on the same physical storage are one storage: the same name for both.
3. **Spread the testers evenly** over the storages. When they are not, the limits keep the full storage from being overrun, and the cases that wait for a disk go to the other one.
4. A tester with a disk that no other machine uses needs no name, and has no limit.

A storage that gets slow takes only its own testers out of the runs alone (`slowDisks`), and a tester that has three system faults in a row rests; the others go on.

### Tester

A case with `regression` set runs in `RegressionExecutor`, never in another executor: whatever fails
on the tester's side (image, checkout, `docker run`, a container that dies or hangs) is a **system
fault** in the answer, and the runner sends the case elsewhere.

- **Container.** The optimized executor's image, checkout, set-up script and process and I/O limits,
  plus `--ulimit core` (`regression_core_limit_mb`, 10 GB), the CTP nodes' limits for open files (327,680) and for
  connections that wait to be taken (2,048; a new container has 128), and labels naming the tester instance and its
  process. **No CPU or memory limit from predictions** (D14): CTP gives a case none, and a 512 MB limit had the
  kernel kill `cub_server` in two of three real cases. `regression_memory_limit_mb` sets one explicitly.
  `scratch: disk` keeps the case's scratch layer in the work directory.
- **Files in RAM** (`scratch: tester`): the layer goes to the tester's `shell_scratch_dir`, a file system on a compressed RAM
  device. `ShellScratch.fitsRegression` keeps these on the disk: a case that writes more than `shell_scratch_max_case_write_mb`
  by the tester's observations of other requests (a regression case hides its writes), a case nobody knows, a failed case that
  runs again alone, and every case once the device has refused a write. A device at its memory limit does that while its file
  system shows free space, and neither the program nor its `sync` hears of it: on func45's kernel 8,226 writes were lost with
  exit code 0. The kernel counts them (`io_stat`). A case that ran meanwhile is a system fault, a crash too, and runs again on
  the disk. The device is used again once it was made anew. The count is read by the device's name taken before the case
  starts: full, the device's file system may shut itself down before the case ends and then cannot say which device it is on
  (F238). A device that was there at the start and cannot be read at the end is a system fault as well.
- **What is left behind.** A tester that starts, once it has its port, removes the containers and work directories
  that an earlier process of the same instance left (instances share Docker, so only its own). Its log names their
  cases: after a crash of the host, what ran then. Whose a directory is stands in a file beside the case's files, written
  first and deleted last: whenever a tester is killed, the next one knows what is left (but for an empty directory,
  which goes with the daily sweep). What Docker is too busy to remove runs on beside the new cases: the tester tries again
  every 30 s for ten minutes, then every 10 minutes, until it is gone. A container of its own cases that Docker
  does not remove within 5 minutes, or a directory that cannot be removed, no longer holds its case's slot: the tester
  answers, and tries again every 10 minutes.
- **CTP** comes from the repository at the commit the Builder fixed for the request (`shell_ctp_from_repo`), whatever
  the tester's own `ctp_sql_pin` says. When it cannot be had, that is a system fault: another CTP could change a verdict.
  All cases share one directory per commit (`SharedCtp`, `ctp_regression_<port>_...` in the work directory): the container
  has it read-only, and the case writes to a layer of its own above it. A copy for each case was two thirds of all files that
  were made and removed around it. A commit that no case asked for in two days goes, and so does what an earlier process left.
- **The checkout** is in the container where the CTP nodes have it, `/home/shell/cubrid-testcases-private-ex`:
  a case's path is in its console and its `.result`, and QAHome recognises a testcase file by
  `.../cubrid-testcases-private-ex/` in front of it. With `tc_checkout_mode=shared`, as both configurations of
  section 13 have it, each container writes to a layer of its own, and the tester's checkout is mounted read-only. A
  re-run with a fix needs that mode.
- **The case as CTP runs it** (`RegressionScript`, after CTP's `Test.runTestCase_linux`): `caseEnv`,
  `ulimit -c`, `JAVA_HOME_64BITS`, `TEST_BIG_SPACE` emptied, `.result` emptied, `$CUBRID/var` and the files in
  `$CUBRID/log` removed, `umask 0002`, then `sh <case>.sh 2>&1` in the foreground, in a session of its own as sshd
  gives it one (`kill 0` in a case ends the case, not the container's script), between a start and an end marker
  with a random token, so the console text is exactly what CTP would have read and nothing a case prints can fake a
  marker.
- **CUBRID's configuration files** (`CubridConf`). CTP's deployment writes the controller's `default.cubrid.*`,
  `default.ha.*`, `default.broker1.*` … into the build's files with its `ini.sh`: ports 1568, 10090, 13091 and 19909,
  and every line as `name = value`. Some cases depend on both. A tester does the same with `cubridConf` (the lines are
  in `shell_docker.conf`), once per build, in a container of its own; each case gets the files before it starts. The
  results are the same, byte for byte, as those of a deployment by CTP. When that container fails, its case is a system
  fault, and one of the cases that waited for it tries again, twice at most, unless Docker did not answer for the 20 minutes
  it has.
  A parameter that an older version does not know would keep its server from starting. `run_shell_docker.sh` gives the
  runner a copy of the settings without it, made by CTP's `strip_unsupported_conf_params`, as `run_shell.sh` does. So
  does `rerun_shell_docker.sh` for QAHome's re-runs, as `rerun_shell.sh`.
  One line more, `inquire_on_exit=3`, is not in CTP's guide, but the VMs have it: the call stacks of their crashes end in
  `er_log` -> `abort()`, which only this value does. With it a fatal error leaves a core file and a call stack in release
  builds too. Without it a release build exits with 1: the crash is still found, in the server's log, but without a stack.
- **CTP's crash checks** run inside the case and after it, with an environment that names the account on
  the tester host (`regression_ssh_host`, `regression_ssh_port`, `regression_ssh_user`): section 8. When the check
  after the case does not end, or ends with another exit code than 0, that is a system fault, unless a crash is in
  the result by then.
- **Timeout** (`caseTimeoutMinutes`, from the start marker): the tester ends the case's processes inside
  the container the way CTP does: `cubrid service stop`, CUBRID's processes by name, shared memory, and last the
  case's own process tree. The case's shell is held first and ended last, because the script goes on with the
  after-case check when it is gone, and a core of the stop must be there by then. When `docker exec` fails or takes
  over 150 seconds, it is tried again, at first after 10 seconds, then every minute, for `regression_finish_minutes` (30).
- **After the case**, timed out or not, its script has `regression_finish_minutes` for CTP's check, from the moment when
  its cores are counted, and `regression_crash_minutes` (60) in all when it left a core. Only then is the container removed
  by force.
- **The container's end** is not the case's: its result is complete by then. A container that is not gone 5 minutes after
  its script is removed by force, and what Docker does not remove the tester tries again later.
- **Health** until the container's script is done, every half second: free space of the work directory, the scratch
  directory and Docker's root (under `regression_disk_free_min_mb`, 1 GB, is a fault); processes the kernel killed for
  memory on the host (`/proc/vmstat`, so also those of other containers) or in the container (its cgroup);
  hits of the container's process limit. Any of them makes the answer a fault, whatever the verdict.
- **A full disk between two looks** shows in what the case met: "No space left on device", or CUBRID's own words
  for it, in the console, the result or a log of the case's servers. When less than 10 GB were free at some time, that is
  a fault too. With more room the case ran into a limit of its own, `/dev/shm` for example, or made a write fail on
  purpose (`cbrd_29160`), and its verdict counts.
- **The disk's speed** (`DiskProbe`). Every 10 s the tester writes 4 KB to its work directory and waits until
  the disk has it. Normal is 5 to 60 ms. That write waits for a flush of the whole virtual disk, which takes 1 to 9 s for
  minutes, and 25 at most, while the longest cases of a full run write. The cases do not wait for it:
  `shell_overlay_volatile` drops their own flushes.
  - Median of the last 12 at `regression_disk_slow_ms` (10 s) or more: the disk is *slow*. No new regression case starts
    while 4 or more tests run; tests of others do not wait behind it. Lower limits cost time and spared no failure: 200 ms
    took 37 of the 141 minutes of the first full run on func45, and with 1 s only 9 to 16 of 24 cases ran in the first
    quarter of an hour of a debug run at night. Cases beside slow and beside fast writes failed as rarely.
  - A run alone decides about its case, so it waits from `regression_disk_alone_slow_ms` (0.5 s) on, however few tests run,
    but not longer than `regression_disk_alone_wait_minutes` (30) after the disk turned slow. By day the median is 5 ms
    beside one case and 0.1 to 0.3 s beside 24. In a night when it was 0.8 to 1.9 s, cases took 1.25 to 1.4 times as long.
  - One write waiting `regression_disk_stall_ms` (60 s) or more: the disk *hangs*. The tester is unusable meanwhile, and
    section 4 applies to the cases that ran.
- **Memory.** Regression cases take part in the tester's memory eviction (`shell_evict_mem_avail_floor_mb`):
  short of memory, the tester ends the case that frees the most and runs it again later, before the kernel
  kills a server. The ended run counts nowhere. A case that is over, or whose check found a crash, is not taken; when
  the stop comes at that very moment, the case's answer counts.
  - The check runs once a second and waits for nothing, because all of these can stand still for minutes on busy storage:
    `docker kill`, the container's removal and the log lines have threads of their own, and what a case holds comes from
    the kernel's figures of its control group, not from `docker stats`. A removal took up to 115 s, and three full runs on
    func45 ran out of memory while the check waited for one (17 and 18 December).
  - A stop first writes a line to the container's standard input, and the first thing in the container's script has waited
    for that: `kill -9 -1` (`RegressionScript.endsOnALine`). The memory is back within a tenth of a second. `docker kill`
    comes next, but Docker writes the container's state to the disk before it kills, twice with a sync: that took up to
    1.8 s here on a busy disk, and would take a minute when one synced write takes half of that.
  - A case with a process that is writing its core is not stopped, or nobody would hear of the crash. A core that is
    complete, but not seen by the case's checks yet, still goes with a stopped case; the case runs again.
  - What stopped cases still hold counts as free, at most 30 s, or one slow stop would set off others.
  - A case is also stopped when MemAvailable without the pages that wait to be written is under half the floor, for on a
    slow disk nobody gets those soon. Under a quarter of the floor one is stopped every 3 s, whatever is on its way back.
  - If memory runs out all the same, the kernel takes a process of a case (`--oom-score-adj`), not Docker, the Builder or
    the tester. That is a system fault, and the case runs again.
  - `/health` of the tester, `concurrency.memoryEviction`: `evictions`; `longestCheckGapMs`, which should stay near 1,000;
    `longestFreeMs`, until a stopped case had given its memory back; `longestStopMs`, until Docker had answered;
    `unwrittenMb`, what waits for the disk.
  Because of this guard a case of a suite counts only `regression_reserve_percent` (75) of its expected CPU and memory
  when the tester works out whether another test fits. The expectation is near the highest use a run has shown, with
  a margin while few runs are known, and all cases together use half to three quarters of the sum: in a debug run
  with 24 places, 13 cases filled the books with 23.5 GB and used 12 to 18, and 11 cases waited beside them.
- **The programs themselves.** Every thread of the tester and of the Builder writes to the same logs (the console, the
  Builder's own, each request's), so one thread per log does it for all (`BackgroundLog`): a disk that hangs stops nobody
  who has something to log. And `bin/start_tester.sh` and
  `bin/start_builder.sh` keep Java's young generation at 256 MB (`TESTER_JAVA_OPTS`, `BUILDER_JAVA_OPTS`). By its own choice
  the two programs held 4 GB on func45, 1.8 GB of them in the swap file, and stood still while a collection got that back.
  Java's own statistics are off (`-XX:+PerfDisableSharedMem`), for they are a file on the same disk that Java changes 20
  times a second, and while it is written the next change waits. So `jps` and `jstat` do not see the two programs; their
  collections and heap are in `/health`, `jvm`.
- **Statistics** of regression runs have a series of their own per build type (`regression-debug:<test>`), so
  a debug build on disk does not change what the tester expects of developers' runs. A case without one yet uses
  the common series. The Builder asks for them when a request starts, and a tester that is slow then again for a minute.
- **`/tmp`** of the container is on Docker's disk, as on the CTP nodes, not in RAM.
- **Console** read with bounded memory: the first and last 2 MB are kept, the bytes in between counted.

The answer, in the field `regression` of the tester's result:

| Field | Meaning |
|---|---|
| `caseRan` | The case ran to its end and the after-case check after it, or as far as a crash that the check found |
| `result` | The case's `.result` after the check (CTP's verdict text). One over 4 MB keeps its first and last 2 MB, and a line between them says how much is left out and which failure words are in it. One that cannot be read is a fault |
| `console`, `consoleBytes`, `consoleBytesLeftOut`, `consoleCharsLeftOut` | The case's console, as CTP reads it. With the last one the row of a failed case names the length of all of it, as CTP does (`THE CONTENT LENGTH IS`) |
| `timedOut`, `elapseMs`, `exitCode` | The timeout; the case's own duration, start marker to end marker |
| `health` | `diskFreeMinMb`, `diskFreeMinPath`, `diskSyncMaxMs`, `diskStallMs` (the limit for it), `diskSlowPercent`, `oomKills`, `pidsLimitHits` |
| `coresFound`, `crashes` | Core files at the case's end; per crash its archive, what is kept and why, and the SUMMARY of each core (section 8) |
| `address`, `tester` | The account QAHome's links name (`host`, `port`, `user`); the tester instance |
| `fault`, `diskFault` | Empty, or why the result says nothing about the product; whether the disk is the only reason |
| `capture` | Re-runs only: the files the capture kept (`tgz`), or why they are missing (`problem`) |
| `finalCheck`, `afterText`, `container` | For the report when something went wrong |

`/health` of a tester has an object `regression`: the account (`address`, with a `problem` when QAHome may not reach
its host, section 8), whether `kernel.core_pattern` leaves core files where CTP's check finds them (`cores.ok`,
`cores.problem`), whether crash archives can be kept and how many there are (`crashes.ok`, `crashes.problem`,
`archives`, `mb`, `freeMb`), the free space of its work directory, and the disk's speed (`disk`: `ok`, `problem`,
`slow`, `slowForAlone`, `holdsAlone`, `syncMs`, `syncMaxMs`, `pauses`, `pausedMs`). An answer waits for neither the disk nor Docker: it gives what the
last look found, at the free space and the crash archives every 5 seconds, at the images and packages every 30. While the
disk hangs, `disk` says so. `GET /alive` answers only `startedAt`, when the tester's process started, and `diskHangs` while
it does: the Builder asks it whether the tester is still there (section 3, `TesterWatch`).
The runner asks before a run starts and every 5 minutes. A tester with `diskOk` false gets no cases. Failed
cases run alone on testers whose disk is not too slow for that (`quickDiskFirst`); when all are, they wait, and so does a
request whose cases all met a system fault, when all that can take them are: at most 30 minutes in all, which cost no patience, and not at all when three
quarters of that are gone (section 3). The runner looks once more before it lets them wait, and then every 15 seconds. The report says how each disk did.

The settings are described in `conf/tester.conf` (keys `regression_*`).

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
- **There is one import.** Before each call, and after one without a clear answer, the runner looks for the run in
  `verify_main`. QAHome writes that row first and its `num_new_fail` last, after all the failures: only a row with
  that number is an import that went through. As long as there is no row the runner calls again (after 5 s, then
  10 s, up to every 5 minutes, for `infra_wait_minutes`), so a QAHome that is restarted costs a minute. An import
  that stopped half-way cannot be repeated, because QAHome refuses a second one: the mail says which rows to
  delete before it is called by hand.
- **No second call while the first may be at work.** QAHome refuses a second import only once the first has written its
  row. When it hangs before that, two calls import the run twice. So the ledger notes each call and its end. After a call
  that nobody knows the end of (no answer in time, or the runner died in it) the runner only looks for the row, and calls
  again after 30 minutes at the earliest. If there are two imports all the same, the report and a mail say so.
- **A lock costs minutes, not the night.** A statement ends after 2 minutes and is tried again.

How equality with CTP is checked:

1. CTP's own `FeedbackDB` and the writer get the same results on a local database, and every column of
   every table is compared.
2. Finished CTP runs are replayed from their real rows and compared field by field.

## 8. Core files

**Getting them.** Every tester needs `kernel.core_pattern=core` and `kernel.core_uses_pid=1` (root, for the
whole host), and `docker run` gets `--ulimit core` (`regression_core_limit_mb`, 10 GB). A tester whose
setting hides cores says so in `/health`, and the runner writes it into its report and mails it: such a run
finds crashes only through `FATAL ERROR` lines.

**CTP's own functions find them.** CTP looks for crashes in three places: `do_check_more_errors` after
the case, the same function inside a case (CTP's `cubrid` wrapper calls it before every `deletedb`), and
`do_save_snapshot_by_type` after a failed server start or `checkdb`. `crash_check.sh` runs these functions
from the run's CTP, in the container, in a shell of its own; the `shell_utils.sh` that the cases read
sends the calls inside a case there too. So detection, stacks, SUMMARY lines, links and the text in
`.result` are CTP's. At present only a case that calls the last one itself gets there (`bug_bts_9603`), on the VMs too:
CTP's list of failures to ignore (`recovery_ignore_item.conf`) has an empty line, and with that `grep -f` ignores every
failure. What differs is around the functions:

| CTP on a VM | Here |
|---|---|
| Names the node's address and account in text and links | Names the tester host's (`HOME`, `USER`, `hostname -i`, `TEST_SSH_PORT`): QAHome's analysis logs in there |
| Copies `$CUBRID`, the case and `init_path` into `~/ERROR_BACKUP`, then packs them | Mounts them there and packs them sparse with `gzip -1`: the copy would need the size of cores and volumes twice |
| Every archive is full | The tester is asked before anything big is written, and says `full` or `stacks` (below) |
| The name has the time to the second | The tester gives the next free second when containers crash in the same one |
| The archive stays in the node's `~/ERROR_BACKUP` | The tester moves it from the case's work directory to the account's `~/ERROR_BACKUP` (`regression_error_backup_dir`) |
| The full stack is an empty file when gdb dies on a variable. The image's gdb 8.2 does so on a static member in the main thread of a debug server; the issue QAHome makes of it then has neither title nor stack | Asked once more without static members, which gives all frames and variables. When gdb dies all the same: the frames alone, and a line that says so |
| The analyzer asks QAHome's table `core_issue` | There is no database setting in the container, so its answer for an unknown crash (`NEW ISSUE`, the only one in the real rows) is added |
| `CTP_CORE_EXCLUDE_FILE` on the node | `core_exclude_file` of the runner's configuration goes with every case. Blank lines are left out with a note: `grep -f` would match everything with one |

**The address in the links** is `regression_ssh_host`, or else the host of `tester_advertised_address`, or else what the
host's own name resolves to. When it is a loopback address or cannot be resolved, `/health` says so, and the runner
writes it into its report and mails it.

**Many crashes.** Per run and tester, the first `crash_full_archives` (3) crashes with the same SUMMARY are
kept in full. A repeat keeps the full stacks, logs, configuration and the case's script and result; where a
core was there is a text that names the first archive. Its link opens the first archive *and* that one's
core, because `analyze_failure.sh` looks a core up by name. It is counted per tester because the link and the
archive must be on the same host. A repeat that comes while the first archive is still being written keeps
a link to its own stacks. A crash without a core goes by its first `FATAL ERROR` line, a snapshot by its
kind and case, and a core without a SUMMARY (a file that only has such a name, too) by its case.

**A crash always counts.** Its text is in the `.result` before the archive is written; only the text of a failed server
start or `checkdb` comes after it, as in CTP. Until the text is complete, a line like CTP's own stands in for it:
`: NOK found core file (CTP's check of it did not finish)`. So a crash counts too when the stacks of a core never end,
when something kills the check, or when the container fails meanwhile. That line does not ask the exclusion list: a
check that did not end has excluded nothing. On a busy disk a core takes minutes to be written: CTP's check waits until the
kernel is done with it (`CoreDumping` in `/proc/PID/status` of the container's processes), 20 minutes at most, and the
check waits half an hour for the tester's answer. An archive that fails, or takes longer than `regression_crash_minutes`,
changes nothing in QAHome; the runner's report names the crash. The report also lists all crashes by SUMMARY, with
their number, full archives and cases, and the crashes on a tester that was not healthy, which are not in QAHome
(section 4).

**Analysis on the tester host** uses CTP's `analyze_failure.sh`. The account needs CTP, `JAVA_HOME`,
`CTP_HOME` and `dos2unix`, but no gdb: the full stacks were written in the container with the image's own
libraries and are in the archive. To open a core by hand with these libraries: `qahome/bin/core_gdb.sh`.

**Retention** (`CrashStore`; every 10 minutes, and before a new archive). Archives older than
`regression_crash_keep_days` (15, as CTP's old cleanup) go. When free disk falls below
`regression_crash_disk_free_min_gb` (20) the oldest go, as many as it takes to be above it again; when all of them would
not be enough, none goes. Never one of a run that had a case on this tester in the last 3 hours. In the first 3 hours
after its start a tester takes none for space, because it does not know which runs go on. Without room a new crash keeps
only its stacks. A tester deletes only what its own index names (`ERROR_BACKUP/.regression/`), together with the
directory that QAHome's analysis unpacked next to it.

**Unpacked archives** (F240): "Analyze Failure" unpacks an archive next to it, about seven times its size (3.1 GB for a
debug build's 424 MB), and its JSON there is what "Submit To Jira" sends and what the issue names as "All Info". The
directory goes `regression_crash_unpacked_keep_hours` (72: a Friday's analysis, a Monday's report) after its last use,
the archive stays; its last use is the newest time of the directory and its entries, but not before the tester first saw
it (tar gives the unpacked files their old times). When free disk is below the floor, unpacked directories not used for an
hour (and not found within the hour) go first, least lately used first, before any archive and also of a running run; an
archive whose directory was used within the hour stays (a report may follow). A tester deletes such a directory only
whole and only when every entry is its own user's: where the analysis runs as another account (func45: `shell`) the
files are not the tester's, and a directory deleted in part would be worse than one left, since `analyze_failure.sh`
takes an existing one for unpacked and then misses its core. Those go by the root setup's nightly line, after the same
3 days of change time.

## 9. The case set

The plan uses CTP's rules (`Dispatch`), at the testcase commit of the run:

1. Every `<name>/<directory>/<name>.sh` under `shell/`; the directory is `cases` in all of them today. Symbolic links
   do not count.
2. Minus cases with a line that starts with `LINUX_NOT_SUPPORTED` (`skipped_macro`). Blanks before it do not matter; a
   line with a colon does not count, nor what follows a carriage return.
3. Minus the entries of `shell/config/daily_regression_test_excluded_list_linux.conf` (`skipped_temp`). An entry is
   looked for anywhere in the case's path, with a `/` at its end.
4. Minus `shell/_25_unstable/`, treated as one more entry of that list.

At testcases e027a9fb (11 December 2026): 3,953 cases, 21 skipped by macro, 9 by the list. With this
list alone a VM run tests 3,923. Without `_25_unstable` (88 cases) the Docker run tests 3,835. Nothing joins.

## 10. Who notices what

| Event | Noticed by | What happens |
|---|---|---|
| Container killed, `docker run` fails | Tester: no result | System fault, run again |
| Case hangs past its timeout | Tester | Its processes are ended as CTP does, the crash check runs, a failure with `is_timeout=Y` |
| Tester process restarts | Builder: connection lost | The cases in flight are system faults. The restarted tester removes the containers and directories it left behind |
| Tester host dies, freezes or loses its network | Builder: no connection for 5 minutes, or a new process behind it (a tester that takes connections but stands still has 30 minutes) | Its cases are system faults, new ones go to the other testers |
| Tester broken but answering | Builder: three faults in a row | It rests for 5 minutes, then gets up to three cases to try |
| Tester whose cases run and fail | Builder: far more failures than on the others | It rests like that one, and the runner runs no failed case again there |
| No tester left | Runner: patience | Waits, asks again, and after `infra_wait_minutes` section 5 |
| Builder restarts | Runner: request `interrupted` | The journal is read to its end and the rest submitted again |
| Builder's answer to a submission is lost | Runner | Sent again under the same key; the Builder runs it once |
| Runner dies or fails | `run_shell_docker.sh` | Started again; it reads its ledger and the database and goes on with the same request |
| Controller restarts | `start_consumer.sh`: continue mode | The same |
| QAHome's cancel | Builder: lease ends; or the next run | The request is cancelled |
| Database down | Runner | Results wait in the ledger; the run goes on. Away at the start or at the end for `infra_wait_minutes`: the runner stops and is started again |
| Database refuses a row (a lock) | Runner | Tried 5 times, and once more at the end; then the run stops, and its next start writes what is missing, first failures too |
| Import without a clear answer, or QAHome is away | Runner | It looks for the run in `verify_main`, and calls again only when it is not there; 30 minutes later when the last call may still be at work |
| Import stopped half-way | Runner: `verify_main` without `num_new_fail` | Report and mail say what to delete and to call |
| CTP updated itself and lost the edits of `apply.sh` | `run_shell_docker.sh` | The run goes on; a mail says that re-runs are not taken |
| Disk of a tester fills up | Tester: free-disk floor (`admission_disk_free_min_gb`), health facts | No new cases there; cases hit by it are system faults |
| Disk of a tester is full for a moment, between two looks | Tester: the error's text in the console, the result or a server's log, while less than 40 GB were free | A system fault, also when the case passed: the line with its failure may not have been written |
| Disk of a tester gets slow | Tester: disk probe | No new case there while 4 or more run; failed cases run alone elsewhere, also when it gets slow under their request. When the disks of all testers that can take them are slow, they and the cases with a system fault wait up to 30 minutes |
| Disk of a tester hangs | Tester: disk probe | The tester is unusable until the write ends; cases that failed meanwhile are system faults |
| Memory of a tester runs short | Tester: memory floors | First no new case starts; then one case is ended and run again later |
| No room for a crash archive, or it fails | Tester | The crash counts; stacks only, or the report names it |
| Accounting does not add up | Runner | Report, `shell_main.comment`, mail |

## 11. Re-runs from QAHome's failure page

QAHome has three kinds: the failure page's **Rerun** buttons, a re-run of a testcase **pull request**, and a
re-run with a **fix** (changed testcase files that are in no branch). All go to `RERUN_<queue>`, cloned from
the run's own message; `start_consumer.sh` polls it, and `run_rerun.sh` does everything around the cases:
cancel, verdicts to QAHome, published logs. For the cases themselves it calls one script per family. This
queue needs two changes in CTP, which `qahome/controller/apply.sh` makes together with installing the
runner:

- `start_consumer.sh`, `isRerunQueue`: a queue of `run_shell_docker` takes re-runs.
- `run_rerun.sh`: such a queue's shell cases go to `common/ext/rerun/rerun_shell_docker.sh`.

That script asks the same runner jar (`rerun CONF DIR`), which works as in section 3 with these differences:

| | Daily run | Re-run |
|---|---|---|
| Testcases | The run's pinned commit | The same, or the commit QAHome pinned for the pull request or the fix. Exactly this commit runs |
| Runs of a case | A failure runs again alone, up to twice | One. `PASS` or `FAIL` comes from the first run on a healthy tester |
| Load | As many as the testers take | `rerun_max_per_tester` (4) at once on a tester, and at most `alone_tester_max_tests` of anybody, from the moment the re-run is sent |
| Excluded cases | By macro and by list | By macro only: a case of the list is not in the run's failures |
| System faults | "Not tested", no row | `ERROR` with the reason, never `FAIL` |
| Result | Rows and the import | A verdict and a log per case; no row, no import |

**Fix files** never touch the testers' checkout: each container writes them over its private view of it
before the case starts. The Builder checks them against the commit first (paths, sizes, checksums; at
least one must change something). A fix cannot bring a new case: the tester looks for the case in its checkout first. QAHome
sends only files its fix run has read, so none does.

**The case log** has the sections CTP's own runner writes (`result items`, `worker log ...`,
`feedback.log`, captured files), because QAHome's AI analysis and fix page read them. **The capture** is
CTP's script (`rerun_capture_script`), sourced from the case's first line as on the VMs; it keeps the text
files a case writes and removes. More than 8 MB compressed is left out, and the case log says so.

**Restarts and cancels.** The runner keeps a ledger as for a daily run, so the script can start it again
(4 starts in all). The run's id has a digest of the request, so a batch number of another QAHome is another
run. When QAHome cancels, `run_rerun.sh` kills the runner, and `qahome_runner.jar cancel` ends its Builder
request. A package that is gone (HTTP 4xx) ends a re-run at once.

## 12. Tests

The scripts are in `qahome/tests`; each says what it needs in its first lines.

| Level | What | Needs |
|---|---|---|
| Unit tests (`*Test.java`) | Rules of sections 4, 5, 8 and 9, result text, writer against a fake connection, journal, lease, rest, slow disks, submission keys, patience, the runner with a crash before every ledger event and in random trouble (`RunnerRandomTest`) | Nothing |
| `check_writer.sh` | Section 7: the writer against CTP's `FeedbackDB`, lost connections, finished runs replayed, their import, QAHome's pages | A local CUBRID and QAHome; for the replay real rows (not in this repository) |
| `check_builder.sh` | Section 6 over HTTP, a real Builder and fake testers: plan, journal, keys, `maxPerTester`, `testerMaxTests`, rest, lease, restart, a tester that stops half-way through an answer | Nothing |
| `check_tester.sh` | Sections 6, 8 and 11 in containers, through the tester's executor: what a case finds before it starts, a fatal error, a timeout, crashes and repeats, a tester killed while a case runs, crash checks that are cut off, a re-run's fix files and log capture, real cases | Docker, an image |
| `check_root_setup.sh` | Section 13: `tester_root_setup.sh` in a container of its own: check, apply, undo | Docker |
| `check_analysis.sh` | Section 8: CTP's `analyze_failure.sh`, as QAHome calls it, on the archives of `check_tester.sh crash` | The same |
| `check_scripts.sh` | The controller's scripts with a stand-in for the runner: when it is started again, the mails, the message and the testcase commit in continue mode; what `apply.sh` changes in CTP | CTP `develop` |
| `check_runner.sh` | Sections 3 to 5: the script, a real Builder, fake testers; the runner or the controller killed, restarts, `--resume`, QAHome's import and failure page | A local CUBRID and QAHome |
| `check_runner.sh size` | The same with every case of the testcases, 80 at once, a third of a second each, up to 3 MB of output; Builder and runner killed on the way; every row, the memory, the time of QAHome's pages | The same, a clone of the testcases |
| `check_rerun.sh` | Section 11, from the queue: a daily run, then QAHome's button, a pull request and a fix, the runner killed, a cancel; QAHome's page, logs and its own log reader. CTP's real consumer and producer, a real Builder, fake testers | The same, CTP `develop` |
| `check_e2e.sh` | The whole chain with real testers, for either category: the message, CTP's consumer, the build's package in containers, 13 small cases with one known outcome each and 4 real ones, rows, texts, a crash and its archive, QAHome's import, pages and rerun button (a pass, a failure, a fix) | The same, Docker, a build's packages, a clone of the testcases |
| `check_ctp.sh` | About 200 small cases (results of every kind, ways to end, timeouts, core files, repeats, exclusions) through CTP's own `ctp.sh shell` and through the whole chain; every column of the rows is compared. What must differ stands in `ctp/known.txt` with its reason; anything else, and a known difference that is gone, is an error. `check_ctp.sh real shell/...` does it with real cases: does one that fails here fail with CTP in the same image, too? | Docker, a build's packages, CTP `develop`, a local CUBRID; for `real` a clone of the testcases |
| `check_faults.sh` | Every line of section 10 in runs of their own, with real testers: whatever is killed, stopped, full, slow or away, every case ends with the row it has on a healthy system, once | The same |
| `lab.sh` | The laboratory of the last four: a broker and build store on local ports, a CTP tree with `apply.sh`, local testcase repositories, stand-ins for upload and mail. It refuses testers and Builders that are not on this machine | The same |

## 13. Machines

Everything stays on the disk; no RAM disk (`scratch=disk`), except in comparisons with `scratch=tester` (section 4). Skipping a case's own disk syncs
(`shell_overlay_volatile`) counts as disk.

| | func45 (shared) | New tester |
|---|---|---|
| Cores, RAM | 16 vCPUs, 31 GB | 8, 16 GB |
| Used by | Builder, developers' tests, regression | Regression only |
| Configuration | `conf/tester_func45_add.conf`, appended to its `tester.conf` | `conf/tester_8core_16gb.conf` |
| Regression cases at once | 27 (`max_per_tester` in the run's conf; with `regression_scheduling=fleet` 24 and 30 were slower in debug, 27 December 2026), of 30 for everybody (`max_concurrent_tests`) | 8 (`max_concurrent_tests`) |
| No new case under | 11,264 MB of available memory | 5,120 MB |
| A case is ended and run again under | 7,168 MB | 3,072 MB |
| No new case under | 40 GB of free disk | 40 GB |
| Old crash archives go under | 60 GB of free disk | 60 GB |
| The disk counts as slow from | 10 s for a synced 4 KB write, 0.5 s for a run alone | The same |

All testers name the same test image by its content (`docker_test_image=cubridci/cubridci@sha256:...`): the tag moves, and
every start of a tester pulls it. A case's answer names its image, and the run's report says when they differ.

The numbers are start values for round 2, which measures several levels. They come from the performance
work on func45 (`docs/perf/PLAN.md`):

- **Memory sets the number of cases, not the cores.** Half the cases need more than 0.6 GB at their peak, the
  largest measured one 4.3 GB. 16 cases together took at most 16 GB, and the total can rise by several GB within
  seconds. A whole release suite needs only about 13 core-hours.
- **The disk needs room at the start.** The longest cases start first and together. One case writes up to
  64 GB, 15 cases 20 GB or more. A machine should have 200 GB free before a full run.
- **What the storage writes without a pause sets the pace.** A case writes 0.6 to 0.7 GB on average, most of it the volumes
  of its databases, which are formatted and soon deleted again; 24 cases write 200 to 400 MB/s. On func45 the same cases
  came at 34 a minute in the evening and at 20 to 22 in the night of 24 December 2026, when the storage under it wrote only 160 MB/s.
  Settings of the machine did not change that: a file system of its own for the cases' files and a longer write-back
  (`vm.dirty_*`) brought nothing, because 31 GB of memory cannot hold the databases of 24 cases until they are deleted.
  Faster storage would, or a compressing volume under Docker's data and the work directory: such volumes shrink about 100 to 1.
- One tester process on func45 serves developers and the regression, because only then do its limits hold for
  the sum of both. A second process there would count its own cases only.

**Root settings** (`qahome/bin/tester_root_setup.sh check|apply|undo`, run once per machine):

- `kernel.core_pattern=core` and `kernel.core_uses_pid=1`, also at boot. This holds for the whole host:
  developers' shell runs on it then find cores too. `abrt-ccpp` is switched off before that, because it sets the
  pattern when it starts and when it stops.
- The account QAHome logs in to, with CTP, `JAVA_HOME`, `dos2unix`, and an `ERROR_BACKUP` the tester's user can
  write to. A nightly cleanup of the directories (`AUTO_*`) that the analysis unpacked, 3 days after it last unpacked or
  wrote in them (`-cmin +4320`: tar gives what it unpacks old modification times): they belong to that account.
- A nightly `logrotate` for builder-tester's own logs (`qahome/conf/logrotate.conf`), which nothing else cuts.
- The tester's user in the group `docker`.
- A memory group (`/sys/fs/cgroup/memory/qahome_regression`, also at boot) whose memory Linux does not put into the swap
  file. `start_tester.sh` and `start_builder.sh` go into it. Without it 215 MB of func45's tester lay in the swap file; behind
  a very slow disk Java then stood still for almost four minutes, in which the tester neither answered nor watched the memory.
- Only on a new tester: huge pages on request only (a server takes 590 MB instead of 765 to 855), and the
  firewall rule for the Builder.

`undo` puts the settings, the files and the firewall back. It names every step that fails, and can run again then. It
also names what stays: the account and its files, the group `docker`, `dos2unix`, the way into the account's home, and
CTP's lines in its `.bash_profile`, which the analysis of older crashes still needs.

On a new tester the tester runs as the account QAHome logs in to. func45's tester runs as another user, so
there the archives go to that account's `ERROR_BACKUP` through the group. Each tester's configuration names the address
QAHome reaches it at (`regression_ssh_host`, section 8).
