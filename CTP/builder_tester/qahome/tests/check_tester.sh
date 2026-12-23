#!/bin/bash
# Runs cases through the real RegressionExecutor (the tester side of a regression run) in real containers.
#
#   check_tester.sh standins IMAGE                     two stand-in cases: a fatal error, a hang past a 1-minute timeout
#   check_tester.sh cases IMAGE CASES_ROOT shell/...   real cases of a checkout (CASES_ROOT holds shell/); all must run
#
# IMAGE: a per-commit test image with CUBRID in /opt/cubrid (docker images | grep _store_). One container at a time.
# Containers are named ${QDR_CONTAINER_PREFIX:-qdr-regression}_*; the work directory is under ${QDR_WORK:-/tmp}.
set -e
here=$(cd "$(dirname "$0")" && pwd)
bt=$(cd "$here/../.." && pwd)
mode=$1 image=$2; shift 2 || true
[ -n "$image" ] || { sed -n 2,9p "$0"; exit 2; }
work=$(mktemp -d "${QDR_WORK:-/tmp}/check_tester.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/workdir/shell_tc" "$work/workdir/cubrid_src" "$work/home"
# The CTP the cases run with: this tree's (a tester reads ~/cubrid-testtools/CTP)
ln -s "$(cd "$bt/../.." && pwd)" "$work/home/cubrid-testtools"
S=$bt/../common/sched/lib
cp="$bt/lib/json.jar:$bt/lib/jsch-0.1.55.jar:$S/activemq-client-5.8.0.jar:$S/geronimo-jms_1.1_spec-1.1.1.jar"
find "$bt/src" -name '*.java' ! -path '*/builder/test/*' > "$work/sources.txt"
echo "$here/tester/TesterCheck.java" >> "$work/sources.txt"
javac -nowarn -encoding UTF-8 -cp "$cp" -d "$work/classes" @"$work/sources.txt" 2> "$work/javac.log" || { cat "$work/javac.log"; exit 1; }
(cd "$bt/src" && find . -type f ! -name '*.java' | cpio -pdm --quiet "$work/classes")
cat > "$work/tester.conf" <<CONF
work_dir=$work/workdir
cubrid_src_dir=$work/workdir/cubrid_src
shell_tc_dir=$work/workdir/shell_tc
tester_port=18990
tester_advertised_address=check-tester:18990
regression_container_prefix=${QDR_CONTAINER_PREFIX:-qdr-regression}
regression_ssh_host=10.9.8.7
regression_ssh_user=qa
regression_finish_minutes=3
tc_checkout_mode=shared
CONF
run() { nice java -Duser.home="$work/home" -cp "$work/classes:$cp" TesterCheck "$work/tester.conf" "$@"; }
case "$mode" in
    standins)
        tc=$work/tc/shell/_qdr; mkdir -p "$tc/qdr_fatal/cases" "$tc/qdr_sleepy/cases"
        printf '%s\n' '. $init_path/init.sh' 'init test' 'mkdir -p $CUBRID/log' \
            'echo "Time: 12/23/26 20:40:00.000 - FATAL ERROR *** file x.c, line 1 stand-in" >> $CUBRID/log/standin.err' \
            'echo "the case passes; CTP'"'"'s check finds the fatal error"' 'write_ok' > "$tc/qdr_fatal/cases/qdr_fatal.sh"
        printf '%s\n' '. $init_path/init.sh' 'init test' 'cubrid_createdb qdrdb >/dev/null 2>&1' 'cubrid server start qdrdb' \
            'echo "server started, now hanging"' 'sleep 600' 'echo "never printed"' 'write_ok' > "$tc/qdr_sleepy/cases/qdr_sleepy.sh"
        run "$work/tc" "$image" 1 standins shell/_qdr/qdr_fatal/cases/qdr_fatal.sh shell/_qdr/qdr_sleepy/cases/qdr_sleepy.sh;;
    cases)
        root=$1; shift
        run "$root" "$image" 30 ran "$@";;
    *) sed -n 2,9p "$0"; exit 2;;
esac
