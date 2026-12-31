#!/bin/bash
# tester_root_setup.sh check|apply|undo [options] : what a tester of QAHome's shell regression needs from root
# (docs/QAHOME_REGRESSION.md, section 13).
#
#   check   says what is there and what is missing, changes nothing. Any user.
#   apply   makes what is missing, as root. What it replaces is kept in /root/qahome-regression-setup.
#   undo    puts back what apply changed, as root. The account and its files stay, and what else stays it names.
#
#   --tester-user USER   the user the tester runs as (default: the account)
#   --account USER       the account QAHome logs in to for crash analysis (default: shell)
#   --new-tester         a machine only for the regression: also huge pages on request only, and the firewall
#   --builder ADDRESS    with --new-tester: the address that may use the tester's port (default 192.168.2.154)
#   --port PORT          the tester's port (default 8090)
#   --dir DIRECTORY      where builder_tester lies on this machine, for the size of its logs (default: where this file is)
#
# Core files: with kernel.core_pattern=core every process of this host that dies leaves its core file in its working
# directory, in containers too. That is what CTP's check after a case looks for. Developers' shell runs on the same
# tester then find cores as well.
set -u
account=shell; tester=; new=; builder=192.168.2.154; port=8090; dir=$(cd "$(dirname "$0")/../.." && pwd); dir_opt=
mode=${1:-}; shift || true
while [ $# -gt 0 ]; do
    case "$1" in
        --tester-user) tester=$2; shift 2 ;;
        --account) account=$2; shift 2 ;;
        --new-tester) new=1; shift ;;
        --builder) builder=$2; shift 2 ;;
        --port) port=$2; shift 2 ;;
        --dir) dir=${2%/} dir_opt=" --dir $2"; shift 2 ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
    esac
done
tester=${tester:-$account}
case "$mode" in check|apply|undo) ;; *) sed -n '2,21s/^# \{0,1\}//p' "$0"; exit 2 ;; esac
[ "$mode" = check ] || [ "$(id -u)" = 0 ] || { echo "$mode needs root" >&2; exit 2; }
for u in "$account" "$tester"; do
    [[ "$u" =~ ^[a-z_][a-z0-9_-]*$ ]] || { echo "not a user name: $u" >&2; exit 2; }
done
[[ "$dir/" =~ ^/[a-zA-Z0-9_./-]*$ ]] || { echo "not a plain absolute path: $dir" >&2; exit 2; }     # it goes into a line of cron

saved=/root/qahome-regression-setup
sysctl_file=/etc/sysctl.d/99-zz-qahome-regression.conf
thp_file=/etc/tmpfiles.d/qahome-regression.conf
thp=${QDR_THP:-/sys/kernel/mm/transparent_hugepage/enabled}   # QDR_THP, QDR_MEMCG: for the test
memcg=${QDR_MEMCG:-/sys/fs/cgroup/memory}
own_mem=$memcg/qahome_regression                              # bin/start_tester.sh and start_builder.sh go into it
group_file=/etc/tmpfiles.d/qahome-regression-memory.conf
cron_file=/etc/cron.d/qahome-regression
logs_file=/etc/cron.d/qahome-regression-logs
missing=0

ok() { echo "  ok       $*"; }
note() { echo "  note     $*"; }
miss() { echo "  MISSING  $*"; missing=$((missing + 1)); }
did() { echo "  done     $*"; }
fail() { echo "  FAILED   $*"; missing=$((missing + 1)); }
keep() { # keep FILE: its content before the first apply, or that it was not there
    [ -e "$saved$1" ] || [ -e "$saved$1.absent" ] && return
    mkdir -p "$saved$(dirname "$1")"
    if [ -e "$1" ]; then cp -p "$1" "$saved$1"; else : > "$saved$1.absent"; fi
}
put_back() { # put_back FILE
    if [ -e "$saved$1" ]; then cp -p "$saved$1" "$1" && did "$1 as before" || fail "$1"
    elif [ -e "$saved$1.absent" ]; then rm -f "$1" && did "$1 removed" || fail "$1"; fi
}
stays() { echo "$*" >> "$saved/stays"; } # what undo names and does not take back
home_of() { getent passwd "$1" | cut -d: -f6; }

