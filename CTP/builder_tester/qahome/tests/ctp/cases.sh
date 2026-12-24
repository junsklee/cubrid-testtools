#!/bin/bash
# cases.sh DIR ADDRESS:PORT GROUP [NAME...]
#   The testcase repository of check_ctp.sh in DIR (branch develop): small cases that try everything CTP's shell runner and
#   ours must do alike. GROUP: quick (a, b, e, f), timeouts (c) or crashes (d); with NAMEs only these of it. Or
#   GROUP real, and the NAMEs are directories (shell/...) of the real repository, QDR_TC_REPO at QDR_TC_COMMIT.
#   ADDRESS:PORT is the lab's counter (lab.sh). Every case asks it first, under the name of its side (ctp.NAME, docker.NAME).
#
#   a_*  what can stand in a .result, and when       b_*  how a case can run and end, what it leaves behind
#   c_*  timeouts                                    d_*  core files and fatal errors
#   e_*  failures that are repeated                  f_*  which cases a run has: names, macro, exclusion list
#
# A case that is right on both sides ends with the same row on both. What the row is does not matter here: some are
# failures. Cases that must differ stand in known.txt with the reason.
set -e
dir=$1 host=${2%:*} port=${2##*:} group=$3; shift 3
only=$*
mkdir -p "$dir/shell/config"
cd "$dir"
git init -q
git config user.name lab
git config user.email lab@localhost

wanted() { [ -z "$only" ] || [[ " $only " == *" $1 "* ]]; }

# t NAME [PARENT] < BODY: the case PARENT/NAME (shell/_qdr/NAME). In BODY $c is its name, $r its .result, and $n says which
# of its runs this is
t() {
    wanted "$1" || { cat > /dev/null; return 0; }
    local d=${2:-shell/_qdr}/$1/cases
    mkdir -p "$d"
    {   cat <<X
#!/bin/bash
c=$1 r=$1.result
if [ -d /workspace/regression ]; then side=docker; else side=ctp; fi
exec 3<>/dev/tcp/$host/$port; printf 'GET /%s.%s HTTP/1.0\\r\\n\\r\\n' \$side \$c >&3; n=\$(tail -n 1 <&3); exec 3>&-
ok() { echo "\$c-\$1 : OK" >> \$r; }
nok() { echo "\$c-\$1 : NOK \$2" >> \$r; }
X
        cat; } > "$d/$1.sh"
}

list=()   # lines of the exclusion list

quick() {
    # ------------------------------------------------------------ a: the text of a .result
    t a_ok <<'X'
ok 1
X
    t a_nok <<'X'
nok 1
X
    t a_mixed <<'X'
ok 1; nok 2; ok 3
X
    t a_fail <<'X'
echo "$c-1 : FAIL" >> $r
X
    t a_lower <<'X'
echo "$c-1 : nok" >> $r
X
    t a_in_word <<'X'
echo "$c-1 : UNKNOKED" >> $r
X
    t a_no_number <<'X'
echo " : OK" >> $r
X
    t a_text <<'X'
echo "nothing was compared" >> $r
X
    t a_blanks_around <<'X'
printf '   %s-1 : NOK  \n   second  \n\n\n  \t\n third\t\n\n' $c > $r
X
    t a_blank <<'X'
echo "writes nothing"
X
    t a_empty <<'X'
: > $r
X
    t a_spaces <<'X'
printf '   \t  \n \t\n' > $r
X
    t a_control <<'X'
printf '\001\002\000\033\007\n\014' > $r
X
    t a_deleted <<'X'
rm -f $r
X
    t a_directory <<'X'
rm -f $r; mkdir -p $r; echo "x : OK" > $r/x
X
    t a_symlink <<'X'
echo "$c-1 : OK" > other.txt; rm -f $r; ln -s other.txt $r
X
    t a_unreadable <<'X'
ok 1; chmod 000 $r
X
    t a_no_newline <<'X'
printf '%s-1 : OK' $c > $r
X
    t a_no_newline_nok <<'X'
printf '%s-1 : OK\n%s-2 : NOK' $c $c > $r
X
    t a_crlf <<'X'
printf '%s-1 : OK\r\n%s-2 : NOK\r\n' $c $c > $r
X
    t a_cr <<'X'
printf '%s-1 : OK\r%s-2 : NOK\r' $c $c > $r
X
    t a_bom <<'X'
printf '\357\273\277%s-1 : OK\n' $c > $r
X
    t a_bom_only <<'X'
printf '\357\273\277' > $r
X
    t a_utf8 <<'X'
printf '%s-1 : NOK \352\262\260\352\263\274 \342\200\230x\342\200\231 \360\237\230\200 \303\251\n' $c > $r
X
    t a_utf8_ok <<'X'
printf '%s-1 : OK \352\262\260\352\263\274 \342\200\230x\342\200\231 \360\237\230\200 \303\251\n' $c > $r
X
    t a_euckr <<'X'
printf '\261\342\264\353\260\252 : OK\n%s-2 : NOK \260\341\260\372\n' $c > $r
X
    t a_euckr_ok <<'X'
printf '\261\342\264\353\260\252 : OK\n' > $r
X
    t a_bad_utf8 <<'X'
printf '\300\257 \355\240\200 \364\220\200\200 \342\202 \377\376 : OK\n%s : NOK \352\262' $c > $r
X
    t a_nul <<'X'
printf '%s-1 : OK\000tail\n\000\n%s-2 : OK\n' $c $c > $r
X
    t a_nul_nok <<'X'
printf '%s-1 : OK\000tail\n\000\n%s-2 : NOK\n' $c $c > $r
X
    t a_markup <<'X'
cat >> $r <<'Y'
a-1 : NOK <b>bold</b> &amp; <script>alert(1)</script> <!--HTMLESCAPESTART-->
a-2 : 'single' "double" back\slash \' \n %s ${HOME} `id` ; -- /* */
\
Y
X
    t a_long_first <<'X'
nok 1; head -c 200000 /dev/zero | tr '\0' x >> $r; echo >> $r; ok 2
X
    t a_long_middle <<'X'
ok 1; head -c 200000 /dev/zero | tr '\0' x >> $r; echo >> $r; nok 2; head -c 200000 /dev/zero | tr '\0' y >> $r; echo >> $r; ok 3
X
    t a_long_last <<'X'
ok 1; head -c 200000 /dev/zero | tr '\0' x >> $r; echo >> $r; nok 2
X
    t a_long_ok <<'X'
ok 1; head -c 200000 /dev/zero | tr '\0' x >> $r; echo >> $r; ok 2
X
    t a_long_wide <<'X'
# the limit counts characters, and one of these is two for Java: it falls between the two
nok 1; { printf x; printf '\360\237\230\200%.0s' $(seq 70000); echo; } >> $r; ok 2
X
    t a_long_korean <<'X'
yes "$(printf '\352\262\260\352\263\274')" | head -n 40000 | tr '\n' ' ' >> $r; echo >> $r; nok 2
X
    t a_huge <<'X'
yes "a line of a very long result" | head -c 2600000 > $r; nok 1; yes "another line" | head -c 2600000 >> $r
X
    t a_huge_ok <<'X'
yes "a line of a very long result" | head -c 5000000 > $r
X
    t a_console_nok <<'X'
echo "$c-1 : NOK on the console only"; ok 1
X
    t a_late0 <<'X'
( sleep 0.3; ok 1 ) > /dev/null 2>&1 &
X
    t a_late_deleted <<'X'
rm -f $r; ( sleep 0.4; ok 1 ) > /dev/null 2>&1 &
X
    t a_late1 <<'X'
( sleep 1; ok 1 ) > /dev/null 2>&1 &
X
    t a_late4 <<'X'
( sleep 4; ok 1 ) > /dev/null 2>&1 &
X
    t a_late10 <<'X'
( sleep 10; ok 1 ) > /dev/null 2>&1 &
X
    t a_late_nok <<'X'
ok 1; ( sleep 5; nok 2 ) > /dev/null 2>&1 &
X
    t a_core_text <<'X'
echo " : NOK found core file, says the case itself" >> $r
X
    t a_fatal_text <<'X'
echo " : NOK found fatal error on host x(y)" >> $r
X
    t a_error_text <<'X'
echo " : NOK found SERVER-START error on host x (y)" >> $r
X
    t a_end_marker <<'X'
ok 1; echo "ALL_COMPLETED" >> $r; nok 2
X
    t a_start_marker <<'X'
ok 1; echo "ALL_STARTED" >> $r; nok 2
X
    # ------------------------------------------------------------ b: how a case runs, ends, and what it leaves
    t b_exit1 <<'X'
ok 1; exit 1
X
    t b_exit137 <<'X'
ok 1; exit 137
X
    t b_exit_early <<'X'
echo "leaves"; exit 3
ok 1
X
    t b_killed <<'X'
ok 1; kill -9 $$
X
    t b_killed_early <<'X'
echo "before"; kill -9 $$; ok 1
X
    t b_term <<'X'
ok 1; kill -TERM $$; sleep 1; nok 2 "still there"
X
    t b_int <<'X'
ok 1; kill -INT $$; sleep 1; nok 2 "still there"
X
    t b_segv <<'X'
ok 1; kill -SEGV $$; sleep 1; nok 2 "still there"
X
    t b_pipe <<'X'
yes | head -n 1; s=${PIPESTATUS[0]}
[ $s = 141 ] && ok 1 || nok 1 "yes ended with $s"
X
    t b_syntax <<'X'
ok 1
if then
ok 2
X
    t b_crlf_script < <(printf 'ok 1\r\nnok 2 "a script with DOS lines"\r\n')
    t b_set_e <<'X'
set -e; ok 1; false; nok 2
X
    t b_trap <<'X'
trap 'ok 1' EXIT; exit 0
X
    t b_unknown <<'X'
ok 1; no_such_program_qdr -x; nok 2
X
    t b_group_kill <<'X'
ok 1; kill -9 0
X
    t b_group_term <<'X'
trap '' TERM; ok 1; kill 0; sleep 1; ok 2
X
    t b_group_nok <<'X'
nok 1; echo "ends its process group"; kill -9 0
X
    t b_job_quiet <<'X'
ok 1; ( sleep 25; nok 2 ) > /dev/null 2>&1 &
X
    t b_job_console <<'X'
nok 1; ( while sleep 3; do echo "still there"; done ) &
X
    t b_job_console_ok <<'X'
ok 1; ( while sleep 3; do echo "still there"; done ) &
X
    t b_rm_dir <<'X'
nok 1; rm -rf "$PWD"
X
    t b_rm_case <<'X'
ok 1; rm -rf ../../$c
X
    t b_mv_dir <<'X'
ok 1; mv ../cases ../elsewhere
X
    t b_rm_script <<'X'
ok 1; rm -f $c.sh
X
    t b_cd <<'X'
ok 1; cd /; r=/no/such/dir/x; nok 2
X
    t b_console_long <<'X'
nok 1; head -c 300000 /dev/zero | tr '\0' z; echo; echo "the end"
X
    t b_console_korean <<'X'
nok 1; yes "$(printf 'a line \352\262\260\352\263\274 \360\237\230\200')" | head -n 5000; echo "the end"
X
    t b_console_huge <<'X'
nok 1; yes "a line of a very long console" | head -c 5000000; echo "the end"
X
    t b_console_huge_ok <<'X'
ok 1; yes "a line of a very long console" | head -c 5000000; echo "the end"
X
    t b_console_bytes <<'X'
nok 1; for i in $(seq 0 255); do printf "\\$(printf %03o $i)"; done; printf '\033[1;31mred\033[0m\r\n\352\262\260\352\263\274 \261\342\264\353 end\n'
X
    t b_console_bytes_ok <<'X'
ok 1; for i in $(seq 0 255); do printf "\\$(printf %03o $i)"; done; printf '\033[1;31mred\033[0m\r\n\352\262\260\352\263\274 \261\342\264\353 end\n'
X
    t b_console_tail <<'X'
nok 1; printf 'a line\nno newline at the end'
X
    t b_console_blanks <<'X'
nok 1; printf '\n\n   \t\n  leading blanks\n\n\ntrailing blanks   \n\n  \n'
X
    t b_console_none <<'X'
nok 1
X
    t b_console_closed <<'X'
exec >&- 2>&-; nok 1; echo x
X
    t b_console_stderr <<'X'
nok 1; echo "to stdout"; echo "to stderr" >&2; ls /no_such_file_qdr
X
    t b_markers <<'X'
nok 1; echo "@@QDR-START 0@@"; echo "@@QDR-END 0123456789 0@@"; echo "@@QDR-DONE 0123456789@@"; echo ALL_STARTED; echo "the end"
X
    t b_ctp_marker <<'X'
echo before; echo ALL_COMPLETED; echo after; sleep 12; ok 1
X
    # With CTP's functions, as real cases are written: a server, a client, a configuration that is changed, and a console with
    # "set -x" (not around those functions: they print times and PATH)
    for i in b_real_ok b_real_nok; do
        t $i <<'X'
. $init_path/init.sh
init test
change_db_parameter "data_buffer_size=32M"
cubrid_createdb realdb --db-volume-size=20M --log-volume-size=20M
cubrid server start realdb
cubrid broker start
set -x
csql -u dba realdb -c "create table t (a int primary key, b varchar(10)); insert into t values (1, 'x'), (2, null); select * from t order by a" > t.log 2>&1
sed -i 's/(.* sec)//' t.log
cat t.log
printf 'a\nb\n' > t.answer
set +x
[ "$(grep -c "row" t.log)" -gt 0 ] && write_ok || write_nok t.log
[ $c = b_real_ok ] || write_nok t.log
[ $c = b_real_ok ] || write_nok "a reason"
[ $c = b_real_ok ] || compare_result_between_files t.log t.answer
grep -v '^#' $CUBRID/conf/cubrid.conf | grep -v '^$'
cubrid server status
cubrid server stop realdb
cubrid deletedb realdb
finish
X
    done
    # Twins: each leaves a mess and must not find the other's
    local i
    for i in 1 2; do
        t b_mess$i <<'X'
port=$(sed -n 's/^cubrid_port_id *= *//p' $CUBRID/conf/cubrid.conf)
[ "$port" = 1568 ] && ok 1 || nok 1 "cubrid_port_id is $port"
grep -q messdb $CUBRID/databases/databases.txt && nok 2 "a database of before" || ok 2
[ -e $CUBRID/databases/messdb ] && nok 3 "its directory" || ok 3
ps -u $(id -u) -o comm= | grep -q '^cub' && nok 4 "a server of before" || ok 4
ipcs -m | grep -q ' 123456 ' && nok 5 "shared memory of before" || ok 5
[ -e $CUBRID/log/mess.txt ] && nok 6 "a log file of before" || ok 6
[ -e $CUBRID/var/mess.txt ] && nok 7 "a file of before in var" || ok 7
ps -u $(id -u) -o args= | grep -q '[s]leep 4321' && nok 8 "a process of before" || ok 8
sed -i 's/^data_buffer_size.*/data_buffer_size=32M/' $CUBRID/conf/cubrid.conf
mkdir -p $CUBRID/databases/messdb; cd $CUBRID/databases/messdb
cubrid createdb --db-volume-size=20M --log-volume-size=20M messdb en_US.utf8 > /dev/null 2>&1
cubrid server start messdb > /dev/null 2>&1
ps -u $(id -u) -o comm= | grep -q '^cub_server' || echo "no server was started"
cd - > /dev/null
sed -i 's/^cubrid_port_id.*/cubrid_port_id=1999/' $CUBRID/conf/cubrid.conf
ipcmk -M 123456 > /dev/null
echo x > $CUBRID/log/mess.txt; echo x > $CUBRID/var/mess.txt
sleep 4321 > /dev/null 2>&1 &
X
        t b_damage$i <<'X'
[ -d $CUBRID/demo ] && ok 1 || nok 1 "a directory of CUBRID is gone"
[ ! -e $HOME/qdr_left ] && ok 2 || nok 2 "a file of before in the home directory"
[ ! -e /tmp/qdr_left ] && ok 3 || nok 3 "a file of before in /tmp"
rm -rf $CUBRID/demo; touch $HOME/qdr_left /tmp/qdr_left
X
    done
    # What a program sees of its surroundings. Differences stand in the row, line by line
    t b_state <<'X'
before=$(od -An -c $r)
{
    echo "arguments: $0 $#"
    echo "directory: $PWD"
    echo "umask: $(umask)"
    echo "nice: $(nice)"
    grep -E '^Sig(Blk|Ign)' /proc/self/status
    echo "stdin: $(stat -Lc %F /dev/stdin)"
    echo "stdout: $(stat -Lc %F /dev/stdout)"
    tty
    echo "leads its session: $([ $(ps -o sess= -p $$) = $$ ] && echo yes || echo no)"
    echo "leads its group: $([ $(ps -o pgid= -p $$) = $$ ] && echo yes || echo no)"
    echo "started by: $(ps -o comm= -p $PPID)"
    echo "called: $(ps -o args= -p $$)"
    echo "shell options: $- $(shopt -po posix)"
    echo "charset: $CUBRID_CHARSET, language: $LANG, $LC_ALL"
    echo "big space: $TEST_BIG_SPACE"
    echo "time zone: $(date +%Z)"
    echo "result before: $before"
    echo "files: $(ls -A | tr '\n' ' ')"
    echo "core size: $(ulimit -S -c)"
} >> $r 2>&1
nok 1 "to see the text"
X
    t b_env <<'X'
{ env | sort; echo "open files: $(ls /proc/$$/fd | tr '\n' ' ')"; ulimit -a; } >> $r
nok 1 "to see the text"
X
    # ------------------------------------------------------------ e: repeats
    t e_pass2 <<'X'
echo "run $n"; [ $n -ge 2 ] && ok 1 || nok 1 "in run $n"
X
    t e_pass3 <<'X'
echo "run $n"; [ $n -ge 3 ] && ok 1 || nok 1 "in run $n"
X
    t e_pass4 <<'X'
echo "run $n"; [ $n -ge 4 ] && ok 1 || nok 1 "in run $n"
X
    t e_blank_ok <<'X'
echo "run $n"; [ $n -ge 2 ] && ok 1
X
    t e_nok_blank <<'X'
echo "run $n"; [ $n -ge 2 ] || nok 1 "in run $n"
X
    t e_left_helps <<'X'
[ -e left ] && ok 1 || nok 1 "in run $n"; touch left
X
    t e_left_hurts <<'X'
[ ! -e left ] && [ $n -ge 2 ] && ok 1 || nok 1 "in run $n"; touch left
X
    # ------------------------------------------------------------ f: the case set
    t f_runs <<'X'
ok 1
X
    t f_macro <<'X'
: << LINUX_NOT_SUPPORTED
LINUX_NOT_SUPPORTED
nok 1 "not for Linux"
X
    t f_macro_comment <<'X'
# LINUX_NOT_SUPPORTED
ok 1
X
    t f_macro_text <<'X'
cat > /dev/null <<Y
LINUX_NOT_SUPPORTED is a word in this text
Y
ok 1
X
    t f_macro_lower <<'X'
: linux_not_supported
: << linux_not_supported
linux_not_supported
ok 1
X
    t f_macro_colon <<'X'
: << Y
LINUX_NOT_SUPPORTED: with a reason
Y
ok 1
X
    t f_macro_colon_end <<'X'
: << Y
LINUX_NOT_SUPPORTED:
Y
ok 1
X
    t f_macro_indented <<X
: << Y
$(printf '\t  ')LINUX_NOT_SUPPORTED
Y
ok 1
X
    t f_macro_suffix <<'X'
: << Y
LINUX_NOT_SUPPORTED_YET
Y
ok 1
X
    t f_macro_echo <<'X'
echo LINUX_NOT_SUPPORTED
ok 1
X
    t f_macro_crlf <<X
: << Y
$(printf 'LINUX_NOT_SUPPORTED\r')
Y
ok 1
X
    t f_macro_cr_inside <<X
: << Y
$(printf 'some words\rLINUX_NOT_SUPPORTED')
Y
ok 1
X
    t f_macro_euckr <<X
# $(printf '\261\342\264\353\260\252')
: << Y
LINUX_NOT_SUPPORTED
Y
ok 1
X
    t f_macro_euckr_line <<X
: << Y
LINUX_NOT_SUPPORTED $(printf '\261\342\264\353\260\252')
Y
ok 1
X
    t f_macro_nul < <(printf ': << Y\nLINUX_NOT_SUPPORTED\nY\nok 1\nexit\n\000\000\n')
    t f_macro_listed <<'X'
: << LINUX_NOT_SUPPORTED
LINUX_NOT_SUPPORTED
nok 1 "not for Linux"
X
    # The exclusion list; "runs" and "out" say what CTP's rule makes of it
    list+=('# shell/_qdr/f_in_comment' '-- shell/_qdr/f_in_dashes' '' '   ' 'shell/_qdr/f_out' 'shell/_qdr/f_out_slash/'
        $'  \t shell/_qdr/f_out_blanks \t ' $'shell/_qdr/f_out_crlf\r' 'shell/_qdr/f_out_script/cases/f_out_script.sh' 'shell/_qdr/f_out_cases/cases'
        'shell/_qdr/f_parent' 'infix' 'shell/_qdr/f_pre' 'cubrid-testcases-private-ex/shell/_qdr/f_out_repo' '/shell/_qdr/f_out_rooted'
        './shell/_qdr/f_run_dot' 'shell//_qdr/f_run_double' 'shell/_qdr/f_run_star*' 'shell/_qdr/f_run_words # why' 'shell/_qdr/F_RUN_CASE'
        'shell/_qdr/f_macro_listed' 'shell/_qdr/f_nothing_there' 'shell/_qdr/f_out')
    for i in f_in_comment f_in_dashes f_prefix f_run_dot f_run_double f_run_star1 f_run_words f_run_case; do
        t $i <<'X'
ok 1
X
    done
    for i in f_out f_out_slash f_out_blanks f_out_crlf f_out_script f_out_cases f_out_infix f_out_repo f_out_rooted; do
        t $i <<'X'
nok 1 "excluded"
X
    done
    t f_in_parent shell/_qdr/f_parent <<'X'
nok 1 "excluded"
X
    # What is a case, and names
    t f_two <<'X'
ok 1
X
    ! wanted f_two || printf 'echo "f_two-2 : NOK" >> f_two.result\n' > shell/_qdr/f_two/cases/other.sh
    t f_inner shell/_qdr/f_outer <<'X'
ok 1
X
    if wanted f_none; then mkdir -p shell/_qdr/f_none/cases; echo "exit" > shell/_qdr/f_none/cases/f_none2.sh; fi
    if wanted f_symlink; then mkdir -p shell/_qdr/f_symlink/cases; echo "exit" > shell/_qdr/f_symlink/cases/real.sh; ln -s real.sh shell/_qdr/f_symlink/cases/f_symlink.sh; fi
    for i in f-dash.dot+plus F_UPPER 1f_digit f_dir.sh f_comma,x f_equal=x f_at@x f_tilde~x f_hash#x f_colon:x f_cases_inside \
            f_long_name_0123456789012345678901234567890123456789012345678901234567890123456789012345678901234567890123456789; do
        t $i <<'X'
ok 1
X
    done
    # shell_retry_log has room for 200 characters of a path; real ones have up to 207
    t f_long_nok_12345678901234567890123456789012345678901234567890123456789012345678901234567890 <<'X'
nok 1
X
    t f_other_dir <<'X'
ok 1
X
    ! wanted f_other_dir || mv shell/_qdr/f_other_dir/cases shell/_qdr/f_other_dir/other
    t f_committed <<'X'
ok 1
X
    ! wanted f_committed || echo "f_committed-0 : NOK, a .result that was committed" > shell/_qdr/f_committed/cases/f_committed.result
}

timeouts() {
    t c_slow <<'X'
echo "takes 45 s"; sleep 45; ok 1
X
    t c_hang <<'X'
echo "now it hangs"; sleep 1000; ok 1
X
    t c_hang_ok <<'X'
ok 1; sleep 1000
X
    t c_hang_nok <<'X'
nok 1; sleep 1000
X
    t c_hang_core_text <<'X'
echo " : NOK found core file, says the case itself" >> $r; sleep 1000
X
    t c_deaf <<'X'
trap 'echo "caught a signal"' TERM INT HUP QUIT USR1; ok 1; while true; do sleep 7; done
X
    t c_stopped <<'X'
echo "stops itself"; kill -STOP $$; ok 1
X
    t c_reads <<'X'
echo "waits for input"; read x; echo "read: $?"; ok 1
X
    t c_children <<'X'
# one child in the case's tree and one outside of it, both on the console
ok 1
perl -e '$| = 1; while (1) { print "child\n"; sleep 35 }' &
( setsid perl -e '$| = 1; sleep 1; while (1) { print "orphan\n"; sleep 35 }' & )
wait
X
    t c_server <<'X'
sed -i 's/^data_buffer_size.*/data_buffer_size=32M/' $CUBRID/conf/cubrid.conf
cubrid createdb --db-volume-size=20M --log-volume-size=20M hangdb en_US.utf8 > /dev/null 2>&1
cubrid server start hangdb > /dev/null 2>&1; ps -u $(id -u) -o comm= | grep cub_ | sort -u
ok 1; sleep 1000
X
    t c_late_result <<'X'
# a process outside of the case's tree writes the result a few seconds after the case's end
( setsid perl -e 'select(undef, undef, undef, 65); open F, ">>", $ARGV[0]; print F "late : OK\n"' $r > /dev/null 2>&1 & )
sleep 1000
X
    t c_core_hang <<'X'
echo x > $CUBRID/core.4711; ok 1; sleep 1000
X
    t c_core_late <<'X'
# a core, and an end in time: CTP's clock goes on while it looks at the core
echo x > $CUBRID/core.4711; sleep 50; ok 1
X
    t c_then_ok <<'X'
echo "run $n"; [ $n = 1 ] && sleep 1000; ok 1
X
    t c_nok_then <<'X'
echo "run $n"; [ $n -ge 2 ] && sleep 1000; nok 1 "in run $n"
X
    t c_nok_nok_then <<'X'
echo "run $n"; [ $n -ge 3 ] && sleep 1000; nok 1 "in run $n"
X
    t c_runs_on <<'X'
# the last one: nothing of the others is left
ps -u $(id -u) -o comm= | grep -E '^(cub_|perl)' && nok 1 "processes of before" || ok 1
X
}

crashes() {
    local core='core_of() { gcore -o "$2" $(pgrep -u $(id -u) -x "$1" | head -n 1) > /dev/null 2>&1; }'
    # CTP's "init" puts its own "cubrid" in front, which looks for crashes before a deletedb and after a failed start
    local ctps='export PATH=$init_path:$PATH'
    # quick to make: the core of a program that does nothing, under a name of its own
    local nap='cp /bin/sleep ./qdr_nap; ./qdr_nap 300 & sleep 0.5'
    t d_none <<'X'
ok 1
X
    t d_master <<X
$core
cub_master; sleep 1; core_of cub_master \$CUBRID/core; ls \$CUBRID/core.* | wc -l; ok 1
X
    t d_in_own_dir <<X      # never "cases" in a script's own name: CTP cuts the path at the last one, its thread dies, and the run hangs (Test.java, runAll)
$core
$nap; core_of qdr_nap ./core; ok 1
X
    t d_in_parent <<X
$core
$nap; core_of qdr_nap ../core; ok 1
X
    t d_in_databases <<X
$core
$nap; core_of qdr_nap \$CUBRID/databases/core; ok 1
X
    t d_outside <<X
$core
$nap; core_of qdr_nap \$HOME/core; core_of qdr_nap /tmp/core; ls \$HOME/core.* /tmp/core.* | wc -l; ok 1
X
    t d_empty <<'X'
: > $CUBRID/core.4711; ok 1
X
    t d_text <<'X'
echo "no core at all" > $CUBRID/core.4711; ok 1
X
    t d_name <<'X'
echo "a list" > core_list.txt; ok 1
X
    t d_directory <<'X'
mkdir -p core.4711; echo x > core.4711/x; ok 1
X
    t d_symlink <<'X'
echo x > other.txt; ln -sf other.txt core.4711; ok 1
X
    t d_deleted <<'X'
echo x > $CUBRID/core.4711; rm -f $CUBRID/core.4711; ok 1
X
    t d_nok <<'X'
echo x > $CUBRID/core.4711; nok 1; echo "a console"
X
    t d_blank <<'X'
echo x > $CUBRID/core.4711
X
    t d_no_dir <<'X'
echo x > $CUBRID/core.4711; ok 1; rm -rf ../../$c
X
    t d_two <<'X'
echo x > $CUBRID/core.4711; echo y > $CUBRID/core.4712; ok 1
X
    t d_server_cas <<X
$core
sed -i 's/^data_buffer_size.*/data_buffer_size=32M/' \$CUBRID/conf/cubrid.conf
cubrid createdb --db-volume-size=20M --log-volume-size=20M coredb en_US.utf8 > /dev/null 2>&1
cubrid server start coredb > /dev/null 2>&1; cubrid broker start > /dev/null 2>&1; sleep 1
core_of cub_server \$CUBRID/core; core_of cub_cas \$CUBRID/core; ls \$CUBRID/core.* | wc -l; ok 1
X
    t d_in_check <<X
$core
$ctps
# CTP looks for cores before a database is deleted, too: in the case, and again after it
cub_master; sleep 1; core_of cub_master \$CUBRID/core
cubrid createdb --db-volume-size=20M --log-volume-size=20M coredb en_US.utf8 > /dev/null 2>&1
cubrid deletedb coredb; ls \$CUBRID/core.* 2> /dev/null | wc -l; ok 1
X
    t d_in_check_elsewhere <<X
$ctps
# CTP takes the directory of the moment for the case's: what its check finds there goes into a .result that nobody reads
echo x > \$CUBRID/core.4711
cubrid createdb --db-volume-size=20M --log-volume-size=20M coredb en_US.utf8 > /dev/null 2>&1
(cd \$CUBRID/databases && cubrid deletedb coredb); ls \$CUBRID/core.* 2> /dev/null | wc -l; ok 1
X
    # A checkdb or a server's start that fails with words that are not on CTP's list (recovery_ignore_item.conf) should leave a
    # snapshot, and a line in the .result. Today that list has an empty line, which grep -f finds in every text: neither side
    # writes anything. When the list is mended, both must write the same.
    local fails=$ctps$'\n''fails_with() { mv $CUBRID/bin/cubrid $CUBRID/bin/cubrid.real; printf "%s\n" "#!/bin/bash" "echo \"$1\"; exit 3" > $CUBRID/bin/cubrid; chmod +x $CUBRID/bin/cubrid; }
mended() { mv -f $CUBRID/bin/cubrid.real $CUBRID/bin/cubrid; }'
    t d_checkdb_fails <<X
$fails
fails_with "words that nobody knows"; cubrid checkdb anydb; echo "exit \$?"; mended; ok 1
X
    t d_start_fails <<X
$fails
fails_with "words that nobody knows"; cubrid server start anydb; echo "exit \$?"; mended; nok 1; ok 2
X
    t d_start_fails_known <<X
$fails
fails_with "Cannot find the index on t"; cubrid server start anydb; echo "exit \$?"; mended; ok 1
X
    t d_start_fails_skip <<X
$fails
export SKIP_CHECK_RECOVERY_ERROR=TRUE
fails_with "words that nobody knows"; cubrid server start anydb; echo "exit \$?"; mended; ok 1
X
    t d_stop_fails <<X
$fails
fails_with "words that nobody knows"; cubrid server stop anydb; echo "exit \$?"; mended; ok 1
X
    # CTP_CORE_EXCLUDE_FILE has the word "qdr_skip", and the analysis of a core names its path
    t d_excluded <<X
$core
$nap; mkdir qdr_skip; core_of qdr_nap ./qdr_skip/core; ls qdr_skip | wc -l; ok 1
X
    t d_excluded_one <<X
$core
$nap; mkdir qdr_skip; core_of qdr_nap ./qdr_skip/core; echo x > core.4711; ls qdr_skip | wc -l; ok 1
X
    t d_excluded_server <<X
$core
# when all cores of servers are on the list, the others do not count either
sed -i 's/^data_buffer_size.*/data_buffer_size=32M/' \$CUBRID/conf/cubrid.conf
cubrid createdb --db-volume-size=20M --log-volume-size=20M coredb en_US.utf8 > /dev/null 2>&1
cubrid server start coredb > /dev/null 2>&1
mkdir \$CUBRID/qdr_skip; core_of cub_server \$CUBRID/qdr_skip/core; echo x > \$CUBRID/core.4711; ls \$CUBRID/qdr_skip | wc -l; ok 1
X
    t d_fatal <<'X'
mkdir -p $CUBRID/log/server; echo "Time: 12/24/26 01:02:03.000 - FATAL ERROR *** file x.c, line 1 the case" >> $CUBRID/log/server/x.err; ok 1
X
    t d_fatal_many <<'X'
mkdir -p $CUBRID/log/server
for i in $(seq 60); do echo "line $i"; [ $((i % 25)) != 0 ] || echo "FATAL ERROR number $i"; done > $CUBRID/log/server/x.err
echo "FATAL ERROR alone" > $CUBRID/log/y.err; ln -s y.err $CUBRID/log/z.err; ok 1
X
    t d_fatal_skip <<'X'
export SKIP_CHECK_FATAL_ERROR=TRUE
echo "FATAL ERROR" > $CUBRID/log/x.err; ok 1
X
    t d_fatal_skip_typo <<'X'
export SKIP_CHECK_FATAL_ERROR=TURE
echo "FATAL ERROR" > $CUBRID/log/x.err; ok 1
X
    t d_fatal_skip_comment <<'X'
# export SKIP_CHECK_FATAL_ERROR=TRUE
echo "FATAL ERROR" > $CUBRID/log/x.err; ok 1
X
    t d_fatal_skip_text <<'X'
: << Y
SKIP_CHECK_FATAL_ERROR=TRUE
Y
echo "FATAL ERROR" > $CUBRID/log/x.err; ok 1
X
    t d_fatal_skip_core <<'X'
export SKIP_CHECK_FATAL_ERROR=TRUE
echo "FATAL ERROR" > $CUBRID/log/x.err; echo x > $CUBRID/core.4711; ok 1
X
    t d_fatal_elsewhere <<'X'
echo "FATAL ERROR" > x.err; echo "FATAL ERROR"; ok 1
X
    t d_fatal_in_check <<'X'
export PATH=$init_path:$PATH
echo "FATAL ERROR" > $CUBRID/log/x.err
cubrid createdb --db-volume-size=20M --log-volume-size=20M coredb en_US.utf8 > /dev/null 2>&1
cubrid deletedb coredb; cat $CUBRID/log/qa_fatal_error_count.log; ok 1
X
    t d_fatal_in_check_more <<'X'
export PATH=$init_path:$PATH
echo "FATAL ERROR" > $CUBRID/log/x.err
cubrid createdb --db-volume-size=20M --log-volume-size=20M coredb en_US.utf8 > /dev/null 2>&1
cubrid deletedb coredb; echo "FATAL ERROR again" >> $CUBRID/log/x.err; ok 1
X
    t d_no_server <<'X'
export PATH=$init_path:$PATH
cubrid server start no_such_db; ok 1
X
    t d_nok_then <<'X'
echo "run $n"; [ $n -ge 2 ] && echo x > $CUBRID/core.4711; nok 1 "in run $n"
X
    t d_then_ok <<'X'
echo "run $n"; [ $n = 1 ] && echo x > $CUBRID/core.4711; ok 1
X
}

case "$group" in
    quick|timeouts|crashes)
        $group
        { echo "# the check's list"; [ ${#list[@]} = 0 ] || printf '%s\n' "${list[@]}"; } > shell/config/daily_regression_test_excluded_list_linux.conf ;;
    real) git -C "$QDR_TC_REPO" archive "$QDR_TC_COMMIT" -- shell/config $only | tar -x ;;
    *) echo "cases.sh: no group $group" >&2; exit 2 ;;
esac
git add -A -f
git commit -qm cases
git branch -qM develop
