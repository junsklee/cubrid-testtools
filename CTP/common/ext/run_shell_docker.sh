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
# Configuration: $CTP_HOME/conf/shell_docker.conf (or $SHELL_DOCKER_CONF).
# Exit status: the runner's (0 imported, 1 not started, 2 nothing tested, 3 stopped with work left,
# 4 the import did not go through).

is_continue_mode=$1
conf=${SHELL_DOCKER_CONF:-$CTP_HOME/conf/shell_docker.conf}

function conf_value()
{
    sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/[[:space:]]*$//'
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
    local jar java logdir tmplog rc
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
    return $rc
}

run_shell_docker