# ---------------------------------------------------------------- undo
if [ "$mode" = undo ]; then
    [ -d "$saved" ] || { echo "nothing to undo: $saved is not there"; exit 0; }
    for f in "$sysctl_file" "$thp_file" "$cron_file" "$logs_file" "$group_file"; do put_back "$f"; done
    if [ -d "$own_mem" ]; then
        for p in $(cat "$own_mem/cgroup.procs"); do echo "$p" > "$memcg/cgroup.procs"; done 2> /dev/null
        rmdir "$own_mem" 2> /dev/null && did "$own_mem removed" || fail "$own_mem cannot be removed"
    fi
    touch "$saved"/{sysctl,firewall}
    while read -r key value; do
        if sysctl -q -w "$key=$value"; then did "$key=$value"; else fail "$key=$value"; fi
    done < "$saved/sysctl"
    if [ -s "$saved/thp" ]; then cat "$saved/thp" > "$thp" && did "huge pages: $(cat "$saved/thp")" || fail "huge pages"; fi
    while read -r rule; do
        if firewall-cmd -q --permanent --remove-rich-rule="$rule" && firewall-cmd -q --reload; then did "firewall: no $rule"; else fail "firewall: $rule"; fi
    done < "$saved/firewall"
    if [ -e "$saved/abrt-ccpp" ]; then systemctl enable --now abrt-ccpp && did "abrt-ccpp started again" || fail "abrt-ccpp cannot be started"; fi
    sort -u "$saved/stays" 2>/dev/null | while read -r what; do note "stays: $what"; done
    note "the account $account and its files stay; a tester that runs now sees the core setting at its next /health"
    if [ "$missing" -gt 0 ]; then echo "$missing step(s) failed. $saved stays: undo can run again"; exit 1; fi
    kept=$saved.undone.$(date +%Y%m%d_%H%M%S)
    mv "$saved" "$kept" && note "the files from before are kept in $kept"
    exit
fi
[ "$mode" = check ] || { umask 022; mkdir -p "$saved"; chmod 700 "$saved"; }

# ---------------------------------------------------------------- core files
echo "Core files"
# before the setting: when abrt-ccpp stops, it puts back the pattern from before its start
if systemctl is-active -q abrt-ccpp 2>/dev/null || systemctl is-enabled -q abrt-ccpp 2>/dev/null; then
    if [ "$mode" = check ]; then miss "abrt-ccpp off: it replaces kernel.core_pattern whenever it starts"
    elif systemctl disable --now abrt-ccpp; then : > "$saved/abrt-ccpp"; did "abrt-ccpp stopped and disabled"
    else fail "abrt-ccpp cannot be stopped"; fi
else ok "abrt-ccpp is not active"; fi
pattern=$(sysctl -n kernel.core_pattern); pid=$(sysctl -n kernel.core_uses_pid)
if [ "$pattern" = core ] && [ "$pid" = 1 ]; then ok "kernel.core_pattern=core, kernel.core_uses_pid=1"
elif [ "$mode" = check ]; then miss "kernel.core_pattern=core and kernel.core_uses_pid=1 (now: '$pattern', $pid)"
else
    [ -e "$saved/sysctl" ] || printf 'kernel.core_pattern %s\nkernel.core_uses_pid %s\n' "$pattern" "$pid" > "$saved/sysctl"
    if sysctl -q -w kernel.core_pattern=core && sysctl -q -w kernel.core_uses_pid=1; then did "kernel.core_pattern=core (was '$pattern'), kernel.core_uses_pid=1 (was $pid)"
    else fail "kernel.core_pattern cannot be set"; fi
fi
if [ -f "$sysctl_file" ] && grep -q '^kernel.core_pattern *= *core$' "$sysctl_file"; then ok "$sysctl_file sets them at boot"
elif [ "$mode" = check ]; then miss "$sysctl_file, to set them at boot"
else
    keep "$sysctl_file"
    printf '# QAHome shell regression: CTP looks for core files in the working directory\nkernel.core_pattern = core\nkernel.core_uses_pid = 1\n' > "$sysctl_file" \
        && did "$sysctl_file" || fail "$sysctl_file"
fi
later=$(ls /etc/sysctl.d /run/sysctl.d /usr/lib/sysctl.d 2>/dev/null | grep '\.conf$' | sort -u | awk -v f="$(basename "$sysctl_file")" '$0 > f')
for f in $later; do grep -qs '^ *kernel\.core_pattern' {/etc,/run,/usr/lib}/sysctl.d/"$f" && miss "$f comes later and sets kernel.core_pattern too: remove the line there"; done

# ---------------------------------------------------------------- the account QAHome logs in to
echo "The account $account (QAHome's crash analysis logs in to it by SSH)"
home=$(home_of "$account")
if [ -n "$home" ]; then ok "user $account, home $home"
elif [ "$mode" = check ]; then miss "user $account"; home=/home/$account
elif useradd -m -s /bin/bash "$account"; then home=$(home_of "$account"); did "user $account, home $home"
else fail "user $account cannot be made"; exit 1; fi
if [ "$mode" = check ]; then
    [ "$(id -u)" = 0 ] || note "whether $account has a password is visible to root only"
