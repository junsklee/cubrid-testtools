# Usage

## Setup

Prerequisites:
- Java 8+
- Docker
- CUBRID source checkout (or network access for Builder to clone)
- Shell testcases repository
- `GITHUB_TOKEN` env var

Build:
```bash
cd CTP/builder_tester
./bin/compile.sh
```

Configure:
- `conf/builder.conf`
- `conf/tester.conf`

## Run services

Tester (on test machine):
```bash
export GITHUB_TOKEN=your_github_token
./bin/start_tester.sh
```

Builder:
```bash
export GITHUB_TOKEN=your_github_token
./bin/start_builder.sh
```

## Client request

Scripted:
```bash
./bin/test_client.sh
```

Manual:
```bash
curl -X POST http://localhost:8089/build \
  -H "Content-Type: application/json" \
  -d '{
    "commits": ["0d7296a", "dd32812", "6ea587e", "228cd61"],
    "tests": ["shell/_01_utility/_38_csql/csql_hist/cases/csql_hist.sh"],
    "callbackUrl": "http://localhost:8888/callback",
    "workerIp": "localhost",
    "buildType": "debug",
    "use_baseline_cherrypick": true
  }'
```

Notes:
- `tests[]` entries must start with one of: `shell/`, `shell_heavy/`, `shell_perf/` (and end with `.sh`).

### Official builds (no build)

