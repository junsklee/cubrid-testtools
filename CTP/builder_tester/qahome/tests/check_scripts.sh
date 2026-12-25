#!/bin/bash
# The controller's shell scripts by themselves, with stand-ins for the runner (java) and the mail program: what
# run_shell_docker.sh hands to the runner, when it starts it again and what it mails; the settings of a re-run; what
# apply.sh changes in a CTP tree.
# Needs QDR_CTP (CTP develop tree: its consumer and re-run scripts are copied), environment or local.env. Half a minute.
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
: "${QDR_CTP:?}"
ext=$(cd "$here/../../../common/ext" && pwd)
work=$(mktemp -d "${QDR_WORK:-/tmp}/check_scripts.XXXXXX")
[ -n "$QDR_KEEP" ] || trap 'rm -rf "$work"' EXIT
wrong=0
ok() { if [ "$1" = "$2" ]; then echo "  ok    $3"; else echo "  WRONG $3: expected [$2], got [$1]"; wrong=1; fi; }

# ---------------------------------------------------------------- run_shell_docker.sh
mkdir -p "$work/jdk/bin"
cat > "$work/jdk/bin/java" <<'JAVA'
#!/bin/bash
# the runner: notes what it was started with, writes a report of STUB_LINES lines, ends with STUB_RC
case " $* " in *" cancel "*) exit 0 ;; esac    # a re-run's last act
env | grep -E '^(MSG_ID|BUILD_|TC_PIN_|url=)' | sort > "$CTP_HOME/env"
echo start >> "$CTP_HOME/starts"
read -r p t < "$CTP_HOME/result/shell_docker/$MSG_ID/starter"; [ "$(cut -d' ' -f22 "/proc/$p/stat")" = "$t" ] && tr '\0' ' ' < "/proc/$p/cmdline" >> "$CTP_HOME/starters"
case " $* " in *" rerun "*) echo "${@: -2:1}" ;; *) echo "${!#}" ;; esac > "$CTP_HOME/given"    # the settings file
d=$CTP_HOME/result/shell_docker/$MSG_ID
mkdir -p "$d"
{
    echo "Outcome: IMPORTED"
    echo "Not tested: ${STUB_LINES:-0}"
    for ((i = 1; i <= ${STUB_LINES:-0}; i++)); do
        printf '  shell/_06_issues/_18_2h/cbrd_%05d/cases/cbrd_%05d.sh: 4 system faults on 2 testers, last: free disk space fell to <10 MB> & more on 192.0.2.5:8090\n' $i $i
    done
} > "$d/report.txt"
exit "${STUB_RC:-0}"
JAVA
chmod +x "$work/jdk/bin/java"

