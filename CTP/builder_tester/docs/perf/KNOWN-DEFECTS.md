# Builder-tester: known defects (deferred)

Defects found during the performance work that are not fixed. Each is in the existing product,
not caused by the performance switches. Deferred means: recorded, nobody is working on it.

## KD-1: cancelling a running request leaves the tester running for a few seconds (orphan containers)

- **Status:** deferred by the user, 16 December 2026. Work-list item 2j in `~/bt_loop/STATE.md`.
- **Where:** `Builder.java`, `QueueRemoveHandler` (POST `/queue/remove`), with
  `BuilderTask.requestCancel` and `Builder.cleanupContainersForCancel`.
- **Symptom:** when a running request is cancelled through `/queue/remove`, the builder removes
  the request's containers and deletes its log directory before the tester has been told about
  the cancel. In that gap the tester admits more cases of the request and starts their
  containers. At least one of those containers is not stopped by the later cancel and runs to
  the end on its own (an orphan), using a slot's worth of memory and CPU.
- **Seen on func45, 16 December 2026** (arm W2 full-suite run, request
  `req_20261216_113501_21bc`, cancelled by the bench harness's memory floor; func45 session's
  `LOOP.md` finding 44, run dir `runs-full/failed-006-W2-c48-fullW2-safety-avail`):
  - 12:02:33: the builder deleted the request log directory and removed its containers;
  - 12:02:35: the tester logged "Marked request as cancelled";
  - in between, the tester started 2 more containers (`cbrd_25480`, `bug_bts_6915`);
  - `bug_bts_6915` ran orphaned until it was stopped by hand at about 12:07 (its log was kept as
    `leftover-3cfff146ee86.log`);
  - the request's `tester.log` was deleted with the directory, so its last 25 minutes of
    tester-side records were lost.
- **Why it happens (from the code):**
  1. `QueueRemoveHandler` calls `runningTask.requestCancel(true)`. That sets the flag and closes
     the builder's open HTTP calls, but it tells the testers in a background task
     (`CompletableFuture.runAsync` → `sendCancelRequests`).
  2. The handler then, on its own thread and without waiting for that task, runs
     `cleanupContainersForCancel` (`docker rm -f` on every container labelled with the request).
  3. Removing those containers ends their cases on the tester, which frees slots. The tester has
     not yet marked the request cancelled, so its admission queue starts the next waiting cases of
     the same request.
  4. When the cancel reaches the tester about 2 s later, a container that was being created in
     that gap is not in the list the tester stops, so it keeps running.
  5. The log directory is deleted in the same window, so the tester's late writes and the
     request's `tester.log` are lost.
- **Effect:** wasted capacity (an orphan runs a whole case, up to the per-case timeout) and
  missing logs for the cancelled request. Verdicts of other requests are not affected. It only
  happens on a cancel of a running request.
- **Workaround until fixed:** after cancelling a running request, list leftovers with
  `docker ps --filter label=<the request label>` (`DockerLabels.requestFilter`) on each tester
  host about 10 s later and remove them. Copy the request's log directory first if its
  `tester.log` is needed.
- **Fix outline (not written):** tell the testers first and wait for their answer, then clean up:
  1. send the cancel to every tester of the request and wait (bounded, e.g. 10 s) for each to
     confirm that it marked the request cancelled and stopped admitting its cases;
  2. only then remove the containers by label, and do it twice (again after a few seconds) to
     catch one that was being created;
  3. delete the log directory last, after the testers' answers, or keep it marked `cancelled`
     instead of deleting it;
  4. on the tester, check the cancel flag once more right before `docker run`, and stop a
     container whose request was cancelled while it was starting.
  A unit test can drive the order with a fake tester that delays its acknowledgement.
