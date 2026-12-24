#!/bin/bash
#
# Rerun runner of shell and shell_debug for a queue that run_shell_docker.sh consumes: failed cases once more in Docker
# through builder-tester (builder_tester/docs/QAHOME_REGRESSION.md, section 11). run_rerun.sh takes it instead of
# rerun_shell.sh when the queue's exec is run_shell_docker. rerun_common.sh has the contract and the helpers.
#
# How the subset runs:
#   1. the configuration is the daily run's, conf/shell_docker.conf (Builder, testers, case environment, timeouts),
#      without the parameters of CUBRID that this build does not know;
#   2. the testcase commit is the one of the message's TC_PIN_*, for a pull request or a fix the one QAHome pinned.
#      The Builder runs exactly this commit. A fix's files are written over it in each case's own container;
#   3. qahome_runner.jar (rerun CONF DIR) gives every case one run, at low load, and one verdict: PASS or FAIL only
#      from a run on a healthy tester. After a system fault the case runs again; too many of them, or a case that is
#      not there, make an ERROR. It keeps a ledger, so a runner that dies is started again and goes on;
#   4. the case sources CTP's capture script from its first line, as in rerun_shell.sh; the copies come back with its
#      result;
#   5. a cancel from QAHome kills the runner; the command registered with rerun_on_exit then ends its Builder request.
#
# The daily run's judgement (a failure runs again alone, the exclusion list) does not apply: QAHome asks for these
# cases by name and wants to know how each of them ends.