fi
if [ "$(id -u)" = 0 ] && getent passwd "$account" > /dev/null; then
    if [[ "$(getent shadow "$account" | cut -d: -f2)" == \$* ]]; then ok "$account has a password (it must be QAHome's default_ssh_pwd)"
    elif [ "$mode" = check ]; then miss "a password for $account: QAHome's default_ssh_pwd (passwd $account)"
    elif [ -t 0 ]; then echo "  Password of $account: the one QAHome uses for the test machines (default_ssh_pwd)"; passwd "$account" && did "password of $account" || fail "no password for $account"
    else miss "a password for $account: run 'passwd $account' and give QAHome's default_ssh_pwd"; fi
fi
backup=$home/ERROR_BACKUP
group=$(id -gn "$tester" 2>/dev/null || echo "$tester")
have=$(stat -c '%U %G %a' "$backup" 2>/dev/null)
want="$account $group 2775"
if [ "$tester" = "$account" ]; then want_ok=$([ -n "$have" ] && [ "${have%% *}" = "$account" ] && echo 1); else want_ok=$([ "$have" = "$want" ] && echo 1); fi
home_open=$([ "$tester" = "$account" ] || { m=$(stat -c %a "$home" 2>/dev/null) && [ $((8#${m:-0} & 1)) = 1 ] && echo 1; } && echo 1)
if [ -n "$want_ok" ] && [ -n "$home_open" ]; then ok "$backup ($have)"
elif [ "$mode" = check ]; then
    if [ -d "$home" ] && [ -z "$have" ] && ! ls "$home" > /dev/null 2>&1; then note "$backup cannot be seen by $(id -un): check as root or as $account"
    else miss "$backup that $tester can write to ($want), in a home others may pass through (chmod o+x)"; fi
elif install -d -o "$account" -g "$group" -m 2775 "$backup" && { [ "$tester" = "$account" ] || chmod o+x "$home"; }; then
    did "$backup ($want)"
    [ -z "$have" ] || stays "$backup had another owner or mode: $have"
    [ -n "$home_open" ] || stays "others may pass through $home (chmod o-x $home)"
else fail "$backup"; fi
if [ -d "$home" ] && ls "$home" > /dev/null 2>&1; then
    # what CTP's analysis needs when QAHome logs in: ~/.bash_profile sets CTP_HOME and JAVA_HOME
    ctp=$(sed -n 's/^ *export CTP_HOME=//p' "$home/.bash_profile" 2>/dev/null | tail -n 1); ctp=${ctp//\"/}; ctp=${ctp/#\~/$home}; ctp=${ctp/#\$HOME/$home}
    if [ -n "$ctp" ] && [ -f "$ctp/common/script/analyzer.sh" ] && grep -q '^ *export JAVA_HOME=' "$home/.bash_profile"; then ok "CTP_HOME=$ctp and JAVA_HOME in $home/.bash_profile"
    elif [ "$mode" = check ]; then miss "CTP for $account, CTP_HOME and JAVA_HOME in $home/.bash_profile"
    else
        java=$(readlink -f "$(command -v javac || command -v java)" 2>/dev/null | sed -E 's#/(jre/)?bin/javac?$##')
        if [ -z "$java" ]; then fail "no java: install java-1.8.0-openjdk-devel, then apply again"
        elif [ ! -d "$home/cubrid-testtools" ] && ! su - "$account" -c 'git clone -q --depth 1 -b develop https://github.com/CUBRID/cubrid-testtools.git ~/cubrid-testtools'; then fail "CTP: git clone as $account"
        else
            keep "$home/.bash_profile"
            printf '\n# QAHome crash analysis\nexport CTP_HOME=~/cubrid-testtools/CTP\nexport JAVA_HOME=%s\nexport PATH=$CTP_HOME/bin:$CTP_HOME/common/script:$JAVA_HOME/bin:$PATH\n' "$java" >> "$home/.bash_profile" \
                && chown "$account:" "$home/.bash_profile" && did "CTP in $home/cubrid-testtools, CTP_HOME and JAVA_HOME in .bash_profile" \
                && stays "CTP_HOME and JAVA_HOME in $home/.bash_profile: the crash archives that are there still need them" || fail "$home/.bash_profile"
        fi
    fi
else [ "$mode" != check ] || note "$home cannot be read by $(id -un): CTP_HOME and JAVA_HOME of $account not checked"; fi
for c in dos2unix git java; do
    if command -v "$c" > /dev/null; then ok "$c"
    elif [ "$mode" = check ] || [ "$c" != dos2unix ]; then miss "$c"
    elif dnf install -y -q dos2unix; then did "dos2unix installed"; stays "dos2unix (dnf remove dos2unix)"
    else fail "dos2unix cannot be installed"; fi
done
# 3 days after the analysis last unpacked or wrote in it (regression_crash_unpacked_keep_hours=72 of the tester; F240): a
# debug build's archive of 424 MB unpacks to 3.1 GB, and the archive stays for another analysis. The change time, for tar
# gives what it unpacks the archive's old modification times, and an analysis of a FATAL ERROR writes nothing in it.
unpacked_age=-cmin\ +4320
if [ -f "$cron_file" ] && grep -q " $account .*$unpacked_age " "$cron_file"; then ok "$cron_file deletes what the analysis unpacked, 3 days after its last use"
elif [ "$mode" = check ] && [ -f "$cron_file" ] && grep -q " $account " "$cron_file"; then miss "$cron_file deletes what the analysis unpacked only after 15 days (apply makes it 3)"
elif [ "$mode" = check ]; then miss "$cron_file: what the analysis unpacks belongs to $account, and nobody else deletes it"
else
    keep "$cron_file"
    printf '# QAHome shell regression: directories the crash analysis unpacked. The tester deletes the archives itself.\n15 5 * * * %s find %s -mindepth 1 -maxdepth 1 -type d -name "AUTO_*" -user %s %s -exec rm -rf {} +\n' "$account" "$backup" "$account" "$unpacked_age" > "$cron_file" \
        && did "$cron_file" || fail "$cron_file"
fi
if [ "$(id -u)" = 0 ] && command -v sshd > /dev/null; then
    [ "$(sshd -T 2>/dev/null | awk '$1 == "passwordauthentication" {print $2}')" = no ] && miss "sshd takes no passwords: QAHome logs in with one (PasswordAuthentication yes, at least for $account)" || ok "sshd takes passwords"
fi

# ---------------------------------------------------------------- Docker
echo "Docker, for $tester"
if ! command -v docker > /dev/null; then miss "docker"
else
    ok "$(docker --version)"
    if [ "$tester" = root ] || id -nG "$tester" 2>/dev/null | tr ' ' '\n' | grep -qx docker; then ok "$tester is in the group docker"
    elif [ "$mode" = check ]; then miss "$tester in the group docker"
    elif usermod -aG docker "$tester"; then
        did "$tester is in the group docker (from its next login on)"
        stays "$tester is in the group docker, which is as good as root (gpasswd -d $tester docker)"
    else fail "$tester cannot be added to the group docker"; fi
    root=$(docker info --format '{{.DockerRootDir}}' 2>/dev/null)
    if [ -n "$root" ]; then
        free=$(df -BG --output=avail "$root" 2>/dev/null | tail -n 1 | tr -dc 0-9)
        if [ -z "$free" ]; then note "data-root $root: free space unknown to $(id -un)"
        elif [ "$free" -ge 200 ]; then ok "data-root $root has $free GB free"
        else miss "200 GB free under Docker's data-root $root (now $free GB): a suite on disk fills more than 100 GB at its start"; fi
        # Cases make and remove files by the thousand, and each goes through the file system's journal
        journal=$(xfs_info "$(findmnt -n -o TARGET -T "$root" 2>/dev/null)" 2>/dev/null \
            | awk '/^log/ {for (i = 1; i <= NF; i++) {if (sub(/^bsize=/, "", $i)) b = $i; if (sub(/^blocks=/, "", $i)) n = $i}} END {if (n) print int(b * n / 1048576)}')
        if [ "${journal:-64}" -lt 64 ]; then
            note "the file system under $root has a journal of only $journal MB, as one that was small once and then grown: when many"
            note "files are made at once, everything on the machine waits for it. Only a new file system has a larger one"
        elif [ -n "$journal" ]; then ok "the journal of its file system has $journal MB"; fi
    fi
fi

# ---------------------------------------------------------------- builder-tester's own logs
echo "The logs of builder-tester"
line="25 5 * * * $tester cd $dir && /usr/sbin/logrotate -s log/logrotate.state qahome/conf/logrotate.conf"
if [ -z "$dir_opt" ] && [ ! -f "$dir/qahome/conf/logrotate.conf" ]; then note "builder_tester is not in $dir: without --dir DIRECTORY its logs grow without a limit"
elif [ ! -x /usr/sbin/logrotate ]; then miss "logrotate"
elif grep -qxF "$line" "$logs_file" 2>/dev/null; then ok "$logs_file starts them anew above 500 MB and keeps two old ones"
elif [ "$mode" = check ]; then miss "$logs_file: nothing else cuts the logs in $dir"
else
    keep "$logs_file"
    printf '# QAHome shell regression: the logs of builder-tester, which it never cuts itself\n%s\n' "$line" > "$logs_file" && did "$logs_file" || fail "$logs_file"
fi

# ---------------------------------------------------------------- the machine
echo "The machine"
swap=$(awk '/^SwapTotal/ {print int($2 / 1048576 + 0.5)}' /proc/meminfo)
if [ "$swap" -ge 4 ]; then ok "$swap GB of swap"; else miss "4 GB of swap or more (now $swap GB), so that a burst of memory does not kill a server"; fi
# Java stands still in every collection until its memory is back from the swap file: behind a very slow disk for minutes, page by page.
# Meanwhile the tester answers nobody and does not look after the memory of the machine.
if [ ! -e "$memcg/memory.swappiness" ]; then note "no memory groups of the first kind (cgroup v1): start the tester as a service with MemorySwapMax=0, so that its own memory stays out of the swap file"
elif [ "$(cat "$own_mem/memory.swappiness" 2>/dev/null)" = 0 ] && [ "$(stat -c %U "$own_mem/cgroup.procs" 2>/dev/null)" = "$tester" ]; then ok "$own_mem keeps the tester's own memory out of the swap file"
elif [ "$mode" = check ]; then miss "$own_mem: the memory group that keeps the tester's own memory out of the swap file"
elif mkdir -p "$own_mem" && echo 0 > "$own_mem/memory.swappiness" && chown "$tester" "$own_mem/cgroup.procs"; then did "$own_mem: from its next start on the tester's own memory stays out of the swap file"
else fail "$own_mem"; fi
if [ -e "$memcg/memory.swappiness" ]; then
    lines=$(printf 'd %s 0755 root root -\nw %s/memory.swappiness - - - - 0\nz %s/cgroup.procs 0644 %s root -' "$own_mem" "$own_mem" "$own_mem" "$tester")
    if [ "$(cat "$group_file" 2>/dev/null)" = "$lines" ]; then ok "$group_file makes it at boot"
    elif [ "$mode" = check ]; then miss "$group_file, to make it at boot"
    else keep "$group_file"; mkdir -p "$(dirname "$group_file")"; echo "$lines" > "$group_file" && did "$group_file" || fail "$group_file"; fi
fi
if timedatectl show 2>/dev/null | grep -q '^NTPSynchronized=yes'; then ok "the clock is synchronised"; else miss "a synchronised clock (chronyd)"; fi
if [ -n "$new" ]; then
    now=$(sed 's/.*\[\(.*\)\].*/\1/' "$thp" 2>/dev/null)
    if [ "$now" = madvise ] || [ "$now" = never ]; then ok "huge pages: $now"
    elif [ "$mode" = check ]; then miss "huge pages only on request (now '$now'): with them a server takes 765-855 MB instead of 590"
    else [ -e "$saved/thp" ] || echo "$now" > "$saved/thp"; if echo madvise > "$thp"; then did "huge pages: madvise (was $now)"; else fail "huge pages"; fi; fi
    if [ -f "$thp_file" ]; then ok "$thp_file sets that at boot"
    elif [ "$mode" = check ]; then miss "$thp_file, to set that at boot"
    else keep "$thp_file"; echo "w $thp - - - - madvise" > "$thp_file" && did "$thp_file" || fail "$thp_file"; fi
    rule="rule family=\"ipv4\" source address=\"$builder\" port port=\"$port\" protocol=\"tcp\" accept"
    if ! systemctl is-active -q firewalld 2>/dev/null; then ok "no firewalld"
    elif [ "$(id -u)" != 0 ]; then note "firewalld is active; whether $builder may use port $port is visible to root only"
    elif firewall-cmd -q --query-rich-rule="$rule" || firewall-cmd -q --query-port="$port/tcp"; then ok "$builder may use port $port"
    elif [ "$mode" = check ]; then miss "$builder may use port $port"
    elif firewall-cmd -q --permanent --add-rich-rule="$rule" && firewall-cmd -q --reload; then echo "$rule" >> "$saved/firewall"; did "$builder may use port $port"
    else fail "firewall rule for $builder, port $port"; fi
fi

if [ "$missing" -eq 0 ]; then echo "Nothing is missing."; else echo "$missing thing(s) missing.$([ "$mode" = check ] && echo " As root: $0 apply --account $account --tester-user $tester${new:+ --new-tester --builder $builder} --port $port$dir_opt")"; fi
exit $((missing > 0))
