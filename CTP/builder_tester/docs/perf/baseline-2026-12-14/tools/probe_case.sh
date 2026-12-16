#!/bin/sh
# builder-tester performance probe (read-only measurement; nothing outside this container is changed).
# Prints PROBE|... lines: hardware as seen from a test container, fsync latency, and the time/CPU of the
# commands a typical shell case runs (createdb, server start, csql, stop, deletedb) on disk vs RAM disk.
. $init_path/init.sh
init test

now() { date +%s.%N; }
cpu_ns() {
  if [ -r /sys/fs/cgroup/cpuacct/cpuacct.usage ]; then cat /sys/fs/cgroup/cpuacct/cpuacct.usage
  elif [ -r /sys/fs/cgroup/cpu.stat ]; then awk '/^usage_usec/{printf "%d\n", $2*1000}' /sys/fs/cgroup/cpu.stat
  else echo 0; fi
}
# ph <tag> <label> <cmd...> : run cmd, print wall seconds and container CPU seconds
ph() {
  _tag="$1"; _label="$2"; shift 2
  _c0=$(cpu_ns); _s=$(now)
  "$@" > /tmp/probe_last.out 2>&1
  _rc=$?
  _e=$(now); _c1=$(cpu_ns)
  awk -v tag="$_tag" -v l="$_label" -v s="$_s" -v e="$_e" -v c0="$_c0" -v c1="$_c1" -v rc="$_rc" \
    'BEGIN{printf "PROBE|%s|%s|wall=%.3f|cpu=%.3f|rc=%d\n", tag, l, e-s, (c1-c0)/1e9, rc}'
}

CASE_HOME="$PWD"
PROBE_T0=$(now); PROBE_C0=$(cpu_ns)
echo "PROBE|start|epoch=$PROBE_T0|date=$(date '+%Y-%m-%d %H:%M:%S')"

# ---- 1. what the container sees -------------------------------------------------------------
echo "PROBE|spec|nproc=$(nproc)|model=$(awk -F: '/model name/{print $2; exit}' /proc/cpuinfo | sed 's/^ *//')"
echo "PROBE|spec|sockets=$(grep -c '^physical id' /proc/cpuinfo) hypervisor=$(grep -c hypervisor /proc/cpuinfo) mhz=$(awk -F: '/cpu MHz/{print $2; exit}' /proc/cpuinfo)"
echo "PROBE|spec|$(awk '/MemTotal|MemAvailable|SwapTotal|Dirty:|Cached:/{printf "%s%s%s ", $1, $2, $3}' /proc/meminfo)"
echo "PROBE|spec|kernel=$(uname -r)|os=$(sed -n 's/^PRETTY_NAME=//p' /etc/os-release)"
echo "PROBE|spec|loadavg=$(cat /proc/loadavg)"
for m in / /workspace /workspace/testcases "$PWD" /tmp /dev/shm /root/CUBRID; do
  echo "PROBE|mount|$m|$(findmnt -n -o SOURCE,FSTYPE,OPTIONS --target "$m" 2>/dev/null | cut -c1-200)"
  echo "PROBE|df|$m|$(df -Pk "$m" 2>/dev/null | awk 'NR==2{printf "size_gb=%.1f avail_gb=%.1f", $2/1048576, $4/1048576}')"
done
for b in /sys/block/*; do
  [ -r "$b/queue/rotational" ] || continue
  case "$b" in */loop*|*/ram*) continue;; esac
  echo "PROBE|blk|$(basename $b)|rotational=$(cat $b/queue/rotational)|sched=$(cat $b/queue/scheduler 2>/dev/null)|size_gb=$(awk '{printf "%.0f", $1*512/1e9}' $b/size)"
done
echo "PROBE|overlay|metacopy=$(cat /sys/module/overlay/parameters/metacopy 2>/dev/null)|redirect_dir=$(cat /sys/module/overlay/parameters/redirect_dir 2>/dev/null)"
echo "PROBE|cgroup|cpu.max/quota=$(cat /sys/fs/cgroup/cpu/cpu.cfs_quota_us 2>/dev/null || cat /sys/fs/cgroup/cpu.max 2>/dev/null)|mem.limit=$(cat /sys/fs/cgroup/memory/memory.limit_in_bytes 2>/dev/null || cat /sys/fs/cgroup/memory.max 2>/dev/null)"
echo "PROBE|env|CUBRID=$CUBRID|CUBRID_DATABASES=$CUBRID_DATABASES|PWD=$PWD|HOST_UID=$HOST_UID"
echo "PROBE|rel|$(cubrid_rel | grep -v '^$' | head -1)"
echo "PROBE|tree|case_dir_files=$(find . -xdev -type f 2>/dev/null | wc -l)|case_dir_mb=$(du -sm . 2>/dev/null | cut -f1)|repo_files=$(find /workspace/testcases -xdev -type f 2>/dev/null | wc -l)|ctp_copy_mb=$(du -sm /workspace/CTP 2>/dev/null | cut -f1)|ctp_copy_files=$(find /workspace/CTP -type f 2>/dev/null | wc -l)"