function rerun_shell_docker() {
    local conf settings strip jar java heap sha map run dir log id sce name digest where limit began left try rc
    rerun_init shell_docker
    rerun_precheck_message || return 0
    case "$BUILD_SCENARIOS" in
        shell|shell_debug) ;;
        *) rerun_error_all "category ${BUILD_SCENARIOS} does not run in Docker (shell and shell_debug only)"; return 0 ;;
    esac
    conf=${SHELL_DOCKER_CONF:-$CTP_HOME/conf/shell_docker.conf}
    if [ ! -f "$conf" ]; then
        rerun_error_all "no ${conf} on ${USER}@$(hostname)"
        return 0
    fi
    rerun_secrets_from_conf "$conf"
    # as run_shell_docker.sh and rerun_shell.sh: a server does not start with a parameter that is newer than its version.
    # run_rerun.sh removes the copy with this directory
    settings=$conf
    strip=$CTP_HOME/common/script/strip_unsupported_conf_params
    if [ -f "$strip" ] && (umask 077; cp -f "$conf" "$RERUN_FAM_WORK/shell_docker.conf"); then
        settings=$RERUN_FAM_WORK/shell_docker.conf
        bash "$strip" "$settings" "$BUILD_ID"
    fi
    jar=$(rerun_conf_get "$conf" runner_jar)
    jar=${jar:-$CTP_HOME/common/lib/qahome_runner.jar}
    if [ ! -f "$jar" ]; then
        rerun_error_all "no runner ${jar} on ${USER}@$(hostname)"
        return 0
    fi
    java=java
    [ -n "$JAVA_HOME" ] && java=$JAVA_HOME/bin/java
    heap=$(rerun_conf_get "$conf" runner_heap)

    # the testcase commit
    if [ "$RERUN_FIX" == "Y" ] || [ -n "$RERUN_TC_REF" ]; then
        sha=$RERUN_TC_SHA
    elif [ -n "$TC_PIN_ERROR" ]; then
        rerun_error_all "no TC commits for this message: the consumer log has the reason"
        return 0
    else
        sha=$TC_PIN_CUBRID_TESTCASES_PRIVATE_EX
    fi
    if ! [[ "$sha" =~ ^[0-9a-f]{40}$ ]]; then
        rerun_error_all "the message has no commit of cubrid-testcases-private-ex (TC_PIN_CUBRID_TESTCASES_PRIVATE_EX)"
        return 0
    fi
    rerun_set_tc_commit "$sha"

    # sceId = the case's path in the repository
    map=$RERUN_FAM_WORK/cases.map
    : > "$map"
    while IFS=$'\t' read -r id sce <&3; do
        sce=${sce%$'\r'}
        name=$(basename "$(dirname "$(dirname "$sce")")")
        if rerun_bad_path "$sce" || [[ "$sce" != shell/*/*/*.sh ]] || [ "$name.sh" != "${sce##*/}" ]; then
            rerun_verdict "$id" ERROR "" "'${sce}' is not a ${BUILD_SCENARIOS} case (shell/.../<name>/cases/<name>.sh)"
            continue
        fi
        printf '%s\t%s\t%s\n' "$id" "$sce" "$sce" >> "$map"
    done 3< "$RERUN_CASES_FILE"
    [ -s "$map" ] || return 0

    # the runner's input
    dir=$RERUN_FAM_WORK/run
    mkdir -p "$dir"
    cut -f3 "$map" | sort -u > "$dir/cases.txt"
    [ "$RERUN_FIX" != "Y" ] || cp "$RERUN_FIX_FILES" "$dir/fix_files.tsv"
    rerun_capture_script > "$dir/capture.sh"
    # The same batch goes on from its ledger; another QAHome's batch of the same number is another run
    digest=$({ echo "$RERUN_FEEDBACK_URL $BUILD_ID $BUILD_SCENARIOS $url $sha"; cat "$dir/cases.txt" "$dir/fix_files.tsv" 2>/dev/null; } | sha256sum | cut -c1-8)
    run=rerun_${RERUN_BATCH_ID}_${digest}
    rerun_on_exit "timeout 120 '$java' -jar '$jar' cancel '$conf' '$run'"

    log=$RERUN_FAM_WORK/harness.log
    : > "$log"
    where=$(rerun_tc_where)
    limit=${RERUN_HARNESS_TIMEOUT:-72000}
    began=$SECONDS
    for try in 1 2 3 4; do
        left=$((limit - SECONDS + began))
        if [ $left -le 0 ]; then
            RERUN_HARNESS_NOTE="runner timed out after ${limit}s"
            break
        fi
        rerun_log "runner: start ${try}, run ${run}, $(wc -l < "$dir/cases.txt") case(s) (timeout ${left}s)"
        # The message as run_shell_docker.sh gives it to the runner; the testcase pin is this re-run's commit. "env", because
        # start_consumer.sh runs this with sh, where assignments in front of a function's name stay in the shell
        rerun_timeout -k 60 "$left" env "MSG_ID=$run" "BUILD_ID=$BUILD_ID" "BUILD_SCENARIOS=$BUILD_SCENARIOS" "url=$url" \
            "CTP_HOME=$CTP_HOME" TC_PIN_ERROR= "TC_PIN_BRANCH=$RERUN_BRANCH" "TC_PIN_CUBRID_TESTCASES_PRIVATE_EX=$sha" \
            "RERUN_CAPTURE_DIR=$RERUN_NODE_DIR/$RERUN_TAG" "RERUN_TC_WHERE=$where" \
            "$java" "-Xmx${heap:-1g}" '-XX:OnOutOfMemoryError=kill -9 %p' -Dfile.encoding=UTF-8 \
            -jar "$jar" rerun "$settings" "$dir" >> "$log" 2>&1 < /dev/null
        rc=$?
        rerun_log "runner: exit status ${rc}"
        # 0: every case has its verdict; 1: it cannot start; else it stopped or died, and goes on from its ledger
        case $rc in 0|1) break ;; esac
        [ $((SECONDS - began)) -ge $limit ] || [ $try -eq 4 ] || sleep $((try * ${RERUN_RUNNER_PAUSE:-10}))
    done
    rerun_save_log "$log" harness/harness.log
    if [ "$rc" != 0 ] && [ -z "$RERUN_HARNESS_NOTE" ]; then
        RERUN_HARNESS_NOTE="runner exit status ${rc}: $(grep '\[runner\] ' "$log" | grep -v '\[runner\] [A-Z_]* (exit [0-9]*)$' | tail -1 | cut -c1-300 | rerun_scrub_stream)"
        rerun_log "$RERUN_HARNESS_NOTE"
    fi
    touch "$dir/verdicts.tsv"
    rerun_report_cases "$map" "$dir/verdicts.tsv" rerun_shell_docker_case_log "the runner gave no verdict for this case"
}

# rerun_shell_docker_case_log <rerunId> <sce> <key> <status> <note>. The sections "worker log ..." and "feedback.log"
# after it are what QAHome's AI analysis reads: they look as CTP's.
function rerun_shell_docker_case_log() {
    local d=$RERUN_FAM_WORK/run/results/$3 work=$RERUN_FAM_WORK/capture_env_$1 t
    [ -d "$d" ] || return 0
    rerun_case_log_section "how the case ran" "$d/facts.txt"
    [ -f "$d/worker.txt" ] || return 0
    rerun_case_log_section "result items" "$d/result.txt"
    rerun_case_log_section "worker log $(cat "$d/tester.txt")" "$d/worker.txt"
    rerun_case_log_section "feedback.log" "$d/feedback.txt"
    [ -s "$d/capture.tgz" ] || return 0
    # what a case wrote: no links, nothing outside the dir (rerun_capture_publish checks the paths too)
    mkdir -p "$work" && tar xzf "$d/capture.tgz" -C "$work" --no-same-owner 2> /dev/null
    find "$work" -type l -delete 2> /dev/null
    t=$(rerun_capture_publish "$1" "cubrid-testcases-private-ex/$(dirname "$3")")
    [ -n "$t" ] && echo "$t" | rerun_case_log_section "captured files of the cases directory (copied before the case removed them, and at its exit)"
    # rerun_capture_publish looks through every capture_env_*: the next case must not find this one's
    rm -rf "$work"
}
