# Concurrent requests

The Builder runs several requests at once (`max_concurrent_requests`). Their tests share the
testers through one Builder-wide scheduler, and compiles still run one at a time.

## Why

Until now the Builder ran one request at a time. The last 200 production requests on func45
(8–15 December 2026) waited longer in the queue than they ran:

| | queue wait | run time |
|---|---|---|
| total | 13.3 h | 11.2 h |
| median | 167 s | 98 s |
| p90 | 504 s | 244 s |

65 of the 200 requests waited more than 5 minutes. Most requests are one-case SQL repros on
official builds, about 100 s each. They waited behind each other, or behind a full suite:
the shell full suite of 14 December waited 74 minutes behind the SQL full suite.

Official builds and CI packages mean most requests no longer compile anything. What a request
mostly does is run tests, and the testers can run tests from several requests at once.

## Rules

1. **Requests.** At most `max_concurrent_requests` run at once; the rest wait in the queue as
   before. At most `max_concurrent_bulk_requests` of them may be bulk requests: the full SQL
   suite, or at least `bulk_request_min_cases` test executions (cases × builds). A bulk request
   waiting for its turn does not hold up the small requests queued behind it. Otherwise the queue
   keeps arrival order. Requests of QAHome's regression (`QAHOME_REGRESSION.md`) are counted by
   themselves, up to the same number: one of them runs for hours and must not take a place from the
   others. As bulk requests they count like any other.
2. **One compile at a time** (`BuildGate`), whichever request asks, including `/build-single`.
   A request that needs a compile waits for its turn, and once the gate is held it looks for the
   package again: if another request built the same commit while it waited, that package is used.
   A request cancelled while it waits does not compile. The status shows the phase
   `waiting_for_build_slot`.
3. **Compile beside testers.** While a compile runs, a tester on the Builder's host keeps
   `build_colocated_tester_share` of its heavy limit. The default is 0.5; 0 stops new tests until
   the compile ends. It also takes no new heavy test (an I/O-heavy case or a CTP batch shard)
   unless `build_colocated_heavy_tests=true`. Tests already running are left alone, and testers
   on other hosts are not affected. "On the Builder's host" means the tester on `tester_port` at
   any address of this host, or the testers listed in `build_colocated_testers`.
4. **Tester slots are shared.** Every test of every request takes a slot of the tester it goes to,
   in one ledger (`SlotArbiter`), and a tester never has more slots taken than its limit. Before,
   each request sized its dispatch as if it were alone, so two requests sent a tester twice its
   limit. The extra calls then waited in the tester's queue holding its HTTP threads, and a busy
   tester stopped answering `/health` and `/cancel-request`.
   A request asks its testers for their limits when it starts, a slow one again for up to two
   minutes. Without an answer the limit last known holds; 4 only for a tester never heard from.
5. **Fair share.** Placing a test is a turn. A free turn goes to the waiting request that holds the
   fewest slots (max-min fair share); ties go to the request that placed least recently, so
   equals take turns (then the older request). A one-case request arriving
   during a full suite gets the next slot that frees instead of waiting for the suite to end, and
   two big requests split the testers evenly. A request that cannot place anything now is skipped
   until something changes: a slot frees, a tester reports, or a compile starts or ends.
6. **Profiles decide the rest.** Within its turn, a request's own scheduler picks which of its
   tests goes to which tester, by the tests' profiles and the testers' I/O, CPU and memory
   headroom, as before. The load penalty in the score counts every request's tests on the tester,
   not only its own.
7. **Heavy tests.** A tester stays at its heavy limit while any request still has heavy tests to
   place there. It goes up to its post-heavy limit as before: once heavies were seen there, none
   runs, the tester is full and none is waiting to be placed. It then stays up while requests use
   the tester. A new request with heavy tests brings it back to its heavy limit, and once no
   request uses the tester the next one starts from the heavy limit again. With one request at a
   time this is the old per-request rule.
8. **VM testers.** A single-slot tester (VM mode, one case at a time) stays with the request it
   serves while that request keeps it busy, because switching requests reinstalls CUBRID, CTP and
   the databases on the VM. Another request gets it after `vm_tester_affinity_idle_seconds` idle,
   or after `vm_tester_affinity_max_minutes` with the same request: then, while another request
   waits for the VM, its owner steps aside until that request has placed a case there. The owner
   asks again the moment its case ends and used to take the VM straight back every time. If the
   waiting request never places there (its tests do not fit the VM), the owner gets the VM back
   after `vm_tester_affinity_idle_seconds`.
