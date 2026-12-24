#!/bin/bash
# check_ctp.sh [quick|timeouts|crashes [CASE...]] : do CTP's shell runner and ours write the same rows?
#
# The same small cases (ctp/cases.sh: results of every kind, ways to end, timeouts, core files, repeats, exclusions) go
# through CTP's own "ctp.sh shell", which writes to the test database itself, and through the consumer, the runner, a Builder and
# a tester of the lab (lab.sh). Then every column of the rows is compared (ctp/CtpCheck.java). A difference that is not in
# ctp/known.txt, and one there that is gone, is an error. Without an argument all three groups, one after another.
#
#   check_ctp.sh real shell/DIRECTORY...             real cases (QDR_TC_REPO at QDR_TC_COMMIT) in the same way, all but their
#                                                    console output: does a case that fails here fail with CTP, too?
#   check_ctp.sh compare CTP_MAIN_ID OUR_MAIN_ID [HUB_LOG]   once more, for rows that are in the database (QDR_LINES=N: so many
#                                                    lines of a text; HUB_LOG: the lab's log/hub.log, which counted the runs;
#                                                    QDR_REAL=1: they are of real cases)
#   check_ctp.sh show MAIN_ID CASE                   all that the database has of a case
#
# quick takes about 30 minutes, timeouts 25, crashes 40. Two containers at a time, one of each side.
# Needs what lab.sh needs, a running test database whose broker the containers reach (it listens on all addresses), Docker,
# and QDR_PACKAGES, QDR_BUILD, QDR_ENGINE (local.env.example). QDR_KEEP=1 keeps the lab.
set -e
# Nothing that this script starts gets a descriptor of its caller: a left-over would keep the lock of "flock FILE check_ctp.sh".
# 255 is bash's own, for this file
for fd in /proc/$$/fd/*; do fd=${fd##*/}; [ "$fd" -le 2 ] || [ "$fd" = 255 ] || eval "exec $fd>&-"; done
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && { set -a; . "${QDR_LOCAL_ENV:-$here/local.env}"; set +a; }
: "${QDR_CTP:?}" "${QDR_DB_URL:?}" "${QDR_PACKAGES:?}" "${QDR_BUILD:?}" "${QDR_ENGINE:?}"
group=${1:-all}
[ $# -eq 0 ] || shift
if [ "$group" = all ]; then
    rc=0
    trap 'kill $!; wait; exit 143' TERM INT     # the group that runs ends with this script: it is waited for, not in the foreground
    for g in quick timeouts crashes; do bash "$0" $g & wait $! || rc=1; done
    exit $rc
fi

export QDR_LAB=$(mktemp -d "${QDR_WORK:-/tmp}/check_ctp.XXXXXX")
lab=$QDR_LAB
node=qdr-ctp-node-$$
cleanup() {
    set +e
    docker rm -f "$node" > /dev/null 2>&1
    { pkill -P $$; wait; } 2> /dev/null         # the import, and what this script waited for when something ended it
    [ ! -f "$lab/.qdr_lab" ] || bash "$here/lab.sh" stop
    [ -n "$QDR_KEEP" ] && echo "kept: $lab" || rm -rf "$lab"
}
trap cleanup EXIT
[ "$group" != real ] || { : "${1:?}" "${QDR_TC_REPO:?}" "${QDR_TC_COMMIT:?}"; QDR_REAL=1; }
check=(java -Dfile.encoding=UTF-8 "-Ddb.url=$QDR_DB_URL" ${QDR_ALL:+-Dall=true} ${QDR_REAL:+-Dreal=true} "-Dlines=${QDR_LINES:-4}" -cp "$QDR_CTP/common/lib/cubrid_jdbc.jar:$lab/check" CtpCheck)
compile() { mkdir -p "$lab/check"; javac -nowarn -encoding UTF-8 -cp "$QDR_CTP/common/lib/cubrid_jdbc.jar" -d "$lab/check" "$here"/ctp/CtpCheck.java "$here"/java/Db.java; }

case "$group" in
    compare) compile; "${check[@]}" compare "$1" "$2" "$here/ctp/known.txt" ${3:+"$3"}; exit ;;
    show) compile; "${check[@]}" show "$1" "$2"; exit ;;
esac
case "$group" in
    quick) minutes=1 ;;
    timeouts) minutes=1 ;;
    crashes) minutes=10 ;;     # CTP's clock goes on while it looks at a core, and that takes it minutes
    real) minutes=20 ;;
    *) sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
