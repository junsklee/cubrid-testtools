#!/bin/bash
#
# QAHome's daily shell / shell_debug regression in Docker through builder-tester, in place of run_shell.sh.
# Design: builder_tester/docs/QAHOME_REGRESSION.md.
#
# start_consumer.sh calls it as it calls run_shell.sh: no argument for a new message, YES in continue mode.
# init.sh has exported the message's keys (BUILD_ID, BUILD_SCENARIOS, url, MSG_ID) and the testcase commits
# (TC_PIN_*). The runner keeps its own state per message, so both modes do the same: a new message starts,
# a known one goes on where its runner stopped.
#
# Configuration: $CTP_HOME/conf/shell_docker.conf (or $SHELL_DOCKER_CONF). With owner_email set, the run's report
# goes there through CTP's run_mail_send when the run did not end clean (not imported, not tested cases, ...).
# Exit status: the runner's (0 imported, 1 not started, 2 nothing tested, 3 stopped with work left,
# 4 the import did not go through).

is_continue_mode=$1
conf=${SHELL_DOCKER_CONF:-$CTP_HOME/conf/shell_docker.conf}

function conf_value()
{
    sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/[[:space:]]*$//'
}

# mail_owner <runner exit>: the run's report to owner_email (CTP's key) when the run needs a look (section 5)
function mail_owner()
{
    local rc=$1 owner state report title content
    owner=$(conf_value owner_email)
    [ -n "$owner" ] || return 0
    state=$(conf_value state_dir)
    report=${state:-$CTP_HOME/result/shell_docker}/$MSG_ID/report.txt
    if [ "$rc" == 0 ] && ! grep -qE '^(Not tested: [1-9]|Write given up|Accounting problem|Not run alone \(time was up\): [1-9])' "$report" 2>/dev/null; then
        return 0
    fi
    title="[CUBRID QA] ${BUILD_SCENARIOS} ${BUILD_ID} in Docker needs a look (runner exit $rc)"
    content="Dear #TO#,<br><br>the runner of message ${MSG_ID} on ${USER}@$(hostname) says:<pre>$(sed 's/&/\&amp;/g; s/</\&lt;/g' "$report" 2>/dev/null || echo 'no report')</pre>Its log: ${tmplog}<br><br>CUBRID QA"
    if [ -x "$CTP_HOME/common/script/run_mail_send" ]; then
        "$CTP_HOME/common/script/run_mail_send" -to "$owner" -title "$title" -content "$content" >> "$tmplog" 2>&1 \
            && echo "[run_shell_docker] report mailed to $owner" | tee -a "$tmplog" \
            || echo "[run_shell_docker] the mail to $owner failed" | tee -a "$tmplog"
    else
        echo "[run_shell_docker] no $CTP_HOME/common/script/run_mail_send: no mail to $owner" | tee -a "$tmplog"
    fi
}

function run_shell_docker()
{
    case "$BUILD_SCENARIOS" in
        shell|shell_debug) ;;
        *) echo "[run_shell_docker] BUILD_SCENARIOS=$BUILD_SCENARIOS: only shell and shell_debug run here"; return 1 ;;
    esac
    if [ ! -f "$conf" ]; then
        echo "[run_shell_docker] no configuration $conf"
        return 1
    fi
    local jar java logdir rc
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
    echo "[run_shell_docker] $(date '+%F %T') message ${MSG_ID} build ${BUILD_ID} ${BUILD_SCENARIOS} continue=${is_continue_mode:-NO}" | tee -a "$tmplog"

    # url, MSG_ID and TC_PIN_* reach the runner through the environment
    export url MSG_ID BUILD_ID BUILD_SCENARIOS BUILD_URLS CTP_HOME ${!TC_PIN_@}
    "$java" -Xmx1g -Dfile.encoding=UTF-8 -jar "$jar" "$conf" 2>&1 | tee -a "$tmplog"
    rc=${PIPESTATUS[0]}
    echo "[run_shell_docker] $(date '+%F %T') runner exit $rc" | tee -a "$tmplog"
    mail_owner $rc
    return $rc
}

run_shell_docker
