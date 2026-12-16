#!/bin/bash
gcc -O2 -o /tmp/scan /eng/scan.c && gcc -O2 -o /tmp/nothp /eng/nothp.c || exit 1
cat > /tmp/one.sh <<'X'
cd /tmp/db
TIMEFORMAT="%R"; 
echo -n "createdb wall "; { time cubrid createdb testdb en_US >/dev/null 2>&1; } 2>&1
echo -n "server start wall "; { time cubrid server start testdb >/dev/null 2>&1; } 2>&1
csql -u dba testdb -c "create table t(a int); insert into t select rownum from db_class a, db_class b limit 5000; select count(*) from t" >/dev/null 2>&1
for n in cub_server cub_master cub_pl java; do for p in $(pgrep -x $n); do echo "$n $(awk '/^RssAnon|^AnonHugePages/{printf "%s %d MiB ", $1, $2/1024}' /proc/$p/status /proc/$p/smaps_rollup 2>/dev/null)"; done; done
/tmp/scan $(pgrep -x cub_server | head -1)
cubrid service stop >/dev/null 2>&1; cubrid deletedb testdb >/dev/null 2>&1
X
mkdir -p /tmp/db
for i in 1 2; do echo "== THP as on the host ($(cat /sys/kernel/mm/transparent_hugepage/enabled))"; bash /tmp/one.sh; echo "== THP off for the process tree"; /tmp/nothp bash /tmp/one.sh; done