9. **Consumer VMs.** The QA consumer VMs (`executionMode: consumer`) are one entry in the ledger
   with limit `consumer_max_parallel`, so two consumer requests share the VMs instead of each
   taking that many. They have no affinity (rule 8), even at one slot.
10. **Waiting is not stalling.** Smart scheduling still reports a request's remaining tests as
    "Not run" when nothing could be placed for `smart_scheduling_stall_timeout_minutes` while its
    testers ran nothing. A tester held back by a compile on its host (rule 3), or a VM kept for
    another request (rule 8), counts as waiting, not stalled: a long compile no longer fails the
    heavy tests of a request whose only tester is on the Builder's host.
11. **Cancel.** A cancelled request's slots go back to the ledger only once its testers were told
    to stop its tests, at most a minute later. Its calls are cut at once, but its tests run until
    the tester kills them, and handing those slots to another request earlier put one test too
    many on the tester. A request that ends gives back every slot it still holds.
12. **Housekeeping.** Log rotation and stale-container cleanup run in the background, one round at
    a time, instead of inside `POST /build`. On a busy disk they took longer than clients wait
    (10 s): the Builder accepted the request, but the client saw a timeout and could send it
    again.

The tester itself is unchanged in what it admits. It never knew requests and still doesn't: it
admits by the case's predicted demand, longest first.

## What was made safe for concurrent requests

Two read-only audits listed what assumed one request at a time.

| Shared thing | Problem with two requests | Now |
|---|---|---|
| Tester capacity | Each request used all of it | One ledger (rules 4–5) |
| `cubrid_src_dir` checkout | Two fetches or checkouts failed on `index.lock` or a ref lock | Lock per checkout (`RepoLocks`) around repository setup, PR resolution and direct builds, including `/build-single` without Docker |
| Testcase branch resolution | Two fetches of different branches read each other's `FETCH_HEAD`, so a request ran another branch's cases. The tester on the same host fetches there too | Fetch into `refs/remotes/<remote>/<branch>` with `--no-write-fetch-head`, under the checkout's lock, retried on a ref lock |
| Build directory rotation | Kept packages only after a request's whole build phase | Each package is marked in use as soon as it is known |
| Request log rotation | The Builder could delete a running or queued request's logs; the tester judged activity by the directory's own mtime | The Builder keeps held requests; the tester also looks at `tests/` |
| `POST /build` container cleanup | Removed other running requests' kept containers and just-exited containers (results still being copied, an image between `docker run` and `docker commit`) | Skips held requests' containers and containers that exited less than 10 minutes ago |
| Tester HTTP threads | peak + 8, all held by waiting `/test` calls | 3 × peak + 16 |
| Tester image cache | A request's image could be evicted between two of its cases (the SQL case then failed with no image and no package) | Images used in the last `image_evict_grace_minutes` are not evicted |
| Tester testcase workspaces | Each request's clone (minutes, with submodules) and each finished request's deletion held the base repository's lock, so every other request's cases waited | Only base-repository changes hold it; the reuse check, clone and deletion do not |
| SQL batch container names, tester test ids | Could collide between two requests | Request id in the name; 63-bit random id |
| Report timestamps | Shared `SimpleDateFormat` | One per thread |
| Dashboard | Showed only the oldest running request, so the others had no cancel button | Shows every running request, each with its own cancel button |

Already safe, per the audits:

- cancel and finalize act only on their own request (container labels, `killAll=false`);
- container names carry the request id;
- per-request log directories, workspaces and SQL agents;
- the static build cache and per-commit CI download locks;
- `ConsumerPool` with several open requests.

## Configuration

`builder.conf`:

```properties
max_concurrent_requests=4          # shipped; 1 (the code default) = one at a time, as before
max_concurrent_bulk_requests=1
bulk_request_min_cases=1000
build_colocated_tester_share=0.5   # 0 = nothing new on a co-located tester during a compile
build_colocated_heavy_tests=false
# build_colocated_testers=192.168.2.154:8090
vm_tester_affinity_idle_seconds=120
vm_tester_affinity_max_minutes=60
```

`max_concurrent_builds` was never read, and still is not. Compiles are always one at a time.

`tester.conf`:

```properties
image_evict_grace_minutes=30
```

## Where to see it

- `GET :8089/status`
  - `activeTasks` (several), `queuedTaskIds` and `maxConcurrentRequests`;
  - `buildGate`: whether a compile runs, whose, and how many wait;
  - `testerSlots`: per tester `inflight`/`limit`/`heavyCap`/`peakCap`, plus `colocated`,
    `throttledByBuild` and `keptFor`; per request `slots` and `heavyBacklog`.
