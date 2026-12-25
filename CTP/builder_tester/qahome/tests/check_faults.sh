#!/bin/bash
# check_faults.sh [SCENARIO...] : breaks everything that can break during a daily run, one thing at a time, in small runs
# with real testers and containers (tester/FaultsE2E.java; docs/QAHOME_REGRESSION.md, section 10). Whatever happens, each
# case must end with the verdict it has on a healthy system, once, and the run with one import. About a minute each:
#
#   container dockerrun tester host frozen     a case's container is killed; "docker run" fails; a tester's process dies and
#                                              comes back; its host is gone for good; its host stands still without a word
#   builder runner consumer cancel power       each part killed in mid-run; QAHome's cancel; everything at once
#   disk slowdisk memory slowdocker            a case fills a tester's disk; its disk is slow; its memory is short, and Docker slow
#   slowio                                     the disk of Builder and testers stands still again and again (ten minutes; needs gcc)
#   database qahome import                     QAHome's database or web server is away; the runner dies during the import call
#   nobody package two                         no tester is left; the build's package is broken; two messages in the queue
#
# Needs what check_e2e.sh needs, QDR_CUBRID_ENV (the test database is stopped for a moment), and for "disk" and "slowdisk"
#   QDR_SMALL_DISK   a directory on a file system with 0.6 to 1.8 GB free, which is full for some minutes. /run/user/<uid> is
#                    one that needs no root. But it is memory, and the account's login sessions keep their sockets there:
#                    meanwhile VS Code, for example, can make no new ones
# QDR_KEEP=1 keeps the lab. At most two containers at a time.
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && { set -a; . "${QDR_LOCAL_ENV:-$here/local.env}"; set +a; }
: "${QDR_QAHOME_DIR:?}" "${QDR_QAHOME_PORT:?}" "${QDR_DB_URL:?}" "${QDR_PACKAGES:?}" "${QDR_BUILD:?}" "${QDR_ENGINE:?}" "${QDR_CUBRID_ENV:?}"
for s in "${@:-disk}"; do case "$s" in disk|slowdisk) : "${QDR_SMALL_DISK:?is not set: see the head of this script}" ;; esac; done
export QDR_LAB=$(mktemp -d "${QDR_WORK:-/tmp}/check_faults.XXXXXX")
lab=$QDR_LAB
cleanup() { set +e; bash "$here/lab.sh" stop; [ -n "$QDR_KEEP" ] && echo "kept: $lab" || rm -rf "$lab"; }
trap cleanup EXIT
bash "$here/lab.sh" make
bash "$here/lab.sh" start
bash "$here/lab.sh" cases nap3_1 nap3_2 nap3_3 nap3_4 nap3_5 flaky wrong eats1 eats2 holds1 holds2 unstable
bash "$here/lab.sh" build "$QDR_BUILD" "$QDR_ENGINE" "$QDR_PACKAGES"
cp=$(cat "$lab/classes/bt.cp"):$lab/ctp/common/lib/cubrid_jdbc.jar
mkdir -p "$lab/e2e"
javac -nowarn -encoding UTF-8 -cp "$cp" -d "$lab/e2e" "$here"/tester/{FaultsE2E,LabClient,FakeTester}.java
java -Dfile.encoding=UTF-8 "-Dcubrid.env=$QDR_CUBRID_ENV" "-Dsmall.disk=$QDR_SMALL_DISK" -Dimage=cubridci/cubridci:test_rl8.10 -cp "$cp:$lab/e2e" \
    FaultsE2E "$here/lab.sh" "$lab" "$QDR_DB_URL" "http://127.0.0.1:$QDR_QAHOME_PORT/qaresult" "$QDR_QAHOME_DIR" "$QDR_BUILD" "$@"
