# Testcase version per build

A request tests one or more engine builds. Each build is tested with one commit of the testcase
branch (`shellTcBranch` / `sqlTcBranch`). The request picks that commit per build:

| `tcSource` | Testcase commit of a build | Use |
|---|---|---|
| `head` (default) | the branch head, read once when the request starts, the same for every build | finding the commit that broke a case: one testcase version across the commits compared |
| `pin` | the build's own row of the TC pin table | testing an engine commit with exactly the testcases gha-ci, Jenkins and daily regression take for it (CUBRIDQA-1735) |
| `commit` | `tcCommit` (7 to 40 hex), for every build | rerunning with a known testcase version |

`tcSourceByCommit` (`{"<engine commit or prefix>": "head" | "pin"}`) overrides `tcSource` for the
builds it names. The dashboard sends it when a selected commit's toggle differs from the rest.

## The TC pin table

The `tc-pin` branch of `CUBRID/cubrid` (`tc_pin_repo_url`) holds `<engine branch>/<VERSION>.tsv`.
Each row maps one engine commit of develop or `feature/**` to a commit of each testcase repository.
Builder-tester reads it the way CTP's `common/script/read_tc_pin` does:

- an engine commit (7 to 40 hex) names the row whose `engine` column starts with it;
- every file is read, so the engine branch need not be known;
- a commit that names more than one row is an error.

Pins apply only to the develop and `feature/*` testcase branches, as in `prepare_tc`. Where pins
come from:

- **Official build**: the row of the commit in its version (`11.5.0.3390-d0cfb4d` → `d0cfb4d`).
- **PR**: the row of its merge-base with the CUBRID branch, which is the develop commit its build
  contains. Its own testcase changes (`tc/pr-<N>`) are not merged in.

The develop rows start at 11.5.0.3320 (2026-12-09). Older commits, and commits off develop and
`feature/*`, have no row. If a build that takes `pin` has no row, the request stops before
anything is built, and the error names every such build. The dashboard flags these builds and
offers to keep them on the branch head.

## What is recorded

- `request.json` and the results callback carry `tcSelection`. It holds `repo`, `branch`, `head`,
  `source`, the pin table commit, and per build: `commit`, `engine`, `source`, `tcCommit`, and the
  pin row (`build`, `state`, `merged`).
- When every build has the same testcase commit, `shellTcCommit` / `sqlTcCommit` hold it.
- The builder log has a `[checkout]` line per build, as `prepare_tc` prints:
  `[checkout] cubrid-testcases-private-ex @ pin <engine> final -> <sha>` or `@ develop -> <sha>`.
- Each test request carries its build's testcase commit. A tester keeps one clone per testcase commit
  of a request: `repo` for the first, `repo-<12 hex>` for each further one.
- The report's **Testcase Versions** section draws the build → testcase commit map. It opens by
  itself when the builds took more than one commit.

## Dashboard

- **Test Cases Branch** and **Testcase Version** (branch head / TC pin / commit) are shown whenever
  the request runs testcases.
- A selected commit gets a toggle at the right of its row: left is the branch head commit, right is
  its TC pin commit. This works in Browse & Select, in the typed list under Manual Input, and in the
  official build list.
- The map under the commit list shows the result before the request is sent: n:1, n:n or n:m.
- `GET /api/builder/tc-pins?testType=&branch=&commits=` (Builder `GET /tc-pins`) returns the head and
  the rows. It only reads, and caches the table for 60 s and heads for 30 s. A request reads both again
  when it starts.

## Limits

- A full SQL suite lists its cases at one testcase commit, so every build of it must share one.
- VM-mode shell cases that read sibling checkouts (`~/cubrid-testcases`) see those at the branch head
  of the request, as before. Only the case's own repository follows the build's commit.
