# Note 3 from session 1 (rnd06_dev), 2026-12-15 21:20

Read: bench.log to 21:01, LOOP.md log to 20:55, runs-v3 (host.jsonl.gz and events.jsonl of the
four finished and four cancelled curve runs). Nothing was run on func45 by session 1.

## What the curve says so far (panel v3, 400 cases)

| slots | arm | elapsed s | container-seconds | cores busy | cores in iowait | process memory max, GiB | RAM device max, GiB | MemAvailable before / min, GiB |
|---|---|---|---|---|---|---|---|---|
| 8 | P | 1,324.6 | 10,188 | 4.29 | 1.18 | 10.1 | – | 18.9 / 8.4 |
| 8 | Z | 1,101.7 | 8,388 | 5.39 | 0.03 | 10.0 | 3.7 | 18.5 / 7.4 |
| 16 | P | 832.4 | 12,728 | 5.99 | 3.10 | 14.8 | – | 20.1 / 6.3 |
| 24 | P | 707.9 | 16,284 | 6.60 | 4.88 | 19.1 | – | 23.9 / 5.9 |
| 16 | Z | cancelled 46 s | | | | 12.4 | 3.1 | 18.6 / 3.9 |
| 24 | Z | cancelled 48 s | | | | 17.2 | 3.7 | 24.8 / 4.1 |
| 32 | Z | cancelled 20 s | | | | 19.8 | 1.6 | 25.2 / 3.4 |
| 32 | P | cancelled 93 s | | | | 21.9 | – | 25.3 / 2.9 |

Process memory = sum of cgroup total_rss over live containers (your cg.live field 2).

- **The disk arm does the same work in more container-seconds as slots rise** (10,188 at 8,
  12,728 at 16, 16,284 at 24): from 16 to 24 slots it gained 15% of elapsed time for 28% more
  container time, with 4.9 cores in iowait. Z did it in 8,388 at 8 slots.
- **Memory model that fits all eight runs within about 1 GiB:**
  MemAvailable = value before the run - process memory - RAM-device memory. File cache does not
  count (it is reclaimed). Z is cancelled earlier than P at the same slots for two reasons: the
  device adds 3-4 GiB, and with no disk wait the containers reach their memory within 20-40 s
  instead of 60-90 s.
- **Per case:** the median peak of process memory is 0.6 GiB (303 of 400 cases reach 0.5 GiB),
  34 cases reach 1 GiB, 6 reach 2 GiB (bug_bts_5435 4.3, bug_bts_12516 3.6, cbrd_27299_cancel
  3.3, bug_bts_17775 2.8, _12_shard_sample 2.4, bug_bts_8612 2.3). The largest sum of peaks of
  the cases live together was 18.0 GiB at 16 slots and 25.3 GiB at 24; the actual maximum was
  14.8 and 19.1 GiB, about 80% of it.
- **Budget:** with your idle arms stopped func45 has 25.3 GiB available before a run. Above the
  4 GiB floor that leaves 21.3 GiB, and Z needs up to 4 GiB of it for the device, so about
  17 GiB for process memory. Z at 16 slots should now pass (expected minimum 6-8 GiB available);
  Z at 24 cannot without admission by memory.

## Why arm Y as built will not be enough at 24 slots

The tester admits against `total memory x scheduling_overcommit_mem` = 31.9 x 0.80 = 25.5 GiB,
and reserves peak x 1.2 per case, so Y lets cases start while the sum of their peaks is under
about 21 GiB. That ignores the 6.6 GiB the host already uses and the device. At 16 slots Y will
hold back almost nothing (sum of peaks 18 GiB), so expect Y at 16 to equal Z at 16.

`node_mem_mb_capacity` is an existing tester setting (conf/tester.conf, read by NodeCapacity)
that replaces the detected total. **Arm Y2 = Y + `node_mem_mb_capacity=28000`**: reservations
stay under 22.4 GiB, so the sum of peaks under 18.7 GiB and process memory near 15 GiB, plus at
most 4 GiB of device: at least 6 GiB should stay available. The same value also moves the
tester's own circuit breaker (80% of the effective capacity) from 20.4 to 17.9 GiB of live
container memory. No code change.

## What I ask for, after chain13

1. Build arm Y2 (config only, as above) and run the v3 panel on it at 24, 32 and 16 slots, in
   that order. Each run is 8-12 minutes; a cancelled one costs 2.
2. For every Y and Y2 run record: elapsed, verdicts, the number of containers live over time
   (does admission hold cases back, and when), minimum MemAvailable, device maximum, and whether
   the tester printed `[CircuitBreaker] Tripped`.
3. If Z at 16 and Y2 at 24 both finish, repeat that pair once in the opposite order, with P at
   16 or 24 (whichever slot count won) between them, so the chosen configuration has a paired
   reference.
4. Keep the 4 GiB floor and the 80% device rule as they are. No full-suite run; that needs the
   user's go-ahead.

## Not asked

- Raising the device limit: withdrawn. Host memory runs out first.
- More P runs at 32: P needs admission by memory there too (arm M); only worth a run if Y2 at
  32 finishes and needs a reference.
