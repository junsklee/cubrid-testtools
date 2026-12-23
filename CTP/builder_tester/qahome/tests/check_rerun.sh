#!/bin/bash
# check_rerun.sh : QAHome's rerun button through the whole chain on this machine (lab.sh): QAHome's own page calls,
# CTP's re-run producer, its consumer and run_rerun.sh with rerun_shell_docker.sh, the runner, a real Builder, fake
# testers that run the small cases below with bash (tester/RerunE2E.java). About two minutes.
#
# Needs what lab.sh needs, a running test database and local_qahome.sh, and QDR_WORK. QDR_KEEP=1 keeps the lab.
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
: "${QDR_QAHOME_DIR:?}" "${QDR_QAHOME_PORT:?}" "${QDR_DB_URL:?}"
export QDR_LAB=$(mktemp -d "${QDR_WORK:-/tmp}/check_rerun.XXXXXX")
lab=$QDR_LAB
cleanup() { set +e; bash "$here/lab.sh" stop; [ -n "$QDR_KEEP" ] && echo "kept: $lab" || rm -rf "$lab"; }
trap cleanup EXIT
bash "$here/lab.sh" make

# The testcases. Each compares a file it wrote with its answer, and removes the file, as real cases do. lib.sh stands
# for CTP's init.sh, whose finish would stop this machine's CUBRID.
src=$lab/tc-src
mkdir -p "$src/shell/_qdr" "$src/shell/config" && cd "$src" && git init -q && git config user.email lab@localhost && git config user.name lab
cat > shell/_qdr/lib.sh <<'SH'
name=$(basename "$0" .sh)
set -x
function compare_result_between_files { { set +x; } 2>/dev/null; if cmp -s "$1" "$2"; then echo "$name-1 : OK" >> "$name.result"; else { echo "$name-1 : NOK"; echo "diff $1 $2 failed"; diff -y "$1" "$2"; } >> "$name.result"; fi; set -x; }
SH
for c in ok1 ok2 later still broken inpr gone faulty slow; do
    mkdir -p "shell/_qdr/$c/cases"
    printf '. ../../lib.sh\necho "what %s wrote" > out.log\ncompare_result_between_files out.log %s.answer\nrm -f out.log\n' $c $c > "shell/_qdr/$c/cases/$c.sh"
    echo "right answer of $c" > "shell/_qdr/$c/cases/$c.answer"
done
echo "what later wrote" > shell/_qdr/later/cases/later.answer
: > shell/config/daily_regression_test_excluded_list_linux.conf
# broken: only a fix of its answer makes it pass
printf '. ../../lib.sh\necho "right answer of broken" > out.log\ncompare_result_between_files out.log broken.answer\nrm -f out.log\n' > shell/_qdr/broken/cases/broken.sh
echo "wrong answer of broken" > shell/_qdr/broken/cases/broken.answer
git add -A && git commit -qm cases && git branch -qm develop
git checkout -q -b pr
echo "what inpr wrote" > shell/_qdr/inpr/cases/inpr.answer && git rm -rq shell/_qdr/gone && git commit -qam "a pull request"
git update-ref refs/pull/7/head pr && pr=$(git rev-parse pr) && git checkout -q develop && git branch -qD pr
cd "$lab"

build=11.5.0.9991-0e2e1e2
bash "$here/lab.sh" tc "$src"
bash "$here/lab.sh" start
bash "$here/lab.sh" build $build 0e2e1e2000000000000000000000000000000001
bash "$here/lab.sh" builder start
bt=$(cd "$here/../.." && pwd)
mkdir -p e2e qa
cp=$(cat classes/bt.cp):$lab/ctp/common/lib/cubrid_jdbc.jar
javac -nowarn -encoding UTF-8 -cp "$cp" -d e2e "$here/tester/RerunE2E.java" "$here/tester/LabClient.java" "$here/tester/FakeTester.java"
java "-Dbuilder.port=${QDR_BUILDER_PORT:-18089}" -cp "$cp:e2e" RerunE2E "$here/lab.sh" "$lab" "$QDR_DB_URL" "http://127.0.0.1:$QDR_QAHOME_PORT/qaresult" \
    "$QDR_QAHOME_DIR" $build "$pr" "${1:-shell_debug}" || rc=1
if [ -z "$rc" ]; then
    web=$QDR_QAHOME_DIR/webapps/qaresult
    q=$web/WEB-INF/classes:$(ls "$web"/WEB-INF/lib/*.jar | tr '\n' ':')
    javac -nowarn -encoding UTF-8 -cp "$q" -d qa "$here/lab/ReadRerunLogs.java"
    java -cp "$q:qa" ReadRerunLogs "$web" rerun.properties "$QDR_DB_URL" 2> qa.err || { tail -n 20 qa.err; rc=1; }
fi
if [ -n "$rc" ]; then
    for f in log/builder.log log/consumer.log ctp/result/shell_docker/current_runtime_logs/runtime.log; do echo "--- end of $f"; tail -n "${QDR_TAIL:-40}" "$f"; done
fi
exit ${rc:-0}
