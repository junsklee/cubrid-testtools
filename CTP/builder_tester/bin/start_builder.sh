#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"
PROJECT_ROOT="$( cd "$SCRIPT_DIR/.." && pwd )"
LOG_FILE="$SCRIPT_DIR/builder_output.log"
PID_FILE="$SCRIPT_DIR/builder.pid"

# Check for Java
if ! command -v java >/dev/null 2>&1; then
  echo "Error: Java runtime not found. Please install JRE/JDK." >&2
  exit 1
fi

# Set classpath
CLASSPATH="$PROJECT_ROOT/lib/json.jar:$PROJECT_ROOT/lib/jsch-0.1.55.jar:$PROJECT_ROOT/lib/builder-tester.jar:$PROJECT_ROOT/build"
# ActiveMQ client for consumer execution (consumer_activemq_url), from the CTP this directory is in
CTP_ROOT="$( cd "$PROJECT_ROOT/.." && pwd )"
for jar in common/sched/lib/activemq-client-5.8.0.jar common/sched/lib/geronimo-jms_1.1_spec-1.1.1.jar \
           common/sched/lib/geronimo-j2ee-management_1.1_spec-1.0.1.jar common/sched/lib/hawtbuf-1.9.jar \
           common/lib/slf4j-api-1.7.19.jar; do
  if [ -f "$CTP_ROOT/$jar" ]; then
    CLASSPATH="$CLASSPATH:$CTP_ROOT/$jar"
  fi
done

# Configuration file
CONFIG_FILE="$PROJECT_ROOT/conf/builder.conf"
if [ "${1:-}" != "" ]; then
  CONFIG_FILE="$1"
fi
if [ ! -f "$CONFIG_FILE" ]; then
  echo "Error: Configuration file not found: $CONFIG_FILE" >&2
  exit 1
fi

# If already running, refuse to start
if [ -f "$PID_FILE" ]; then
  oldpid=$(cat "$PID_FILE" || true)
  # A stale PID file whose pid was reused by another process must not block the start
  if [ -n "${oldpid:-}" ] && kill -0 "$oldpid" 2>/dev/null \
     && grep -qa "com.navercorp.cubridqa.builder.Builder" "/proc/$oldpid/cmdline" 2>/dev/null; then
    echo "Builder already running with pid $oldpid (PID file: $PID_FILE)" >&2
    exit 0
  fi
fi

# The Builder compiles commits with this token. A login shell has it from the profile; ssh HOST 'command', cron and
# sudo -u do not, and then the Builder looks healthy until the first request for a commit fails.
if [ -z "${GITHUB_TOKEN:-}" ]; then
  echo "Warning: GITHUB_TOKEN is not set: every request for a commit that the Builder has to compile will end with \"Build failed\"." >&2
  echo "         Start the Builder from a login shell of its account (bash -lc '...' over ssh)." >&2
fi

# Java's own choice on a machine with 32 GB is a young generation of up to 2.6 GB. Most of it lies still between two
# collections, so the system puts it into the swap file while the tests need the memory, and the next collection, in which
# the whole program stands still, waits for the disk to get it back.
# PerfDisableSharedMem: Java's own statistics are otherwise a file in /tmp that it changes 20 times a second, and while the
# system writes that file to a slow disk the next change waits, and with it often the whole program. jps and jstat do not see
# the program without that file; the collections stand in the answer of /health ("jvm").
JAVA_OPTS=${BUILDER_JAVA_OPTS--Xmn256m -XX:ParallelGCThreads=4 -XX:+PerfDisableSharedMem}

# tester_root_setup.sh makes a memory group that Linux keeps out of the swap file. This script goes into it, and Java with it.
# Without it Java waited for minutes behind a very slow disk, in the middle of a collection, for one page after the other.
GROUP=${QDR_MEMCG:-/sys/fs/cgroup/memory}/qahome_regression/cgroup.procs
if [ -w "$GROUP" ]; then echo $$ > "$GROUP" || echo "Warning: cannot go into $(dirname "$GROUP"): Java's memory may go into the swap file" >&2; fi

# Start in background
# UTF-8 regardless of the login locale: under LC_ALL=en_US the JVM default is ISO-8859-1,
# which mangles non-Latin-1 text (Korean in custom scripts, test output) in files and HTTP bodies.
nohup java $JAVA_OPTS -cp "$CLASSPATH" \
  -Dfile.encoding=UTF-8 \
  -Djava.util.logging.SimpleFormatter.format='%1$tY-%1$tm-%1$td %1$tH:%1$tM:%1$tS %4$s %2$s %5$s%6$s%n' \
  com.navercorp.cubridqa.builder.Builder "$CONFIG_FILE" \
  >> "$LOG_FILE" 2>&1 &
PID=$!

echo "$PID" > "$PID_FILE"
echo "Builder started (pid $PID). Logs: $LOG_FILE, PID file: $PID_FILE"
