# QAHome's shell regression in Docker: runbook

For the people who look after QAHome and builder-tester. How to set it up, how to see that a day went well, and what to
do when it did not. Why it is built this way is in the design, `QAHOME_REGRESSION.md`.

This text describes the state after the switch from the regression VMs. Messages are quoted from the code of commit
71a81197 (24 December 2026).

| You want to | Go to |
|---|---|
| React to a mail, or to something odd in QAHome | [1. Something is wrong](#1-something-is-wrong) |
| Know what runs where | [2. What runs where](#2-what-runs-where) |
| Set it up | [3. Deploy](#3-deploy) |
| Know what a normal day looks like | [4. The daily run](#4-the-daily-run) |
| Look up a message | [5. Messages](#5-messages) |
| Pause, cancel, run again, add a tester, free disk space ... | [6. Common jobs](#6-common-jobs) |
| Handle a machine that is down | [7. When a part is down](#7-when-a-part-is-down) |
| Go back to the VMs | [8. Back to the VMs](#8-back-to-the-vms) |
| Find a log | [9. Logs and files](#9-logs-and-files) |
| Know what it cannot do | [10. Limits](#10-limits) |

**Words used here**

| Word | Meaning |
|---|---|
| Run | One test of one build in one category: `shell` (release build) or `shell_debug` (debug build). One queue message makes one run |
| Message id | The name of a run, like `261224-121427-845-000001`. It is in every mail and names the run's directory |
| Controller | The account that takes the messages: `shell_ctrl@192.168.1.104`, with CTP in `~/CTP` |
| Consumer | CTP's `start_consumer.sh` on the controller. It starts one runner for each message |
| Runner | The Java program that does one run. It lists the cases, gives them to the Builder and writes the results to QAHome |
| Builder | The scheduler of builder-tester, port 8089 on func45 (192.168.2.154). Its page for people is `http://192.168.2.154:8091` |
| Tester | The program that runs cases in containers, port 8090: one on func45, one on each new machine |
| Request | A list of cases that the runner gives to the Builder, like `req_20261224_121439_d742`. A run makes several, one after the other |
| System fault | A case ended without a result that can be trusted, because of a machine: disk full, container killed, tester gone. It is not a failure. The case runs again, on another tester if there is one |
| Not tested | A case that met a system fault at least four times, or that no tester could run for two hours. It has no row in QAHome, and the run's test rate stays under 100% |
| Alone | A failed case runs again, with little else on the tester, until it passes, but not more than twice. The last result counts |

---

## 1. Something is wrong

### 1.1 First look

On the controller (`ssh shell_ctrl@192.168.1.104`):

```
cat ~/CTP/common/sched/status/STATUS.TXT                                # the run that goes on now; no such file: none
tail -n 20 ~/CTP/result/shell_docker/current_runtime_logs/runtime.log   # what the newest run says
ls -td ~/CTP/result/shell_docker/[0-9]*/ | head -n 4                    # the last runs, newest first
cat ~/CTP/result/shell_docker/<message id>/report.txt                   # the report of a run; no such file: it is not over, or was refused at once
tail -n 20 ~/CTP/result/shell_docker/<message id>/runner.log            # the log of that run; runtime.log is a link to the newest one
```

On func45 (`ssh jun2@192.168.2.154`), one line for each tester. Put all testers of the `testers=` line into the address,
with commas:

```
curl -s 'http://127.0.0.1:8089/testers?ips=192.168.2.154:8090' | jq -r '.testers | to_entries[] | "\(.key): " + (.value |
  if .error then "NO ANSWER: \(.error)"
  else "\(.status), code \(.code.fingerprint), \(.regression.workDirFreeMb) MB free, disk ok \(.regression.diskOk), slow \(.regression.disk.slow), crash links to \(.regression.address.user)@\(.regression.address.host)",
    (.regression | .cores, .crashes, .disk, .address | .problem // "" | select(. != "") | "PROBLEM: " + .) end)'
```

Good is one line for each tester and no line with `PROBLEM` or `NO ANSWER`:

```
192.168.2.154:8090: healthy, code d31f3892ae52, 215000 MB free, disk ok true, slow false, crash links to shell@192.168.2.154
```

What the Builder works on:

```
curl -s http://127.0.0.1:8089/status | jq '{active: [.activeTasks[]?.taskId], waiting: .queuedTaskIds, atOnce: .maxConcurrentRequests}'
```

### 1.2 What do you see?

| You see | It means | Go to |
|---|---|---|
| Mail `... in Docker stopped with work left (runner exit 3)` | The run cannot go on at the moment. It tries again by itself | 1.3 |
| Mail `... in Docker stopped with work left (runner exit N)`, N is 5 or above 128 | The runner died. It is started again by itself and goes on where it was | 1.3 |
| Mail `... in Docker needs a look (runner exit 0, ...)` | The run is over and in QAHome. The report has a line you should read | 1.4 |
| Mail `... in Docker did not start`, or `... needs a look (runner exit 1, ...)` | The message, the package or a setting is wrong. QAHome has nothing of the run and says `NO RESULT (ENDED)` | 1.5 |
| Mail `... needs a look (runner exit 2, ...)` | No case could be tested, or too few. No failure page in QAHome | 1.6 |
| Mail `... needs a look (runner exit N, started again 10 time(s))`, N is 3, 5 or above 128 | The run gave up part way | 1.7 |
| Mail `... needs a look (runner exit 4, ...)`, or a complete run has no failure page | The results are in QAHome. The import is missing, or only half of it is there | 1.8 |
| QAHome says `NO RESULT (OR RUNNING)` for hours | The run waits, or nobody took the message | 1.9 |
| Test rate under 100% | Some cases were not tested | 1.10 |
| Many more failures than the day before | A bad build, or a tester that makes cases fail | 1.11 |
| The run does not move, or takes too long | | 1.12 |
| A rerun stays open, or ends with `ERROR` | | 1.13 |
| A crash link opens nothing, or **Analyze Failure** fails | | 6.8 |
| A machine is down | | 7; the same one again and again: 7.9 |

No mail is not a proof that all is well. A run that waits for its package, a tester or QAHome's database says nothing
for up to two hours, one that waits in the Builder's queue for up to 24 hours, and a consumer that is not running never
says anything. The last lines of `runtime.log` tell you what a silent run waits for. The short morning check is in 4.3.

### 1.3 Mail "stopped with work left"

The runner is started again after 1, 2, 3 ... 10 minutes, ten times at most. Nothing is lost: the results so far are on
disk, on the controller and at the Builder. Each start waits up to two hours for what is missing. So a run can hold on
for almost a day, and the messages behind it wait. The next mail comes when the run ends.

The line `Why:` in the mail has the reason. It is also at the end of the run's `runner.log` (1.1):

| `Why:` says | Do this |
|---|---|
| `no usable tester for 120 min: ...` | 7.2, and 7.1 when it goes on with `the Builder does not answer` |
| `the package ... is not there: ...` | The package store does not answer: 7.6 |
| `no case plan of ...: ...` | With `cannot be fetched now`, `cannot be resolved` or `another fetch there goes on`: the Builder gets nothing from GitHub, 7.7. Else 7.1 |
| `QAHome's database is away: ...`, `QAHome's database took no write for 120 min (...)` | 7.4. When the database is back the run ends by itself |
| `QAHome does not have every row of the run: ...` | The database refused some rows. The next start writes them. If that has not helped twice, the run is imported with the gap, and the report says so |
| `the ledger cannot be written (...)` | The controller's disk is full: `df -h ~`, free some space |
| A Java error (exit 5) | Keep the log and give it to the developers of builder-tester. The restart often helps |
| Nothing: the mail has `no report yet`, or an old report, and the runner's exit is 137 | It was killed. `runner.log` has a line with `OutOfMemoryError`: its own limit was too low. Set `runner_heap=2g` in `conf/shell_docker.conf`, then stop and start the consumer (6.1). No such line: most often the kernel did it for memory: `free -m`, `dmesg \| tail` on the controller |
| Nothing, but the log ends with `another runner works on ...: stopping` | Two runners for one run, for example `--resume` by hand while the consumer has the same message. `ps -ef \| grep '[q]ahome_runner.jar'`, and end the one you started by hand |

### 1.4 Mail "needs a look (runner exit 0"

The run is complete and in QAHome. The mail came because the report has one of these lines. Each is explained in 5.2:
`Not tested: ` with a number, `Not run alone:`, `Crash on a tester that was not healthy`, `Crash without an archive`,
`Tester ...:`, `Left out ...:`, `Configuration:`, `Write given up`, `Accounting problem`; or because the runner had to
be started again (`started again K time(s)` in the title); or because CTP was replaced
(`This CTP lost the changes of ...`): then the reruns don't work, 3.4, step 2.

### 1.5 The run did not start (`did not start`, or exit 1)

QAHome has nothing of this run, and waiting would not have helped. The mail says why, in its first line or behind
`Why:`. The same is in the run's log. A run without a directory has only a line in the consumer's log:

```
tail -n 5 ~/CTP/result/shell_docker/<message id>/runner.log
grep 'no configuration' ~/nohup.out | tail -n 1
```

| It says | Do this |
|---|---|
| `the package ... is not there: HTTP 404` | The store said so for ten minutes: 7.6 |
| `no case plan of ...: ... cannot be fetched: ...` | GitHub does not have this testcase commit: 7.7 |
| `no case plan of ...: ... No exclusion list ... at ...` | `exclude_file` in `conf/shell_docker.conf` names a file that this testcase commit does not have. Was it moved or renamed? |
| `no runner ...` | CTP was replaced and the new parts are gone: 3.4, step 2 |
| `no configuration ...` (no mail comes for this one) | The same |
| `BUILD_SCENARIOS=...: only shell and shell_debug run here`, `BUILD_TYPE=coverage: ...` | The message belongs to another queue. Whoever sent it must use one whose consumer can run it; for coverage that is `run_shell` on a VM |
| `CTP has lost message ...` | The consumer was stopped in the first seconds of the run, and then another queue of its line had its turn, which empties CTP's message file. Send the message again (6.4). Its build: `grep -a 'MSG_ID=<message id>' ~/nohup.out \| grep -aoE 'BUILD_(ID\|SCENARIOS)=[^ ]+' \| sort -u` |
| `cannot start: ...` | The message or `conf/shell_docker.conf` is wrong: 5.4 |

When the cause is gone, run the build again (6.4).

### 1.6 Nothing or too little could be tested (exit 2)

`Why:` says `no case could be tested` or `only N of K cases could be tested, less than import_min_percent (50)`. The
other cases met system faults until the runner gave up. QAHome has the rows but no import, because that would make a run
with hardly any results the newest one of its build. The comment of the run begins with `Not imported by the runner:`.

The report's `System fault, Nx: ...` lines say what was wrong; look the reason up in 5.5. Repair it, then run the build
again (6.4). If the reason is `no image of the build: ...` on every tester, the package itself may be broken: try to
install it by hand.

You want the few results in QAHome all the same? 6.3 says how.

### 1.7 The run gave up part way (exit 3, 5 or above 128, started again 10 times)

QAHome has the results so far (`shell_main: none yet` in the report: it has none). The run is not imported, so it has no
failure page. Repair the cause (1.3), then go on with the run (6.3). That works for 14 days.

### 1.8 The import did not go through (exit 4)

All results are in QAHome's database, only the last step is missing. The runner has called it again and again for two
hours.

| `Why:` says | Do this |
|---|---|
| `the import did not go through for 120 min (...)` | QAHome's web server was away, or its answer in the brackets says what is wrong. Repair it (7.5), then go on with the run (6.3), not by hand as the text says: the runner looks first whether QAHome has the import, so it never imports twice |
| `QAHome's import stopped half-way ...` | The list of failures in QAHome is not complete. For example, the web server was restarted while the import ran. See below |
| `feedback_notice_qahome_url is not set` | 3.4, step 3. Then 6.3 |

**An import that stopped half-way** has to be deleted first, because QAHome refuses a second one. Somebody who may write
to QAHome's database does this, with the number behind `shell_main:` in the report:

```
select id, num_new_fail from verify_main where src_id=<number> and src_tb='shell_main';     -- good: one row, num_new_fail is NULL
delete from verify_item where main_id=<that id>;
delete from verify_main where id=<that id>;
```

`num_new_fail` has a number: stop, the import is complete. Two rows: 5.2, "imported this run N times". After the two
deletes go on with the run (6.3).

### 1.9 QAHome has no run for a build

1. On the controller, look at `STATUS.TXT` (1.1).
   - It names this build: the run waits. `tail -n 3` of `runtime.log` says for what. `waiting for ...`: go to section 7;
     after two hours the run stops and tries again, and a mail comes (1.3).
     `the request waits for others in the Builder's queue`: 1.12.
   - It names another build: messages are done one after the other. Wait.
   - No such file: go on with 2.
2. Is the consumer there, and with the right script? `ps -u $USER -f | grep '[s]tart_consumer.sh'` must show the line
   of 3.4, step 5, with `run_shell_docker`. Nothing there: start it (6.1).
3. The consumer is there and idle: the message never came, or somebody deleted it. QAHome's page
   `monitor/activeTest.nhn?buildId=<build>` lists the messages of a build that still wait. Nothing there: look at the
   producer (`message@192.168.1.91`), or send the message by hand (6.4).

### 1.10 The test rate is under 100%

This is how QAHome shows cases that were not tested. They are named with their reason in the report (`Not tested: N`)
and in the comment of the run. Look the reason up in 5.5 and repair it.

The run cannot be completed later, because QAHome takes one import for a run. If the missing cases matter, run the build
again (6.4). If the same few cases are missing every day, or a reason says `on 2 tester(s)` or more, the case itself may
break the tester, for example by filling its disk or its memory: tell the developers of builder-tester.

A test rate under 100% **and** no failure page: the run is still going on, or it gave up (1.7).

### 1.11 Many more failures than usual

A failure is only recorded when the machine was healthy while the case ran, and when the case failed twice more,
alone. (Crashes and timeouts are recorded at once, as on the VMs; a timeout beside a slow disk the second time.) So first
think of the build.

1. Compare with the other category and the build before. Do the same cases fail? Do they fail with the same text? Until
   a case has passed once in Docker, **Show Pass Log** shows its last pass on a VM. Other paths there
   (`/home/shell/CUBRID`, in Docker `/root/CUBRID`) mean nothing.
2. Read the report. Which of these are there?
   - `Not run alone: N failed case(s): ...`: these N did not get both of their further runs and count from the last one they
     had, so some may be wrong. It happens when hundreds of cases fail (the time for runs alone is 4 hours) or when no
     tester was left.
   - `Disk of ...: slow at` many looks, or many `System fault` lines: the tester had a bad day.
3. Press **Rerun** in QAHome for five of them. They pass: the case is unsteady, or the tester makes it fail. Keep the
   case name, the build and both texts for the developers of builder-tester.
4. Do all wrong failures come from one tester? QAHome shows the node of each case. Take that tester out (6.5).

### 1.12 The run does not move, or takes too long

While cases are open, `runtime.log` gets a `progress:` line every 5 minutes. `SUITE` cases wait for their first run,
`ALONE` cases for their second or third one, `DONE` cases have their end.

| You see | It means | Do this |
|---|---|---|
| `DONE` grows | It works | Wait. The usual times are in 4.1 |
| `the request waits for others in the Builder's queue` | A developer's full suite is first, because only one big request runs at a time. Small requests do not hold the run up, nor the run them | Wait. The Builder's page shows which requests run and how far they are, but not whose they are: if it takes too long, ask the developers. After 24 hours the run gives up its open cases; no mail comes before |
| `in flight N`, `DONE` stays the same | A few long cases are left | Wait. A case ends after 60 minutes at the latest, one that usually takes more than 20 after 120 |
| `DONE` grows slowly, and a tester runs fewer cases than it may | In the first hour that is normal: the longest cases come first and need the most memory, so memory sets their number (`concurrency.hostPressure.paused` in the tester's `/health`). Later its disk is slow, and it holds back new cases until fewer than 4 run: `[DiskProbe]` in its log (5.8) | Wait. In every run: `regression_disk_slow_ms` in its settings must be 10000, as in `qahome/conf` |
| `ALONE=N` goes down slowly | Failed cases run one at a time on each tester | Wait. It ends when they have run for 4 hours; time in which they wait for a slow disk does not count |
| `writes waiting N (...)`, N grows | QAHome's database does not take the rows | 7.4 |
| `waiting for ...` | Something is missing at the start or the end of the run | Section 7 |
| `the disk of every tester is slow: ...`, `the disk of every tester that can take them is slow: ...` | Failed cases, or cases with a system fault, wait for a faster disk, 30 minutes at most. The second: other testers have a quick disk, but the cases met a system fault there | Nothing |
| `start K of 10 again in S s` | The runner stopped and starts again soon | 1.3 |
| No new line for 10 minutes and none of these | The runner may be gone: `ps -ef \| grep '[q]ahome_runner.jar'` | Not there, and no consumer either: start the consumer (6.1), the run goes on. There, but silent: keep `jstack <pid>`, then stop and start the consumer |

### 1.13 A rerun stays open, or ends with ERROR

Reruns are done by the same consumer, between two runs. While a daily run goes on, they wait. That is as before.
New is that a case also waits while the disk of its tester is slow, 30 minutes at most (`[DiskProbe]` in the tester's log, 5.8).

`ERROR` says nothing about the product. The note beside it gives the reason; the list is in 5.7.

---

## 2. What runs where

```
message@192.168.1.91              sends a message for each daily build: shell_debug, shell
   |   queue QUEUE_CUBRID_QA_SHELL_LINUX
   v
controller                        start_consumer.sh -> run_shell_docker.sh -> runner (Java)
shell_ctrl@192.168.1.104               |                       |                  |
                                       | cases, results        | rows             | import, once at the end
                                       v                       v                  v
func45 = 192.168.2.154            Builder :8089          QAHome's database   QAHome's web server
                                       |                 192.168.1.86:33080  192.168.1.86:8080
                                       v                                          |
testers                           tester :8090 on func45                          | "Analyze Failure" logs in by SSH
                                  tester :8090 on each new machine  <-------------+ (port 22, account shell)
```

| Part | Machine and account | Settings | Start and stop |
|---|---|---|---|
| Consumer and runner | `shell_ctrl@192.168.1.104` | `~/CTP/conf/shell_docker.conf` | 6.1 |
| Builder | func45, `jun2` | `~/cubrid-testtools/CTP/builder_tester/conf/builder.conf` | `bin/start_builder.sh`, `bin/stop_builder.sh` |
| Tester, shared with the developers | func45, `jun2` | `~/cubrid-testtools/CTP/builder_tester/conf/tester.conf` | `bin/start_tester.sh`, `bin/stop_tester.sh` |
| Tester only for the regression | new machine, `shell` | `~/bt_settings/tester.conf` | `bin/start_tester.sh ~/bt_settings/tester.conf`, `bin/stop_tester.sh` |
| Packages of the builds | `http://192.168.1.91:8080/REPO_ROOT/store_01/` | | not ours |

The Builder and the tester on func45 also serve the developers. Stop them only when nothing runs (3.2, step 4), and tell
the developers first.

Start them only from a **login shell** of `jun2`: log in by SSH and type the command, or `ssh jun2@192.168.2.154 "bash -lc '...'"`.
Its `.bash_profile` sets `GITHUB_TOKEN`. Without the token the regression runs as always and every check of 1.1 is good,
but each developer's request for a commit that the Builder has to compile ends with `Build failed`. This happened on
24 December 2026.

---

## 3. Deploy

Builder and testers first, then the controller. All parts must come from the same commit.

### 3.1 What you need first

| Value | Where it is | Where it goes |
|---|---|---|
| QAHome's database (`feedback_db_*`), import address (`feedback_notice_qahome_url`), mail (`owner_email`) | On the controller, the template of the VM runs: `~/CTP/conf/shell_template_for_shell.conf` if it is there, else `~/CTP/conf/shell_template.conf` | `conf/shell_docker.conf`, same names |
| Which cases are left out | Same file: `testcase_exclude_from_file`, `testcase_exclude_by_macro` | Compare with `exclude_file` and `exclude_macro` of `conf/shell_docker.conf`. If they differ, take the live values |
| CUBRID's settings for the tests: the lines that start with `default.cubrid.`, `default.ha.`, `default.cm.`, `default.broker1.`, `default.broker2.` or `default.brokercommon.` | Same file. **Never take a line that starts with `default.ssh.`**: one of them is a password | The last part of `conf/shell_docker.conf`, in place of the lines there. Lines like `env.<worker>.cubrid. ...` are for one VM only: if there are any, ask why before you leave them out. Keep `default.cubrid.inquire_on_exit=3` even if the template does not have it: the VMs run with it |
| Character set and big directory of the cases | Same file: `cubrid_db_charset`, `large_space_dir` | `case_env.CUBRID_CHARSET` (without it `en_US`, as CTP's own default) and `case_env.TEST_BIG_SPACE` (a directory inside the container) of `conf/shell_docker.conf` |
| Crashes that are not reported | On a VM worker: `echo $CTP_CORE_EXCLUDE_FILE` | Not set: nothing to do. A file: copy it to the controller and set `core_exclude_file` to its path |
| The password QAHome uses for the test machines | `default_ssh_pwd` in QAHome's `constant.properties` | Password of the account `shell` on each tester |
| Read access to `CUBRID/cubrid-testcases-private-ex` on GitHub | The owner of the GitHub account for tests | `~/.netrc` of the tester's account, readable for the owner only |

### 3.2 Builder and tester on func45

Steps 1 to 4 as `jun2`, step 5 as root.

**Step 1. Keep what is there.**

```
cd ~/cubrid-testtools
C=<commit to deploy>
B=~/bt_settings/before_$(date +%Y%m%d_%H%M); mkdir -p $B
git status --short | grep -v '^??'         # good: only conf/builder.conf and conf/tester.conf
git rev-parse HEAD > $B/commit
cp -p CTP/builder_tester/conf/builder.conf CTP/builder_tester/conf/tester.conf CTP/builder_tester/lib/builder-tester.jar $B/
cp -a CTP/builder_tester/build $B/build
echo $B
```

Other files changed: stop, somebody works in this tree. Never use `git stash` here, it holds the owner's old work.

**Step 2. Get the new code, keep the local settings.**

```
git fetch origin
git diff HEAD $C -- CTP/builder_tester/conf/builder.conf CTP/builder_tester/conf/tester.conf \
    CTP/builder_tester/qahome/conf | grep -E '^(\+\+\+|[+-][^+#-])'
```

Good: nothing but names of files (`+++ b/...`). Other lines are settings that changed in the new version. No step below
takes them over:

- of `builder.conf` and `tester.conf`: put them into the two files by hand after the next block;
- of `tester_func45_add.conf`: put them into func45's `tester.conf` by hand, too;
- of `tester_8core_16gb.conf`: into `~/bt_settings/tester.conf` of each new tester;
- of `shell_docker.conf`: into the controller's `~/CTP/conf/shell_docker.conf` (3.4, step 2, names them again).

```
git checkout -- CTP/builder_tester/conf/builder.conf CTP/builder_tester/conf/tester.conf
git merge --ff-only $C
cp -p $B/builder.conf $B/tester.conf CTP/builder_tester/conf/
```

Only the first time, the settings of the regression:

```
sed -i '/^tc_checkout_mode=/d' CTP/builder_tester/conf/tester.conf                       # the next line brings it again
cat CTP/builder_tester/qahome/conf/tester_func45_add.conf >> CTP/builder_tester/conf/tester.conf
grep -E '^[a-z]' CTP/builder_tester/conf/tester.conf | cut -d= -f1 | sort | uniq -d      # good: nothing
```

A key that this prints is there twice, and the last one counts: delete the other line. Also only the first time, the test image
by its content instead of a name that moves (3.3 says why):

```
I=$(docker image inspect --format '{{index .RepoDigests 0}}' cubridci/cubridci:test_rl8.10); echo "$I"     # good: cubridci/cubridci@sha256:...
sed -i "s|^docker_test_image=.*|docker_test_image=$I|" CTP/builder_tester/conf/tester.conf CTP/builder_tester/conf/builder.conf
grep ^docker_test_image= CTP/builder_tester/conf/tester.conf CTP/builder_tester/conf/builder.conf        # good: two lines with sha256
```

**Step 3. Compile.** The programs that run keep the old code until they are started again.

```
bash CTP/builder_tester/bin/compile.sh | tail -n 3                                       # good: Compilation successful!
cat CTP/builder_tester/build/com/navercorp/cubridqa/builder/build_stamp.properties       # the fingerprint of the new code
```

**Step 4. Start again when nothing runs.** A restart ends every request that runs.

```
curl -s http://127.0.0.1:8089/status | jq -c '[(.activeTasks | length), .queuedRequests]'   # good: [0,0]
cd CTP/builder_tester/bin && bash stop_tester.sh && bash stop_builder.sh && bash start_builder.sh && bash start_tester.sh
tr '\0' '\n' < /proc/$(cat builder.pid)/environ | grep -c '^GITHUB_TOKEN=.'                  # good: 1
```

`0`: this was not a login shell (2). Log in again and repeat the step.

Good: `Builder started (pid ...)` and `Tester started (pid ...)`. These lines also come when the program ends a second
later, so look once more after 20 seconds with the tester check of 1.1. Good: `healthy`, the fingerprint of step 3, and
`crash links to shell@192.168.2.154`. No answer: the last lines of `bin/tester_output.log` and `bin/builder_output.log`
say why.

The VM tester in the container `bt_vm_sim` gets the new code with `bash ../vm_sim/refresh_tester.sh`.

**Step 5. The settings that need root**, once for each machine:

```
S=/home/jun2/cubrid-testtools/CTP/builder_tester/qahome/bin/tester_root_setup.sh
bash $S check --account shell --tester-user jun2
bash $S apply --account shell --tester-user jun2
bash $S check --account shell --tester-user jun2          # once more: does every setting hold?
```

`check` changes nothing. `apply` asks for the password of `shell` (3.1), so run it at a terminal. What it does:

- Core files stay where the case ran: `kernel.core_pattern=core`, `kernel.core_uses_pid=1`. This holds for the whole
  machine. A developer's shell test that crashes a server then leaves a core and fails, as on the VMs. The service
  `abrt-ccpp`, which would change that back, is switched off.
- The account `shell` for QAHome's logins, with CTP, and `/home/shell/ERROR_BACKUP`, which `jun2` can write to.
- A nightly job that deletes what the analysis unpacked, 3 days after the analysis last unpacked or wrote in it (15 days before F240; `check` names the old line,
  `apply` replaces it). The archive stays, so a later "Analyze Failure" unpacks it again.
- A nightly job that starts builder-tester's own logs anew when they are larger than 500 MB, and keeps two old ones.

Good: every line of the last `check` starts with `ok` or `note`, and it ends with `Nothing is missing.` It cannot repair
three things, which stay `MISSING`: too little free disk (200 GB), too little swap (4 GB), a clock that is not
synchronised.

`bash $S undo` puts the settings back; the lines with `stays:` name what it leaves, like the account and its files.
After a line with `FAILED`, repair the cause and run `undo` again.

### 3.3 A new tester (8 cores, 16 GB)

The machine: Rocky Linux 8 as func45, one big disk for everything with 200 GB free (Docker's data-root too), its XFS
made at that size (one that is grown from a small image keeps a journal of 10 MB, as func45's; step 2 names it), 4 GB of
swap, a synchronised clock, Docker, git and the Java 8 JDK (`java-1.8.0-openjdk-devel`). It must reach the Builder's
network, `192.168.1.91:8080`, `github.com`, Docker Hub once, and `jira.cubrid.org` if crashes are reported from QAHome.

Its storage must write 200 MB/s for minutes, not only into a cache. Look before the machine is in use, for the test keeps
the disk busy until all is written:

```
dd if=/dev/zero of=/home/dd.test bs=16M count=2560 oflag=direct conv=fdatasync; rm /home/dd.test     # 40 GB: at most 200 s
```

**As root:**

```
scp jun2@192.168.2.154:cubrid-testtools/CTP/builder_tester/qahome/bin/tester_root_setup.sh /root/
bash /root/tester_root_setup.sh apply --account shell --new-tester --builder 192.168.2.154 --dir /home/shell/builder-tester/CTP/builder_tester
```

Good: as in 3.2, step 5. With `--new-tester` it also sets huge pages to `madvise` and opens port 8090 for the Builder in
firewalld. The tester runs as the same account that QAHome logs in to.

**As `shell`, in a new login** (the group `docker` counts from the next login on):

```
docker info --format '{{.DockerRootDir}}'                                       # good: a directory on the big disk
docker pull <func45's test image, see below> && docker tag <the same> cubridci/cubridci:test_rl8.10
GIT_TERMINAL_PROMPT=0 git ls-remote https://github.com/CUBRID/cubrid-testcases-private-ex refs/heads/develop    # good: one line
git clone https://github.com/CUBRID/cubrid-testcases-private-ex ~/cubrid-testcases-private-ex
git clone <repository of func45's code> ~/builder-tester && git -C ~/builder-tester checkout <commit of the Builder>
bash ~/builder-tester/CTP/builder_tester/bin/compile.sh | tail -n 3             # good: Compilation successful!
mkdir -p ~/bt_settings && cp ~/builder-tester/CTP/builder_tester/qahome/conf/tester_8core_16gb.conf ~/bt_settings/tester.conf
```

(Take the whole repository: compiling needs files outside `builder_tester`. `~/cubrid-testtools` in this account is CTP
for QAHome's analysis. Leave it alone.)

**The same test image everywhere.** `cubridci/cubridci:test_rl8.10` is a name that moves: each start of a tester pulls the
newest image with it. Testers started on different days would run the cases in different systems. So every tester names the
image by its content. As `jun2` on func45:

```
grep ^docker_test_image= ~/cubrid-testtools/CTP/builder_tester/conf/tester.conf      # good: cubridci/cubridci@sha256:...
```

Use it in the line `docker pull` above and set `docker_test_image=` to it. (The `docker tag` is for `core_gdb.sh`, 6.8.)
When the images differ all the same, the run's report says so (5.2).

For a newer image, on func45:

```
docker pull cubridci/cubridci:test_rl8.10
docker image inspect --format '{{index .RepoDigests 0}}' cubridci/cubridci:test_rl8.10      # another one than above: there is a newer image
```

Between two runs, set it as `docker_test_image=` on every tester, on func45 in `builder.conf` too (developers' tests get it as
well). On the others do the `docker pull` and `docker tag` with it. Then start Builder and testers again (3.2, step 4).

In `~/bt_settings/tester.conf` set `regression_ssh_host=<address of this machine>`, the one QAHome's web server reaches.
Without it the crash links name what the machine's own name stands for, often `127.0.0.1`. Leave the line
`cubrid_src_dir` in: the tester does not start without it, but the directory need not exist. Then:

```
bash ~/builder-tester/CTP/builder_tester/bin/start_tester.sh ~/bt_settings/tester.conf
(crontab -l 2>/dev/null; echo '@reboot sleep 60; bash -l $HOME/builder-tester/CTP/builder_tester/bin/start_tester.sh $HOME/bt_settings/tester.conf >> $HOME/bt_settings/start.log 2>&1') | crontab -
```

**Check from func45** with the command of 1.1 and the new address. Good: `healthy`, the same fingerprint as func45's
tester, more than 200,000 MB free, `crash links to shell@<address of this machine>`, no `PROBLEM`.

**Check with real cases** (3.5, with this tester in `testers=`). Then add it to `testers=` on the controller (6.5).

The Builder's own list of testers needs no change: the runner names the testers in every request. A tester that is not
in the Builder's list never gets developers' tests.

### 3.4 The controller

As `shell_ctrl@192.168.1.104`. Do steps 2 to 6 on one day: the consumer that runs now updates CTP from time to time, and
that removes the new parts again.

**Step 1. CTP must be `develop` of December 2026 or later.**

```
export CTP_HOME=~/CTP
grep -c TC_PIN_BRANCH ~/CTP/common/sched/init.sh; ls ~/CTP/common/ext/run_rerun.sh ~/CTP/common/lib/cubrid_jdbc.jar
df -h ~ | tail -n 1
```

Good: a number above 0, both files, and 5 GB of free disk (the runs of 14 days take about 3 GB). If the first two are
not good, update CTP first: `cd ~/CTP/common/script && ./upgrade.sh` (it keeps `conf`).

**Step 2. Put the new parts in.** This changes nothing for the consumer that runs now.

```
git clone <repository of func45's code> ~/regression-src        # the first time; later: git -C ~/regression-src fetch
git -C ~/regression-src checkout <commit of the Builder>
bash ~/regression-src/CTP/builder_tester/qahome/controller/apply.sh ~/CTP
```

Good, the first time:

```
built /tmp/qahome_runner.XXXXXX (<commit>)
conf/shell_docker.conf is the template: fill it in (QAHome's database, import URL, owner, testers)
applied to /home/shell_ctrl/CTP
```

`... nothing changed` means that CTP does not look as expected: step 1. The script can be run again at any time. It
keeps a `conf/shell_docker.conf` that is there, and says where that differs from this version's template:

```
conf/shell_docker.conf stays as it is. Where it differs from this version's template:
  alone_timeouts: yes, the template has no
```

Take over by hand what you have not set differently on purpose. An old value makes other results than the VMs'. The
script needs `javac`, `jar` and `unzip`.

**Step 3. Fill in `~/CTP/conf/shell_docker.conf`** with the values of 3.1 and `testers=`. It has a password: keep it
readable for the owner only. Write nothing behind a value, also no `# comment`. Then:

```
grep -E '^(builder_url|testers|feedback_db_(host|port|name|user)|feedback_notice_qahome_url|owner_email)=' ~/CTP/conf/shell_docker.conf
grep '^default\.' ~/CTP/conf/shell_docker.conf | cut -d. -f1,2 | sort | uniq -c
timeout 5 bash -c '</dev/tcp/<database host>/<database port>' && echo database port open
curl -s 'http://192.168.2.154:8089/testers?ips=192.168.2.154:8090' | grep -o '"status":"[a-z]*"'
```

Good: eight lines, each with a value; `default.broker1`, `default.cubrid`, `default.ha` and the like, but no
`default.ssh`; `database port open`; `"status":"healthy"` for each tester.

**Step 4. Check the chain** without QAHome (3.5).

**Step 5. The start file.** QAHome's **Test Machines** page starts `~/start_test.sh`, so it must hold the new command.
Look at it first (`cat ~/start_test.sh`) and keep the old one:

```
cp -p ~/start_test.sh ~/start_test_vm.sh
```

In the line of `QUEUE_CUBRID_QA_SHELL_LINUX`, change `-exec run_shell` to `-exec run_shell_docker` and add
`--without-sync`. Leave everything else as it is:

```
nohup start_consumer.sh -q QUEUE_CUBRID_QA_SHELL_LINUX -exec run_shell_docker --without-sync &
```

An account can have only one consumer, for all its queues: CTP refuses a second one (`ERROR: duplicated starting`). So when
the line names several queues, keep them all, and change only the script of this queue. It has the same place behind `-exec` as
the queue has behind `-q`:

```
nohup start_consumer.sh -q QUEUE_ONE,QUEUE_CUBRID_QA_SHELL_LINUX -exec run_one,run_shell_docker --without-sync &
```

As before, the consumer works on one message at a time: the runs of its queues wait for each other.

`--without-sync` keeps CTP from updating itself, which would undo step 2. You can leave it out once the changes of
`apply.sh` are in CTP's `develop`.

**Step 6. Change over.** Only when no run goes on, because a consumer that finds an open message goes on with it, and
the other script cannot do that.

```
ls ~/CTP/common/sched/status/STATUS.TXT                                       # good: No such file or directory
grep MSG_ID ~/CTP/common/sched/status/*                                       # good: nothing
cd ~/CTP/common/script && sh stop_consumer.sh
ps -u $USER -f | grep '[s]tart_consumer.sh'                                   # good: nothing
cd ~ && bash ~/start_test.sh
ps -u $USER -f | grep '[s]tart_consumer.sh'                                   # good: the line of step 5
grep start_consumer.sh ~/start_test_vm.sh                                     # good: no queue here that is not in that line
tail -n 3 ~/nohup.out                                                         # good: No build, while the queues are empty
```

### 3.5 Check the chain without QAHome

This gives a few cases to the Builder as a rerun does. Nothing goes to QAHome. While it runs, each tester named here
takes at most 4 tests in all, the developers' too, so use short cases. **Not while a daily run goes on:** the limit
holds from the moment the check is sent, so the run drains to 4 cases and stands until the check has had its turn
(seen once: a debug run fell from 20 cases at once to 4 while three repeats waited 16 minutes for a place). For a
check beside a run set
`alone_tester_max_tests=0` in the copy of the settings. On the controller:

```
export CTP_HOME=~/CTP
BUILD=<a daily build, like 11.5.0.3390-d0cfb4d>
TC=$(bash ~/CTP/common/script/read_tc_pin -b develop -e ${BUILD##*-} | awk '$1 == "cubrid-testcases-private-ex" {print $2}')
D=~/check/check-$(date +%y%m%d-%H%M%S); mkdir -p $D
cat > $D/cases.txt <<'EOF'
shell/_11_codecoverage/system_parameter/broker_file1/cases/broker_file1.sh
shell/_12_javasp/case_caution_04/cases/case_caution_04.sh
EOF
(umask 077; sed 's/^testers=.*/testers=192.168.2.154:8090/' ~/CTP/conf/shell_docker.conf > $D/shell_docker.conf)
MSG_ID=$(basename $D) BUILD_ID=$BUILD BUILD_SCENARIOS=shell TC_PIN_BRANCH=develop TC_PIN_CUBRID_TESTCASES_PRIVATE_EX=$TC \
  url=http://192.168.1.91:8080/REPO_ROOT/store_01/$BUILD/drop/CUBRID-$BUILD-Linux.x86_64.sh \
  java -jar ~/CTP/common/lib/qahome_runner.jar rerun $D/shell_docker.conf $D
cat $D/verdicts.tsv
grep -rhoE 'broker_port=[0-9]+' $D/results | sort | uniq -c
```

Good: the last log line is `[runner] DONE (exit 0)`, `verdicts.tsv` has a line with `PASS` for each case, and the last
command shows only the number of `default.broker2.BROKER_PORT` in `conf/shell_docker.conf` (13091): the cases ran with
CUBRID's settings of 3.1. `FAIL`: the texts are in `$D/results/<case>/`. `ERROR`: the reason stands beside it (5.7).

Put the address of the tester you want to check into the `sed` line. For a debug build use `BUILD_SCENARIOS=shell_debug`
and an address that ends with `-Linux.x86_64-debug.sh`. Take a new directory for each check, as the block does: a name
that was used before gives the old results again.

---

## 4. The daily run

### 4.1 A normal run

The producer sends two messages for a daily build, `shell_debug` first, then `shell`. They run one after the other. A
run goes through these steps, all in `runtime.log`:

```
[run_shell_docker] 2026-12-24 12:14:35 message 261224-121427-845-000001 build 11.5.0.3390-d0cfb4d shell continue=NO
2026-12-24 12:14:35 [runner] runner 67fe27a888, run of build 11.5.0.3390-d0cfb4d (shell, release), message 261224-121427-845-000001, ...
2026-12-24 12:14:35 [runner] testers: using [192.168.2.154:8090]
2026-12-24 12:14:38 [runner] plan: 3836 cases to run, 21 skipped by macro, 97 by the list; CTP df75ed59d03fbf3dfe59cd93401b011623a3f960
2026-12-24 12:14:39 [runner] shell_main 50905: 3836 to run, 21 skipped by macro, 97 by the list
2026-12-24 12:14:39 [runner] request req_20261224_121439_d742: 3836 cases in the suite on [192.168.2.154:8090]
2026-12-24 12:14:39 [runner] progress: {SUITE=3836, ALONE=0, DONE=0, NOT_TESTED=0}, in flight 3836, writes waiting 0
2026-12-24 12:19:49 [runner] progress: {SUITE=3817, ALONE=0, DONE=19, NOT_TESTED=0}, in flight 3817, writes waiting 0
...
2026-12-24 14:35:59 [runner] request req_20261224_121439_d742 (SUITE) ended done; {SUITE=0, ALONE=4, DONE=3832, NOT_TESTED=0}
2026-12-24 14:35:59 [runner] request req_20261224_143559_d247: 4 cases alone on [192.168.2.154:8090]
2026-12-24 14:50:51 [runner] every case has its end: {SUITE=0, ALONE=0, DONE=3836, NOT_TESTED=0}; writing what is left (1)
2026-12-24 14:50:52 [runner] rows: 3834 passed, 2 failed, 118 skipped, 0 duplicate rows; shell_main: 3836 planned, 3834 passed, 2 failed
2026-12-24 14:50:54 [runner] import http://192.168.1.86:8080/qaresult/shellImportAction.nhn?main_id=50905: HTTP 200 [Success] Data Import Complete! srcId=50905
[runner] IMPORTED (exit 0)
[run_shell_docker] 2026-12-24 14:50:54 runner exit 0
```

(From the first full run on func45. It was started by hand and wrote to a test QAHome; the message number and the import
address are written here as in a daily run.)

The first `[runner]` line ends with `CUBRID's settings {...}`: the `default.` lines of 3.1, which every case gets.
QAHome shows the results as they come, the first about 15 seconds after the start. The failure page is there after the
import.

The case numbers depend on the testcases of the build. On 11 December 2026 there were 3,953 cases: 3,835 run, 21 are
left out by their `LINUX_NOT_SUPPORTED` line and 97 by the exclusion list; the run above has one new case more. 88 of these
97 are `shell/_25_unstable` (`extra_excludes`). Some VM runs had them, others left them out by the live settings.

**How long it takes.** The first two full runs (24 December 2026, func45 as the only tester, 16 cases at once):

| Category | Time | Look at it after |
|---|---|---|
| `shell_debug` | 2 h 41 min | 4 hours |
| `shell` | 2 h 36 min | 4 hours |

With 27 cases at once and the fleet order (`regression_scheduling=fleet`, the setting since 27 December 2026, D171), func45
alone: `shell` (build 3515) 1 h 44 min until the suite's last case and 2 h 19 min with the repeats of failed cases at the end;
`shell_debug` (build 3643) 2 h 09 min and 2 h 22 min. The debug suite is held back by memory, not by the order.

The longest cases start first, so `DONE` grows slowly at the beginning: about 200 after half an hour, 650 to 700 after an
hour, 1,450 after an hour and a half, 2,100 to 2,500 after two hours. Each failed case runs again at the end, alone, once
or twice, which adds its own time.

### 4.2 Is it healthy right now?

| Look at | Good |
|---|---|
| `tail -n 2` of `runtime.log` | A `progress:` line, not older than 5 minutes, with a higher `DONE` than the one before |
| The same line | `writes waiting` below 20 and nothing behind it in brackets |
| `grep -c 'system fault, again' runtime.log` | A handful. Hundreds mean that a tester is broken |
| Tester check (1.1) | No `PROBLEM`, more than 60,000 MB free |
| `ps -u $USER -f \| grep '[s]tart_consumer.sh'` | The consumer, with `run_shell_docker` behind `-exec` |

### 4.3 In the morning

```
for d in $(ls -td ~/CTP/result/shell_docker/[0-9]*/ | head -n 2); do echo "== $d"; head -n 7 $d/report.txt; done
```

Good, for both runs of the day:

```
Run build 11.5.0.3390-d0cfb4d (shell, release), message 261224-121427-845-000001, testcases develop@85b418ba56, ...
Outcome: IMPORTED (exit 0)
shell_main: 50905
Planned: 3836 to run, 21 skipped by macro, 97 by the list
CTP: df75ed59d03fbf3dfe59cd93401b011623a3f960
Phases: {SUITE=0, ALONE=0, DONE=3836, NOT_TESTED=0}
Not tested: 0
```

Then look at the failures in QAHome as before. These cases behave differently than on the VMs, for a reason that is known
(state of December 2026). They need no new search:

| Case | On func45 |
|---|---|
| `_06_issues/_11_1h/bug_bts_5342` | Fails on builds before 11.5.0.3643, in release: an engine bug (CBRD-29158), which shows here more often than on the VMs |
| `_35_cherry/issue_21654_server_side_loaddb/stat_info` | Passes in release, but checks nothing: it looks at the counters of a load before there are any. The report names it (5.2) |
| `_06_issues/_24_1h/cbrd_25369`, `_35_cherry/issue_21654_server_side_loaddb/with_dml_1`, `_01_utility/_40_broker/_enhance_b2` | Fail now and then while other cases run beside them, and pass when they run again alone |
| `_06_issues/_17_1h/cbrd_20759/hide_cubrid_replay`, `.../hide_broker_log_runner` | Look every 0.05 s, with `ps`, for a program that lives 0.05 to 0.14 s and hides its password after its start. When the last look comes too early they see the password and fail, now and then also in every repeat. On the VMs 6 and 1 of 214 runs had to repeat them |
| `_35_cherry/issue_21654_server_side_loaddb/cbrd_23372`, `_06_issues/_24_2h/cbrd_25511`, `_06_issues/_24_1h/cbrd_25232`, `_06_issues/_25_2h/cbrd_26159`, `_06_issues/_25_2h/cbrd_26247`, `_06_issues/_25_1h/cbrd_26020`, `_06_issues/_11_2h/bug_bts_6327` | Look a moment too early for a lock, for the port of the CUBRID manager, or for a line of the broker's log. With 24 cases at once they fail now and then at first and pass when repeated |
| `_06_issues/_11_2h/bug_bts_5295` | The console says `python: command not found`. It changes nothing: the check that needs `python` (2) looks for an error in the output, where the program never writes one, so it cannot fail on the VMs either |
| `_06_issues/_26_2h/cbrd_26777`, `cbrd_27831` | Four checks more in debug than on the VMs: there the group may write to `$CUBRID` itself (mode 0775), and the cases leave these checks out. With that mode they do so here too |
| `_06_issues/_26_2h/cbrd_26777` | Gives a `createdb` through the CUBRID manager 30 s. On a slow disk with 24 cases starting at once that was not enough (checks 4, 6, 7 and 9); it passes when repeated |
| `_06_issues/_24_1h/cbrd_25232` | Takes 6 minutes, as on the VMs: its `openssl s_client` waits for an input that never comes, until the CUBRID manager ends the connection |

---

## 5. Messages

`N`, `K` stand for numbers, `...` for text that changes.

### 5.1 Mails

They go to `owner_email`. The title starts with `[CUBRID QA] <category> <build> in Docker`, and the body has the run's
report.

| Title goes on with | When | Do this |
|---|---|---|
| `did not start` | The start script found that the run cannot be done | 1.5 |
| `stopped with work left (runner exit N)` | Once in a run, about a minute after the runner stopped or died for the first time | 1.3 |
| `needs a look (runner exit N, started again K time(s))` | At the end of a run that was not imported, was started again, or has a line in its report that you should read. A clean run sends no mail | By the exit number: |

| Exit | Meaning | Go to |
|---|---|---|
| 0 | Imported | 1.4 |
| 1 | Not started, QAHome has nothing | 1.5 |
| 2 | Nothing or too little tested, no import | 1.6 |
| 3 | Stopped with work left, given up after 10 restarts | 1.7 |
| 4 | The import did not go through | 1.8 |
| 5, or above 128 | The runner failed or was killed, given up after 10 restarts | 1.7 |

At the end of the body stands `Its log: ...`, the file with everything this run said. A long report has no middle in the
mail (`... (cut here: the whole report is ...)`).

### 5.2 The report

`~/CTP/result/shell_docker/<message id>/report.txt`. Lines marked with * cause a mail.

| Line | Meaning | Do this |
|---|---|---|
| `Outcome: ... (exit N)` | How the run ended | 5.1 |
| `Why: ...` | Why it ended without an import | 1.3 to 1.8 |
| `shell_main: N` | The number of the run in QAHome's database. `none yet`: QAHome has nothing of it | |
| `Planned: ...`, `Phases: ...` | Cases to run and what became of them | |
| `CTP: ...` | The commit of CTP in the containers, the same for the whole run | |
| `Not tested: N` *(N above 0)*, then one line for each case | No row in QAHome, with the reason | 1.10 |
| `Not run alone: N failed case(s): ...` * | These failures count from the last run they had, not from their third, because the time was up or no tester was left | 1.11 |
| `Crashes found: N, K different`, then for each SUMMARY `Nx ...`, `full: ...`, `case: ...` | All crashes of the run. `full:` names the archives with a core file, on which tester. `(the disk stood still for N s while it ran)` beside a case: a debug server ends itself after some waits of a minute (`stop_execution`) or five (`pgbuf_timed_sleep`), so the storage may be the reason | Look at them in QAHome |
| `Crash on a tester that was not healthy, not in QAHome: ...` * | A case crashed while, for example, the disk was full. It ran again. The archive is kept | Usually the machine's fault. Look at the archive (6.8) if the same SUMMARY comes again |
| `Crash without an archive: ...` * | The crash is in QAHome, its files are not | The reason stands there. Disk full: 6.9 |
| `Passed without any check: N`, then one line for each case | The case's result has neither `OK` nor `NOK`. CTP counts that as passed, so QAHome shows an ordinary OK, but the case tested nothing | Read the case. Usually it looks for something that is already over on a fast machine. `stat_info` does this in every release run on func45 |
| `Suite: N results in ..., N cases at once on average` | The first runs. On average at once: far below the limit means that the tester waited for memory, the disk or developers' tests | |
| `Alone: ...` | The further runs of failed cases | |
| `On <tester>: N results, N system faults, N case(s) stopped for memory and run again; least free disk N MB; longest wait for the disk N ms` | What each tester did. Stopped for memory: more than 1 in 100 means too many cases at once | 6.6 |
| `System fault, Nx: ...` or `System fault, Nx, the first: ...` | Reasons of system faults, the most frequent first. Reasons that differ only in their numbers are one line | 5.5 |
| `System faults: N more reasons` | The list was cut | |
| `Configuration: N blank line(s) of ... left out: ...` * | `core_exclude_file` has empty lines, which would hide every crash | Remove them |
| `Configuration: not a key of shell_docker.conf, without effect: ...` * | Most likely a spelling mistake: the default holds instead | Correct or delete the line in `conf/shell_docker.conf` |
| `Configuration: the cases ran in different test images (docker_test_image of the testers): ...` * | A tester pulled a newer image at its last start. Behind each tester stand the first digits of the image's id | Set the same image on all testers (3.3). A case that fails on one tester only may come from this |
| `Tester ...: core files are not found there (...)` * | `kernel.core_pattern` is not `core` on that machine. Crashes were found only through the server's log | 3.2, step 5 |
| `Tester ...: crash archives are not kept there (...)` * | The tester cannot write to `ERROR_BACKUP` | The same |
| `Tester ...: QAHome may not find its crash archives (...)` * | The address in the crash links is wrong | `regression_ssh_host` in the tester's settings (3.3), then restart the tester |
| `Left out ...: ...` * | This tester got no cases at the last look: it does not answer, its disk hangs or is full, or it runs old code | 7.2 |
| `Disk of ...: slow at N of K looks; ...` | How often the disk was slow. -1 ms: not measured yet | Slow at more than a quarter of the looks: `regression_disk_slow_ms` must be 10000 in the tester's settings. If it is, tell the owner of the storage |
| `Cases that ran again waited ... for a disk fast enough for a run alone` | Failed cases, or cases with a system fault: 30 minutes at most | |
| `Write given up: ...` * | The database refused a row for good | Give the line to the developers of builder-tester. QAHome lacks this row |
| `Accounting problem: ...` * | Rows are missing in QAHome's database, also after two more starts | The same. The run was imported without them |
| `Accounting problem: QAHome has imported this run N times ...` * | Two calls of the import were at work at the same moment, for example one by hand. Each failure stands in QAHome's list twice | The statements of 1.8 show both rows. Delete the one with the **lower** `id`, `verify_item` first: QAHome's failure list may show only the newer one |

### 5.3 The runner's log

`runner.log` in the run's directory; the newest run's is also `runtime.log` (1.1). The same lines are in the consumer's
`~/nohup.out`. In the order in which they can come:

| Line | Meaning | Do this |
|---|---|---|
| `[run_shell_docker] ... message ... continue=NO` | A new run. `YES`: a run goes on after a stop | |
| `[run_shell_docker] ... cannot write to ...` | The run's directory cannot be made | `df -h ~` |
| `NOTE: ...` | A remark on the settings | Read it |
| `ledger: N events read; ...` | The runner was started again and knows what was done | |
| `the ledger had N unreadable line(s), dropped` | It was killed while writing. Nothing is lost, the case runs again | |
| `cancelling request ... of run ...: ...` | A run left a request behind. `cancelled`: it is ended now. `the Builder does not have it any more`: it was over. Anything else: the Builder did not do it; the next run tries again | |
| `cancelling req_...: ...` | The Builder did not answer. It is tried again | |
| `run ... has a runner: left alone` | A rerun or a run by hand goes on beside this one | |
| `the state of run ... is older than 14 days: deleted` | Tidying up | |
| `earlier run ...: ...` | Tidying up did not work; the text says why. Often a file that somebody put into the directory | Remove that file |
| `testers: using ...; left out: ...`, `testers: none usable; left out: ...` | The testers of this run | Left out: 7.2 |
| `tester ...: core files are not found there ...` | As in the report | 3.2, step 5 |
| `tester ...: its disk is too slow for a run alone (a synced 4 KB write takes N ms)`, `... fast enough again ...` | Normal is 5 to 60 ms, up to 300 with many cases, and 1 to 9 s while the longest cases write. From 500 ms on (`regression_disk_alone_slow_ms`) failed cases do not run alone there, or wait; the cases of the suite go on | Most of the night: tell the owner of the storage |
| `waiting for a usable tester: ...` | 120 minutes, then the runner stops and is started again (1.3) | 7.2 |
| `waiting for the other testers: ...` | 10 minutes at most, then the run starts without them | 7.2 |
| `waiting for the package: ...` | `HTTP 404`: ten minutes, then the run ends (1.5). Else 120 minutes, then as above | 7.6 |
| `waiting for the case plan: ...` | 120 minutes, then as above. When the commit does not exist, or has no exclusion list, the run ends at once (1.5) | 7.7 when it names a commit, else 7.1 |
| `waiting for QAHome's database: ...`, `waiting for the counts: ...`, `waiting for shell_main.comment: ...` | 120 minutes, then as above | 7.4 |
| `...: fine again` | The waiting is over | |
| `NOT_STARTED: ...` | The run is given up, nothing is in QAHome | 1.5 |
| `plan: ...`, `shell_main N: ...`, `request ...` | See 4.1 | |
| `going on with shell_main N: ...`, `after the restart: N decided row(s) to write` | After a restart | |
| `progress: {...}, in flight N, writes waiting N` | Every 5 minutes | 1.12 |
| `system fault, again: <case>: ...` | The case runs again | 5.5 when there are many |
| `not tested: <case>: ...` | Given up | 1.10 |
| `ignored: ...` | A late answer for a case that has its result | |
| `request ... ended done` | | |
| `request ... ended interrupted: ...` | The Builder was started again. The rest of the cases is sent again | |
| `request ... ended cancelled: ...` | Somebody cancelled it on the Builder's page. The rest is sent again | To cancel the run, use QAHome (6.2) |
| `request ... ended error: ...` | The Builder could not do it. It is tried again | Comes again and again: the text says why |
| `request ... gave no result for N min: cancelling it` | It was silent for longer than any case can take | Tell the developers of builder-tester |
| `the Builder did not take N cases: ...` | One tester of the request does not answer: the runner leaves it out at once and sends the cases to the others. Or the Builder has a problem of its own: the text says which | 7.2, 7.1 |
| `the Builder does not answer: ...`, `the Builder does not give the results of ...` | | 7.1 |
| `the disk of every tester is slow: ...`, `the disk of every tester that can take them is slow: ...`, `the disks are slow still: ...`, `fast enough again: ...` | Failed cases, or cases with a system fault, wait for a faster disk, 30 minutes at most | |
| `the time for alone runs (240 min) is up` | The rest of the failures counts from the last run it had | 1.11 |
| `giving up the open cases of the suite: no result for N min (...)`, `giving up the open cases that failed: no result for N min (...)` | For two hours none of them got a result, or the request waited for 24 hours in the Builder's queue. The first kind is not tested, the second counts from its first run. The brackets have the last trouble | 1.10, and section 7 |
| `write failed (N): row of ...` | One row could not be written; it is tried again | Many: 7.4 |
| `written after N failures: ...` | It is written now | |
| `set aside, the database refuses it: ...` | Also in the report as `Write given up` | 5.2 |
| `cubrid_build does not list ...: no last passed run is kept for this run` | QAHome does not know the build. The results are complete; only "last passed" is missing on the case pages | |
| `every case has its end: ...` | The end of the testing | |
| `the counters of shell_main do not match the rows (...): writing them again` | Repaired by itself | |
| `rows: ... PROBLEMS: ...` | Rows are missing. The next line says what comes now | 1.3 |
| `NOTHING_TESTED: ...: no import` | | 1.6 |
| `import ...: HTTP 200 [Success] ...` | The run is in QAHome | |
| `import ...: ...` with anything else | QAHome's answer. The call is repeated, every 5 minutes in the end, for two hours | 7.5 |
| `reading verify_main: ...` | QAHome's database does not answer | 7.4 |
| `QAHome has begun with the import and is not through with it` | 30 minutes at most | |
| `nobody knows how the last call of the import ended, ...` | QAHome did not answer, or the runner died before the answer came. The runner looks for the import in QAHome and calls again only if it is not there after 30 minutes. Don't call it by hand meanwhile: QAHome could import the run twice | |
| `imported before` | A run was started again after its import. Fine | |
| `IMPORT_FAILED: ...` | | 1.8 |
| `STOPPED: ...: stopping; run again to go on` | The runner is started again | 1.3 |
| `another runner works on ...: stopping` | | 1.3 |
| `[runner] IMPORTED (exit 0)` and other last lines | `NOT_STARTED` 1, `NOTHING_TESTED` 2, `STOPPED` 3, `IMPORT_FAILED` 4, `FAILED` 5; `DONE` 0 for a rerun | 5.1 |
| `[run_shell_docker] ... start K of 10 again in S s` | The next try | 1.3 |
| `[run_shell_docker] ... started again 10 time(s): given up. To go on by hand: ...` | | 1.7 |
| `[run_shell_docker] ... This CTP lost the changes of builder_tester/qahome/controller/apply.sh: ...` | Something updated CTP. The run goes on, but reruns are not taken | 3.4, step 2 |
| `[run_shell_docker] ... the mail to ... failed: ...`, `no .../run_mail_send: no mail to ...` | | Mail settings in CTP's `conf/common.conf` |

### 5.4 "cannot start"

| `[runner] cannot start: ...` | Do this |
|---|---|
| `TC_PIN_ERROR is set: ...` | CTP could not find the testcase commit of the build. The reason stands above it in `~/nohup.out` (GitHub, or no row for this build). Send the message again later (6.4) |
| `TC_PIN_BRANCH ...`, `TC_PIN_CUBRID_TESTCASES_PRIVATE_EX ...` | The message has no such commit, or CTP is too old: 3.4, step 1 |
| `BUILD_ID is not set`, `BUILD_ID is not valid: ...`, `url (BUILD_URLS) ...` | The message is not one for this queue. Look who sent it |
| `BUILD_ID has more than 40 characters ...`, `MSG_ID has more than 30 characters ...` | QAHome's columns are not wider. Take a shorter name for a run by hand |
| `feedback_db_host is not set`, `testers names no tester ...`, `builder_url is ...`, `... must be a whole number`, `... must be between ...`, `... must be yes or no` | Repair this line of `conf/shell_docker.conf` |
| `default.... is not valid: ...` | Repair this `default.` line (3.1). Letters, digits and usual signs only, 200 characters at most |
| `core_exclude_file cannot be read: ...`, `... is longer than 64 KB` | Repair the file, or its path |
| `no JDBC driver ...`, `cannot load the JDBC driver ...` | The controller's CTP is not complete: 3.4, step 1 |

### 5.5 Reasons of system faults

| Reason | Do this |
|---|---|
| `free disk space fell to N MB (floor N MB) while the case ran`, `the disk was full while the case ran: ...` | 6.9 |
| `the RAM device under the case's files refused N write(s) while it ran` | Only with `scratch=tester`: the device was at its memory limit. The case ran again on the disk, and so does every later one until the device under `shell_scratch_dir` is made anew (`bench/host-settings.sh zram-revert`, then `zram-apply`, as root, when nothing runs) |
| `the kernel killed N process(es) for memory while the case ran` | The machine ran out of memory. This counts every container on it, not only ours. Fewer cases at once (6.6), and look who else runs there |
| `the container hit its process limit N time(s)` | Always the same case: tell its author |
| `the disk hung while the case ran (a synced 4 KB write took N s), and it failed` (or `timed out`) | The storage stood still for a minute or longer (`ran alone`: 10 s or longer): tell its owner |
| `the disk was slow in N% of the time (...), and the case timed out` | The storage was busy for most of an hour. The case runs again, once: its second timeout counts |
| `the case did not start: ...`, `Docker is not available on this tester` | Mostly Docker's own text follows. `systemctl status docker` on the tester |
| `this tester does not run regression cases (no Docker, or VM mode)` | Take it out of `testers=` (6.5) |
| `the container ended while the case ran` | Somebody removed the container, or Docker was restarted |
| `no answer from the tester (...)` | In the brackets: `Connection refused`: the tester was stopped and not back after 5 minutes, 7.2. `... has not answered for N s`: its machine is down, stands still or has no network, 7.2. `... takes connections, but has not answered for N s`, `...'s disk has taken no write for N s`: it stood still for half an hour, most likely on its disk: tell the storage's owner. `... is another process than the one that took the case ...`: it was started again, nothing to do |
| `no image of the build: ...` | The package, Docker Hub or the disk; the text says which. On all testers: 7.6 |
| `testcase checkout failed: ...`, `no CTP for the case: ...` | The tester cannot get code from GitHub: 7.7 |
| `the container's set-up took over 20 minutes` | The tester is overloaded or its disk is slow |
| `CUBRID's configuration files could not be made: ...` | `docker ...` follows: as for `the case did not start`. Else a `default.` line that CTP cannot use (3.1) |
| `the case could not be ended after its timeout`, `CTP's after-case check did not finish...`, `CTP's after-case check ended with ...` | Rare. Always the same case: tell the developers of builder-tester |
| `files of a fix need tc_checkout_mode=shared on the tester` | 3.2, step 2 |
| `request cancelled`, `the tester was interrupted` | Somebody cancelled the request or stopped the tester |
| `no result`, `no container ran`, `the tester could not run the case: ...`, `the case did not run to its end`, `the result cannot be read: ...`, `the case's result cannot be read: ...` | Many: tell the developers of builder-tester, with the tester's log |

A case that is not tested says `N system fault(s) on K tester(s), last: <reason>`,
`no result in N requests; before: ...` (the Builder never placed it) or `no result for N min (...)` (given up after two
hours, 5.3). The same reason on several testers points to the case or the build, not to a machine.

### 5.6 In QAHome: a run's comment, a case's text

The comment: `Not imported by the runner: ...` (1.6), `N case(s) could not be tested (system faults, no row):` with the
list, `N failed case(s) were not run alone: ...`, `tester ...: ...` and `ACCOUNTING: ...` mean the same as the lines of
the report (5.2).

In the text of a case, `NOK found core file (CTP's check of it did not finish)` and
`NOK found SERVER-START error (CTP's snapshot of it did not finish)` are real failures; only the archive is missing or
cut. `... N bytes left out ...`: the case wrote a result of more than 4 MB.

### 5.7 Reruns

The consumer's log has lines that start with `[RERUN]`. Each batch has a directory `~/CTP/result/rerun/batch_<number>`.
Notes beside an `ERROR` in QAHome:

| Note | Do this |
|---|---|
| `not tested: ...` | System faults, reasons in 5.5. Press the button again when the cause is gone |
| `case not found at ...` | The case is not in this testcase commit. Moved or renamed? |
| `skipped by its LINUX_NOT_SUPPORTED line (exclude_macro)` | The case does not run on Linux |
| `the package ... is not there: ...` | `HTTP 404`: the build is gone from the package store. Use a newer run. Else 7.6 |
| `the message has no commit of cubrid-testcases-private-ex ...` | The run is older than the pinned testcase commits. Use a newer run |
| `no TC commits for this message: ...` | As `TC_PIN_ERROR` in 5.4 |
| `no .../shell_docker.conf on ...`, `no runner ... on ...` | 3.4, step 2 |
| `no usable tester for ...` | 7.2 |
| `the runner gave no verdict for this case`, `runner exit status N: ...` | The runner failed four times. Its log is published with the batch (`harness.log`). Give it to the developers of builder-tester |
| `runner timed out after ...` | The batch took longer than 20 hours |

### 5.8 Logs of a tester and of the Builder

Tester, `bin/tester_output.log`:

| Line | Meaning |
|---|---|
| `Failed to start tester: Missing required configuration: ...`, `... Directory does not exist: shell_tc_dir = ...` | It did not start. Repair its settings file |
| `[DiskProbe] the disk is slow: ...`, `... is fast again after N s: ...`, `... starts all the same after N s: ...` | `limit 10000`: no new regression case starts while 4 tests run. `limit 500`: a failed case that runs alone waits, up to 30 minutes |
| `Removed N regression container(s) an earlier run of this tester left behind`, `Removed the work directories of N case(s) an earlier run of this tester left behind: ...` | Tidying up after the tester or its machine died. The second line names the cases that ran then. Again and again: 7.9 |
| `Could not remove container ...`, `Could not remove the regression containers left behind: ...`, `Could not end the timed-out case in ...` | Docker is in trouble: `systemctl status docker`, `df -h`. The tester tries again: a timed-out case after 10 s, then every minute, for half an hour; what an earlier run left behind every 30 s for ten minutes, then every 10 minutes; the containers of its own cases every 10 minutes |
| `Crash archive ... deleted: older than 15 days`, `... deleted: free disk space is N MB` | Old archives go. The second one: the disk is getting full (6.9) |
| `Free disk space is N MB, M MB are wanted; the K crash archives of finished runs have only L MB and stay` | Deleting all archives would not be enough, so none is deleted. Free something else (6.9) |
| `Crash archive ...: the archive could not be moved to ...`, `Crash archives: the index could not be written: ...` | The tester cannot write to `ERROR_BACKUP`: disk space or rights (3.2, step 5) |
| `Crash archive ... could not be deleted`, `The unpacked crash archive ... stays` | Files of another account (the tester takes an unpacked directory whole or not at all). The nightly job of `shell` deletes them |

Builder, `bin/builder_output.log` and the request's own log:

| Line | Meaning |
|---|---|
| `Nobody asked for the results for 1800 s; the request is cancelled` | The runner is gone. The next runner sends the rest again |
| `N system faults in a row on ...; no new case there for 300 s` | That tester is broken. Look at it (7.2) |
| `tester ... has not answered for N s; N case(s) there are lost` (also `takes connections, but has not ...`, `...'s disk has taken no write ...`), `tester ... is another process than the one that took the case (started ...); N case(s) there are lost` | The tester is gone, or was started again. Its cases run again |
| `Cannot close the connection to ...` | Nothing to do |
| `Cannot write the result of ... to the journal: ...` | The Builder's disk is full (6.9) |
| `The Builder restarted while this request was running; it did not finish. Send it again.` | The runner does that by itself |
| `Cancel requested (running) by ...`, `Cancelled before it was queued` | Somebody cancelled it: the first line says who |
| `Tester ... runs other Builder-Tester code than this Builder` | Bring both to the same commit (6.10) |

---

## 6. Common jobs

### 6.1 Pause and continue

On the controller:

```
cd ~/CTP/common/script && sh stop_consumer.sh        # pause; the run stops at once
cd ~ && bash ~/start_test.sh                         # continue; the same run goes on where it was
```

The pause holds for every queue in the consumer's line. Results stay. The Builder works on for up to 30
minutes without a runner; those results are not lost either. A rerun that was going on is not resumed: press its button
again.

To stop **after** the current run, wait until `STATUS.TXT` is gone (1.1), then stop the consumer. It also shows a rerun, which
starts right after a run when one waits.

### 6.2 Cancel a run

In QAHome: **Test Machines**, the row of the queue, **cancel**, **Yes**. This stops the consumer with its runner,
forgets the message, and starts the consumer again as it was. What QAHome has of the run stays, without an import.

The Builder ends the request at the latest after 30 minutes, or when the next run starts. At once:

```
ls -td ~/CTP/result/shell_docker/[0-9]*/ | head -n 3                          # find the message id
export CTP_HOME=~/CTP
java -jar ~/CTP/common/lib/qahome_runner.jar cancel ~/CTP/conf/shell_docker.conf <message id>
```

Good: `cancelling request ... of run ...: cancelled`, or `run ... has no open request` when nothing was left, or neither
when the run never sent one; then `[runner] DONE (exit 0)`. `cannot start: no run ...`: the message id is wrong.
`run ... has a runner: nothing cancelled`: the run still goes on.

Do not cancel on the Builder's page: the runner sends the request again.

### 6.3 Go on with a run that gave up, or import it

For a run that ended with exit 3, 4, 5 or above 128, not older than 14 days. On the controller:

```
nohup bash ~/CTP/common/ext/run_shell_docker.sh --resume <message id> > ~/resume.log 2>&1 < /dev/null &
tail -f ~/resume.log
```

Good: it ends with `[runner] IMPORTED (exit 0)`. `--resume: no run '...'`: the id is wrong, or the run is older than 14
days.

**Import a run that was tested in part** (exit 2): `--resume` does not help here, it ends with exit 2 again. Think
first: QAHome will show this run as the newest of its build. Then call the address that stands behind `Why:` in the
report, once:

```
grep '^Why:' ~/CTP/result/shell_docker/<message id>/report.txt
curl -s '<address>' | sed 's/<[^>]*>//g' | grep -v '^[[:space:]]*$'          # good: [Success] Data Import Complete!
```

### 6.4 Run a build again

On `message@192.168.1.91`, send its message again:

```
B=11.5.0.3390-d0cfb4d
S=http://192.168.1.91:8080/REPO_ROOT/store_01/$B/drop
sender.sh QUEUE_CUBRID_QA_SHELL_LINUX $S/CUBRID-$B-Linux.x86_64.sh       shell       default PROPS:TC_SOURCE=pin
sender.sh QUEUE_CUBRID_QA_SHELL_LINUX $S/CUBRID-$B-Linux.x86_64-debug.sh shell_debug default PROPS:TC_SOURCE=pin
```

It shows the message and asks `Do you accept above message [Y/N]:`; answer with a capital `Y`. `File not found for ...`:
the package is not in the store. Without `PROPS:TC_SOURCE=pin` the run takes the newest testcases instead of those that
belong to the build.

QAHome shows the newest run of a build, so the new run replaces the old one there.

### 6.5 Take a tester out, or add one

Change the line `testers=` in `~/CTP/conf/shell_docker.conf` on the controller. It counts from the next request on.

- **Take it out at once**: stop the tester on its machine as well (`bash bin/stop_tester.sh`). Its cases run again on
  the others. Not on func45, where the developers use it.
- **Restart one tester during a run**: allowed. The cases it had run again. It gets new ones when it is back, at the
  latest 5 minutes later.
- **Add one**: first 3.3 and the check of 3.5. A second machine shortens the run from the next message on.

### 6.6 Change the number of cases at once

| Where | Setting | Counts from |
|---|---|---|
| func45, only the regression | `max_per_tester` in `~/CTP/conf/shell_docker.conf`. It holds for every tester; one with a lower limit of its own keeps that | The next request |
| New tester | `max_concurrent_tests`, `max_concurrent_tests_heavy_queue`, `max_concurrent_tests_post_heavy` in `~/bt_settings/tester.conf`, all three the same | A restart of the tester |
| func45, for everybody | The same three in its `conf/tester.conf` | A restart. Talk to the developers first |
| Further runs of failed cases | `testcase_retry_num` (how often), `alone_max_per_tester`, `alone_tester_max_tests` in `shell_docker.conf` | The next request. More at once makes these results less sure |

Memory sets the number, not the cores: count 1 GB for each case and leave 5 GB (new tester) or 11 GB (func45) free. Go
up in steps of 2. Go back when the report shows more than 1 in 100 cases `stopped for memory`, or when more failed cases
pass in their second run than before.

### 6.7 Leave out a case

- **For good**: add its path to `shell/config/daily_regression_test_excluded_list_linux.conf` in the repository
  `cubrid-testcases-private-ex`. It counts from the first build that is tested with that commit.
- **From the next run on**: add its directory to `extra_excludes` in `~/CTP/conf/shell_docker.conf`, with a comma:

  ```
  extra_excludes=shell/_25_unstable, shell/_06_issues/_12_2h/bug_bts_1234
  ```

Both show up in QAHome as skipped. Check with the next run's `plan:` line that the number `by the list` went up by one,
not by a hundred. A line `LINUX_NOT_SUPPORTED` at the start of a line in the case has the same effect as on the VMs.

### 6.8 Look at a crash

**In QAHome**: open the case, click **REPORT ISSUE FOR BELOW CRASH**. On the page that opens, type anything into the two
JIRA fields and press **Analyze Failure**. Good: the output has `JSON FOR CREATING: ..._CREATE.json`. **Submit To Jira**
makes a real issue.

| The page says | Do this |
|---|---|
| `Auth fail` | The account's password on the tester is not QAHome's `default_ssh_pwd`: `passwd shell` as root |
| `Algorithm negotiation fail` | The tester's SSH server refuses what QAHome's old client offers. Compare with func45: `update-crypto-policies --show` must say `DEFAULT` |
| `Connection refused`, `timeout` | The tester's SSH server or the network |
| `Not get the package file path of failure.` | The archive is gone: older than 15 days, or deleted to free the disk (6.9) |
| `Core file ... does not exist!` | The wrong archive for this core. Use the link in the case's text |

**By hand**, on the tester as an account that may use Docker (`jun2` on func45, `shell` on a new tester):

```
ls -lt ~shell/ERROR_BACKUP | head
bash ~/cubrid-testtools/CTP/builder_tester/qahome/bin/core_gdb.sh ~shell/ERROR_BACKUP/AUTO_<build>_<time>.tar.gz
```

(`~/builder-tester/...` on a new tester.) This opens gdb with the libraries of the container the server crashed in; gdb
on the machine itself would show wrong frames. The first three crashes with the same SUMMARY in a run have a core file.
A repeat has only the stacks and logs, and a text that names the archive with the core.

### 6.9 Free disk space

A tester starts no new case under 40 GB (one goes on). A full run wants 200 GB at its start.

```
df -h /; docker system df; du -xsh ~shell/ERROR_BACKUP ~/tmp/tester_work 2>/dev/null
docker images cubrid-test --format '{{.Repository}}:{{.Tag}}  {{.CreatedSince}}  {{.Size}}'
```

| What | May I delete it? |
|---|---|
| Images `cubrid-test:...` of old builds, about 2 GB each | Yes: `docker rmi <name>`. Docker refuses one that is in use. The tester makes it again when it needs it |
| Crash archives `ERROR_BACKUP/AUTO_*.tar.gz` | The tester deletes them after 15 days. Under 60 GB free it deletes the oldest sooner, but only if that brings the disk above 60 GB again, none of a run that goes on, and none in its first 3 hours after a start. By hand: oldest first. The links in QAHome to them are dead then |
| Directories in `ERROR_BACKUP` | Yes, as `shell`. The analysis unpacks them again |
| `~/tmp/tester_work` | Not while the tester runs. After a start it removes by itself what a dead tester left |
| `log/regression` below the Builder's `builder_tester` directory | No. The runs that go on read it. The Builder deletes it after 14 days |

On func45 most of the disk belongs to others. Never use `docker system prune` there: it would delete stopped containers
that people want to keep. Never touch the container `bt_vm_sim`: it is a production tester.

### 6.10 Update the code

Builder, testers and controller together, when no run goes on (`STATUS.TXT` is gone):

1. func45: 3.2, steps 1 to 4, without the "only the first time" part.
2. Each new tester: `git -C ~/builder-tester fetch && git -C ~/builder-tester checkout <commit>`, `bin/compile.sh`,
   `bin/stop_tester.sh`, `bin/start_tester.sh ~/bt_settings/tester.conf`. Before the start: changed settings of
   `qahome/conf/tester_8core_16gb.conf`, if step 1 has shown any.
3. Controller: 3.4, step 2, with the settings it names. The next run uses it, and its log names the values that decide
   verdicts: `a failed case again 2 time(s), a timeout never, 60 minutes for a case`.
4. The check of 3.5.

To update **CTP on the controller**: stop the consumer (6.1), `cd ~/CTP/common/script && ./upgrade.sh`, then 3.4, step 2
again, because the update replaces everything but `conf`. Start the consumer. The CTP inside the containers is a
different matter: each run takes the newest `develop` when it starts, and keeps it to its end. To hold all runs at one
commit, set `ctp_sql_pin=<commit>` in the Builder's `conf/builder.conf` and restart the Builder (3.2, step 4). That
counts for the developers' tests as well.

**Back to the version before**, on func45. `B` is the directory of 3.2, step 1. This is the way after a bad update:

```
B=~/bt_settings/before_<date>_<time>
cd ~/cubrid-testtools
git checkout -- CTP/builder_tester/conf/builder.conf CTP/builder_tester/conf/tester.conf
git reset -q --keep $(cat $B/commit)
cp -p $B/builder.conf $B/tester.conf CTP/builder_tester/conf/
bash CTP/builder_tester/bin/compile.sh | tail -n 3                                   # good: Compilation successful!
diff $B/build/com/navercorp/cubridqa/builder/build_stamp.properties CTP/builder_tester/build/com/navercorp/cubridqa/builder/build_stamp.properties
```

Good: `diff` shows other times at most, but the same fingerprint. Then 3.2, step 4. The new testers and the controller
go back to the same commit with `git checkout`. A version without the regression (before December 2026) cannot run it:
then also 8.

### 6.11 After a reboot

| Machine | Do this |
|---|---|
| Controller | `bash ~/start_test.sh`. A run that was going on continues |
| func45 | Log in as `jun2` (a login shell, 2): `cd ~/cubrid-testtools/CTP/builder_tester/bin && bash start_builder.sh && bash start_tester.sh`. They do not start by themselves. Good: no `Warning: GITHUB_TOKEN is not set`. Then the check of 1.1 |
| New tester | It starts by itself after a minute (3.3). Check it from func45 (1.1) |

---

## 7. When a part is down

Most outages need nothing from you but the repair. The run waits, and goes on by itself.

| Part | What the run does | How long it can take |
|---|---|---|
| 7.1 Builder | At the start: waits, stops, is started again (1.3). Later: waits; when the Builder is back it sends the rest again | At the start almost a day. Later 2 hours, then open cases are "not tested" |
| 7.2 Tester | Its cases run again on the others | As long as another tester is there. The last one: as 7.1 |
| 7.3 Controller | Nothing. It goes on when the consumer is started again | 14 days |
| 7.4 QAHome's database | At the start and at the end: waits, stops, is started again. In between it goes on testing and keeps the rows | Almost a day |
| 7.5 QAHome's web server | Tests and rows are not affected. The import is called again and again | 2 hours, then 6.3 |
| 7.6 Package store | No answer at the start: as 7.1. It answers, but does not have the package: ends after ten minutes (1.5). Later it matters only for a tester that has no image of the build yet | Almost a day |
| 7.7 GitHub | At the start: as 7.1. Later it matters only for a tester that lacks the testcase commit or CTP | At the start almost a day. Later 2 hours |
| 7.8 Message queue | A run that goes on is not affected | |
| 7.9 The same machine again and again | One case may take it down. The run tries that case again each time | Hours |

### 7.1 The Builder

On func45, logged in as `jun2` (a login shell, 2):

```
cd ~/cubrid-testtools/CTP/builder_tester/bin
tail -n 50 builder_output.log
bash start_builder.sh                                             # good: no warning about GITHUB_TOKEN
curl -s http://127.0.0.1:8089/status | jq .queuedRequests          # good: a number
```

`Builder already running with pid ...` but no answer: `bash stop_builder.sh`, then start it. The stop may take 30
seconds and end with `Force killing Builder (pid ...)...`; that does no harm. In the runner's log
`request ... ended interrupted` follows, then a new request with the rest. Results that the Builder had are not lost.

### 7.2 A tester

The check of 1.1 says what is wrong, and so does `left out` in the runner's log:

| Text | Do this |
|---|---|
| `does not answer: ...` | Is the machine up? `tail -n 50 bin/tester_output.log`, `bash bin/start_tester.sh ...`. It answers on the machine but not from func45: firewall (3.3) |
| `says it is ...` | Not `healthy`: the same log says why |
| `runs a tester without regression support` | Old code: 6.10 |
| `its disk hangs: ...` | The storage. Nothing to do on the tester; it goes on by itself |
| `free disk N MB, below N MB` | 6.9 |
| `core files are not found there (...)` | Somebody changed `kernel.core_pattern`, often a package like `abrt`. As root: `tester_root_setup.sh check`, then `apply` (3.2, step 5) |
| `crash archives are not kept there (...)` | The text says why, mostly rights or disk space. The same script repairs the rights |
| `QAHome may not find its crash archives (...)` | Set `regression_ssh_host` in the tester's settings (3.3) and restart the tester |

`ERROR_BACKUP` deleted by hand needs nothing: the tester makes it again. A tester that goes away in the middle of a
request gets cases again when it is back. One that was already away when the request was sent joins with the run's next
request.

### 7.3 The controller

After a reboot or a full disk: 6.11. The consumer finds its open message and goes on with it (`continue=YES`). Is the
machine lost for good? Set up another account (3.4). QAHome's **Test Machines** page has the controller's address in its
own table, which must be changed too.

### 7.4 QAHome's database

The log says `waiting for QAHome's database: ...` or `writes waiting N (...)` with the database's own text. Repair the
database. Nothing else: the rows that wait are written when it answers.

Down at the start or at the end of a run, the runner waits two hours, stops with exit 3 and is started again, ten times.
That is almost a day. After that: 6.3.

### 7.5 QAHome's web server

Start it. For two hours the run calls the import again by itself. After that it ends with exit 4: go on with the run
(6.3), it only makes the import. Don't restart the web server while a run is near its end: an import that is cut off has
to be repaired by hand (1.8).

### 7.6 The package store

A run takes the `.tar.gz` that lies beside the `.sh` of the queue message (for a debug build
`...-Linux.x86_64-debug.tar.gz`):

```
curl -sI http://192.168.1.91:8080/REPO_ROOT/store_01/<build>/drop/CUBRID-<build>-Linux.x86_64.tar.gz | head -n 1
```

- No answer: the store is down. The run waits, and is started again for almost a day (1.3).
- `404`: the file was never there, or was deleted. The run waits ten minutes, in case the store is just starting, and
  then ends (1.5). When the package is there, run the build again (6.4).

### 7.7 GitHub

The Builder and every tester need `github.com` for the testcases and for CTP. Try on the machine and account that
complains:

```
GIT_TERMINAL_PROMPT=0 git ls-remote https://github.com/CUBRID/cubrid-testcases-private-ex refs/heads/develop
```

On func45 the token is not in `~/.netrc` but in the addresses of the clone, so there it is
`git -C ~/cubrid-testcases-private-ex ls-remote upstream refs/heads/develop`. Good: one line.

`could not read Username`, `Authentication failed` or `Repository not found`: the token is missing, wrong or expired.

What the runner says about it, behind `waiting for the case plan:` or `no case plan of ...:`

| Text | Meaning |
|---|---|
| `Testcase commit ... is not in ... and cannot be fetched now: ...`, `... is not in ... yet, and another fetch there goes on` | GitHub is away, the token is wrong, or a fetch takes long. The run waits. The text at the end is git's own |
| `The CTP commit the cases would run with cannot be resolved: ...` | The same for CTP |
| `Testcase commit ... is not in ... and cannot be fetched: ...` | GitHub answers, but does not have this commit. The run ends at once (1.5). Was it pushed? Then run the build again (6.4). Was it removed by a force push? Use a newer build |

### 7.8 The message queue

The consumer asks again by itself when the queue is back. Reruns and new runs wait until then.

### 7.9 The same machine goes down again and again

One case may do that, for example by taking all memory. A tester that is started again names the cases that ran when it
ended. On that machine (`~/builder-tester/...` on a new tester):

```
grep 'work directories of' ~/cubrid-testtools/CTP/builder_tester/bin/tester_output.log | tail -n 5
```

```
Removed the work directories of 2 case(s) an earlier run of this tester left behind: shell/<...>/a.sh, shell/<...>/b.sh
```

The machine does not come back: the runner knows which cases were lost there, unless it is func45, where the Builder
goes down as well. On the controller:

```
grep 'no answer from the tester' ~/CTP/result/shell_docker/<message id>/runner.log | grep -oE 'shell/[^:]+' | sort | uniq -c | sort -rn | head
```

The case that is there every time: add it to `extra_excludes` (6.7) and tell its owner. A run that goes on has its list
of cases already and goes on trying it: cancel the run (6.2), then run the build again (6.4). No such case: look at the
machine itself.

---

## 8. Back to the VMs

The VM workers are not changed by the switch, so this takes minutes. On the controller:

1. Let the run end, or cancel it (6.2). Then:

   ```
   ls ~/CTP/common/sched/status/STATUS.TXT                              # good: No such file or directory
   grep MSG_ID ~/CTP/common/sched/status/QUEUE_CUBRID_QA_SHELL_LINUX    # good: nothing
   ```

   **Do not go on while one of them shows something.** The VM script would take the message for an old VM run and go on
   with that. After a cancel both are empty. If they are not, stop the consumer and look at the files before you empty
   them.

2. Change the consumer:

   ```
   cd ~/CTP/common/script && sh stop_consumer.sh
   cp -p ~/start_test.sh ~/start_test_docker.sh
   cp -p ~/start_test_vm.sh ~/start_test.sh
   cd ~ && bash ~/start_test.sh
   ps -u $USER -f | grep '[s]tart_consumer.sh'                          # good: -exec run_shell, without _docker
   ```

3. Look at the workers before the next message: QAHome's **Test Machines** page lists them, or
   `ssh shell@192.168.1.104 'df -h ~'` and so on up to `114`.

4. Was a build lost on the way? Send its messages again (6.4). QAHome then shows the VM run of it.

Nothing else has to be undone. The new files in `~/CTP` do nothing for `run_shell`, and the VM consumer updates CTP by
itself, which removes them. To come back to Docker: 3.4, steps 2, 5 and 6.

Only the reruns change: they now run on the VMs again, also those of builds that were tested in Docker.

---

## 9. Logs and files

| File | Where | What | Kept |
|---|---|---|---|
| `~/nohup.out` | Controller | Everything the consumer and the runners say. CTP writes passwords into it: do not pass it on | Emptied by a cancel or a start in QAHome; else it grows |
| `~/CTP/result/shell_docker/current_runtime_logs/runtime.log` | Controller | A link to the `runner.log` of the newest run | |
| `~/CTP/result/shell_docker/<message id>/` | Controller | One run, also one that did not start: `runner.log`, `report.txt`, `run.jsonl` (everything the runner knows; do not edit), `message.env` | 14 days |
| `~/CTP/result/rerun/batch_<number>/` | Controller | One batch of reruns | The newest 20 |
| `~/CTP/common/sched/status/`, `.../result/consumerMsg.info` | Controller | The message that is worked on | Until it is done |
| `~/cubrid-testtools/CTP/builder_tester/bin/builder_output.log`, `.../log/system/builder.log` | func45 | The Builder | About 12 MB more with each suite. Starts anew above 500 MB, two old ones stay (`.1.gz`, `.2.gz`) |
| `.../builder_tester/log/requests/<request>/` | func45 | One request, with the logs of its cases | The Builder's own rules |
| `.../builder_tester/log/regression/` | func45 | The results of each request (`<request>.jsonl`) and the names already used (`keys/`) | 14 days, compressed after 3 |
| `bin/tester_output.log` | Tester | The tester | As the Builder's |
| `ERROR_BACKUP/AUTO_<build>_<time>.tar.gz` | Tester, account `shell` | Crash archives | 15 days, less when the disk gets full |
| `/etc/sysctl.d/99-zz-qahome-regression.conf`, `/etc/cron.d/qahome-regression`, `/etc/cron.d/qahome-regression-logs` | Tester, root | What `tester_root_setup.sh` made. The old values are in `/root/qahome-regression-setup` | |

---

## 10. Limits

- **A tester that was away when a request was sent joins with the next request.** The first request has the whole suite,
  so this can be hours later. The runner waits 10 minutes for such a tester before the suite starts.
- **Cancel in QAHome, not on the Builder's page.** The runner sends a cancelled request again.
- **Testers and Builder on func45 do not start by themselves** after a reboot.
- **CTP on the controller must not update itself** (`--without-sync`) until the changes of `apply.sh` are in its
  `develop`.
- **While failed cases run alone, a tester takes at most 4 tests in all.** On func45 the developers feel that. The same
  holds for reruns. The limit begins when such a request is sent, not when its first case starts. One consumer never
  sends a rerun during its own daily run (1.13). A second sender on the same testers (a consumer started with
  `--rerun-only`, a second queue, a check by hand as in 3.5) drains a run in progress to 4 cases until its own cases
  are through.
- **One big request at a time.** A developer's request with 1,000 cases or more and the regression wait for each other.
  With more testers, `max_concurrent_bulk_requests` in the Builder's settings can go to 2.
- **Processes killed for memory are counted for the whole machine.** Somebody else's container that runs out of memory
  makes our cases run again.
- **A run is imported once.** What was not tested stays untested in this run.
- **The Builder knows a run by its message id for 14 days.** A run started by hand needs a name that was not used
  before, or it gets the old results.
- **Coverage builds do not belong here.** A message with `BUILD_TYPE:coverage` is refused with a mail (1.5). It needs a
  queue whose consumer runs `run_shell`.
- **QAHome's Test Machines page still lists the VMs** as this queue's machines. It reads them from the VM template.
