#!/bin/bash
# Checks the QAHome writer against CTP on a local database (make_qaresu.sh made it).
#
#   check_writer.sh ctp       the same results through CTP's FeedbackDB and through the writer: equal in every column?
#   check_writer.sh faults    lost connections and lost answers at every statement, locks: no row lost, none twice?
#   check_writer.sh replay    real finished runs (QDR_SAMPLES/run_*.jsonl) through the writer: equal to CTP's rows?
#   check_writer.sh import    a local QAHome imports the replayed runs: same failures, same new/old marks as production?
#   check_writer.sh pages     its pages for these runs: Function tab, failure list, case pages, crash links as in the rows?
#   check_writer.sh all
#
# Needs (environment or local.env): QDR_CTP (a CTP develop tree), QDR_DB_URL; for replay and import QDR_SAMPLES;
# for import and pages a running local_qahome.sh (QDR_QAHOME_PORT) and the rows of an earlier "replay" (and "import").
# Every mode but pages replaces the rows the others left.
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
: "${QDR_CTP:?}" "${QDR_DB_URL:?}"
bt=$(cd "$here/../.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/ctp/result"
for d in "$QDR_CTP"/*; do [ "$(basename "$d")" = result ] || ln -s "$d" "$work/ctp/"; done
cp="$bt/lib/json.jar:$(ls "$QDR_CTP"/common/lib/*.jar "$QDR_CTP"/shell/lib/*.jar | tr '\n' ':')"
javac -nowarn -encoding UTF-8 -cp "$cp" -d "$work/classes" "$bt"/src/com/navercorp/cubridqa/builder/qahome/*.java "$here"/java/*.java \
    2> "$work/javac.log" || { cat "$work/javac.log"; exit 1; }
hostport=${QDR_DB_URL#jdbc:cubrid:}; IFS=: read -r host dbport name _ <<< "$hostport"
printf 'feedback_type=database\nfeedback_db_host=%s\nfeedback_db_port=%s\nfeedback_db_name=%s\nfeedback_db_user=dba\nfeedback_db_pwd=\ntest_category=shell\n' \
    "$host" "$dbport" "$name" > "$work/shell.conf"
run() {
    CTP_HOME=$work/ctp MSG_ID=261223-010203-004-000001 java -ea -Xmx1g -Dfile.encoding=UTF-8 -cp "$work/classes:$cp" -Ddb.url="$QDR_DB_URL" \
        -Dctp.home="$work/ctp" -Dctp.conf="$work/shell.conf" -Dsamples="$QDR_SAMPLES" -Dqahome.url="http://127.0.0.1:$QDR_QAHOME_PORT/qaresult" "$@"
}
rc=0
case "$1" in
    ctp|all) run WriterVsCtp || rc=1;;
esac
case "$1" in
    faults|all) run WriterFaults || rc=1;;
esac
case "$1" in
    replay|all) run ReplayRuns || rc=1;;
esac
case "$1" in
    import|all) run ImportCheck || rc=1;;
esac
case "$1" in
    pages|all) run PageCheck || rc=1;;
esac
case "$1" in ctp|faults|replay|import|pages|all) ;; *) sed -n '2,10p' "$0"; exit 2;; esac
exit $rc
