#!/bin/bash
# check_e2e.sh [shell|shell_debug] : a small daily run from the queue message to QAHome's pages, with everything real
# but the size: CTP's consumer, the runner, a Builder, two testers, the build's package in containers, QAHome with its
# import, its pages and its rerun button (tester/EndToEnd.java). Thirteen small cases with one known outcome each
# (lab/cases.sh: passes, failures, a flaky one, a hang, a crash, exclusions) and four real ones.
# Eight minutes, and one more when the build's image is not there yet. At most two containers at a time.
#
# Needs what lab.sh needs, a running test database and local_qahome.sh, Docker, and:
#   QDR_PACKAGES   directory with CUBRID-<QDR_BUILD>-Linux.x86_64[-debug].tar.gz
#   QDR_BUILD      e.g. 11.5.0.3390-d0cfb4d;  QDR_ENGINE its full commit
#   QDR_TC_REPO    a clone of cubrid-testcases-private-ex (only read);  QDR_TC_COMMIT the commit that fits the build
# QDR_KEEP=1 keeps the lab.
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && { set -a; . "${QDR_LOCAL_ENV:-$here/local.env}"; set +a; }
: "${QDR_QAHOME_DIR:?}" "${QDR_QAHOME_PORT:?}" "${QDR_DB_URL:?}" "${QDR_PACKAGES:?}" "${QDR_BUILD:?}" "${QDR_ENGINE:?}" "${QDR_TC_REPO:?}" "${QDR_TC_COMMIT:?}"
category=${1:-shell}
export QDR_LAB=$(mktemp -d "${QDR_WORK:-/tmp}/check_e2e.XXXXXX")
lab=$QDR_LAB
cleanup() { set +e; bash "$here/lab.sh" stop; [ -n "$QDR_KEEP" ] && echo "kept: $lab" || rm -rf "$lab"; }
trap cleanup EXIT
bash "$here/lab.sh" make
bash "$here/lab.sh" start
bash "$here/lab.sh" cases plain wrong flaky flaky2 flaky3 silent mute fatal crash hang nap2 macro listed unstable -- "$QDR_TC_REPO" "$QDR_TC_COMMIT" \
    shell/_06_issues/_12_2h/bug_bts_9280 shell/_01_utility/_40_broker/broker shell/_06_issues/_24_2h/cbrd_25616 shell/_06_issues/_24_2h/cbrd_25547
bash "$here/lab.sh" build "$QDR_BUILD" "$QDR_ENGINE" "$QDR_PACKAGES"
bash "$here/lab.sh" builder start
bash "$here/lab.sh" tester start 1
bash "$here/lab.sh" tester start 2
limit=3   # minutes. For "hang", which runs twice; the archive of "crash" is written inside the case and takes one or two on a busy machine
bash "$here/lab.sh" conf testers=127.0.0.1:18191,127.0.0.1:18192 case_timeout_minutes=$limit lease_minutes=5 infra_wait_minutes=5 tester_wait_minutes=1
cp=$(cat "$lab/classes/bt.cp"):$lab/ctp/common/lib/cubrid_jdbc.jar
mkdir -p "$lab/e2e" "$lab/pages"
javac -nowarn -encoding UTF-8 -cp "$cp" -d "$lab/e2e" "$here"/tester/{EndToEnd,LabClient,FakeTester}.java
rc=0
java -Dfile.encoding=UTF-8 -cp "$cp:$lab/e2e" EndToEnd "$here/lab.sh" "$lab" "$QDR_DB_URL" "http://127.0.0.1:$QDR_QAHOME_PORT/qaresult" "$QDR_QAHOME_DIR" "$QDR_BUILD" "$category" || rc=1
if [ -f "$lab/main_id" ]; then
    # QAHome's lists, case pages and marks of the run, against its rows
    javac -nowarn -encoding UTF-8 -cp "$cp" -d "$lab/pages" "$here"/java/{PageCheck,Db}.java
    java -Dfile.encoding=UTF-8 "-Ddb.url=$QDR_DB_URL" "-Dqahome.url=http://127.0.0.1:$QDR_QAHOME_PORT/qaresult" -cp "$cp:$lab/pages" PageCheck "$(cat "$lab/main_id")" || rc=1
fi
if [ $rc != 0 ]; then
    for f in log/consumer.log log/tester1.log log/tester2.log ctp/result/shell_docker/current_runtime_logs/runtime.log; do echo "--- end of $f"; tail -n "${QDR_TAIL:-25}" "$lab/$f" | cut -c1-400; done
fi
exit $rc
