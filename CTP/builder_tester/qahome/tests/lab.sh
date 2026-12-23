#!/bin/bash
# lab.sh : QAHome's production chain, small and on this machine, for tests. Message queue, package store, the pinned
# testcases, a controller with CTP's own consumer and re-run producer, a Builder; QAHome itself is local_qahome.sh.
# Nothing in it can reach production: every address is 127.0.0.1, github.com/CUBRID is a directory, uploads and mails
# end in files.
#
#   lab.sh make                      a new lab in $QDR_LAB (an old one there is removed)
#   lab.sh start | stop | status     the message queue and the package store; stop ends everything of the lab
#   lab.sh tc REPO                   cubrid-testcases-private-ex: branch develop (and refs/pull/*) of this repository
#   lab.sh build BUILD SHA40 [DIR]   a build of store_01: its packages (from DIR, else empty files), its row in QAHome's
#                                    database, and its row in the testcase pin table (develop as it is now)
#   lab.sh conf KEY=VALUE ...        lines of the controller's shell_docker.conf
#   lab.sh send shell|shell_debug BUILD     the daily message, as CTP's producer sends and records it
#   lab.sh consumer start|stop|kill  CTP's start_consumer.sh for run_shell_docker
#   lab.sh producer                  one pass of CTP's start_rerun_producer.sh
#   lab.sh builder start|stop|kill   a real Builder on port ${QDR_BUILDER_PORT:-18089}
#
# $QDR_LAB: ctp/ the controller's CTP (develop with controller/apply.sh), home/ its HOME, git/ what github.com/CUBRID
# has, repo/ the store, builder/, log/, run/ (process ids).
# Needs (environment or local.env): QDR_CTP (a CTP develop tree with its jars), QDR_DB_URL and QDR_BROKER_URL (local),
# QDR_QAHOME_DIR and QDR_QAHOME_PORT (local_qahome.sh).
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
: "${QDR_CTP:?}" "${QDR_DB_URL:?}" "${QDR_BROKER_URL:?}" "${QDR_QAHOME_DIR:?}" "${QDR_QAHOME_PORT:?}"
for v in QDR_DB_URL QDR_BROKER_URL; do
    case "${!v}" in *127.0.0.1*|*localhost*) ;; *) echo "$v is not local" >&2; exit 2;; esac
done
bt=$(cd "$here/../.." && pwd)
lab=${QDR_LAB:-${QDR_WORK:-/tmp}/lab}
store_port=${QDR_STORE_PORT:-31617}
builder_port=${QDR_BUILDER_PORT:-18089}
store=http://127.0.0.1:$store_port/REPO_ROOT/store_01
java_home=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
queue=QUEUE_CUBRID_QA_SHELL_LINUX

die() { echo "lab.sh: $*" >&2; exit 1; }

# in the controller's account: nothing of this shell's environment gets in
controller() {
    env -i HOME="$lab/home" USER="$USER" LOGNAME="$USER" JAVA_HOME="$java_home" PATH="$java_home/bin:/usr/bin:/bin" \
        LANG=C.UTF-8 GIT_CONFIG_NOSYSTEM=1 CTP_HOME="$lab/ctp" RERUN_POLL_SECONDS="${RERUN_POLL_SECONDS:-5}" RERUN_RUNNER_PAUSE="${RERUN_RUNNER_PAUSE:-1}" "$@"
}

# lab_java CLASS_AND_ARGS: Lab.java, with the controller's conf/
lab_java() { controller java -cp "$lab/classes/lab:$lab/ctp/common/sched/lib/cubridqa-scheduler.jar" Lab "$@"; }

alive() { local p; p=$(cat "$lab/run/$1.pid" 2>/dev/null) && [ -n "$p" ] && kill -0 "$p" 2>/dev/null; }

# up NAME COMMAND...: in a session of its own, so that "down" finds all of it
up() {
    local n=$1; shift
    alive "$n" && die "$n runs already"
    setsid "$@" >> "$lab/log/$n.log" 2>&1 < /dev/null &
    echo $! > "$lab/run/$n.pid"
}

