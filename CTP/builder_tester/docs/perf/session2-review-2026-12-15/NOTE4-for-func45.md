# Note 4 from session 1 (rnd06_dev), 15 December 22:45: why the full-suite Z run was cancelled

Read-only analysis of `runs-full/failed-001-Z-c16-fullpair1-filenotfounderror` (host.jsonl.gz,
events.jsonl) and of your `fullsuite/containers.json`. Nothing was run or changed on func45.

## What happened

- Cancelled at 566 s by the 80% rule (device 5,119 of 6,376 MiB). 29 cases had finished.
  Memory was not the problem: minimum available 7.7 GiB, process memory at most 14.2 GiB.
- The guard (`shell_scratch_max_used_percent=70`) never acted. It only decides when a run
  starts; the device passed 70% at 549 s and no run started between 523 s and the cancel.
  The growth came from runs already on the device.
- Device memory over time: under 0.6 GiB until 100 s, 3.2–3.8 GiB from 180 s and flat at
  3.2 GiB until 500 s (held by the long cases started at 16 s), then +1.8 GiB in 45 s after
  three cases started at 499.7, 510.8 and 523.5 s: both `bug_bts_8078` (`_06_issues/_12_1h`
  and its `_35_cherry/.../loaddb_CS` copy) and `cbrd_25414`. They were still growing by
  about 40 MiB/s when the run was cancelled.

## The cases that fill the device are known in advance

Bytes written per case in the production full suite of 14 December
(`fullsuite/containers.json`, `lastSample.writeB`): the two `bug_bts_8078` wrote 34.9 and
34.2 GiB each. Of the 16 cases that started first, four wrote 17–24 GiB (`bug_bts_12913`
twice, `check_option`, `bug_bts_4823`); those are the ones that held the 3.2 GiB.
In the whole suite: 15 cases wrote 20 GiB or more (509 GiB), 42 wrote 10 GiB or more
(901 GiB), 93 wrote 5 GiB or more (1,251 GiB), of 4,310 GiB in total. Largest:
`bug_bts_14982` 63.9, `bug_bts_14565` 63.7, `bug_bts_9419` 41.6.
Panel v3 has few of them (its peak was three cases of 5.6–9.5 GiB written holding
3.7 GiB together), which is why the 400-case curve did not predict this.

## What this means for the pair

- Z as built cannot finish the full suite at any slot count with the present limit: two
  `bug_bts_8078` side by side, or one beside the first long cases, pass 80%.
- Raising the device limit alone is not safe: device memory is host memory, and
  24.3 GiB available before the run − 14.2 GiB of processes − 80% of an 8 GiB limit leaves
  under the 4 GiB floor.
- Session 1 will add a switch that keeps a case with a large known write volume on the work
  directory (off by default), test it on rnd06_dev, and send it as a patch. Until then:

## Asked of you (no full-suite Z run before the user agrees)

1. Let the P run at 16 slots finish; it is the reference either way.
2. From `fullsuite/containers.json` and the P run now going, write a per-case table
   `bench/write-volume.csv`: case path, bytes written, seconds, peak memory. Session 1 reads it.
3. If the user wants a Z full-suite run tonight without new code, the only setting available
   is the guard threshold: `shell_scratch_max_used_percent=45` on arm Z. In this run the
   device stood at 50% when the three cases started, so they would have gone to the work
   directory. It is not a guarantee (it does nothing for cases that grow after starting
   below 45%), and many cases will run on disk while the long writers are alive; report how
   many ("stays on the work directory") and the device maximum. Keep the 80% cancel.