To test published builds instead of building commits, name their versions in `officialBuilds`
instead of `commits`/`prNumber` (the dashboard's **CUBRID Build → Official build**):
```bash
curl -X POST http://localhost:8089/build \
  -H "Content-Type: application/json" \
  -d '{
    "officialBuilds": ["11.4.7.1995-f39ab8c", "11.5.0.2856-1b26459"],
    "tests": ["shell/_01_utility/_38_csql/csql_hist/cases/csql_hist.sh"],
    "shellTcBranch": "release/11.4",
    "callbackUrl": "http://localhost:8888/callback",
    "workerIps": ["localhost"],
    "buildType": "release"
  }'
```
- Each version is a directory of the build store (`official_build_store_url`); testers download
  `<version>/drop/CUBRID-<version>-Linux.x86_64.tar.gz`, or `-debug.tar.gz` with `"buildType": "debug"`
  (release and debug only). The Builder checks that every package exists before accepting the request.
- At most 20 versions, of different commits. Results, reports and per-commit images identify a build
  by its commit (the version's hash suffix); the callback adds `"buildSource": "official"` and
  `buildVersions` (commit -> version), and lists builds oldest version first in `commitOrder`.
- `buildOnly`, `commitBuildMode` and `reuseArtifacts` do not apply. Pick the testcases branch of the
  build's release line (`release/11.4`; `develop` for the current line): the dashboard fills it in.

### CI packages instead of builds (`ciBuilds`)

Before building a commit, the Builder looks for the package CUBRID's GHA CI built of it
(`ci_build_store_url`, default `http://192.168.1.48:30080/builds/`): `develop/<sha>/<mode>/` holds
develop pushes (the squash-merge commits, kept about 30 days), `pr/<sha>/<mode>/` the heads of PRs
CI ran on, forks included (about 9 days). It uses the package when one passes its checks and builds
the commit otherwise, so a request needs nothing new. The optional request field `ciBuilds` says:
- `auto` (default, `ci_builds` in builder.conf): a CI package when there is one, otherwise build.
- `only`: CI packages only; a commit without one fails as a failed build does (its reason in the
  build log and the callback). Refused with `commitBuildMode` `baseline_cherrypick`, `buildOnly` and
  `officialBuilds`.
- `off`: always build (the dashboard's **Advanced Configuration → Skip CI Builds**).

What to know:
- A release package is a RelWithDebInfo build, as the Builder's. **A debug package is CI's optdebug
  build** (`-O2`, asserts and every `!NDEBUG` path on; `cubrid_rel` says "optdebug build"), not the
  Builder's `-O0` debug build. Use `"ciBuilds": "off"` to test the Builder's own debug build.
- It applies to commits in `checkout` mode and to PR heads (`prNumber`), which are builds of the
  commit's own tree; `baseline_cherrypick` builds and build-only uploads always build. A fork's PR
  head that the Builder cannot check out can still run from `pr/` (give its full 40-character sha).
- The Builder downloads the package (about 410 MB, 5-15 s), checks it (about 4 s) and serves it to
  testers as it serves its own builds, so testers need no access to the store and no change. The
  check: `build.meta` and `CUBRID/.gha-ci-build.meta` inside the archive name the commit and mode,
  every path and link stays under `CUBRID/`, `bin/cubrid_rel` is there, and the gzip stream is whole.
  Nothing from the package runs on the Builder.
- Packages are kept as `build_<sha7>_ci_*` in `work_dir` and reused by later requests; rotation
  (`max_tar_files`) removes them with the Builder's own builds. A Builder build is never served as
  a CI package, or the other way round.
- The callback adds `buildSources`, commit -> where its package came from:
  `{"source": "ci", "namespace": "develop", "binary": "release", "runId": "...", "builtAt": "...",
  "cached": false, ...}` or `{"source": "built", "ciUnavailable": "develop: no package; pr: no package"}`.
  The commit's build log (`/api/log/<id>/builds/build_<sha7>.log`) names the CI run it came from.

Check status and health:
```bash
curl http://localhost:8089/status
curl http://localhost:8090/health
```

### Health endpoints

#### Builder `/health` (default 8089)

```bash
curl http://localhost:8089/health
```

Response fields:
- `status`: service health
- `service`: "Builder"
- `timestamp`: milliseconds
- `activeTasks`: current running build tasks
- `workDir`: Builder working directory
- `dockerEnabled`: whether Docker builds are enabled
- `maxConcurrentBuilds`: concurrency limit for builds

#### Tester `/health` (default 8090)

```bash
curl http://localhost:8090/health
```

Response fields:
- `status`: service health
- `service`: "Tester"
- `timestamp`: milliseconds
- `workDir`: Tester working directory
- `dockerEnabled`: whether Docker is used for tests
- `maxConcurrentTests`: concurrency limit for tests
- `testReadTimeoutMinutes`: Builder→Tester read timeout in minutes

### Status endpoint (Builder)

List all active tasks:

```bash
curl "http://localhost:8089/status"
```

Fields:
- `activeTasks[]`: array of running tasks
  - `taskId`: request ID (e.g., `req_YYYYMMDD_HHMMSS_XXXX`)
  - `progress`: map of `<commit_sha>` to integer progress (0, 20, 100, -1)

Query a specific task:

```bash
curl "http://localhost:8089/status?taskId=req_20250814_123034_6077"
```

Possible responses:
- `{ "status": "running", "taskId": "...", "progress": { ... } }` (`"cancelRequested": true` while a cancel takes effect)
- `{ "status": "queued", "taskId": "...", "queuePosition": 1 }`: accepted, waiting for a free slot
- `{ "status": "removed" | "cancelled", "taskId": "...", "removedAt": <ms>, "removedBy": "<client>", "message": "..." }`:
  taken off the queue (or stopped while running) through `POST /queue/remove`, e.g. the dashboard's
  remove button; its logs and report are deleted.
- `{ "status": "interrupted", "taskId": "...", "removedAt": <ms>, "message": "..." }`: the Builder restarted while the
  request was running (its callback gets an error too); queued requests are queued again after a restart.
  These records are kept for the last 1000 requests in `log/system/ended_requests.jsonl`.
- `{ "status": "not_found", "taskId": "..." }`

## Direct Tester invocation

Synchronous run (returns PASS/FAIL):
```bash
curl -X POST http://localhost:8090/test \
  -H "Content-Type: application/json" \
  -d '{
    "buildPackage": "/path/to/cubrid_xxx.tar.gz",
    "testPath": "shell/_01_utility/_38_csql/csql_hist/cases/csql_hist.sh",
    "testDir": "/abs/path/to/.../cases",
    "testScript": "csql_hist.sh",
    "testName": "csql_hist",
    "expectedBuildVersion": "6ea587e",
    "keepAlive": false
  }'
```

Keep-alive (debug) run:
```bash
# keepAlive true returns container info
{
  "status": "started",
  "containerName": "tester_debug_<n>_<ts>",
  "execCommand": "docker exec -it tester_debug_<n>_<ts> bash",
  "workspace": "/tmp/tester_work/test_.../docker_..."
}
```

## Multi-Node Testing

Distribute tests across multiple tester nodes for parallel execution:

```bash
# Start multiple tester nodes (on different machines or ports)
./bin/start_tester.sh  # Node 1 on port 8090
./bin/start_tester.sh  # Node 2 on port 8091 (with modified conf)
./bin/start_tester.sh  # Node 3 on port 8092 (with modified conf)

# Send request with multiple worker IPs
curl -X POST http://localhost:8089/build \
  -H "Content-Type: application/json" \
  -d '{
    "commits": ["6ea587e"],
    "tests": ["shell/test1.sh", "shell/test2.sh", "shell/test3.sh"],
    "callbackUrl": "http://localhost:8089/callback",
    "workerIps": ["192.168.1.10", "192.168.1.11", "192.168.1.12"],
    "buildType": "debug"
  }'
```

Tests are distributed using round-robin algorithm. Remote testers automatically serve log files via HTTP endpoints for comprehensive result viewing. See docs/MULTI_NODE_TESTING.md for details.

## Ccache Performance Optimization

Enable compiler cache for faster rebuilds:

```bash
# Install and setup ccache
./bin/manage_ccache.sh install
./bin/manage_ccache.sh setup

# Check ccache status
./bin/manage_ccache.sh status

# Monitor cache statistics
./bin/manage_ccache.sh stats
```

Configure in `conf/builder.conf`:
```properties
ccache_enabled=true
ccache_dir=~/ccache
ccache_max_size=15G
parallel_jobs=0  # Auto-detect CPU cores
```

See docs/CCACHE_GUIDE.md for detailed setup.

## Notes on isolated builds

Builder supports two multi-commit build modes (configure `commit_build_mode` in `conf/builder.conf`):

- `checkout` (default): builds each commit via full-history `git checkout <commit>` with no baseline/cherry-pick isolation.
- `baseline_cherrypick`: uses a common baseline (parent of earliest commit) and cherry-picks each target commit for consistent versioning.
  - **The baseline commit itself is automatically excluded from build targets** to avoid version numbering issues.
  - Docker build path: clone into writable target, checkout temp branch at baseline, reset hard to baseline, cherry-pick only the target commit, `git submodule sync && git submodule update --init --recursive --checkout --force`, clean, build, package.
  - Direct host fallback: create temp branch + `git worktree add` at baseline, reset hard to baseline, cherry-pick only the target commit, sync submodules, clean, build, package, remove worktree and delete temp branch.
  - Merge commits are cherry-picked with `-m 1`.

## Logs

- System logs: `~/cubrid-testtools/CTP/builder_tester/log/system/{builder.log,tester.log}`
- Request logs: `~/cubrid-testtools/CTP/builder_tester/log/requests/req_*/{builder.log,builds/,tests/}`
- Metadata: `~/cubrid-testtools/CTP/builder_tester/log/.metadata.json`
- Service stdout: `bin/builder_output.log`, `bin/tester_output.log`
- See log/LOG_MANAGEMENT.md for comprehensive logging architecture

## Report System

Enhanced HTML reports provide detailed test result analysis:

### Interactive Report Features
- **Status-based color coding**: Green (pass), red (fail), orange (errors), gray (unknown)
- **Multi-attempt log viewing**: Individual log access for each test retry
- **Context-aware navigation**: Smart modal navigation preserving current view
- **Flaky test detection**: Automatic identification of tests with mixed results

### Viewing Test Execution Logs
- Click any test result in the report to view detailed execution logs
- Multi-attempt tests show separate logs for each retry attempt
- Remote test logs are automatically fetched and displayed
- Modal windows provide easy navigation between different test attempts

## Troubleshooting

- Docker permissions: `docker ps`
- Token: ensure `GITHUB_TOKEN` is set in the environment where services start
- Build issues: inspect `log/requests/req_*/builds/*`
- Test issues: inspect `log/requests/req_*/tests/*` and container logs `docker logs <container>`
- Multi-node issues: verify all tester nodes are reachable and check network connectivity
- Report modal issues: check browser console for JavaScript errors, verify log files exist in request directory