# ---- 2. RAM disk + raw storage latency ------------------------------------------------------
RAM=/mnt/ramprobe; DISK="$PWD/probe_disk_$$"
mkdir -p $RAM "$DISK"
if mount -t tmpfs -o size=8g,mode=0755 tmpfs $RAM 2>/tmp/probe_mount.err; then echo "PROBE|ram|tmpfs mounted at $RAM"; else echo "PROBE|ram|MOUNT FAILED $(cat /tmp/probe_mount.err)"; RAM=/tmp/ramprobe; mkdir -p $RAM; fi
# overlay 'volatile' (fsync becomes a no-op on the upper layer) support test
mkdir -p $RAM/ovt/l $RAM/ovt/u $RAM/ovt/w $RAM/ovt/m
if mount -t overlay overlay -o volatile,lowerdir=$RAM/ovt/l,upperdir=$RAM/ovt/u,workdir=$RAM/ovt/w $RAM/ovt/m 2>/tmp/probe_vol.err; then echo "PROBE|overlay|volatile=supported"; umount $RAM/ovt/m; else echo "PROBE|overlay|volatile=unsupported ($(tr '\n' ' ' < /tmp/probe_vol.err | cut -c1-80))"; fi
rm -rf $RAM/ovt
for d in "$DISK" /workspace $RAM; do
  case "$d" in "$DISK") tag=fsync8k.case_dir_overlay;; /workspace) tag=fsync8k.workspace_bind;; *) tag=fsync8k.tmpfs;; esac
  ph storage "$tag.x1000" dd if=/dev/zero of="$d/probe_dd.bin" bs=8k count=1000 oflag=dsync
  rm -f "$d/probe_dd.bin"
  case "$d" in "$DISK") tag=seq512m.case_dir_overlay;; /workspace) tag=seq512m.workspace_bind;; *) tag=seq512m.tmpfs;; esac
  ph storage "$tag" dd if=/dev/zero of="$d/probe_dd.bin" bs=1M count=512 conv=fdatasync
  rm -f "$d/probe_dd.bin"
done

# ---- 3. the commands of a typical shell case, on disk vs RAM disk ---------------------------
body() {  # body <medium> <dir> <rep> <dbname>
  _m="$1"; _dir="$2"; _rep="$3"; _db="$4"
  mkdir -p "$_dir" && cd "$_dir" || return 1
  ph "$_m.rep$_rep" createdb      cubrid createdb $_db en_US
  echo "PROBE|$_m.rep$_rep|dbsize|apparent_mb=$(du -sm --apparent-size . | cut -f1)|allocated_mb=$(du -sm . | cut -f1)"
  ph "$_m.rep$_rep" server_start  cubrid server start $_db
  ph "$_m.rep$_rep" csql_ddl_dml  csql -u dba $_db -c "create table t(a int primary key, b varchar(100)); insert into t select rownum, 'x'||rownum from db_class a, db_class b limit 2000; select count(*) from t;"
  ph "$_m.rep$_rep" csql_x5       sh -c "for i in 1 2 3 4 5; do csql -u dba $_db -c 'select 1;' || exit 1; done"
  ph "$_m.rep$_rep" server_stop   cubrid server stop $_db
  ph "$_m.rep$_rep" service_stop  cubrid service stop
  ph "$_m.rep$_rep" deletedb      cubrid deletedb $_db
  cd / ; rm -rf "$_dir"
}
cubrid service stop > /dev/null 2>&1
for rep in 1 2 3; do
  B_S=$(now); B_C=$(cpu_ns); body disk "$DISK/seq$rep" $rep pdisk$rep; B_E=$(now); B_C1=$(cpu_ns)
  awk -v r=$rep -v s=$B_S -v e=$B_E -v c0=$B_C -v c1=$B_C1 'BEGIN{printf "PROBE|disk.rep%d|BODY_TOTAL|wall=%.3f|cpu=%.3f\n", r, e-s, (c1-c0)/1e9}'
  B_S=$(now); B_C=$(cpu_ns); body ram "$RAM/seq$rep" $rep pram$rep; B_E=$(now); B_C1=$(cpu_ns)
  awk -v r=$rep -v s=$B_S -v e=$B_E -v c0=$B_C -v c1=$B_C1 'BEGIN{printf "PROBE|ram.rep%d|BODY_TOTAL|wall=%.3f|cpu=%.3f\n", r, e-s, (c1-c0)/1e9}'
