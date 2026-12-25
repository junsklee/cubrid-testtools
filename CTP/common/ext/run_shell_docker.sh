#!/bin/bash
#
# QAHome's daily shell / shell_debug regression in Docker through builder-tester, in place of run_shell.sh.
# Design: builder_tester/docs/QAHOME_REGRESSION.md. Operating it: builder_tester/docs/QAHOME_REGRESSION_RUNBOOK.md.
#
# start_consumer.sh calls it as it calls run_shell.sh: no argument for a new message, YES in continue mode.
# init.sh has exported the message's keys (BUILD_ID, BUILD_SCENARIOS, url, MSG_ID) and the testcase commits
# (TC_PIN_*). The runner keeps its own state per message, so both modes do the same: a new message starts,
# a known one goes on where its runner stopped. The consumer may have other queues besides this one.
#
#   run_shell_docker.sh --resume MSG_ID     by hand, in the controller's account: goes on with a run whose runner
#                                           gave up, or whose import did not go through
#
# A runner that stops with work left (no tester, QAHome's database away, a full disk) or dies is started again after
# a pause, at most runner_restarts times: start_consumer.sh takes the message for finished when this script returns.
#
# Configuration: $CTP_HOME/conf/shell_docker.conf (or $SHELL_DOCKER_CONF). With owner_email set, the run's report
# goes there through CTP's run_mail_send when the run needs a look (not started, not imported, not tested cases, ...).
# Exit status: the runner's (0 imported, 1 not started, 2 nothing tested, 3 stopped with work left,
# 4 the import did not go through, 5 the runner failed).

is_continue_mode=$1
by_hand=
lost=
CTP_HOME=${CTP_HOME:-$(cd "$(dirname "$0")/../.." && pwd)}
conf=${SHELL_DOCKER_CONF:-$CTP_HOME/conf/shell_docker.conf}

function conf_value()
{
    sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/[[:space:]]*$//'
}

