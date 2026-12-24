#!/bin/bash
# cases.sh DIR ADDRESS:PORT NAME... [-- REPO COMMIT PATH...]
#   A testcase repository in DIR (branch develop) for the lab's real testers: the small cases NAME, all in shell/_qdr,
#   each with one known outcome, and real cases (PATH: shell/.../case) out of REPO at COMMIT, which is only read.
#   ADDRESS:PORT is the lab's counter (lab.sh): every case asks it first, so a test knows how often a case ran.
#
#   nap*      runs a few seconds and passes          (nap: 5 s, nap3_x: 3 s, ...)
#   plain     passes when its directory, TEST_BIG_SPACE and CUBRID's port are those of a regression node
#   wrong     fails always: a comparison with another answer, Korean text in it
#   flaky     fails the first time, passes the second time
#   flaky2    fails twice, passes the third time
#   flaky3    fails three times, passes the fourth time
#   silent    ends without a word: its .result stays blank, which fails
#   mute      compares nothing either, but calls "finish", whose line in the .result is enough to pass (as under CTP)
#   fatal     passes, but the server's log has a new FATAL ERROR
#   crash     passes, but leaves a core file
#   hang      never ends
#   eats*     writes 2 GB into its directory; passes when all of it fits
#   holds*    holds 400 MB of memory for 8 s and passes
#   macro     not for Linux (LINUX_NOT_SUPPORTED);  listed: in the exclusion list;  _25_unstable/x: left out by the scope
set -e
dir=$1 host=${2%:*} port=${2##*:}; shift 2
mkdir -p "$dir/shell/config"
cd "$dir"
git init -q
git config user.name lab
git config user.email lab@localhost

# small NAME LINE... : the case, with CTP's own functions and the counter's answer in $n
small() {
    local d=shell/_qdr/$1/cases
    mkdir -p "$d"
    {   printf '%s\n' '#!/bin/bash' '. $init_path/init.sh' 'init test' "exec 3<>/dev/tcp/$host/$port" "printf 'GET /$1 HTTP/1.0\\r\\n\\r\\n' >&3" 'n=$(tail -n 1 <&3)' 'exec 3>&-'
        printf '%s\n' "${@:2}" 'finish'; } > "$d/$1.sh"
}

listed=
while [ $# -gt 0 ] && [ "$1" != -- ]; do
    case "$1" in
        nap*) s=${1#nap}; s=${s%%_*}; small "$1" "sleep ${s:-5}" 'write_ok' ;;
        plain) small plain 'cubrid_rel' \
            'is="$PWD $TEST_BIG_SPACE $(grep ^cubrid_port_id $CUBRID/conf/cubrid.conf)"' \
            'case "$is" in "/home/shell/cubrid-testcases-private-ex/shell/_qdr/plain/cases /home/qa/big_space cubrid_port_id = 1568") write_ok ;; *) write_nok "$is" ;; esac' ;;
        wrong) small wrong 'printf "a line\n한글 결과\nthe end\n" > out.log' 'compare_result_between_files out.log wrong.answer'
            printf 'a line\n한글 정답\nthe end\n' > shell/_qdr/wrong/cases/wrong.answer ;;
        flaky) small flaky 'if [ "$n" -gt 1 ]; then write_ok; else write_nok "run $n of flaky"; fi' ;;
        flaky2) small flaky2 'if [ "$n" -gt 2 ]; then write_ok; else write_nok "run $n of flaky2"; fi' ;;
        flaky3) small flaky3 'if [ "$n" -gt 3 ]; then write_ok; else write_nok "run $n of flaky3"; fi' ;;
        silent) small silent 'echo "nothing is compared"' 'exit 0' ;;
        mute) small mute 'echo "nothing is compared"' ;;
        fatal) small fatal 'mkdir -p $CUBRID/log' 'echo "Time: 12/24/26 01:02:03.000 - FATAL ERROR *** file x.c, line 1 the lab" >> $CUBRID/log/fatal.err' 'write_ok' ;;
        crash) small crash 'sed -i "s/^data_buffer_size *=.*/data_buffer_size=32M/" $CUBRID/conf/cubrid.conf' \
            'cubrid createdb --db-volume-size=20M --log-volume-size=20M qdrdb en_US.utf8 > /dev/null 2>&1' 'cubrid server start qdrdb' \
            'gcore -o $CUBRID/core $(pgrep -x cub_master | head -n 1) > /dev/null 2>&1' 'cubrid server stop qdrdb' 'cubrid deletedb qdrdb' 'write_ok' ;;
        hang) small hang 'echo "now it hangs"' 'sleep 3600' 'write_ok' ;;
        eats*) small "$1" 'if dd if=/dev/zero of=big.dat bs=1M count=2048 && sync; then write_ok; else write_nok "2 GB did not fit"; fi' 'rm -f big.dat' ;;
        holds*) small "$1" 'head -c 400M /dev/zero | tail -c 400M | sleep 8' 'write_ok' ;;
        macro) small macro ': << LINUX_NOT_SUPPORTED' 'LINUX_NOT_SUPPORTED' 'write_nok "this case is not for Linux"' ;;
        listed) small listed 'write_nok "this case is in the exclusion list"'; listed=shell/_qdr/listed ;;
        unstable) small x 'write_nok "this case is unstable"'; mkdir -p shell/_25_unstable; mv shell/_qdr/x shell/_25_unstable/x ;;
        *) echo "cases.sh: no case $1" >&2; exit 2 ;;
    esac
    shift
done
[ $# -eq 0 ] || { repo=$2 commit=$3; shift 3; git -C "$repo" archive "$commit" "$@" | tar x; }
{ echo "# the lab's list"; [ -z "$listed" ] || echo "$listed"; } > shell/config/daily_regression_test_excluded_list_linux.conf
git add -A
git commit -qm cases
git branch -qM develop
