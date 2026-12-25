#!/bin/bash
# The runner end to end on this machine: run_shell_docker.sh with the runner's jar (build_runner.sh), a real Builder
# (port ${QDR_BUILDER_PORT:-18089}) against fake testers, the local CUBRID 9.3 database and the local QAHome's import.
#
#   check_runner.sh     a normal run; runs whose runner is killed (SIGKILL): started again by the script, by the
#                       consumer's continue mode, and by hand (--resume); the first message once more.
#                       Rows, retry log, shell_main, verify_main/verify_item, failure page, mails.
#   check_runner.sh size
#                       one run with every case of the real testcase repository, the runner and the Builder killed on
#                       the way: nothing missing, how long the steps take, the memory (SizeE2E). Needs QDR_TC_REPO, a
#                       clone of cubrid-testcases-private-ex, and QDR_TC_COMMIT; it is only read.
#
# Needs (environment or local.env): QDR_CTP (CTP develop tree, for its cubrid_jdbc.jar), QDR_DB_URL, QDR_QAHOME_PORT,
# a running database and local_qahome.sh. About a minute. Work directory under ${QDR_WORK:-/tmp}.
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
: "${QDR_CTP:?}" "${QDR_DB_URL:?}" "${QDR_QAHOME_PORT:?}"
case "$QDR_DB_URL" in *127.0.0.1*|*localhost*) ;; *) echo "QDR_DB_URL is not local" >&2; exit 2;; esac
bt=$(cd "$here/../.." && pwd)
port=${QDR_BUILDER_PORT:-18089}
case "$1" in ""|size) ;; *) echo "usage: check_runner.sh [size]" >&2; exit 2;; esac
[ "$1" != size ] || : "${QDR_TC_REPO:?}" "${QDR_TC_COMMIT:?}"
work=$(mktemp -d "${QDR_WORK:-/tmp}/check_runner.XXXXXX")
[ -n "$QDR_KEEP" ] || trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/home/cubrid-testtools/CTP/builder_tester/log" "$work/work" "$work/cubrid_src" "$work/ctp/common/lib"
if [ "$1" = size ]; then
    main=SizeE2E commit=$(git -C "$QDR_TC_REPO" rev-parse "$QDR_TC_COMMIT^{commit}")
    # A repository with one branch, and the Builder's clone. The objects stay where they are (clone --shared copies them
    # when the source is a shallow clone)
    from=$(cd "$QDR_TC_REPO" && cd "$(git rev-parse --git-common-dir)" && pwd)
    git init -q --bare "$work/tc.git"
    git init -q "$work/tc"
    for g in "$work/tc.git" "$work/tc/.git"; do
        echo "$from/objects" > "$g/objects/info/alternates"
        [ ! -f "$from/shallow" ] || cp "$from/shallow" "$g/shallow"
        git --git-dir="$g" symbolic-ref HEAD refs/heads/develop
        git --git-dir="$g" update-ref refs/heads/develop "$commit"
    done
    git -C "$work/tc" remote add upstream "$work/tc.git"
    git -C "$work/tc" update-ref refs/remotes/upstream/develop "$commit"
    git -C "$work/tc" ls-tree -r --name-only "$commit" shell | awk -F/ 'NF > 2 && $NF == $(NF - 2) ".sh"' > "$work/all.txt"
