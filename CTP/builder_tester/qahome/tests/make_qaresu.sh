#!/bin/bash
# Creates a small local copy of QAHome's database for tests: the full schema, two rows, no users, no passwords.
#
#   make_qaresu.sh <database name>
#
# Needs (environment or local.env, see local.env.example):
#   QDR_CUBRID_ENV    file that sets up a CUBRID 9.3 environment of its own (never the production one)
#   QDR_QAHOME_SRC    QAHome source tree (qaresult_enhance), for its DDL files and stored procedures
#   QDR_SCHEMA        schema file of QAHome's database (cubrid unloaddb -s)
#   QDR_INDEXES       index file of the same unload
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
db=${1:?database name}
for v in QDR_CUBRID_ENV QDR_QAHOME_SRC QDR_SCHEMA QDR_INDEXES; do
    [ -e "${!v}" ] || { echo "$v is not set or does not exist: ${!v}" >&2; exit 2; }
done
. "$QDR_CUBRID_ENV"
case "$CUBRID" in "" ) echo "no CUBRID in $QDR_CUBRID_ENV" >&2; exit 2;; esac
if awk -v d="$db" '$1 == d { found = 1 } END { exit !found }' "$CUBRID_DATABASES/databases.txt" 2>/dev/null; then
    echo "database $db exists already" >&2; exit 2
fi

dir=$CUBRID_DATABASES/$db
mkdir -p "$dir/ddl"
echo "creating $db in $dir"
cubrid createdb --db-volume-size=64M --log-volume-size=64M -F "$dir" -L "$dir" "$db" en_US.iso88591 > "$dir/createdb.log" 2>&1

# The schema without users, passwords and grants.
tr -d '\r' < "$QDR_SCHEMA" | grep -v -i "add_user\|set_password\|MANUAL_USER" > "$dir/ddl/01_schema.sql"
{
    tr -d '\r' < "$QDR_INDEXES" | grep -v -i "^COMMIT"
    # Tables and columns that came later. A file is left out when the schema already has its tables.
    for f in shell_last_pass_ddl memo_columns_ddl verify_ai_analysis_ddl verify_rerun_ddl crash_report_ddl \
             tracking_commit_schema verify_ai_fix_ddl; do
        [ -f "$QDR_QAHOME_SRC/doc/$f.sql" ] || continue
        echo
        echo "-- $f"
        tr -d '\r' < "$QDR_QAHOME_SRC/doc/$f.sql"
        echo ";"
    done
} > "$dir/ddl/02_later.sql"
# Statement by statement (no -e): what exists already gives an error and is left as it is.
csql -S -u dba -l -i "$dir/ddl/01_schema.sql" "$db" > "$dir/ddl/01_schema.log" 2>&1 || true
csql -S -u dba -l -e -i "$dir/ddl/02_later.sql" "$db" > "$dir/ddl/02_later.log" 2>&1 || true

# The only rows: who looks after a category. QAHome's import of a run fails without them
csql -S -u dba -c "insert into verify_assignee_default(id, env_os, env_bit, sce_mcat, sce_cat, assignee, charger)
    values (1, 'linux', '64bits', 'basic', 'shell', 'lab', 'lab'), (2, 'linux', '64bits', 'basic', 'shell_debug', 'lab', 'lab')" "$db" > "$dir/ddl/03_rows.log" 2>&1

mkdir -p "$dir/ddl/sp"
"${JAVA_HOME:-/usr/lib/jvm/java-1.8.0}/bin/javac" -d "$dir/ddl/sp" "$QDR_QAHOME_SRC/src/java/QAHomepage_SP.java"
mkdir -p "$dir/java"
cp "$dir/ddl/sp/"*.class "$dir/java/"
# QAHome's procedures need a server that starts its Java machine
grep -qxF "[@$db]" "$CUBRID/conf/cubrid.conf" || printf '[@%s]\njava_stored_procedure=yes\n' "$db" >> "$CUBRID/conf/cubrid.conf"

n=$(csql -S -u dba -l -c "select count(*) from db_class where is_system_class = 'NO'" "$db" | awk '/count/ { print $NF }')
echo "created $db: $n tables and views"
