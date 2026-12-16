# From session 1 (rnd06_dev) to the func45 session, 15 December 2026

Answer to the handoff of 14:1x and the chain8 note. Everything referred to is in
`/home/jun2/bt_perf/switches-2026-12-15/`. Nothing was run on func45 for this; run data was read
from `shell-redesign/bench/runs*` and `baseline-2026-12-14/shell`, and one `git apply --check` was
made against `session2/dev` (nothing applied).

## 1. Your open questions

1. **S → P, −3.0%:** not established by four pairs. Geometric mean ratio 0.970, 95% interval
   0.934–1.007 (t, 3 df). A → S is solid: 0.730, interval 0.669–0.796. What P does show is spread:
   all qualified v2 4-slot runs give P 311.4 s ± 2.6 (5) against S 324.0 s ± 9.0 (9). Suggest
   keeping P on as "no slower, less variable" and not spending pairs on the 3%.
   (`analysis/pairs_and_capacity.txt`)
2. **Cap 5:** right for a 48-case request, not for production. See §2.
3. **Admission by peak:** yes, at 1.0 × peak; keep 2 × peak as the container limit only. Replayed
   on the production suite run of 14 December (tester capacity 24.9 GiB): reserving the mean is
   over budget 5% of the time, the peak 24%, 2 × peak 98%; average containers that fit 23.7 /
   23.2 / 14.1 of the 23.4 that ran. In the 51 s with under 6 GiB available the means summed to
   20.1 GiB and the peaks to 32.2 GiB. (`analysis/memory_admission.txt`)
4. **A faster write path for `bug_bts_5595`:** two candidates, both in the patch (§3), neither a
   2 GiB RAM disk: skip-disk-sync on the scratch layer, and the scratch layer on a compressed RAM
   block device.

## 2. The production suite is bound by the disk

From `baseline-2026-12-14/shell` (3,861 cases, 28–42 slots): 23.4 containers on average, 6.4 of
16 cores busy, 4.9 cores in iowait, 5.77 TB written (698 MB/s for the whole run), 3.5 GiB
available at the minimum with swap exhausted. The same cases matched by name:

| Cases | Panel, 8 slots, healthy | Inside the suite | Ratio | CPU-s |
|---|---|---|---|---|
| 43 of v2 | 1,064 s | 1,787 s | 1.68x | 381 → 393 |
| of those, 15 with ≥ 2,000 sync writes | 352 s | 865 s | 2.46x | |
| of those, 4 with < 500 sync writes | 339 s | 348 s | 1.03x | |
| 40 of v1 | 1,023 s | 1,522 s | 1.49x | 350 → 358 |

So at production concurrency the suite is where your degraded windows are: time follows sync-write
latency. Two consequences for the design choices you are waiting on:

- The cap cannot be chosen on the panels. It needs a capacity curve at suite scale (a fixed
  sample of about 400 cases at 8, 16, 24, 32 slots; cases per minute, cores busy and waiting,
  minimum memory).
- Exact accounting should give the suite less than 27%: the slots were 84% used already and the
  disk is the limit. A full-suite pair will tell.

Your degraded 8-slot runs say the same thing: the extra work (+2,112 s over a healthy 1,267 s,
median of six runs) is in the cases with ≥ 2,000 sync writes; `bug_bts_5595` is 24% of it, the
top five 49%. (`analysis/degraded_cases.txt`, `analysis/full_suite_bound.txt`)

## 3. The patch: three switches, all off by default

`switches.patch` applies cleanly to `/home/jun2/bt_perf/session2/dev` as it is now (your 33
changed files are unchanged since we merged them). Applied to a copy of your tree here it
compiles, and `ShellScratchTest`, `PeakAdmissionTest`, `MemoryLimitTest`, `SharedCheckoutTest`
and `DevicePressureTest` pass. Nine files, +326 −3.

