#!/bin/bash
# A second ("shadow") builder+tester on the production host, beside the live one, so that old and
# new code can be timed on the same machine (docs/perf/PLAN.md, phase 0).
#
# The services resolve their data from the Java user.home (~/cubrid-testtools/..., ~/tmp/...), so
# the shadow runs with -Duser.home=$SHADOW_HOME: its logs, work dirs and testcase clones live there
# and nothing of the live instance is written. Child processes (git, docker) keep the real HOME.
#
#   bench/shadow.sh deploy   copy this checkout's build to the host and (re)create the shadow home
#   bench/shadow.sh start | stop | status
#
# BT_SSH: the ssh command for the host, e.g. "ssh -F ~/.ssh/config func45"
set -euo pipefail
SSH=${BT_SSH:?set BT_SSH to the ssh command for the production host}
SHADOW_HOME=${SHADOW_HOME:-/home/jun2/bt_shadow}
BUILDER_PORT=${SHADOW_BUILDER_PORT:-28089}
TESTER_PORT=${SHADOW_TESTER_PORT:-28090}
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP=$SHADOW_HOME/cubrid-testtools/CTP/builder_tester

case "${1:-}" in
deploy)
  (cd "$HERE" && bash bin/compile.sh >/dev/null)
  $SSH "mkdir -p $APP $SHADOW_HOME/tmp"
  (cd "$HERE" && tar czf - bin build lib conf bench) | $SSH "cd $APP && rm -rf build lib && tar xzf -"
  $SSH "SHADOW_HOME=$SHADOW_HOME BUILDER_PORT=$BUILDER_PORT TESTER_PORT=$TESTER_PORT SHADOW_TC_CHECKOUT_MODE=${SHADOW_TC_CHECKOUT_MODE:-} SHADOW_ATTEMPT_PARALLELISM=${SHADOW_ATTEMPT_PARALLELISM:-} SHADOW_MAX_CONCURRENT_REQUESTS=${SHADOW_MAX_CONCURRENT_REQUESTS:-} bash -s" <<'REMOTE'
set -euo pipefail
APP=$SHADOW_HOME/cubrid-testtools/CTP/builder_tester
LIVE=$HOME/cubrid-testtools/CTP
# CTP as the live instance has it (jars on the classpath, the fallback CTP for shell cases)
for d in common shell bin conf isolation sql; do
  [ -e "$SHADOW_HOME/cubrid-testtools/CTP/$d" ] || ln -s "$LIVE/$d" "$SHADOW_HOME/cubrid-testtools/CTP/$d"
done
# testcase base repos: local clones (objects hard-linked, no network, no shared FETCH_HEAD)
for r in cubrid-testcases-private-ex cubrid-testcases; do
  if [ ! -d "$SHADOW_HOME/$r/.git" ]; then
    git clone -q --no-checkout "$HOME/$r" "$SHADOW_HOME/$r"
    b=$(git -C "$HOME/$r" rev-parse --abbrev-ref HEAD)
    git -C "$SHADOW_HOME/$r" checkout -q -B "$b" "origin/$b" -- 2>/dev/null || git -C "$SHADOW_HOME/$r" reset -q
  else
    git -C "$SHADOW_HOME/$r" fetch -q origin || true
  fi
done
# the live conf, with the shadow's ports and without the consumer queue
cp "$LIVE/builder_tester/conf/tester.conf" "$APP/conf/tester.conf"
cp "$LIVE/builder_tester/conf/builder.conf" "$APP/conf/builder.conf"
setkey() { # file key value
  if grep -q "^$2=" "$1"; then sed -i "s|^$2=.*|$2=$3|" "$1"; else echo "$2=$3" >> "$1"; fi
}
setkey "$APP/conf/tester.conf" tester_port "$TESTER_PORT"
setkey "$APP/conf/tester.conf" build_cache_size 40
setkey "$APP/conf/tester.conf" shell_tc_preferred_remote origin
# the performance switches are opt-in (default off): the shadow is where they are on
setkey "$APP/conf/tester.conf" tc_checkout_mode "${SHADOW_TC_CHECKOUT_MODE:-shared}"
setkey "$APP/conf/tester.conf" attempt_parallelism "${SHADOW_ATTEMPT_PARALLELISM:-4}"
setkey "$APP/conf/builder.conf" max_concurrent_requests "${SHADOW_MAX_CONCURRENT_REQUESTS:-4}"
setkey "$APP/conf/builder.conf" listen_port "$BUILDER_PORT"
setkey "$APP/conf/builder.conf" tester_port "$TESTER_PORT"
setkey "$APP/conf/builder.conf" consumer_activemq_url ""
setkey "$APP/conf/builder.conf" smart_scheduling_tester_nodes "127.0.0.1:$TESTER_PORT"
setkey "$APP/conf/builder.conf" vm_tester_nodes ""
echo "deployed: $(cat $APP/build/com/navercorp/cubridqa/builder/build_stamp.properties | tr '\n' ' ')"
REMOTE
  ;;
start)
  $SSH "SHADOW_HOME=$SHADOW_HOME bash -s" <<'REMOTE'
set -euo pipefail
APP=$SHADOW_HOME/cubrid-testtools/CTP/builder_tester
cd "$APP"
CP="lib/json.jar:lib/jsch-0.1.55.jar:lib/builder-tester.jar:build"
for jar in common/sched/lib/activemq-client-5.8.0.jar common/sched/lib/geronimo-jms_1.1_spec-1.1.1.jar \
           common/sched/lib/geronimo-j2ee-management_1.1_spec-1.0.1.jar common/sched/lib/hawtbuf-1.9.jar common/lib/slf4j-api-1.7.19.jar; do
  [ -f "../$jar" ] && CP="$CP:../$jar"
done
FMT='%1$tY-%1$tm-%1$td %1$tH:%1$tM:%1$tS %4$s %2$s %5$s%6$s%n'
startone() { # name class conf
  if [ -f bin/$1.pid ] && kill -0 "$(cat bin/$1.pid)" 2>/dev/null; then echo "$1 already running"; return; fi
  GITHUB_TOKEN=${GITHUB_TOKEN:-shadow-no-token} setsid nohup java -cp "$CP" -Dfile.encoding=UTF-8 -Duser.home="$SHADOW_HOME" \
    -Dtester.project.root="$APP" -Djava.util.logging.SimpleFormatter.format="$FMT" "$2" "$3" >> bin/$1_output.log 2>&1 < /dev/null &
  echo $! > bin/$1.pid
  echo "$1 started (pid $(cat bin/$1.pid))"
}
startone tester com.navercorp.cubridqa.builder.Tester conf/tester.conf
startone builder com.navercorp.cubridqa.builder.Builder conf/builder.conf
REMOTE
  ;;
stop)
  $SSH "cd $APP/bin && for s in builder tester; do [ -f \$s.pid ] && kill \$(cat \$s.pid) 2>/dev/null && echo \"\$s stopped\"; rm -f \$s.pid; done; true"
  ;;
status)
  $SSH "curl -s -m 5 http://127.0.0.1:$BUILDER_PORT/health | cut -c1-200; echo; curl -s -m 5 http://127.0.0.1:$TESTER_PORT/health | cut -c1-200; echo"
  ;;
*)
  echo "usage: $0 deploy|start|stop|status" >&2; exit 2 ;;
esac
