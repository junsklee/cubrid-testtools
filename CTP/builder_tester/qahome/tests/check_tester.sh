#!/bin/bash
# Runs cases through the real RegressionExecutor (the tester side of a regression run) in real containers.
#
#   check_tester.sh standins IMAGE                     stand-in cases: what a case finds (configuration files, var, log, umask,
#                                                      standard input), a CTP that another case has written into, a fatal error,
#                                                      a late result and none, a hang past a 1-minute timeout
#   check_tester.sh crash IMAGE                        two crashes with one SUMMARY (gcore of a server): the first is kept in
#                                                      full, the second keeps its stacks and opens the first; then a tester
#                                                      killed while a case runs, and what the next one cleans up
#   check_tester.sh cut IMAGE                          checks that are cut off: the container is removed after a crash or a failed
#                                                      server start inside the case and while an archive is written, a gdb that
#                                                      never ends (with and without an exclusion list), a check that is killed; a core
#                                                      that the list excludes; a server that leaves a core when it is stopped at the
#                                                      timeout; a job that goes on printing after its case
#   check_tester.sh rerun IMAGE                        what a re-run of a failed case adds: the files of a fix, and CTP's log
#                                                      capture (QDR_CTP: a CTP that has rerun_common.sh), also at a timeout
#   check_tester.sh cases IMAGE CASES_ROOT shell/...   real cases of a checkout (CASES_ROOT holds shell/); all must run
#
# IMAGE: a per-commit test image with CUBRID in /opt/cubrid (docker images | grep _store_). At most two containers at a time.
# Containers are named ${QDR_CONTAINER_PREFIX:-qdr-regression}_*; the work directory is under ${QDR_WORK:-/tmp}.
set -e
[ -z "$QDR_LOCAL_ENV" ] || { set -a; . "$QDR_LOCAL_ENV"; set +a; }
here=$(cd "$(dirname "$0")" && pwd)
bt=$(cd "$here/../.." && pwd)
mode=$1 image=$2; shift 2 || true
[ -n "$image" ] || { sed -n 2,20p "$0"; exit 2; }
work=$(mktemp -d "${QDR_WORK:-/tmp}/check_tester.XXXXXX")
# QDR_KEEP=DIR: what the crash mode archived goes there (check_analysis.sh reads it)
trap '[ -z "$QDR_KEEP" ] || [ ! -d "$work/home/ERROR_BACKUP" ] || { mkdir -p "$QDR_KEEP"; mv "$work/home/ERROR_BACKUP" "$work"/tester_*/*.reply.json "$QDR_KEEP/"; }; rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/home"
# The CTP the cases run with: QDR_CTP, or this tree's; from a repository, as testers have it. QDR_OWN_CTP=1: as a tester with
# shell_ctp_from_repo=false, which copies ~/cubrid-testtools/CTP for each case
ctp=$(cd "${QDR_CTP:-$bt/..}/.." && pwd)
ln -s "$ctp" "$work/home/cubrid-testtools"
git init -q --bare "$work/ctp.git"
(   cd "$ctp" && export GIT_DIR=$work/ctp.git GIT_INDEX_FILE=$work/ctp.index
    git --work-tree=. -c core.autocrlf=false add -f CTP/bin CTP/common CTP/conf CTP/sql CTP/shell CTP/isolation
    git update-ref refs/heads/develop "$(git -c user.name=t -c user.email=t@localhost commit-tree "$(git write-tree)" -m CTP)" )