# conf_number KEY DEFAULT: the default too when the value is no whole number ("10 # often")
function conf_number()
{
    local value
    value=$(conf_value "$1")
    [[ "$value" =~ ^[0-9]{1,6}$ ]] && echo $((10#$value)) || echo "$2"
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

# The run's report as HTML. An argument of a command takes at most 128 KB: a longer report loses its middle.
function report_html()
{
    local report bytes
    report=$(run_dir)/report.txt
    bytes=$(stat -c %s "$report" 2>/dev/null) || { echo "no report yet"; return; }
    if [ "$bytes" -le 80000 ]; then
        cat "$report"
    else
        head -c 50000 "$report" | sed '$d'
        echo "... (cut here: the whole report is $report)"
        tail -c 30000 "$report" | sed 1d
    fi | sed 's/&/\&amp;/g; s/</\&lt;/g'
}

# mail_owner TITLE TEXT: to owner_email (CTP's key), with the run's report
function mail_owner()
{
    local owner content
    owner=$(conf_value owner_email)
    [ -n "$owner" ] || return 0
    content="Dear #TO#,<br><br>$2<br>The runner of message ${MSG_ID} on ${USER}@$(hostname) says:<pre>$(report_html)</pre>Its log: ${tmplog}<br><br>CUBRID QA"
    if [ -x "$CTP_HOME/common/script/run_mail_send" ]; then
        "$CTP_HOME/common/script/run_mail_send" -to "$owner" -title "[CUBRID QA] ${BUILD_SCENARIOS} ${BUILD_ID} in Docker $1" -content "$content" >> "$tmplog" 2>&1 \
            && say "mailed to $owner: $1" \
            || say "the mail to $owner failed: $1"
    else
        say "no $CTP_HOME/common/script/run_mail_send: no mail to $owner"
    fi
}

# not_started REASON: the message is used up, and its build has no run
function not_started()
{
    say "$1"
    mail_owner "did not start" "$1"
    return 1
}

# needs_a_look RC: whether the owner should read the report of a run that ended
function needs_a_look()
{
    [ "$1" != 0 ] || [ "$restarts" -gt 0 ] || [ -n "$note" ] || grep -qE \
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

# The message in continue mode. CTP has it in one file for all queues of a consumer. At each queue's turn it empties that file
# and removes STATUS.TXT: after a stop only the first queue of the line surely finds both. The queue's own status file still
# names the message, and this run's note (message.env) has what the runner needs of it. Stopped before there was a note,
# the message is lost.
function take_message()
{
    local status=$CTP_HOME/common/sched/status file=/dev/null f id
    [ -z "$MSG_ID" ] || file=$(grep -lsxF "MSG_ID:$MSG_ID" "$status"/* | head -n 1)
    if [ ! -f "$file" ]; then
        for f in "$status"/*; do
            id=$(sed -n 's/^MSG_ID://p' "$f" 2>/dev/null)
            [ -n "$id" ] || continue
            if [ -f "$(MSG_ID=$id run_dir)/message.env" ]; then
                file=$f
                lost=
                unset url ${!BUILD_@} ${!TC_PIN_@}
                . "$(MSG_ID=$id run_dir)/message.env"
                break
            fi
            lost=${lost:-$id}
        done
    fi
    if [ -n "$lost" ]; then
        MSG_ID=$lost
        unset url ${!BUILD_@} ${!TC_PIN_@}
    elif [ -f "$file" ] && [ ! -f "$status/STATUS.TXT" ]; then
        # as start_consumer.sh and init.sh write it: QAHome's Test Machines page and its cancel read it
        printf '%s\n' "QUEUE:${file##*/}" "$(grep '^START_TIME:' "$file")" "TEST_TYPE:$BUILD_SCENARIOS" "TEST_BUILD:$BUILD_ID" > "$status/STATUS.TXT"
    fi
}

# The testcase commits in continue mode: start_consumer.sh exports what it noted when the message came. Killed before
# it did, it exports none; then this run's own note has them, or the message, into which init.sh writes them.
function take_pins()
{
    local message=$CTP_HOME/common/sched/result/consumerMsg.info line
    [ -z "$TC_PIN_BRANCH" ] || return 0
    [ ! -f "$(run_dir)/message.env" ] || . "$(run_dir)/message.env"
    if [ -z "$TC_PIN_BRANCH" ] && grep -qxF "MSG_ID:$MSG_ID" "$message" 2>/dev/null; then
        for line in $(grep -E '^TC_PIN_[A-Z_]+:[A-Za-z0-9._:/-]+$' "$message"); do
            export "${line%%:*}=${line#*:}"
        done
    fi
}

# Where the runner reads its settings: a copy without the parameters that this build does not know, as run_shell.sh makes
# one of its template. CTP's own script has the list of them.
function settings_for_build()
{
    local copy strip=$CTP_HOME/common/script/strip_unsupported_conf_params
    copy=$(run_dir)/shell_docker.conf
    if [ -f "$strip" ] && (umask 077; cp -f "$conf" "$copy"); then
        bash "$strip" "$copy" "$BUILD_ID" | tee -a "$tmplog" >&2
        echo "$copy"
    else
        echo "$conf"
    fi
}

function run_shell_docker()
{
    local jar java logdir rc most pause heap wait_s
    # the run's own log; as in CTP, the newest run's is current_runtime_logs/runtime.log
    logdir=$CTP_HOME/result/shell_docker/current_runtime_logs
    mkdir -p "$logdir" "$(run_dir)"
    tmplog=$(run_dir)/runner.log
    [ -n "$by_hand" ] || ln -sfn "$tmplog" "$logdir/runtime.log"
    say "message ${MSG_ID} build ${BUILD_ID} ${BUILD_SCENARIOS} continue=${is_continue_mode:-NO}"
    if [ -n "$lost" ]; then
        not_started "CTP has lost message $MSG_ID: it was stopped in its first seconds, and another queue of the consumer had its turn. Send it again."
        return 1
    fi
    case "$BUILD_SCENARIOS" in
        shell|shell_debug) ;;
        *) not_started "BUILD_SCENARIOS=$BUILD_SCENARIOS: only shell and shell_debug run here"; return 1 ;;
    esac
    # Its producer sends it to the same queue. As a normal run it would hide the day's results in QAHome
    if [ "$BUILD_TYPE" == "coverage" ]; then
        not_started "BUILD_TYPE=coverage: a code coverage run needs CTP's run_shell.sh on a regression node. Send its message to a queue of its own."
        return 1
    fi
    jar=$(conf_value runner_jar)
    jar=${jar:-$CTP_HOME/common/lib/qahome_runner.jar}
    if [ ! -f "$jar" ]; then
        not_started "no runner $jar (builder_tester/qahome/build_runner.sh makes it)"
        return 1
    fi
    java=java
    [ -n "$JAVA_HOME" ] && java=$JAVA_HOME/bin/java
    # CTP's own update puts its files back, without what apply.sh added to two of them
    note=
    if ! grep -q run_shell_docker "$CTP_HOME/common/script/start_consumer.sh" 2>/dev/null \
            || ! grep -q shell_docker "$CTP_HOME/common/ext/run_rerun.sh" 2>/dev/null; then
        note="This CTP lost the changes of builder_tester/qahome/controller/apply.sh: QAHome's re-runs of this queue are not taken. Run it again."
        say "$note"
    fi
    [ "$is_continue_mode" != "YES" ] || take_pins
    save_message || say "cannot write to $(run_dir)"

    # url, MSG_ID and TC_PIN_* reach the runner through the environment
    export url MSG_ID BUILD_ID BUILD_SCENARIOS BUILD_URLS CTP_HOME ${!TC_PIN_@}
    heap=$(conf_value runner_heap)
    [[ "$heap" =~ ^[0-9]+[mMgG]$ ]] || heap=1g
    most=$(conf_number runner_restarts 10)
    pause=$(conf_number runner_restart_pause_seconds 60)
    restarts=0
    # another run's runner cancels the open requests of runs without a runner. In the pauses this file says that one comes back
    echo "$$ $(sed 's/.*) //' /proc/$$/stat | cut -d' ' -f20)" > "$(run_dir)/starter"
    while true; do
        "$java" "-Xmx$heap" '-XX:OnOutOfMemoryError=kill -9 %p' -Dfile.encoding=UTF-8 -jar "$jar" "$(settings_for_build)" 2>&1 | tee -a "$tmplog"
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
    rm -f "$(run_dir)/starter"
    if needs_a_look $rc; then
        mail_owner "needs a look (runner exit $rc, started again $restarts time(s))" "The run ended. $note"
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
    by_hand=YES
elif [ "$1" == "YES" ]; then
    take_message
fi
run_shell_docker
