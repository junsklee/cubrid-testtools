#!/bin/bash
# build_runner.sh [OUT_JAR] : builds the runner of QAHome's shell regression in Docker (package builder.qahome,
# docs/QAHOME_REGRESSION.md) as one jar with org.json in it, for a controller whose CTP has no builder_tester.
# Default OUT_JAR: ./qahome_runner.jar. Java 8. The JDBC driver is not in it: the runner loads
# $CTP_HOME/common/lib/cubrid_jdbc.jar, as CTP does.
set -e
here=$(cd "$(dirname "$0")" && pwd)
bt=$(cd "$here/.." && pwd)
out=$(readlink -f "${1:-qahome_runner.jar}")
work=$(mktemp -d "${TMPDIR:-/tmp}/build_runner.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes"
javac -nowarn -encoding UTF-8 -source 8 -target 8 -cp "$bt/lib/json.jar" -d "$work/classes" \
    "$bt"/src/com/navercorp/cubridqa/builder/qahome/*.java 2> "$work/javac.log" || { cat "$work/javac.log"; exit 1; }
(cd "$work/classes" && unzip -qo "$bt/lib/json.jar" 'org/*')
commit=$(git -C "$bt" rev-parse --short=10 HEAD 2>/dev/null || echo unknown)
dirty=$(git -C "$bt" status --porcelain -- src/com/navercorp/cubridqa/builder/qahome 2>/dev/null | head -1)
printf 'Main-Class: com.navercorp.cubridqa.builder.qahome.QahomeRunner\nImplementation-Version: %s%s\n' "$commit" "${dirty:+-dirty}" > "$work/manifest"
jar cfm "$out" "$work/manifest" -C "$work/classes" .
echo "built $out ($commit${dirty:+-dirty})"
