#!/bin/bash
#
# QAHome's daily shell / shell_debug regression in Docker through builder-tester, in place of run_shell.sh.
# Design: builder_tester/docs/QAHOME_REGRESSION.md. Operating it: builder_tester/docs/QAHOME_REGRESSION_RUNBOOK.md.
#
# start_consumer.sh calls it as it calls run_shell.sh: no argument for a new message, YES in continue mode.
# init.sh has exported the message's keys (BUILD_ID, BUILD_SCENARIOS, url, MSG_ID) and the testcase commits
# (TC_PIN_*). The runner keeps its own state per message, so both modes do the same: a new message starts,
# a known one goes on where its runner stopped.
#
#   run_shell_docker.sh --resume MSG_ID     by hand, in the controller's account: goes on with a run whose runner
#                                           gave up, or whose import did not go through
#
# A runner that stops with work left (QAHome's database away, a full disk) or dies is started again after a pause,
# at most runner_restarts times: start_consumer.sh takes the message for finished when this script returns.
#
# Configuration: $CTP_HOME/conf/shell_docker.conf (or $SHELL_DOCKER_CONF). With owner_email set, the run's report
# goes there through CTP's run_mail_send when the run needs a look (not imported, not tested cases, restarts, ...).
# Exit status: the runner's (0 imported, 1 not started, 2 nothing tested, 3 stopped with work left,
# 4 the import did not go through, 5 the runner failed).

is_continue_mode=$1
CTP_HOME=${CTP_HOME:-$(cd "$(dirname "$0")/../.." && pwd)}
conf=${SHELL_DOCKER_CONF:-$CTP_HOME/conf/shell_docker.conf}

function conf_value()
{
    sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/[[:space:]]*$//'
}

function say()
{
    echo "[run_shell_docker] $(date '+%F %T') $*" | tee -a "$tmplog"
}

function run_dir()
{
    local state
    state=$(conf_value state_dir)
    echo "${state:-$CTP_HOME/result/shell_docker}/$MSG_ID"
}

# mail_owner TITLE TEXT: to owner_email (CTP's key), with the run's report
function mail_owner()
{
    local owner report content
    owner=$(conf_value owner_email)
    [ -n "$owner" ] || return 0
    report=$(run_dir)/report.txt
    content="Dear #TO#,<br><br>$2<br>The runner of message ${MSG_ID} on ${USER}@$(hostname) says:<pre>$(sed 's/&/\&amp;/g; s/</\&lt;/g' "$report" 2>/dev/null || echo 'no report yet')</pre>Its log: ${tmplog}<br><br>CUBRID QA"
    if [ -x "$CTP_HOME/common/script/run_mail_send" ]; then
        "$CTP_HOME/common/script/run_mail_send" -to "$owner" -title "[CUBRID QA] ${BUILD_SCENARIOS} ${BUILD_ID} in Docker $1" -content "$content" >> "$tmplog" 2>&1 \
            && say "mailed to $owner: $1" \
            || say "the mail to $owner failed: $1"
    else
        say "no $CTP_HOME/common/script/run_mail_send: no mail to $owner"
    fi
}

# needs_a_look RC: whether the owner should read the report of a run that ended
function needs_a_look()
{
    [ "$1" != 0 ] || [ "$restarts" -gt 0 ] || grep -qE \
        '^(Not tested: [1-9]|Not run alone: |Write given up|Accounting problem|Crash on a tester|Crash without an archive|Tester |Left out |Configuration: )' \
        "$(run_dir)/report.txt" 2>/dev/null
}

# What --resume needs of the message, beside the run's ledger
function save_message()
{
    local dir name
    dir=$(run_dir)
    mkdir -p "$dir" || return 1
    [ -f "$dir/message.env" ] && return 0
    for name in MSG_ID BUILD_ID BUILD_SCENARIOS BUILD_URLS url ${!TC_PIN_@}; do
        [ -z "${!name}" ] || printf 'export %s=%q\n' "$name" "${!name}"
    done > "$dir/message.env.tmp" && mv "$dir/message.env.tmp" "$dir/message.env"
}

function run_shell_docker()
{
    case "$BUILD_SCENARIOS" in
        shell|shell_debug) ;;
        *) echo "[run_shell_docker] BUILD_SCENARIOS=$BUILD_SCENARIOS: only shell and shell_debug run here"; return 1 ;;
    esac
    local jar java logdir rc most pause heap wait_s
    jar=$(conf_value runner_jar)
    jar=${jar:-$CTP_HOME/common/lib/qahome_runner.jar}
    if [ ! -f "$jar" ]; then
        echo "[run_shell_docker] no runner $jar (builder_tester/qahome/build_runner.sh makes it)"
        return 1
    fi
    java=java
    [ -n "$JAVA_HOME" ] && java=$JAVA_HOME/bin/java

    logdir=$CTP_HOME/result/shell_docker/current_runtime_logs
    mkdir -p "$logdir"
    tmplog=$logdir/runtime.log
    # a new message starts a new log; continue mode adds to it
    [ "$is_continue_mode" == "YES" ] || : > "$tmplog"
    say "message ${MSG_ID} build ${BUILD_ID} ${BUILD_SCENARIOS} continue=${is_continue_mode:-NO}"
    save_message || say "cannot write to $(run_dir)"

    # url, MSG_ID and TC_PIN_* reach the runner through the environment
    export url MSG_ID BUILD_ID BUILD_SCENARIOS BUILD_URLS CTP_HOME ${!TC_PIN_@}
    heap=$(conf_value runner_heap)
    most=$(conf_value runner_restarts)
    most=${most:-10}
    pause=$(conf_value runner_restart_pause_seconds)
    pause=${pause:-60}
    restarts=0
    while true; do
        "$java" "-Xmx${heap:-1g}" '-XX:OnOutOfMemoryError=kill -9 %p' -Dfile.encoding=UTF-8 -jar "$jar" "$conf" 2>&1 | tee -a "$tmplog"
        rc=${PIPESTATUS[0]}
        say "runner exit $rc"
        case $rc in
            0|1|2|4) break ;;
        esac
        # 3: stopped with work left; 5, or 128 and a signal: it died. The next one goes on from its ledger
        if [ "$restarts" -ge "$most" ]; then
            say "started again $most time(s): given up. To go on by hand: bash $CTP_HOME/common/ext/run_shell_docker.sh --resume $MSG_ID"
            break
        fi
        restarts=$((restarts + 1))
        wait_s=$((restarts * pause))
        [ $wait_s -le 600 ] || wait_s=600
        say "start $restarts of $most again in $wait_s s"
        sleep $wait_s
        # after the pause: QAHome's cancel kills the runner a moment before this script, and that needs no mail
        [ $restarts != 1 ] || mail_owner "stopped with work left (runner exit $rc)" "It is started again now, and again if need be: $most times at most."
    done
    if needs_a_look $rc; then
        mail_owner "needs a look (runner exit $rc, started again $restarts time(s))" "The run ended."
    fi
    return $rc
}

if [ ! -f "$conf" ]; then
    echo "[run_shell_docker] no configuration $conf"
    exit 1
fi
if [ "$1" == "--resume" ]; then
    MSG_ID=$2
    if [ -z "$MSG_ID" ] || [ ! -f "$(run_dir)/message.env" ]; then
        echo "[run_shell_docker] --resume: no run '$MSG_ID' ($(run_dir)/message.env)"
        exit 1
    fi
    . "$(run_dir)/message.env"
    is_continue_mode=YES
fi
run_shell_docker