- `GET :8089/health`: `maxConcurrentRequests`, `maxConcurrentBulkRequests` and `buildGate`;
  `maxConcurrentBuilds` is now 1.
- Dashboard: every running request is listed with its own cancel button.

## Code

| File | Contents |
|---|---|
| `concurrency/BuildGate.java` | The one-compile gate |
| `concurrency/RepoLocks.java` | Per-checkout locks |
| `concurrency/HostIdentity.java` | Is a tester on this host |
| `scheduler/SlotArbiter.java` | Slot ledger and fair turns |
| `scheduler/TesterLimits.java` | Rules 3, 7 and 8 |
| `scheduler/ClusterScheduler.java` | The Builder-wide directory, limits and ledger |
| `scheduler/SmartDispatch.java` | One request's smart-scheduling loop over the shared ledger |
| `scheduler/NodeDirectory.java` | Nodes join and leave; `view()` gives each request its testers |

In `BuilderTask`, all three distribution paths take slots from the ledger: smart scheduling, the
legacy work queue (also consumer mode) and the SQL full-suite batch shards.

One change applies to a single request too. In a request's view, free slots now come from the
ledger, which counts in-flight tests exactly. Before, the tester snapshot's free slots were
reduced again by the dispatches of the last 10 s, which the snapshot already counted. That left
slots unused for up to a poll interval plus 10 s after each burst of dispatches. Resource headroom
still counts those dispatches as before.

Not changed here:

- a tester serving several Builders: each Builder's ledger counts only its own tests;
- the tester's admission queue order;
- SQL agent pools per request (two requests on the same commit keep up to 8 warm agents);
- CTP payload eviction on the tester (4 kept; this matters only with 5 or more CTP versions in use
  at once);
- workspace reuse between builds of different branches, which interleaved branches make rebuild
  more often (results stay correct).

## Tests

- `SlotArbiterTest` (58 checks):
  - limits across requests and fair turns;
  - equals taking turns on a single-slot tester, and a VM changing hands after its max time;
  - the shipped `builder.conf` agreeing with the value this document gives (needs
    `-Dbuilder.tester.home=<CTP/builder_tester>` when not run from inside the project);
  - passing, and a change during a turn not being lost;
  - compile throttle and share 0;
  - VM affinity, consumer VMs without affinity, heavy backlog and the ramp rule;
  - slots given back when a request ends;
  - waits that end when the work runs out;
  - the build gate and cancelling while waiting.
- `ConcurrentDispatchTest` (14 checks): two fake testers polled over HTTP and requests placing
  through `SmartDispatch`.
  - A 3-case request arriving during a 24-case one got slots while the big one was still
    placing, and finished first. Its first test usually started 0.4–1 s after it arrived; under
    load on a busy machine, up to 5 s.
  - No tester ever exceeded its limit.
  - During a compile, the co-located tester ran at most half its limit and took no heavy test.
  - A compile longer than the stall timeout made a request wait instead of fail.
- `ConcurrentAdmissionTest` (10 checks):
  - the bulk rule;
  - a small request starting beside a full suite while a second full suite waits;
  - the request limit.
- End to end (not a class): the real Builder from this tree against two fake testers that kill
  a cancelled request's cases, with 5 requests on an official build.
  - Neither tester had more than its limit of 4, also through the cancel.
  - The second bulk request waited while a later small one started.
  - Two requests converged to 4 and 4 slots.
  - The cancelled request's slots were released.
  - All other callbacks were complete.
  - `POST /build` answered in 0.03–0.9 s.
- An independent review of the concurrency code found no deadlock, permanent slot leak or
  admission bug. It did find rules 10 and 11, waits that outlived their work, a lost wake-up,
  the ramp drifting from the old rule, consumer-VM affinity, and `/build-single` without the
  checkout lock. All are fixed and tested.

No timing on production yet: see the rollout below.

## Rollout

1. Deploy the code with `max_concurrent_requests=4`, as `conf/builder.conf` ships it: production
   is the test bed for real incoming load, and does not need to stay stable while it is.
2. Watch `/status` `testerSlots`, the tester's `/health`, and requests ending as expected
   (callbacks, cancels, no slots left taken after they end).
3. Compare queue waits from request ids and `builder.log` start times, as in the table above.
4. If it misbehaves, `max_concurrent_requests=1` and a Builder restart run requests one at a
   time again. The shared fixes stay, free slots still come from the ledger (see Code), and
   housekeeping still runs off the request path.
