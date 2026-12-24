#!/bin/bash
# apply.sh [--conf CONF] CTP_DIR : puts QAHome's shell regression in Docker into the CTP tree of a controller (a checkout of
# cubrid-testtools develop, or a branch of it): the two scripts, the runner's jar and, when it is not there yet, the
# configuration; and it teaches CTP's consumer the new exec in two places:
#
#   common/script/start_consumer.sh   isRerunQueue: a queue of run_shell_docker takes QAHome's re-run requests
#   common/ext/run_rerun.sh           re-runs of such a queue go to rerun_shell_docker.sh
#
# Run again it changes nothing more. It stops when one of these places does not look as expected: nothing is changed then.
# Nothing of CTP's own behaviour changes for the other queues. --conf CONF: copied to conf/shell_docker.conf. Without it a
# conf/shell_docker.conf that is there stays as it is, and the values in it that differ from this version's template are named.
set -e
[ "$1" != "--conf" ] || [ $# -lt 3 ] || { own_conf=$(readlink -m "$2"); shift 2; }
here=$(cd "$(dirname "$0")" && pwd)
src=$(cd "$here/../../.." && pwd)            # this tree's CTP
[ $# -eq 1 ] && [ -d "$1" ] || { sed -n '2,/^set -e/s/^# \{0,1\}//p' "$0"; exit 2; }
ctp=$(cd "$1" && pwd)
consumer=$ctp/common/script/start_consumer.sh
rerun=$ctp/common/ext/run_rerun.sh

function stop() { echo "apply.sh: $*: nothing changed" >&2; exit 1; }

[ -z "$own_conf" ] || [ -f "$own_conf" ] || stop "no file $own_conf"

old_list='run_sql|run_sql_by_cci|run_shell|run_jdbc|'
new_list='run_sql|run_sql_by_cci|run_shell|run_shell_docker|run_jdbc|'
old_family='family=$(rerun_family_of "$BUILD_SCENARIOS")'
new_family='[ "$family" != shell ] || [ "${regular_exec%.sh}" != run_shell_docker ] || family=shell_docker'
for f in "$consumer" "$rerun" "$ctp/common/ext/rerun/rerun_common.sh" "$ctp/common/sched/init.sh"; do
    [ -f "$f" ] || stop "$f is not there: this CTP has no re-runs (needs develop of 2026-12 or later)"
done
grep -q 'TC_PIN_BRANCH' "$ctp/common/sched/init.sh" || stop "$ctp/common/sched/init.sh does not decide the testcase commits (TC_PIN_*)"
if ! grep -qF "$new_list" "$consumer"; then
    [ "$(grep -cF "$old_list" "$consumer")" = 1 ] || stop "isRerunQueue of $consumer is not as expected"
fi
if ! grep -qxF "$new_family" "$rerun"; then
    [ "$(grep -cxF "$old_family" "$rerun")" = 1 ] || stop "$rerun does not choose the family as expected"
fi
jar=$(mktemp "${TMPDIR:-/tmp}/qahome_runner.XXXXXX")
trap 'rm -f "$jar"' EXIT
bash "$here/../build_runner.sh" "$jar" || stop "the runner does not compile"

# edit FILE SED_PROGRAM: in place, the mode kept
function edit() { cp -p "$1" "$1.qdr" && sed "$2" "$1" > "$1.qdr" && mv "$1.qdr" "$1"; }
grep -qF "$new_list" "$consumer" || edit "$consumer" "s/$old_list/$new_list/"
grep -qxF "$new_family" "$rerun" || {
    line=$(grep -nxF "$old_family" "$rerun" | cut -d: -f1)
    cp -p "$rerun" "$rerun.qdr"
    { head -n "$line" "$rerun"; echo "$new_family"; tail -n +$((line + 1)) "$rerun"; } > "$rerun.qdr" && mv "$rerun.qdr" "$rerun"
}
mkdir -p "$ctp/common/lib" "$ctp/conf"
install -m 755 "$src/common/ext/run_shell_docker.sh" "$ctp/common/ext/run_shell_docker.sh"
install -m 755 "$src/common/ext/rerun/rerun_shell_docker.sh" "$ctp/common/ext/rerun/rerun_shell_docker.sh"
install -m 644 "$jar" "$ctp/common/lib/qahome_runner.jar"
if [ -n "$own_conf" ]; then
    install -m 600 "$own_conf" "$ctp/conf/shell_docker.conf"
elif [ ! -f "$ctp/conf/shell_docker.conf" ]; then
    install -m 600 "$here/../conf/shell_docker.conf" "$ctp/conf/shell_docker.conf"
    echo "conf/shell_docker.conf is the template: fill it in (QAHome's database, import URL, owner, testers)"
else
    # The template leaves the lines of the site empty (the password is one of them): those are not shown
    other=$(awk '
        /^[ \t]*[#!]/ || !/=/ { next }
        { k = $0; sub(/[ \t]*=.*/, "", k); sub(/^[ \t]+/, "", k); v = $0; sub(/^[^=]*=[ \t]*/, "", v); sub(/[ \t\r]+$/, "", v) }
        FNR == NR { if (!(k in template)) order[++n] = k; template[k] = v; next }
        { own[k] = v }
        END { for (i = 1; i <= n; i++) { k = order[i]
            if (template[k] != "" && own[k] != template[k] && k !~ /^(builder_url|testers)$/)
                print "  " k ": " (own[k] == "" ? "not set" : own[k]) ", the template has " template[k] } }
        ' "$here/../conf/shell_docker.conf" "$ctp/conf/shell_docker.conf")
    if [ -n "$other" ]; then
        echo "conf/shell_docker.conf stays as it is. Where it differs from this version's template:"
        echo "$other"
    else
        echo "conf/shell_docker.conf stays as it is, with the values of this version's template"
    fi
fi
bash -n "$consumer" && bash -n "$rerun" && bash -n "$ctp/common/ext/run_shell_docker.sh" && bash -n "$ctp/common/ext/rerun/rerun_shell_docker.sh"
echo "applied to $ctp"
