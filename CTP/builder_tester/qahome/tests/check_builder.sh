#!/bin/bash
# The Builder side of a regression run over HTTP: a real Builder process (port ${QDR_BUILDER_PORT:-18089}, its own
# home and work directory) against fake testers and a fake package store, with a small testcase repository made here.
#
#   check_builder.sh      /shell-plan (also while a remote is away), /testers, /build + /results, maxPerTester, rest of a faulty tester,
#                         a cancel while a tester stops in the middle of an answer, lease, restart
#
# Needs nothing else: no Docker, no CUBRID. Takes about two minutes. The work directory is under ${QDR_WORK:-/tmp}.
set -e
here=$(cd "$(dirname "$0")" && pwd)
bt=$(cd "$here/../.." && pwd)
port=${QDR_BUILDER_PORT:-18089}
work=$(mktemp -d "${QDR_WORK:-/tmp}/check_builder.XXXXXX")
[ -n "$QDR_KEEP" ] || trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/home/cubrid-testtools/CTP/builder_tester/log" "$work/work" "$work/cubrid_src"
# The testcases: 12 to run, one skipped by its macro, one by the exclusion list, one in _25_unstable
src=$work/tc-src
mkdir -p "$src/shell/config" && cd "$src" && git init -q && git config user.email check@local && git config user.name check
for i in $(seq 1 12); do mkdir -p "shell/_qdr/c$i/cases"; printf '. $init_path/init.sh\ninit test\nwrite_ok\n' > "shell/_qdr/c$i/cases/c$i.sh"; done
mkdir -p shell/_qdr/mac/cases shell/_qdr/listed/cases shell/_25_unstable/u1/cases
printf 'LINUX_NOT_SUPPORTED\n' > shell/_qdr/mac/cases/mac.sh
printf 'write_ok\n' > shell/_qdr/listed/cases/listed.sh
printf 'write_ok\n' > shell/_25_unstable/u1/cases/u1.sh
printf 'shell/_qdr/listed\n' > shell/config/daily_regression_test_excluded_list_linux.conf
git add -A && git commit -qm cases && git branch -qm develop
git clone -q --bare "$src" "$work/tc.git" && git clone -q -o upstream "$work/tc.git" "$work/tc"
commit=$(git -C "$work/tc" rev-parse HEAD)
# The CTP of the runs: only its branch's head is asked for here
git clone -q --bare "$src" "$work/ctp.git"
cd "$work"
cat > builder.conf <<CONF
listen_port=$port
tester_port=18990
cubrid_src_dir=$work/cubrid_src
shell_tc_dir=$work/tc
shell_tc_branch=develop
sql_tc_dir=$work/tc
work_dir=$work/work
ctp_sql_repo=file://$work/ctp.git
smart_scheduling_enabled=true
scheduling_node_poll_interval_seconds=1
use_docker=false
max_concurrent_requests=4
CONF
[ -z "$QDR_BUILDER_MORE" ] || tr ";" "\n" <<< "$QDR_BUILDER_MORE" >> builder.conf    # e.g. regression_scheduling=fleet;regression_profile_file=/tmp/p.gz
S=$bt/../common/sched/lib
cp="$bt/lib/json.jar:$bt/lib/jsch-0.1.55.jar:$S/activemq-client-5.8.0.jar:$S/geronimo-jms_1.1_spec-1.1.1.jar"
find "$bt/src" -name '*.java' ! -path '*/builder/test/*' > sources.txt
echo "$here/tester/BuilderCheck.java" >> sources.txt
javac -nowarn -encoding UTF-8 -cp "$cp" -d classes @sources.txt 2> javac.log || { cat javac.log; exit 1; }
(cd "$bt/src" && find . -type f ! -name '*.java' | cpio -pdm --quiet "$work/classes")
printf '#!/bin/bash\ncd %s && exec java -Duser.home=%s/home -cp "%s:%s/classes" com.navercorp.cubridqa.builder.Builder %s/builder.conf >> %s/builder.out 2>&1\n' \
    "$work" "$work" "$cp" "$work" "$work" "$work" > start_builder.sh
java -cp "$cp:classes" BuilderCheck "$work/start_builder.sh" "$port" "$commit" "$work" || { echo "--- end of the Builder's output:"; tail -n 60 builder.out; exit 1; }
