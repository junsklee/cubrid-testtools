#!/bin/sh
# Benchmark B1: what a typical ad-hoc shell request runs (modelled on the dashboard requests of
# 2026-12: create a database, start it, a little SQL, several logins, stop, delete).
. $init_path/init.sh
init test
db=dbbench
cubrid service stop
cubrid deletedb $db
cubrid_createdb $db
cubrid server start $db
csql -u dba $db -c "create table t(a int primary key, b varchar(100)); insert into t select rownum, 'x'||rownum from db_class a, db_class b limit 2000; select count(*) from t;" > result.txt 2>&1
if grep -q 2000 result.txt; then write_ok; else write_nok "count"; fi
for i in 1 2 3 4 5 6; do
  if csql -u dba $db -c "select 1;" > login_$i.log 2>&1; then write_ok; else write_nok "login $i"; fi
done
cubrid service stop
cubrid deletedb $db
rm -rf *.txt *.err *.log
finish
