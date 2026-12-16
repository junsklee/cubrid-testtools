#!/usr/bin/env python3
"""Submit one ad-hoc request to a builder and time it from the client side.

  run_request.py --builder http://host:8089 --tester host:8090 --script bench/cases/adhoc_shell.sh \
                 --official 11.5.0.3390-d0cfb4d --build-type debug --runs 2 [--reps 5] [--set key=value ...]

Prints one JSON line per repetition: request id, seconds from submit to finished, final status of
each (build, test). Server-side phase times come from the request's own logs
(docs/perf/baseline-*/tools/phases.py, attempts.py).
"""
import argparse, json, sys, time, urllib.request, urllib.error


def call(url, body=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"} if data else {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.getcode(), r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--builder", required=True)
    ap.add_argument("--tester", required=True, help="host:port the builder should use")
    ap.add_argument("--script", help="shell case file (testType shell)")
    ap.add_argument("--sql", help="SQL case file (testType sql)")
    ap.add_argument("--answer", help="expected answer file for --sql")
    ap.add_argument("--official", default="11.5.0.3390-d0cfb4d", help="comma-separated official build versions")
    ap.add_argument("--build-type", default="debug")
    ap.add_argument("--runs", type=int, default=2)
    ap.add_argument("--reps", type=int, default=1)
    ap.add_argument("--callback", default=None)
    ap.add_argument("--set", action="append", default=[], help="extra request field, key=value (value parsed as JSON if possible)")
    a = ap.parse_args()

    body = {"officialBuilds": a.official.split(","), "executionMode": "docker", "buildType": a.build_type,
            "runMode": "fixed-runs", "minRuns": a.runs, "maxRuns": a.runs, "tests": ["custom_script_test"],
            "callbackUrl": a.callback or (a.builder.rstrip("/") + "/callback"), "workerIps": [a.tester],
            "cubridBranch": "develop"}
    if a.sql:
        body.update(testType="sql", customSqlScript=open(a.sql).read(), sqlTcBranch="develop",
                    customSqlAnswer=open(a.answer).read() if a.answer else "PLACEHOLDER\n")
    else:
        body.update(testType="shell", customShellScript=open(a.script).read(), shellTcBranch="develop")
    for kv in a.set:
        k, v = kv.split("=", 1)
        try:
            body[k] = json.loads(v)
        except ValueError:
            body[k] = v

    for rep in range(a.reps):
        t0 = time.time()
        code, text = call(a.builder.rstrip("/") + "/build", body)
        if code >= 300:
            print(json.dumps({"error": "submit failed", "http": code, "body": text[:300]})); sys.exit(1)
        task = json.loads(text)["taskId"]
        started = None
        while True:
            try:
                code, text = call(a.builder.rstrip("/") + "/status?taskId=" + task, timeout=20)
                st = json.loads(text).get("status", "?") if code < 300 else "?"
            except Exception:
                st = "?"
            if st == "?":
                # a busy builder or proxy can fail one poll; only a definite answer ends the wait
                time.sleep(2)
                continue
            if st == "running" and started is None:
                started = time.time()
            if st not in ("queued", "running"):
                break
            time.sleep(0.25)
        t1 = time.time()
        print(json.dumps({"rep": rep + 1, "taskId": task, "submit_to_done_s": round(t1 - t0, 2),
                          "queued_s": round((started or t1) - t0, 2), "final": st}), flush=True)


if __name__ == "__main__":
    main()