addr=$(ip -4 -o addr show docker0 | awk '{sub("/.*", "", $4); print $4}')
import_port=${QDR_IMPORT_PORT:-31619}
bash "$here/lab.sh" make
compile
# java itself, not a function: the trap ends the children of this shell
"${check[@]}" import "$import_port" > "$lab/log/import.log" 2>&1 < /dev/null &
bash "$here/lab.sh" start
bash "$here/ctp/cases.sh" "$lab/tc-src" "$addr:${QDR_COUNTER_PORT:-31618}" "$group" "$@"
bash "$here/lab.sh" tc "$lab/tc-src"
bash "$here/lab.sh" build "$QDR_BUILD" "$QDR_ENGINE" "$QDR_PACKAGES"
bash "$here/lab.sh" builder start
bash "$here/lab.sh" tester start 1
# crash_full_archives: CTP archives every crash. Ours links the fourth crash of a run with the same SUMMARY to the first archive (design,
# section 8; check_tester.sh crash), and the made-up crashes all have one SUMMARY
bash "$here/lab.sh" conf testers=127.0.0.1:18191 case_timeout_minutes=$minutes testcase_retry_num=2 lease_minutes=5 infra_wait_minutes=5 tester_wait_minutes=1 crash_full_archives=1000 \
    "feedback_notice_qahome_url=http://127.0.0.1:$import_port/import?main_id=<MAINID>"
mkdir -p "$lab/node/conf" "$lab/node/out"
: > "$lab/node/conf/core_excludes"
if [ "$group" = crashes ]; then
    echo qdr_skip > "$lab/node/conf/core_excludes"
    bash "$here/lab.sh" conf "core_exclude_file=$lab/node/conf/core_excludes"
fi
# CUBRID's settings are ours on both sides
grep '^default\.' "$lab/ctp/conf/shell_docker.conf" > "$lab/node/conf/default.conf"

msg=$(bash "$here/lab.sh" send shell "$QDR_BUILD" | sed -n 's/^MSG_ID //p')
bash "$here/lab.sh" consumer start
# CTP's side runs in the image that the tester makes for its first case
images() { docker image ls --format '{{.Repository}}:{{.Tag}}' "qdr-test:${QDR_ENGINE:0:7}_store_release_*" | head -n 1; }
for i in $(seq 600); do image=$(images); [ -z "$image" ] || break; sleep 1; done
[ -n "$image" ] || { echo "the tester makes no image"; tail -n 30 "$lab/log/tester1.log"; exit 1; }
IFS=: read -r _ _ _ db_port db_name _ <<< "$QDR_DB_URL"
nice docker run --rm --init --name "$node" --memory 4g --memory-swap 4g --cpus 2 --shm-size=2g -v "$QDR_CTP:/in/CTP:ro" -v "$lab/tc-src:/in/tc:ro" \
    -v "$lab/node/conf:/in/conf:ro" -v "$here/ctp:/in/tools:ro" -v "$lab/node/out:/out" -e "DB=$addr:$db_port:$db_name" -e CATEGORY=shell_ctp \
    -e TIMEOUT=$((minutes * 60)) -e RETRIES=2 -e "HOST_UID=$(id -u)" -e "HOST_GID=$(id -g)" --entrypoint bash "$image" /in/tools/node.sh > "$lab/log/node.log" 2>&1 < /dev/null &
ctp=$!

rc=0
run=$lab/ctp/result/shell_docker/$msg
"${check[@]}" finished "$msg" 120 || rc=1
grep -E 'runner exit|^\[runner\]' "$run/runner.log" | tail -n 2
wait "$ctp" || { echo "CTP's side ended with an error:"; tail -n 5 "$lab/log/node.log" "$lab/node/out/ctp.txt"; rc=1; }
grep -E '^(Not tested|Not run alone|Write given up|Accounting|Outcome|Tester|Left out|Configuration)' "$run/report.txt" || true
ours=$(sed -n 's/.*shell_main \([0-9][0-9]*\): .* to run, .*/\1/p' "$run/runner.log" | head -n 1)
"${check[@]}" compare "$(tr -d '[:space:]' < "$lab/node/out/logs/current_task_id")" "$ours" "$here/ctp/known.txt" "$lab/log/hub.log" || rc=1
exit $rc
