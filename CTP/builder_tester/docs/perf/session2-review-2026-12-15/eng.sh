#!/bin/bash
# Fixed engine steps of a shell case, timed (wall / user+sys CPU of the command's own process tree).
t() { TIMEFORMAT="%R %U %S"; { time "$@" > /tmp/cmd.out 2>&1; } 2> /tmp/t.out; local rc=$?
      printf "%-44s wall %6.2f s  own cpu %5.2f  rc=%d\n" "$(echo "$*" | cut -c1-44)" $(awk 'END{print $1, $2+$3}' /tmp/t.out) $rc; }
srv() { local p=$(pgrep -x cub_server | head -1); [ -n "$p" ] && { awk '/^VmRSS|^RssAnon/{printf "%s %d MiB  ", $1, $2/1024}' /proc/$p/status; echo; /tmp/scan $p; }; }
gcc -O2 -o /tmp/scan /eng/scan.c || exit 1
mkdir -p /tmp/db && cd /tmp/db
echo "== defaults ($(grep -E '^(data_buffer_size|db_volume_size|log_volume_size)' $CUBRID/conf/cubrid.conf | tr '\n' ' '))"
t cubrid createdb testdb en_US
du -sh --apparent-size /tmp/db | tr '\n' ' '; du -sh /tmp/db
t cubrid server start testdb
srv
t csql -u dba testdb -c "create table t(a int); insert into t values(1); select count(*) from t"
t cubrid broker start
t cubrid broker stop
t cubrid server stop testdb
t cubrid service stop
t cubrid deletedb testdb
echo "== small volumes and buffer (db_volume_size=20M log_volume_size=20M data_buffer_size=32M)"
cp $CUBRID/conf/cubrid.conf /tmp/cubrid.conf.orig
printf '\ndb_volume_size=20M\nlog_volume_size=20M\ndata_buffer_size=32M\n' >> $CUBRID/conf/cubrid.conf
t cubrid createdb testdb en_US
du -sh /tmp/db
t cubrid server start testdb
srv
t csql -u dba testdb -c "create table t(a int); insert into t values(1); select count(*) from t"
t cubrid server stop testdb
t cubrid service stop
t cubrid deletedb testdb
cp /tmp/cubrid.conf.orig $CUBRID/conf/cubrid.conf
echo "== start/stop again with defaults, 3 times (server start, stop)"
cubrid createdb testdb en_US > /dev/null 2>&1
for i in 1 2 3; do t cubrid server start testdb; t cubrid server stop testdb; done
t cubrid service start
t cubrid service stop