else
main=RunnerE2E
# The testcases: 8 to run, one skipped by its macro, one by the exclusion list, one in _25_unstable
src=$work/tc-src
mkdir -p "$src/shell/config" && cd "$src" && git init -q && git config user.email check@local && git config user.name check
for c in c1 c2 c3 c4 flaky fail core fault; do mkdir -p "shell/_qdr/$c/cases"; printf 'write_ok\n' > "shell/_qdr/$c/cases/$c.sh"; done
mkdir -p shell/_qdr/mac/cases shell/_qdr/listed/cases shell/_25_unstable/u1/cases
printf 'LINUX_NOT_SUPPORTED\n' > shell/_qdr/mac/cases/mac.sh
printf 'write_ok\n' > shell/_qdr/listed/cases/listed.sh
printf 'write_ok\n' > shell/_25_unstable/u1/cases/u1.sh
printf 'shell/_qdr/listed\n' > shell/config/daily_regression_test_excluded_list_linux.conf
git add -A && git commit -qm cases && git branch -qm develop
git clone -q --bare "$src" "$work/tc.git" && git clone -q -o upstream "$work/tc.git" "$work/tc"
commit=$(git -C "$work/tc" rev-parse HEAD)
fi
cd "$work"
cat > builder.conf <<CONF
listen_port=$port
tester_port=18990
cubrid_src_dir=$work/cubrid_src
shell_tc_dir=$work/tc
shell_tc_branch=develop
sql_tc_dir=$work/tc
work_dir=$work/work
smart_scheduling_enabled=true
scheduling_node_poll_interval_seconds=1
use_docker=false
max_concurrent_requests=4
CONF
[ -z "$QDR_BUILDER_MORE" ] || tr ";" "\n" <<< "$QDR_BUILDER_MORE" >> builder.conf    # e.g. regression_scheduling=fleet;regression_profile_file=/tmp/p.gz
S=$bt/../common/sched/lib
cp="$bt/lib/json.jar:$bt/lib/jsch-0.1.55.jar:$S/activemq-client-5.8.0.jar:$S/geronimo-jms_1.1_spec-1.1.1.jar"
find "$bt/src" -name '*.java' ! -path '*/builder/test/*' > sources.txt
javac -nowarn -encoding UTF-8 -cp "$cp" -d classes @sources.txt 2> javac.log || { cat javac.log; exit 1; }
(cd "$bt/src" && find . -type f ! -name '*.java' | cpio -pdm --quiet "$work/classes")
printf '#!/bin/bash\ncd %s && exec java -Duser.home=%s/home -cp "%s:%s/classes" com.navercorp.cubridqa.builder.Builder %s/builder.conf >> %s/builder.out 2>&1\n' \
    "$work" "$work" "$cp" "$work" "$work" "$work" > start_builder.sh
mkdir e2e && javac -nowarn -encoding UTF-8 -cp "$bt/lib/json.jar" -d e2e "$here/tester/"{RunnerE2E,SizeE2E,FakeTester}.java
bash "$here/../build_runner.sh" "$work/qahome_runner.jar"
# CTP_HOME of the runner: common/lib/cubrid_jdbc.jar, and a run_mail_send that keeps the mail here
mkdir -p "$work/ctp/common/script"
printf '#!/bin/bash\necho "$@" >> %s/mail.txt\n' "$work" > "$work/ctp/common/script/run_mail_send"
chmod +x "$work/ctp/common/script/run_mail_send"
ln -s "$QDR_CTP/common/lib/cubrid_jdbc.jar" "$work/ctp/common/lib/cubrid_jdbc.jar"
bash start_builder.sh & builder=$!
# set -e must not stop the cleanup half way
cleanup() { set +e; pkill -f "builder.Builder $work/builder.conf"; wait "$builder" 2>/dev/null; [ -n "$QDR_KEEP" ] || rm -rf "$work"; }
trap cleanup EXIT
for i in $(seq 1 100); do curl -sf "http://127.0.0.1:$port/health" > /dev/null && break; sleep 0.3; done
java -cp "$bt/lib/json.jar:$QDR_CTP/common/lib/cubrid_jdbc.jar:e2e" $main "$port" "$bt/../common/ext/run_shell_docker.sh" "$work/ctp" "$work" \
    "$QDR_DB_URL" "http://127.0.0.1:$QDR_QAHOME_PORT/qaresult" "$work/qahome_runner.jar" "$commit" "$work/all.txt" \
    || { echo "--- end of the Builder's output:"; tail -n 40 builder.out; for f in logs/*.log; do echo "--- $f"; tail -n 30 "$f"; done; exit 1; }