# ctp NAME CONF_LINE...: a CTP tree for one case, with the consumer's scripts as apply.sh leaves them
ctp() {
    ctp=$work/$1
    shift
    mkdir -p "$ctp/common/ext/rerun" "$ctp/common/lib" "$ctp/common/script" "$ctp/common/sched/result" "$ctp/conf"
    cp "$ext/run_shell_docker.sh" "$ctp/common/ext/"
    cp "$ext/rerun/rerun_shell_docker.sh" "$QDR_CTP/common/ext/rerun/rerun_common.sh" "$ctp/common/ext/rerun/"
    touch "$ctp/common/lib/qahome_runner.jar"
    echo '# run_shell_docker' > "$ctp/common/script/start_consumer.sh"
    echo '# shell_docker' > "$ctp/common/ext/run_rerun.sh"
    printf '#!/bin/sh\necho "$4" >> "$CTP_HOME/mails"\nprintf %%s "$6" > "$CTP_HOME/mail"\n' > "$ctp/common/script/run_mail_send"
    chmod +x "$ctp/common/script/run_mail_send"
    cp "$QDR_CTP/common/script/strip_unsupported_conf_params" "$ctp/common/script/"
    printf '%s\n' "owner_email=owner@example.com" "runner_restart_pause_seconds=0" "$@" > "$ctp/conf/shell_docker.conf"
}
# script [NAME=VALUE...] [-- ARG...]: runs it as start_consumer.sh does, with "sh"; its exit status in $rc
script() {
    local vars=()
    while [ $# -gt 0 ] && [ "$1" != "--" ]; do vars+=("$1"); shift; done
    shift
    env -i PATH="$PATH" HOME="$work" USER="$USER" CTP_HOME="$ctp" JAVA_HOME="$work/jdk" MSG_ID=msg-1 BUILD_ID=11.5.0.1-abc BUILD_SCENARIOS=shell \
        url=http://store.example/x.tar.gz "${vars[@]}" timeout 60 sh "$ctp/common/ext/run_shell_docker.sh" "$@" > "$ctp/log" 2>&1 < /dev/null
    rc=$?
}
lines() { cat "$ctp/$1" 2>/dev/null | wc -l | tr -d ' '; }
seen() { grep -c "$1" "$ctp/$2" 2>/dev/null | tr -d ' '; }

echo "== run_shell_docker.sh"
ctp clean
script TC_PIN_BRANCH=develop TC_PIN_COMMIT=0123
ok "$rc $(lines starts) $(lines mails)" "0 1 0" "a clean run: one start, no mail"
ok "$(grep -c '^TC_PIN_\|^url=http' "$ctp/env")" 3 "the runner gets the package and the testcase commit"
script -- YES
ok "$rc $(seen '^TC_PIN_COMMIT=0123$' env)" "0 1" "continue mode without the testcase commit: from the run's own note"

ctp older default.cubrid.ha_enable_replication_option=yes default.cubrid.inquire_on_exit=3
before=$(cat "$ctp/conf/shell_docker.conf")
script BUILD_ID=11.4.0.1-abc
given=$(cat "$ctp/given")
ok "$rc $(grep -c 'ha_enable_replication_option' "$given") $(grep -c 'inquire_on_exit=3' "$given") $(seen 'removed ha_enable_replication_option' log)" "0 0 1 1" \
    "a build that does not know a parameter gets settings without it, by CTP's own list"
ok "$(cat "$ctp/conf/shell_docker.conf")" "$before" "... in a copy"
ok "$(stat -c %a "$given")" 600 "... that nobody else can read: it has the database's password"
script MSG_ID=msg-2 BUILD_ID=11.5.0.1-abc
ok "$rc $(grep -c 'ha_enable_replication_option=yes' "$(cat "$ctp/given")")" "0 1" "a build that knows it keeps it"
rm "$ctp/common/script/strip_unsupported_conf_params"
script MSG_ID=msg-3 BUILD_ID=11.4.0.1-abc
ok "$rc $(cat "$ctp/given")" "0 $ctp/conf/shell_docker.conf" "a CTP without that script: the settings as they are"

ctp message
printf 'MSG_ID:msg-1\nTC_PIN_BRANCH:release/11.4\nTC_PIN_COMMIT:4567\nTC_PIN_ODD:$(touch %s/odd)\n' "$ctp" > "$ctp/common/sched/result/consumerMsg.info"
script -- YES
ok "$rc $(seen '^TC_PIN_BRANCH=release/11.4$' env) $(seen '^TC_PIN_COMMIT=4567$' env) $(seen TC_PIN_ODD env)" "0 1 1 0" "... or from the message"
ok "$(ls "$ctp/odd" 2>/dev/null)" "" "a value of the message is not run"
ctp other
printf 'MSG_ID:msg-2\nTC_PIN_BRANCH:develop\n' > "$ctp/common/sched/result/consumerMsg.info"
script -- YES
ok "$rc $(seen TC_PIN env)" "0 0" "not from another message"

ctp queues
script TC_PIN_BRANCH=develop TC_PIN_COMMIT=0123
mkdir "$ctp/common/sched/status"
echo MSG_ID:msg-9 > "$ctp/common/sched/status/QUEUE_BEFORE"    # another queue's open message is not ours
printf 'MSG_ID:msg-1\nBUILD_IS_FROM_GIT:1\nSTART_TIME:2026-12-24 00:34:12 KST\n' > "$ctp/common/sched/status/QUEUE_SHELL"
cp "$ctp/env" "$work/env"
script MSG_ID= BUILD_ID= BUILD_SCENARIOS= url= -- YES
ok "$rc $(lines starts) $(diff "$work/env" "$ctp/env")" "0 2 " "continue mode, the queue is not the consumer's first and its message is gone: from the run's own note"
ok "$(tr '\n' '|' < "$ctp/common/sched/status/STATUS.TXT")" "QUEUE:QUEUE_SHELL|START_TIME:2026-12-24 00:34:12 KST|TEST_TYPE:shell|TEST_BUILD:11.5.0.1-abc|" "... and STATUS.TXT is there again, for QAHome"
echo QUEUE:first > "$ctp/common/sched/status/STATUS.TXT"
script MSG_ID=msg-7 BUILD_ID=11.5.0.2-def BUILD_SCENARIOS=ha_repl BUILD_TYPE=coverage url=http://store.example/y.tar.gz TC_PIN_COMMIT=4567 TC_PIN_ERROR=x -- YES
ok "$rc $(lines starts) $(diff "$work/env" "$ctp/env")" "0 3 " "... or another queue's message is in its place"
ok "$(cat "$ctp/common/sched/status/STATUS.TXT")" QUEUE:first "... and a STATUS.TXT that is there stays"
rm "$ctp/common/sched/status/STATUS.TXT"
script -- --resume msg-1
ok "$rc $(lines starts) $(ls "$ctp/common/sched/status/STATUS.TXT" 2>/dev/null)" "0 4 " "... nor does --resume by hand write one"
printf 'MSG_ID:msg-2\n' > "$ctp/common/sched/status/QUEUE_SHELL_2"
script MSG_ID=msg-2 -- YES
ok "$rc $(lines starts) $(seen '^MSG_ID=msg-2$' env)" "0 5 1" "... but a message that is open is the right one"
script MSG_ID=msg-3
ok "$rc $(lines starts) $(seen '^MSG_ID=msg-3$' env)" "0 6 1" "... and so is a new one"
ctp lost
mkdir "$ctp/common/sched/status"
printf 'MSG_ID:msg-1\n' > "$ctp/common/sched/status/QUEUE_SHELL"
script MSG_ID=msg-7 BUILD_ID=11.5.0.2-def -- YES
ok "$rc $(lines starts) $(sed 's/.*Docker //' "$ctp/mails") $(seen 'CTP has lost message msg-1:' mail)" "1 0 did not start 1" "stopped before the run had a note, and another queue's message is there: nothing starts, a mail names ours"
script MSG_ID= BUILD_ID= BUILD_SCENARIOS= url= -- YES
ok "$rc $(lines starts) $(lines mails)" "1 0 2" "... the same without any message"

ctp restarts runner_restarts=2
script STUB_RC=3
ok "$rc $(lines starts)" "3 3" "a runner that stops is started again, twice at most"
ok "$(grep -o 'sh [^ ]*run_shell_docker.sh ' "$ctp/starters" | wc -l) $(ls "$ctp/result/shell_docker/msg-1/starter" 2>/dev/null)" "3 " "other runners can see that this one is started again, until it ends"
ok "$(sed 's/.*Docker //' "$ctp/mails" | tr '\n' '|')" "stopped with work left (runner exit 3)|needs a look (runner exit 3, started again 2 time(s))|" "a mail at the first stop and one at the end"
ctp comment 'runner_restarts=2   # two are enough'
script STUB_RC=5
ok "$rc $(lines starts)" "5 11" "a value that is no number: the default, 10"

ctp large
script STUB_LINES=900
ok "$rc $(lines mails)" "0 1" "a report of $(stat -c %s "$ctp/result/shell_docker/msg-1/report.txt") bytes is mailed"
ok "$(seen 'cut here' mail) $(seen '^Outcome: IMPORTED\|<pre>Outcome: IMPORTED' mail) $(seen cbrd_00900 mail) $(seen '<10 MB>' mail)" "1 1 1 0" "without its middle, as HTML"

ctp nojar
rm "$ctp/common/lib/qahome_runner.jar"
script
ok "$rc $(lines starts) $(sed 's/.*Docker //' "$ctp/mails")" "1 0 did not start" "no runner: a mail"
ctp category
script BUILD_SCENARIOS=shell_ext
ok "$rc $(lines starts) $(sed 's/.*Docker //' "$ctp/mails")" "1 0 did not start" "a message of another category: a mail"
ctp coverage
script BUILD_TYPE=coverage
ok "$rc $(lines starts) $(sed 's/.*Docker //' "$ctp/mails")" "1 0 did not start" "a code coverage message, which comes through the same queue: a mail"
ctp logs
runs=$ctp/result/shell_docker
script STUB_RC=1
ok "$(seen "Its log: $runs/msg-1/runner.log" mail)" 1 "the mail names the run's own log"
script MSG_ID=msg-2
ok "$(readlink "$runs/current_runtime_logs/runtime.log") $(seen 'runner exit 1$' result/shell_docker/msg-1/runner.log) $(seen 'runner exit 0$' result/shell_docker/msg-2/runner.log)" \
    "$runs/msg-2/runner.log 1 1" "the next message has its own, and is the newest"
script -- --resume msg-1
ok "$(readlink "$runs/current_runtime_logs/runtime.log") $(seen 'runner exit .$' result/shell_docker/msg-1/runner.log)" "$runs/msg-2/runner.log 2" "--resume by hand goes on in the run's log"
ctp updated
: > "$ctp/common/ext/run_rerun.sh"
script
ok "$rc $(lines starts) $(lines mails) $(seen 'lost the changes' mail)" "0 1 1 1" "a CTP that lost apply.sh's changes: the run goes on, and a mail says so"
script -- --resume msg-9
ok "$rc $(lines starts)" "1 1" "--resume of an unknown message"
script -- --resume msg-1
ok "$rc $(lines starts)" "0 2" "--resume of a known one"

# ---------------------------------------------------------------- rerun_shell_docker.sh
echo "== rerun_shell_docker.sh"
# rerun BUILD: a re-run of one case with CTP's own helpers, as run_rerun.sh starts it, up to the runner
rerun() {
    local w=$ctp/rerun
    mkdir -p "$w/logs"
    printf '1\tshell/_01_utility/x1/cases/x1.sh\n' > "$w/cases"
    : > "$w/pgids"
    : > "$w/results"
    env -i PATH="$PATH" HOME="$work" USER="$USER" CTP_HOME="$ctp" JAVA_HOME="$work/jdk" BUILD_ID="$1" BUILD_SCENARIOS=shell BUILD_SCENARIO_BRANCH_GIT=develop \
        BUILD_IS_FROM_GIT=1 url=http://store.example/x.tar.gz TC_PIN_BRANCH=develop TC_PIN_CUBRID_TESTCASES_PRIVATE_EX=0123456789abcdef0123456789abcdef01234567 \
        RERUN_WORK="$w/work" RERUN_LOG_ROOT="$w/logs" RERUN_CASES_FILE="$w/cases" RERUN_RESULTS_FILE="$w/results" RERUN_TC_COMMIT_FILE="$w/tc_commit" \
        RERUN_PGID_FILE="$w/pgids" RERUN_BATCH_ID=77 RERUN_FEEDBACK_URL=http://127.0.0.1:1 timeout 60 sh -c '
            function rerun_result() { printf "%s\t%s\n" "$1" "$2" >> "$RERUN_RESULTS_FILE"; }
            . "$CTP_HOME/common/ext/rerun/rerun_common.sh"
            . "$CTP_HOME/common/ext/rerun/rerun_shell_docker.sh"
            rerun_shell_docker' > "$ctp/log" 2>&1 < /dev/null
}
ctp rerun default.cubrid.ha_enable_replication_option=yes default.cubrid.inquire_on_exit=3
before=$(cat "$ctp/conf/shell_docker.conf")
rerun 11.4.0.1-abc
given=$(cat "$ctp/given")
ok "$(lines starts) $(grep -c 'ha_enable_replication_option' "$given") $(grep -c 'inquire_on_exit=3' "$given") $(stat -c %a "$given")" "1 0 1 600" \
    "a re-run goes without a parameter that its build does not know, too: a copy for its owner only"
ok "$(cat "$ctp/conf/shell_docker.conf")" "$before" "... and the settings stay as they are"
ok "$(cat "$ctp/rerun/results")" "$(printf '1\tERROR')" "a runner that says nothing about a case: an ERROR, no verdict"
rerun 11.5.0.1-abc
ok "$(lines starts) $(grep -c 'ha_enable_replication_option=yes' "$(cat "$ctp/given")")" "2 1" "a build that knows it keeps it"
rm "$ctp/common/script/strip_unsupported_conf_params"
rerun 11.4.0.1-abc
ok "$(lines starts) $(cat "$ctp/given")" "3 $ctp/conf/shell_docker.conf" "a CTP without that script: the settings as they are"

# ---------------------------------------------------------------- apply.sh
echo "== apply.sh"
apply() { bash "$here/../controller/apply.sh" "$@" > "$work/apply.log" 2>&1; rc=$?; }
sums() { (cd "$1" && find . -type f | sort | xargs md5sum); }
changed() { diff "$work/before" <(sums "$tree") | sed -n 's/^> [0-9a-f]* *\.\///p' | sort | tr '\n' ' '; }
tree() {
    local f
    tree=$work/$1
    for f in common/script/start_consumer.sh common/ext/run_rerun.sh common/ext/rerun/rerun_common.sh common/sched/init.sh; do
        mkdir -p "$tree/$(dirname "$f")" && cp -p "$QDR_CTP/$f" "$tree/$f"
    done
    sums "$tree" > "$work/before"
}
tree a
apply "$tree"
ok "$rc $(changed)" "0 common/ext/rerun/rerun_shell_docker.sh common/ext/run_rerun.sh common/ext/run_shell_docker.sh common/lib/qahome_runner.jar common/script/start_consumer.sh conf/shell_docker.conf " "the two edits and our files"
ok "$(diff "$QDR_CTP/common/script/start_consumer.sh" "$tree/common/script/start_consumer.sh" | grep -c '^>') $(diff "$QDR_CTP/common/ext/run_rerun.sh" "$tree/common/ext/run_rerun.sh" | grep -c '^>')" "1 1" "one line in each"
ok "$(stat -c %a "$tree/common/script/start_consumer.sh" "$tree/conf/shell_docker.conf" | tr '\n' ' ')" "$(stat -c %a "$QDR_CTP/common/script/start_consumer.sh") 600 " "modes: the consumer's kept, the configuration for its owner only"
echo '# mine' >> "$tree/conf/shell_docker.conf"
sums "$tree" > "$work/before"
apply "$tree"
ok "$rc $(changed)" "0 common/lib/qahome_runner.jar " "a second time: only the runner is new"
ok "$(grep -c "stays as it is, with the values of this version's template" "$work/apply.log")" 1 "... and it says that the settings are the template's"
sed -i -e 's/^alone_timeouts=.*/ alone_timeouts = yes/' -e '/^max_per_tester=/d' -e 's/^testers=.*/testers=192.0.2.7:8090/' \
    -e 's/^feedback_db_pwd=.*/feedback_db_pwd=not-for-the-log/' "$tree/conf/shell_docker.conf"
apply "$tree"
ok "$rc $(grep -c '^  ' "$work/apply.log") $(grep -c '^  alone_timeouts: yes, the template has no$' "$work/apply.log") $(grep -c '^  max_per_tester: not set, the template has [0-9]*$' "$work/apply.log")" \
    "0 2 1 1" "settings of an earlier version stay, and it names those that differ"
ok "$(grep -c 'not-for-the-log\|192.0.2.7' "$work/apply.log")" 0 "... but not the site's own, nor the password"
tree b
apply --conf "$work/no/such.conf" "$tree"
ok "$rc $(changed)$(grep -c 'nothing changed' "$work/apply.log")" "1 1" "--conf with a file that is not there: nothing changed"
apply --conf "$tree"
ok "$rc $(changed)" "2 " "--conf without a file: how to use it"
sed -i 's/run_shell|/run_shell_x|/' "$tree/common/script/start_consumer.sh"
sums "$tree" > "$work/before"
apply "$tree"
ok "$rc $(changed)$(grep -c 'not as expected' "$work/apply.log")" "1 1" "a consumer that looks different: nothing changed"
exit $wrong