done

# ---- 4. the same bodies, 4 at once (create+start+query+stop each), disk vs RAM disk -----------
par_body() {  # par_body <dir> <dbname>
  mkdir -p "$1" && cd "$1" && cubrid createdb $2 en_US > /dev/null 2>&1 && cubrid server start $2 > /dev/null 2>&1 \
    && csql -u dba $2 -c "create table t(a int primary key); insert into t select rownum from db_class a, db_class b limit 2000;" > /dev/null 2>&1 \
    && cubrid server stop $2 > /dev/null 2>&1 && cubrid deletedb $2 > /dev/null 2>&1
}
AVAIL_MB=$(awk '/MemAvailable/{printf "%d", $2/1024}' /proc/meminfo)
if [ "$AVAIL_MB" -gt 16000 ]; then
  for medium in disk ram; do
    [ $medium = disk ] && base="$DISK" || base="$RAM"
    B_S=$(now); B_C=$(cpu_ns)
    for i in 1 2 3 4; do ( par_body "$base/par$i" p${medium}$i ) & done
    wait
    B_E=$(now); B_C1=$(cpu_ns)
    awk -v m=$medium -v s=$B_S -v e=$B_E -v c0=$B_C -v c1=$B_C1 'BEGIN{printf "PROBE|%s.par4|4_bodies_concurrently|wall=%.3f|cpu=%.3f\n", m, e-s, (c1-c0)/1e9}'
    cubrid service stop > /dev/null 2>&1
    rm -rf "$base"/par*
  done
else
  echo "PROBE|par4|skipped MemAvailable=${AVAIL_MB}MB"
fi

# ---- 5. SQL-environment setup pieces that depend only on the build ---------------------------
if [ -f "$CUBRID/conf/cubrid_locales.all.txt" ] && [ -x "$CUBRID/bin/make_locale.sh" ]; then
  cp "$CUBRID/conf/cubrid_locales.txt" /tmp/probe_locales.bak 2>/dev/null
  cp "$CUBRID/conf/cubrid_locales.all.txt" "$CUBRID/conf/cubrid_locales.txt"
  if cubrid_rel | grep -q debug; then ph sqlenv make_locale_all sh -c "cd $CUBRID/bin && ./make_locale.sh -t 64 -m debug"; else ph sqlenv make_locale_all sh -c "cd $CUBRID/bin && ./make_locale.sh -t 64"; fi
  cp /tmp/probe_locales.bak "$CUBRID/conf/cubrid_locales.txt" 2>/dev/null
  rm -f "$CUBRID"/lib/libcubrid_all_locales.so "$CUBRID"/lib/libcubrid_??_??.so 2>/dev/null
else
  echo "PROBE|sqlenv|make_locale not available"
fi
mkdir -p $RAM/sqlenv && cd $RAM/sqlenv
ph sqlenv createdb_basic_utf8_ram cubrid createdb basic en_US.utf8
ph sqlenv service_start          cubrid service start
ph sqlenv server_start_basic     cubrid server start basic
ph sqlenv broker_restart         cubrid broker restart
ph sqlenv service_stop           cubrid service stop
ph sqlenv deletedb_basic         cubrid deletedb basic
cd /

# ---- 6. what the harness does after every case: chown -R of the workspace --------------------
cd "$CASE_HOME"
umount $RAM 2>/dev/null; rmdir $RAM 2>/dev/null
rm -rf "$DISK"
CASE_DIR="$CASE_HOME"
RT=$(ls -d /workspace/runtime/*/upper 2>/dev/null | head -1)
echo "PROBE|chown|upper_before_mb=$(du -sm "$RT" 2>/dev/null | cut -f1)"
ph harness chown_R_case_dir_first_time chown -R "$HOST_UID:$HOST_GID" "$CASE_DIR"
echo "PROBE|chown|upper_after_mb=$(du -sm "$RT" 2>/dev/null | cut -f1)|upper_files=$(find "$RT" -type f 2>/dev/null | wc -l)"
ph harness chown_R_case_dir_second_time chown -R "$HOST_UID:$HOST_GID" "$CASE_DIR"

PROBE_T1=$(now); PROBE_C1=$(cpu_ns)
awk -v s=$PROBE_T0 -v e=$PROBE_T1 -v c0=$PROBE_C0 -v c1=$PROBE_C1 'BEGIN{printf "PROBE|end|script_wall=%.3f|container_cpu=%.3f\n", e-s, (c1-c0)/1e9}'
echo "PROBE|end|epoch=$PROBE_T1|date=$(date '+%Y-%m-%d %H:%M:%S')"
cd "$CASE_DIR" 2>/dev/null
write_ok
finish