# down NAME [KILL]: ends all processes of its session
down() {
    local p i; p=$(cat "$lab/run/$1.pid" 2>/dev/null) || return 0
    [ "$2" == KILL ] || pkill -TERM -s "$p" 2>/dev/null || true
    [ "$2" == KILL ] || for i in $(seq 1 75); do pgrep -s "$p" > /dev/null || break; sleep 0.2; done
    pkill -KILL -s "$p" 2>/dev/null || true
    for i in $(seq 1 25); do pgrep -s "$p" > /dev/null || break; sleep 0.2; done
    rm -f "$lab/run/$1.pid"
}

setconf() {
    local f=$lab/ctp/conf/shell_docker.conf kv
    for kv in "$@"; do
        case "$kv" in testers=*|builder_url=*) ! grep -qvE '^(testers=|builder_url=http://)?(127\.0\.0\.1:[0-9]+)$' <<< "$(tr ',' '\n' <<< "$kv")" || die "not local: $kv" ;; esac
        grep -v "^#\{0,1\}${kv%%=*}=" "$f" > "$f.new" || true
        echo "$kv" >> "$f.new"
        mv "$f.new" "$f"
    done
}

make_lab() {
    [ ! -e "$lab" ] || [ -f "$lab/.qdr_lab" ] || [ -z "$(ls -A "$lab")" ] || die "$lab is no lab"
    [ ! -d "$lab/run" ] || stop_all
    rm -rf "$lab"
    mkdir -p "$lab"/{home,git,repo/store_01,log,run,builder/home/cubrid-testtools/CTP/builder_tester/log,builder/cubrid_src,classes/lab,classes/bt}
    touch "$lab/.qdr_lab"
    cp -a "$QDR_CTP" "$lab/ctp"
    rm -rf "$lab/ctp/result" "$lab/ctp/common/sched/result" "$lab/ctp/common/sched/status"
    bash "$here/../controller/apply.sh" "$lab/ctp" > "$lab/log/apply.log" 2>&1 || { cat "$lab/log/apply.log"; die "apply.sh failed"; }
    local cp=$lab/ctp/common/sched/lib S=$bt/../common/sched/lib host port name
    IFS=: read -r _ _ host port name _ <<< "$QDR_DB_URL"
    # the controller's settings, as the consumer, the producer and the runner read them
    cat > "$lab/ctp/conf/common.conf" <<CONF
qahome_db_driver=cubrid.jdbc.driver.CUBRIDDriver
qahome_db_url=$QDR_DB_URL
qahome_db_user=dba
qahome_db_pwd=
activemq_user=lab
activemq_pwd=lab
activemq_url=failover:($QDR_BROKER_URL)?timeout=5000&maxReconnectAttempts=3
qahome_server_host=127.0.0.1
qahome_server_user=lab
qahome_server_pwd=lab-upload-secret
qahome_server_port=9
default_ssh_pwd=lab-ssh-secret
default_ssh_port=22
mail_from_nickname=lab
mail_from_address=lab@localhost
CONF
    printf '%s\n' "build.repository.root=$lab/repo" 'scenario_branch_on_git_for_11.5=develop' 'svn.trunk.version=11.5.0' > "$lab/ctp/conf/producer.conf"
    # the template names the real testers: none until a test sets its own
    setconf "testers=127.0.0.1:9" "builder_url=http://127.0.0.1:$builder_port" "feedback_db_host=$host" "feedback_db_port=$port" "feedback_db_name=$name" \
        "feedback_db_user=dba" "feedback_db_pwd=" "owner_email=owner@localhost" \
        "feedback_notice_qahome_url=http://127.0.0.1:$QDR_QAHOME_PORT/qaresult/shellImportAction.nhn?main_id=<MAINID>"
    # the upload to QAHome's web root, and mails: files on this machine
    cat > "$lab/ctp/common/script/run_upload" <<SH
#!/bin/bash
# lab.sh's stand-in: the web root of the local QAHome
while [ \$# -gt 1 ]; do case "\$1" in -from) from=\$2 ;; -to) to=\$2 ;; esac; shift 2; done
echo "\$(date '+%F %T') \$from -> \$to" >> $lab/log/upload.txt
case "\$to" in ./qaresult_en/web/test_error/rerun/*) to=$QDR_QAHOME_DIR/webapps/qaresult/\${to#./qaresult_en/web/} ;; *) echo "[ERROR] unexpected target \$to"; exit 1 ;; esac
mkdir -p "\$to" && cp -r "\$from/." "\$to/" && echo "[INFO] upload done"
SH
    printf '#!/bin/bash\necho "$(date "+%%F %%T") $*" >> %s/log/mail.txt\n' "$lab" > "$lab/ctp/common/script/run_mail_send"
    chmod +x "$lab/ctp/common/script/run_upload" "$lab/ctp/common/script/run_mail_send"
    # https://github.com/CUBRID/ of the controller
    git config -f "$lab/home/.gitconfig" "url.file://$lab/git/.insteadOf" https://github.com/CUBRID/
    git config -f "$lab/home/.gitconfig" user.name lab
    git config -f "$lab/home/.gitconfig" user.email lab@localhost
    local r
    for r in cubrid cubrid-testcases cubrid-testcases-private cubrid-testcases-private-ex; do
        git init -q --bare "$lab/git/$r.git"
        git -C "$lab/git/$r.git" config uploadpack.allowAnySHA1InWant true
        git -C "$lab/git/$r.git" symbolic-ref HEAD refs/heads/develop
        [ $r != cubrid-testcases-private-ex ] || continue
        echo "$r" | commit_file "$lab/git/$r.git" develop README
    done
    javac -nowarn -encoding UTF-8 -cp "$cp/cubridqa-scheduler.jar" -d "$lab/classes/lab" "$here/lab/Lab.java" 2> "$lab/log/javac.log" || { cat "$lab/log/javac.log"; die "Lab.java"; }
    cp=$bt/lib/json.jar:$bt/lib/jsch-0.1.55.jar:$S/activemq-client-5.8.0.jar:$S/geronimo-jms_1.1_spec-1.1.1.jar
    find "$bt/src" -name '*.java' ! -path '*/builder/test/*' > "$lab/classes/sources.txt"
    javac -nowarn -encoding UTF-8 -cp "$cp" -d "$lab/classes/bt" "@$lab/classes/sources.txt" 2> "$lab/log/javac.log" || { cat "$lab/log/javac.log"; die "builder_tester"; }
    (cd "$bt/src" && find . -type f ! -name '*.java' | cpio -pdm --quiet "$lab/classes/bt")
    echo "$cp:$lab/classes/bt" > "$lab/classes/bt.cp"
    cat > "$lab/builder/builder.conf" <<CONF
listen_port=$builder_port
tester_port=18990
cubrid_src_dir=$lab/builder/cubrid_src
shell_tc_dir=$lab/builder/tc
shell_tc_branch=develop
sql_tc_dir=$lab/builder/tc
work_dir=$lab/builder/work
smart_scheduling_enabled=true
scheduling_node_poll_interval_seconds=1
use_docker=false
max_concurrent_requests=4
CONF
    lab_java tables
    echo "lab in $lab"
}

# commit_file BARE_REPO BRANCH PATH < content: one commit more on the branch, without a checkout
commit_file() {
    local g=$1 b=$2 p=$3 blob tree parent
    export GIT_INDEX_FILE=$lab/run/index.$$ GIT_AUTHOR_NAME=lab GIT_AUTHOR_EMAIL=lab@localhost GIT_COMMITTER_NAME=lab GIT_COMMITTER_EMAIL=lab@localhost
    rm -f "$GIT_INDEX_FILE"
    parent=$(git -C "$g" rev-parse -q --verify "refs/heads/$b" || true)
    [ -z "$parent" ] || git -C "$g" read-tree "$parent"
    blob=$(git -C "$g" hash-object -w --stdin)
    git -C "$g" update-index --add --cacheinfo "100644,$blob,$p"
    tree=$(git -C "$g" write-tree)
    git -C "$g" update-ref "refs/heads/$b" "$(git -C "$g" commit-tree "$tree" ${parent:+-p "$parent"} -m "$p")"
    rm -f "$GIT_INDEX_FILE"
    unset GIT_INDEX_FILE
}

head_of() { git -C "$lab/git/$1.git" rev-parse refs/heads/develop; }

new_build() {
    local b=$1 engine=$2 dir=$3 drop=$lab/repo/store_01/$1/drop f row='engine\tcubrid-testcases\tcubrid-testcases-private\tcubrid-testcases-private-ex\tstate\n'
    [[ "$engine" =~ ^[0-9a-f]{40}$ ]] && [ "${engine#"${b##*-}"}" != "$engine" ] || die "$engine is not the commit of $b"
    mkdir -p "$drop"
    for f in "CUBRID-$b-Linux.x86_64"{,-debug}.{sh,tar.gz}; do
        if [ -n "$dir" ] && [ -f "$dir/$f" ]; then ln -sf "$(readlink -f "$dir/$f")" "$drop/$f"; else [ -e "$drop/$f" ] || echo "no package" > "$drop/$f"; fi
    done
    printf "$row%s\t%s\t%s\t%s\tfinal\n" "$engine" "$(head_of cubrid-testcases)" "$(head_of cubrid-testcases-private)" "$(head_of cubrid-testcases-private-ex)" \
        | commit_file "$lab/git/cubrid.git" tc-pin "develop/$b.tsv"
    lab_java build "$b"
}

builder() {
    case "$1" in
        start)
            [ -d "$lab/builder/tc" ] || git clone -q -o upstream "$lab/git/cubrid-testcases-private-ex.git" "$lab/builder/tc"
            up builder java "-Duser.home=$lab/builder/home" -cp "$(cat "$lab/classes/bt.cp")" com.navercorp.cubridqa.builder.Builder "$lab/builder/builder.conf"
            local i
            for i in $(seq 1 100); do curl -sf "http://127.0.0.1:$builder_port/health" > /dev/null && return; alive builder || break; sleep 0.3; done
            tail -n 30 "$lab/log/builder.log"; die "no Builder" ;;
        stop) down builder ;;
        kill) down builder KILL ;;
        *) die "builder start|stop|kill" ;;
    esac
}

consumer() {
    case "$1" in
        start) controller_up consumer bash "$lab/ctp/common/script/start_consumer.sh" -q $queue -exec run_shell_docker -s china --without-sync ;;
        stop) down consumer ;;
        kill) down consumer KILL ;;
        *) die "consumer start|stop|kill" ;;
    esac
}

controller_up() {
    local n=$1; shift
    up "$n" env -i HOME="$lab/home" USER="$USER" LOGNAME="$USER" JAVA_HOME="$java_home" PATH="$java_home/bin:/usr/bin:/bin" \
        LANG=C.UTF-8 GIT_CONFIG_NOSYSTEM=1 RERUN_POLL_SECONDS="${RERUN_POLL_SECONDS:-5}" RERUN_RUNNER_PAUSE="${RERUN_RUNNER_PAUSE:-1}" "$@"
}

stop_all() {
    local f
    for f in "$lab"/run/*.pid; do [ -f "$f" ] && down "$(basename "$f" .pid)"; done
    return 0
}

cmd=$1
[ $# -eq 0 ] || shift
case "$cmd" in
    make) make_lab ;;
    start)
        controller_up hub java -Xmx256m -cp "$lab/classes/lab:$lab/ctp/common/sched/lib/cubridqa-scheduler.jar" Lab hub "$QDR_BROKER_URL" "$store_port" "$lab/repo"
        for i in $(seq 1 100); do grep -q '^hub: ' "$lab/log/hub.log" 2>/dev/null && exit 0; alive hub || break; sleep 0.2; done
        tail -n 20 "$lab/log/hub.log"; die "no message queue" ;;
    stop) stop_all ;;
    status) for f in "$lab"/run/*.pid; do [ -f "$f" ] && { n=$(basename "$f" .pid); echo "$n: $(alive "$n" && echo "runs, pid $(cat "$f")" || echo dead)"; }; done ;;
    tc) git -C "$1" push -q "$lab/git/cubrid-testcases-private-ex.git" +develop:develop '+refs/pull/*:refs/pull/*' ;;
    build) new_build "$@" ;;
    conf) setconf "$@" ;;
    send) case "$1" in shell) d= ;; shell_debug) d=-debug ;; *) die "send shell|shell_debug BUILD" ;; esac
        lab_java send "$1" "$2" "$store/$2/drop/CUBRID-$2-Linux.x86_64$d.sh" "$lab/repo/store_01/$2/drop" ;;
    consumer) consumer "$1" ;;
    producer) controller bash "$lab/ctp/common/script/start_rerun_producer.sh" --once ;;
    builder) builder "$1" ;;
    *) sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