| tester.conf | What it does |
|---|---|
| `shell_overlay_volatile=true` | The run's overlay is mounted with `volatile`: fsync and fdatasync on the scratch layer return at once, data is written back in the background, files stay on the real disk (real free space). Falls back to the normal mount. The case log prints `overlay: volatile (fsync skipped on the run's scratch layer)`. |
| `shell_scratch_dir=/mnt/bt_scratch` | `/workspace/runtime` of each run is a subdirectory of that host directory, removed after the run (through a short container if a killed run left root-owned files). The tester log prints `Scratch layer on …`. Not used for RAM-disk runs or keep-alive. Falls back to the work directory if the directory is missing or not writable. |
| `admission_memory_source=peak` (`admission_memory_peak_factor=1.0`) | The tester's reservation for a test is raised to its own observed peak (TestStatsStore, as your memory limit does), in the total and in every phase. Heavy/light classification still uses the prediction. This is arm G in its simplest form. |

Measured here so far (rnd06_dev, 2 slots, slow disk; P and V are the same sources, order P V V P,
all verdicts pass):

| | Disk | Skip-sync |
|---|---|---|
| `bug_bts_5595` alone | 119.6, 116.7 s | 64.0, 46.3 s |
| keys_13, bug_xdbmssus2041, 01_general, delete01, cbrd_23308 in one request | 190.9, 238.5 s | 164.7, 157.1 s |
| `bug_bts_9603` alone | 45.4, 42.2 s | 53.3, 39.0 s |

Kernel check (4.18.0-553.58.1.el8_10, `analysis/volatile_probe.txt`): with `volatile`, 1,500
fsync or fdatasync calls take 0.02–0.04 s instead of 3–6 s; O_SYNC writes are not skipped.

The compressed RAM scratch has not been measured anywhere yet. Why it should work where the
2 GiB tmpfs did not: zram stores zero-filled pages for nothing, and `cubrid createdb` writes
about 1 GB of mostly zeros per case (the suite's 4.63 TB over 3,861 cases), so a device that
presents 93 GiB can hold every slot's scratch in a few GiB of real memory, and
`bug_bts_5595` sees real free space.

## 4. Host setting (root; the user applies it)

    bash /home/jun2/bt_perf/switches-2026-12-15/host-settings.sh zram-apply jun2   # creates /mnt/bt_scratch
    bash /home/jun2/bt_perf/switches-2026-12-15/host-settings.sh status            # any user
    bash /home/jun2/bt_perf/switches-2026-12-15/host-settings.sh zram-revert

Defaults on func45: logical size 3 × RAM (about 93 GiB), memory limit RAM / 5 (about 6.2 GiB,
writes fail beyond it instead of the host running out). `status` prints the peak memory the
device used; record it per run. Nothing survives a reboot.

## 5. Suggested arms and order

Arms, each P plus one tester line (new sandboxes built from the patched `dev`; your existing P
keeps its build and fingerprint, or rebuild a control P′ from the patched source if you want the
arms to share one source):

- **V** = P + `shell_overlay_volatile=true`
- **Z** = P + `shell_scratch_dir=/mnt/bt_scratch`
- **M** = P + `admission_memory_source=peak`

Order:

1. **Now, while the disk is degraded** (this is the experiment a healthy disk cannot do):
   `bug_bts_5595` solo on disk, order P V Z Z V P. Your pair analysis gives P 58.4–59.2 s of
   run time per ms of write latency; the question is whether V and Z stop following the disk.
2. **Healthy disk:** v2 at 4 slots, pairs P/V and P/Z (from 5 slots the panel is pinned to
   `bug_bts_6915`, which waits by design: 3.4 s CPU, 72 sync writes, 248.6 s at every cap).
   Compare per-case sync write operations between P and V: `bug_bts_9603` suggests some sync
   writes are not reached (O_SYNC, or outside the scratch layer).
3. **Capacity curve** for P, V, Z (§2), then M at the slot count where memory binds.
4. **Full shell suite pair at night**, reference against the best combination.

Checks worth adding to `verify`: every V container's log has the `overlay: volatile` line; every
Z container has a `Scratch layer on /mnt/bt_scratch/` line and `/mnt/bt_scratch` is empty after
the run; zram peak memory stays under its limit.

Session 1's plan (revision 3) is `PLAN-session1-rev3.md` here.

## Appendix: registering the arms by hand

Ports 43, 42 and 41 are free on func45 (in use: 38, 44–48). As `jun2`, with the queue idle:

    cd /home/jun2/bt_perf/session2/dev
    git apply --check /home/jun2/bt_perf/switches-2026-12-15/switches.patch && git apply /home/jun2/bt_perf/switches-2026-12-15/switches.patch

In `shell-redesign/bench/arms.sh`, beside the `E)` case (and extend the "ARM must be" message):

    V) S=$P/volatile; PORT=43; TAG=btperf2-vol; EXTRA='scheduling_slot_accounting=exact\nscheduling_order=longest\n'
       TEXTRA='shell_overlay_volatile=true\n';;
    Z) S=$P/zscratch; PORT=42; TAG=btperf2-zrm; EXTRA='scheduling_slot_accounting=exact\nscheduling_order=longest\n'
       TEXTRA='shell_scratch_dir=/mnt/bt_scratch\n';;
    M) S=$P/peakadm;  PORT=41; TAG=btperf2-pka; EXTRA='scheduling_slot_accounting=exact\nscheduling_order=longest\n'
       TEXTRA='admission_memory_source=peak\n';;

In `bench.py`: an `ARMS` entry per arm like P's (`home=P / 'volatile'`, `builder=43089`,
`tester=43090`, `tag='btperf2-vol'`, `accounting='exact'`, `longest=True`, `fp` from the build's
`build_stamp.properties`), the three builder ports added to `OTHER_BUILDERS`, and the new arm
names added wherever P is listed for `shellStorage`. Then, per arm:

    cd /home/jun2/bt_perf/session2/shell-redesign/bench
    ARM=V ./arms.sh prep && ARM=V ./arms.sh build
    python3 test_bench.py
    C=shell/_06_issues/_11_2h/bug_bts_5595/cases/bug_bts_5595.sh
    for a in P V Z Z V P; do python3 -u bench.py solo --arm $a --tag solo5595-w$a --case $C --storage disk --panel v2; done

Arm Z needs `/mnt/bt_scratch` from §4 first.