S=$bt/../common/sched/lib
cp="$bt/lib/json.jar:$bt/lib/jsch-0.1.55.jar:$S/activemq-client-5.8.0.jar:$S/geronimo-jms_1.1_spec-1.1.1.jar"
find "$bt/src" -name '*.java' ! -path '*/builder/test/*' > "$work/sources.txt"
echo "$here/tester/TesterCheck.java" >> "$work/sources.txt"
javac -nowarn -encoding UTF-8 -cp "$cp" -d "$work/classes" @"$work/sources.txt" 2> "$work/javac.log" || { cat "$work/javac.log"; exit 1; }
(cd "$bt/src" && find . -type f ! -name '*.java' | cpio -pdm --quiet "$work/classes")
# run PORT ARGS... : TesterCheck as the tester on that port, with a work directory of its own
run() {
    local port=$1 dir=$work/tester_$1; shift
    mkdir -p "$dir/shell_tc" "$dir/cubrid_src"
    cat > "$work/$port.conf" <<CONF
work_dir=$dir
cubrid_src_dir=$dir/cubrid_src
shell_tc_dir=$dir/shell_tc
tester_port=$port
tester_advertised_address=check-tester:$port
regression_container_prefix=${QDR_CONTAINER_PREFIX:-qdr-regression}
regression_ssh_host=10.9.8.7
regression_ssh_user=qa
regression_finish_minutes=${finish:-3}
regression_crash_minutes=${finish:-60}
tc_checkout_mode=shared
ctp_sql_repo=file://$work/ctp.git
ctp_sql_ref=develop
shell_ctp_from_repo=$([ -n "$QDR_OWN_CTP" ] && echo false || echo true)
CONF
    nice java -Duser.home="$work/home" -cp "$work/classes:$cp" TesterCheck "$work/$port.conf" "$@"
}
case "$mode" in
    standins)
        tc=$work/tc/shell/_qdr; mkdir -p "$tc/qdr_conf/cases" "$tc/qdr_fatal/cases" "$tc/qdr_sleepy/cases" "$tc/qdr_late/cases" "$tc/qdr_blank/cases" "$tc"/qdr_ctp{1,2}/cases
        # What a case does to its CTP stays with it
        for n in 1 2; do
            printf '%s\n' '. $init_path/init.sh' 'init test' 'echo "CTP on $(stat -f -c %T $CTP_HOME)"' \
                '[ ! -e $init_path/qdr_left ] && [ -s $CTP_HOME/bin/ini.sh ] && ! grep qdr_left $init_path/init.sh && write_ok || write_nok "of another case"' \
                'echo left > $init_path/qdr_left; echo "# qdr_left" >> $init_path/init.sh; rm $CTP_HOME/bin/ini.sh' \
                '[ -s $init_path/qdr_left ] && [ ! -e $CTP_HOME/bin/ini.sh ] && grep qdr_left $init_path/init.sh && write_ok || write_nok "cannot write"' > "$tc/qdr_ctp$n/cases/qdr_ctp$n.sh"
        done
        printf '%s\n' 'left=$(cd $CUBRID && ls -A var && find log -type f && ls conf | grep org)' '. $init_path/init.sh' 'init test' \
            '[ -z "$left" ] && write_ok || write_nok "left: $left"' '[ "$(umask)" = 0002 ] && write_ok || write_nok "umask $(umask)"' \
            'read -t 2 line; [ $? -gt 128 ] && write_ok || write_nok "standard input ends"' \
            'cd $CUBRID/conf && grep -v "^#" cubrid.conf cubrid_ha.conf cubrid_broker.conf' > "$tc/qdr_conf/cases/qdr_conf.sh"
        printf '%s\n' '. $init_path/init.sh' 'init test' 'mkdir -p $CUBRID/log' \
            'echo "Time: 12/23/26 20:40:00.000 - FATAL ERROR *** file x.c, line 1 stand-in" >> $CUBRID/log/standin.err' \
            'echo "the case passes; CTP'"'"'s check finds the fatal error"' 'write_ok' > "$tc/qdr_fatal/cases/qdr_fatal.sh"
        printf '%s\n' '. $init_path/init.sh' 'init test' 'cubrid_createdb qdrdb >/dev/null 2>&1' 'cubrid server start qdrdb' \
            'echo "server started, now hanging"' 'sleep 600' 'echo "never printed"' 'write_ok' > "$tc/qdr_sleepy/cases/qdr_sleepy.sh"
        # A result that is written after the case's end, by something the case left running, and one that never comes
        printf '%s\n' '. $init_path/init.sh' 'init test' '(sleep 4; write_ok) < /dev/null > /dev/null 2>&1 &' > "$tc/qdr_late/cases/qdr_late.sh"
        printf '%s\n' '. $init_path/init.sh' 'init test' 'echo "ends without a result"' > "$tc/qdr_blank/cases/qdr_blank.sh"
        run 18990 "$work/tc" "$image" 1 standins shell/_qdr/qdr_{conf/cases/qdr_conf,ctp1/cases/qdr_ctp1,ctp2/cases/qdr_ctp2,fatal/cases/qdr_fatal,late/cases/qdr_late,blank/cases/qdr_blank,sleepy/cases/qdr_sleepy}.sh;;
    crash)
        tc=$work/tc/shell/_qdr
        for n in qdr_core1 qdr_core2; do
            mkdir -p "$tc/$n/cases"
            # gcore writes the core a crash would leave: of cub_master, which takes seconds, or with
            # QDR_CORE_OF=cub_server one of 2.7 GB, which takes minutes. The first one is found inside the case, by the
            # check of CTP's cubrid wrapper before deletedb, the second one after the case
            printf '%s\n' '. $init_path/init.sh' 'init test' \
                'sed -i "s/^data_buffer_size *=.*/data_buffer_size=32M/" $CUBRID/conf/cubrid.conf' \
                'cubrid createdb --db-volume-size=20M --log-volume-size=20M qdrdb en_US.utf8 >/dev/null 2>&1' \
                'cubrid server start qdrdb' "pid=\$(pgrep -x ${QDR_CORE_OF:-cub_master} | head -n 1)" \
                'gcore -o $CUBRID/core $pid > /dev/null 2>&1; ls -s $CUBRID/core.*' \
                'cubrid server stop qdrdb' "$([ $n = qdr_core2 ] || echo 'cubrid deletedb qdrdb')" 'write_ok' > "$tc/$n/cases/$n.sh"
        done
        mkdir -p "$tc/qdr_killed/cases"
        printf '%s\n' 'echo running; sleep 300' > "$tc/qdr_killed/cases/qdr_killed.sh"
        run 18990 "$work/tc" "$image" 10 crash shell/_qdr/qdr_core1/cases/qdr_core1.sh shell/_qdr/qdr_core2/cases/qdr_core2.sh > "$work/crash.log" 2>&1 &
        crash=$!
        # A tester killed while a case runs leaves a container and a work directory; the next one removes both
        run 18991 "$work/tc" "$image" 10 killed shell/_qdr/qdr_killed/cases/qdr_killed.sh > "$work/killed.log" 2>&1 &
        killed=$!
        for i in $(seq 1 120); do grep -q "case is running" "$work/killed.log" && break; sleep 0.5; done
        grep -q "case is running" "$work/killed.log" || { cat "$work/killed.log"; kill $killed $crash; docker ps -aq --filter "name=${QDR_CONTAINER_PREFIX:-qdr-regression}_" | xargs -r docker rm -f; exit 1; }
        pkill -9 -f "TesterCheck $work/18991.conf" || true
        wait $killed || true
        rc=0
        run 18991 "$work/tc" "$image" 10 leftovers || rc=1
        wait $crash || rc=1
        cat "$work/crash.log"
        [ $rc = 0 ] && echo "CRASH CHECK PASSED" || { echo "CRASH CHECK FAILED"; exit 1; };;
    cut)
        tc=$work/tc/shell/_qdr finish=1
        put() {
            mkdir -p "$tc/$1/cases"
            printf '%s\n' '. $init_path/init.sh' 'init test' \
                'cubrid createdb --db-volume-size=20M --log-volume-size=20M qdrdb en_US.utf8 > /dev/null 2>&1' \
                'cubrid server start qdrdb' "${@:2}" > "$tc/$1/cases/$1.sh"
        }
        core='gcore -o $CUBRID/core $(pgrep -x cub_master | head -n 1) > /dev/null 2>&1; ls -s $CUBRID/core.*'
        gdb='printf "#!/bin/bash\nsleep 1000\n" > $CUBRID/bin/gdb; chmod +x $CUBRID/bin/gdb'
        put qdr_gone_inside write_ok "$core" 'cubrid server stop qdrdb' 'cubrid deletedb qdrdb' 'echo the case goes on' 'sleep 600'
        # the first one, so that a full archive is written: that takes seconds
        put qdr_gone_after write_ok "$core" 'head -c 400M /dev/urandom > $CUBRID/fill'
        # a log volume that is none: the server does not start, and CTP's cubrid wrapper backs that up. Only without the empty line
        # in its list of failures to ignore: with that line grep -f takes every failure for one of them
        put qdr_gone_start write_ok 'sed -i "/^$/d" $init_path/recovery_ignore_item.conf' 'cubrid server stop qdrdb' \
            'dd if=/dev/zero of=qdrdb_lgat bs=1M count=1 conv=notrunc' 'cubrid server start qdrdb' 'echo the case goes on' 'sleep 600'
        put qdr_killed_check write_ok "$core" '(until grep -qs "did not finish" /workspace/regression/result; do sleep 0.01; done; pkill -9 -f crash_check.sh) &'
        put qdr_excluded write_ok "$core"
        put qdr_gdb write_ok "$core" "$gdb"
        put qdr_gdb_excludes write_ok "$core" "$gdb"
        put qdr_stop write_ok 'gcore -o $CUBRID/held $(pgrep -x cub_master | head -n 1) > /dev/null 2>&1' \
            '(while pgrep -x cub_server > /dev/null; do sleep 0.1; done; mv $CUBRID/held.* $CUBRID/core.4711) &' 'echo now hanging' 'sleep 600'
        put qdr_dots '(while :; do printf .; sleep 0.01; done) &' write_ok
        c() { echo "shell/_qdr/$1/cases/$1.sh"; }
        # this one's archive has to be written to its end: the usual limits, not the one minute of the others
        (finish=; run 18991 "$work/tc" "$image" 1 cut $(c qdr_stop)) > "$work/second.log" 2>&1 &
        rc=0
        run 18990 "$work/tc" "$image" 10 cut $(for n in gone_after gone_inside gone_start killed_check excluded dots gdb gdb_excludes; do c qdr_$n; done) || rc=1
        wait $! || rc=1
        cat "$work/second.log"
        [ $rc = 0 ] && echo "CUT CHECK PASSED" || { echo "CUT CHECK FAILED"; exit 1; };;
    rerun)
        for n in qdr_rerun qdr_rerun_slow; do
            d=$work/tc/shell/_qdr/$n/cases; mkdir -p "$d"
            printf '%s\n' '#!/bin/bash' '. $init_path/init.sh' 'init test' 'cat new.txt' 'echo "line $LINENO of 13 says so"' \
                'echo "what the case wrote" > out.log' 'echo "left behind" > left.txt' 'echo "one more line" >> tracked.txt' \
                'head -c 3000 /dev/urandom > binary.bin' 'rm -f out.log' "$([ $n = qdr_rerun ] && echo : || echo 'sleep 600')" \
                'if cmp expected.txt the.answer; then write_ok; else write_nok; fi' ':' > "$d/$n.sh"
            echo "wrong answer" > "$d/the.answer"; echo "right answer" > "$d/expected.txt"; echo "a line" > "$d/tracked.txt"
        done
        git -C "$work/tc" init -q
        git -C "$work/tc" add -A
        git -C "$work/tc" -c user.name=qdr -c user.email=qdr@localhost commit -q -m cases
        (RERUN_TAG=check; . "$work/home/cubrid-testtools/CTP/common/ext/rerun/rerun_common.sh"; rerun_capture_script) > "$work/capture.sh"
        export QDR_CAPTURE=$work/capture.sh
        run 18991 "$work/tc" "$image" 1 rerun shell/_qdr/qdr_rerun_slow/cases/qdr_rerun_slow.sh > "$work/slow.log" 2>&1 &
        rc=0
        run 18990 "$work/tc" "$image" 5 rerun shell/_qdr/qdr_rerun/cases/qdr_rerun.sh || rc=1
        wait $! || rc=1
        cat "$work/slow.log"
        [ $rc = 0 ] && echo "RERUN CHECK PASSED" || { echo "RERUN CHECK FAILED"; exit 1; };;
    cases)
        root=$1; shift
        run 18990 "$root" "$image" 30 ran "$@";;
    *) sed -n 2,20p "$0"; exit 2;;
esac
