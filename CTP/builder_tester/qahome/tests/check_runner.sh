#!/bin/bash
# The runner end to end on this machine: run_shell_docker.sh with the runner's jar (build_runner.sh), a real Builder
# (port ${QDR_BUILDER_PORT:-18089}) against fake testers, the local CUBRID 9.3 database and the local QAHome's import.
#
#   check_runner.sh     a normal run; runs whose runner is killed (SIGKILL): started again by the script, by the
#                       consumer's continue mode, and by hand (--resume); the first message once more.
#                       Rows, retry log, shell_main, verify_main/verify_item, failure page, mails.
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
work=$(mktemp -d "${QDR_WORK:-/tmp}/check_runner.XXXXXX")
[ -n "$QDR_KEEP" ] || trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/home/cubrid-testtools/CTP/builder_tester/log" "$work/work" "$work/cubrid_src" "$work/ctp/common/lib"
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
S=$bt/../common/sched/lib
cp="$bt/lib/json.jar:$bt/lib/jsch-0.1.55.jar:$S/activemq-client-5.8.0.jar:$S/geronimo-jms_1.1_spec-1.1.1.jar"
find "$bt/src" -name '*.java' ! -path '*/builder/test/*' > sources.txt
javac -nowarn -encoding UTF-8 -cp "$cp" -d classes @sources.txt 2> javac.log || { cat javac.log; exit 1; }
(cd "$bt/src" && find . -type f ! -name '*.java' | cpio -pdm --quiet "$work/classes")
printf '#!/bin/bash\ncd %s && exec java -Duser.home=%s/home -cp "%s:%s/classes" com.navercorp.cubridqa.builder.Builder %s/builder.conf >> %s/builder.out 2>&1\n' \
    "$work" "$work" "$cp" "$work" "$work" "$work" > start_builder.sh
mkdir e2e && javac -nowarn -encoding UTF-8 -cp "$bt/lib/json.jar" -d e2e "$here/tester/RunnerE2E.java" "$here/tester/FakeTester.java"
bash "$here/../build_runner.sh" "$work/qahome_runner.jar"
# CTP_HOME of the runner: common/lib/cubrid_jdbc.jar, and a run_mail_send that keeps the mail here
mkdir -p "$work/ctp/common/script"
printf '#!/bin/bash\necho "$@" >> %s/mail.txt\n' "$work" > "$work/ctp/common/script/run_mail_send"
chmod +x "$work/ctp/common/script/run_mail_send"
ln -s "$QDR_CTP/common/lib/cubrid_jdbc.jar" "$work/ctp/common/lib/cubrid_jdbc.jar"
bash start_builder.sh & builder=$!
# set -e must not stop the cleanup half way
cleanup() { set +e; kill "$builder" 2>/dev/null; wait "$builder" 2>/dev/null; [ -n "$QDR_KEEP" ] || rm -rf "$work"; }
trap cleanup EXIT
for i in $(seq 1 100); do curl -sf "http://127.0.0.1:$port/health" > /dev/null && break; sleep 0.3; done
java -cp "$bt/lib/json.jar:$QDR_CTP/common/lib/cubrid_jdbc.jar:e2e" RunnerE2E "$port" "$bt/../common/ext/run_shell_docker.sh" "$work/ctp" "$work" \
    "$QDR_DB_URL" "http://127.0.0.1:$QDR_QAHOME_PORT/qaresult" "$work/qahome_runner.jar" "$commit" \
    || { echo "--- end of the Builder's output:"; tail -n 40 builder.out; for f in logs/*.log; do echo "--- $f"; tail -n 30 "$f"; done; exit 1; }
