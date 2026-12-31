#!/bin/bash
# check_root_setup.sh [IMAGE] : qahome/bin/tester_root_setup.sh as root in a container of its own (no network, no privileges:
# the host's settings cannot be reached): check, apply, apply again, check, undo, for a shared and for a new tester.
# sysctl, systemctl, firewall-cmd, docker, git and dnf are stand-ins there.
here=$(cd "$(dirname "$0")" && pwd)
image=${1:-cubridci/cubridci:test_rl8.10}
if [ "$1" != inside ]; then
    docker image inspect "$image" > /dev/null || exit 2
    if [ -x /usr/sbin/logrotate ]; then       # the image has none: conf/logrotate.conf for real, in a directory of its own, with a smaller limit
        t=$(mktemp -d) && cd "$t" && mkdir -p bin log/system && sed 's/500M/500k/' "$here/../conf/logrotate.conf" > l.conf
        (for i in $(seq 200); do echo "$i $(printf '%04000d' 0)"; [ "$i" != 180 ] || { : > half; sleep 2; }; done) >> bin/tester_output.log & echo small > log/system/tester.log
        until [ -e half ]; do sleep 0.1; done; sleep 0.3
        /usr/sbin/logrotate -s state l.conf; wait
        got="$(zcat bin/tester_output.log.1.gz | awk '{print $1}' | paste -sd' ') $(awk '{print $1}' bin/tester_output.log | paste -sd' ') $(cat log/system/tester.log) $(ls log/system)"
        cd /; rm -r "$t"
        [ "$got" = "$(seq -s' ' 200) small tester.log" ] || { echo "WRONG: the logs after logrotate: ${got:0:300}"; exit 1; }
        echo "ok: a large log starts anew, no line is lost, a small one stays"
    fi
    exec timeout 300 docker run --rm --network none -v "$here/..:/q:ro" --entrypoint bash "$image" /q/tests/check_root_setup.sh inside
fi

# ---------------------------------------------------------------- inside the container
bad=0
want() { if grep -qE -- "$2" <<< "$out"; then echo "ok: $1"; else echo "WRONG: $1: no '$2' in:"; sed 's/^/    /' <<< "$out"; bad=1; fi; }
is() { if [ "$2" = "$3" ]; then echo "ok: $1"; else echo "WRONG: $1: '$2', not '$3'"; bad=1; fi; }
stub() { printf '#!/bin/bash\n%s\n' "$2" > "/usr/local/bin/$1"; chmod 755 "/usr/local/bin/$1"; }
export PATH=/usr/local/bin:$PATH
mkdir -p /etc/cron.d /s; echo '|/usr/libexec/abrt-hook-ccpp %P' > /s/kernel.core_pattern; echo 1 > /s/kernel.core_uses_pid
echo 'always [always] madvise never' | sed 's/^always //' > /s/thp; export QDR_THP=/s/thp
mkdir -p /s/mem; echo 60 > /s/mem/memory.swappiness; : > /s/mem/cgroup.procs; export QDR_MEMCG=/s/mem      # plain files: the kernel's own are not here
stub mkdir '/usr/bin/mkdir "$@" || exit; for d; do case "$d" in /s/mem/*) echo 60 > "$d/memory.swappiness"; echo 4711 > "$d/cgroup.procs" ;; esac; done'
stub rmdir 'case "$1" in /s/mem/*) rm "$1"/{memory.swappiness,cgroup.procs} ;; esac; exec /usr/bin/rmdir "$@"'
stub sysctl 'case "$1" in -n) cat "/s/$2" ;; -q) echo "${3#*=}" > "/s/${3%%=*}"; echo "$3" >> /s/sysctl.log ;; esac'
stub systemctl 'case "$*" in "is-active -q firewalld") [ -e /s/firewalld ] ;; *" -q abrt-ccpp") [ -e /s/abrt ] ;; "disable --now abrt-ccpp") rm -f /s/abrt; echo "|/usr/lib/systemd/systemd-coredump %P %u" > /s/kernel.core_pattern ;; "enable --now abrt-ccpp") : > /s/abrt; echo "|/usr/libexec/abrt-hook-ccpp %P" > /s/kernel.core_pattern ;; *) exit 1 ;; esac'
: > /s/rules
stub firewall-cmd 'a="$*"; r=${a#*rich-rule=}; case "$a" in *--query-rich-rule=*) grep -qxF "$r" /s/rules ;; *--query-port=*) exit 1 ;; *--add-rich-rule=*) echo "$r" >> /s/rules ;; *--remove-rich-rule=*) [ ! -e /s/broken ] && grep -vxF "$r" /s/rules > /s/left; [ ! -e /s/broken ] && mv /s/left /s/rules ;; esac'
stub timedatectl 'echo NTPSynchronized=yes'
stub docker 'case "$1" in --version) echo "Docker version 26" ;; info) echo / ;; esac'
stub git 'mkdir -p ~/cubrid-testtools/CTP/common/script && : > ~/cubrid-testtools/CTP/common/script/analyzer.sh'
stub dnf 'printf "#!/bin/bash\n" > /usr/local/bin/dos2unix; chmod 755 /usr/local/bin/dos2unix'
rm -f "$(command -v dos2unix)"
command -v java > /dev/null || { mkdir -p /opt/jdk/bin; printf '#!/bin/bash\n' > /opt/jdk/bin/java; chmod 755 /opt/jdk/bin/java; ln -s /opt/jdk/bin/java /usr/local/bin/java; }
getent group docker > /dev/null || groupadd docker
useradd -m jun2 2>/dev/null; : > /s/abrt; : > /s/firewalld
s=/q/bin/tester_root_setup.sh
bt=/home/jun2/bt; mkdir -p $bt/qahome/conf $bt/log; cp /q/conf/logrotate.conf $bt/qahome/conf/; chown -R jun2 $bt
printf '#!/bin/bash\necho "$(id -un) $PWD $*" > log/seen\n' > /usr/sbin/logrotate; chmod 755 /usr/sbin/logrotate

out=$($s check --tester-user jun2 2>&1); rc=$?
is "check: something is missing" $rc 1
want "check: the core setting" "MISSING  kernel.core_pattern=core .*abrt-hook-ccpp"
want "check: abrt-ccpp" "MISSING  abrt-ccpp off"
want "check: the account" "MISSING  user shell"
want "check: the memory group" "MISSING  /s/mem/qahome_regression: the memory group"
want "check: the command to run" "As root: .* apply --account shell --tester-user jun2 --port 8090$"
want "check: builder_tester is elsewhere" "note     builder_tester is not in /: "
out=$($s check --tester-user jun2 --dir $bt 2>&1)
want "check: the logs" "MISSING  /etc/cron.d/qahome-regression-logs"
want "check: the command names the directory" "As root: .* --port 8090 --dir $bt$"
is "a directory that cron would misread" "$($s check --dir '/home/50%' 2>&1; echo $?)" "not a plain absolute path: /home/50%
2"
is "check changes nothing" "$(cat /s/sysctl.log 2>/dev/null; ls -d /etc/sysctl.d/99-zz* /etc/cron.d/qahome* /home/shell 2>/dev/null)" ""

out=$($s apply --tester-user jun2 --dir $bt < /dev/null 2>&1); rc=$?
want "apply: the core setting" "done     kernel.core_pattern=core \(was '\|/usr/lib"
is "the core setting" "$(cat /s/kernel.core_pattern)" core
want "apply: abrt-ccpp" "done     abrt-ccpp stopped"
is "the memory group" "$(cat /s/mem/qahome_regression/memory.swappiness) $(stat -c %U /s/mem/qahome_regression/cgroup.procs) $(cat /s/mem/memory.swappiness)" "0 jun2 60"
is "the memory group at boot" "$(cut -d" " -f1,2,3,4 /etc/tmpfiles.d/qahome-regression-memory.conf | paste -sd";")" "d /s/mem/qahome_regression 0755 root;w /s/mem/qahome_regression/memory.swappiness - -;z /s/mem/qahome_regression/cgroup.procs 0644 jun2"
is "ERROR_BACKUP" "$(stat -c '%U %G %a' /home/shell/ERROR_BACKUP)" "shell jun2 2775"
su - jun2 -c 'touch /home/shell/ERROR_BACKUP/AUTO_x.tar.gz && rm /home/shell/ERROR_BACKUP/AUTO_x.tar.gz && echo written' > /s/w 2>&1; is "the tester's user can write archives there" "$(cat /s/w)" written
is "the account's login has CTP and java" "$(su - shell -c '[ -f "$CTP_HOME/common/script/analyzer.sh" ] && [ -x "$JAVA_HOME/bin/java" ] && command -v dos2unix > /dev/null && echo yes')" yes
want "apply: the password is for a person" "MISSING  a password for shell: run 'passwd shell'"
is "nothing for a new tester" "$(cat /s/thp /s/rules)" "[always] madvise never"
echo shell:secret | chpasswd
usermod -aG docker jun2
out=$($s apply --tester-user jun2 --dir $bt < /dev/null 2>&1); rc=$?
is "applied twice: nothing more to do" "$(grep -c 'done ' <<< "$out")" 0
out=$($s check --tester-user jun2 --dir $bt 2>&1)
is "check: only what this container cannot have" "$(grep MISSING <<< "$out" | grep -v 'GB free\|of swap')" ""

mkdir -p /home/shell/ERROR_BACKUP/AUTO_old; chown shell /home/shell/ERROR_BACKUP/AUTO_old; touch -d '20 days ago' /home/shell/ERROR_BACKUP/AUTO_old; su shell -c 'mkdir /home/shell/ERROR_BACKUP/AUTO_new'
su shell -c 'mkdir -m 755 ~shell/ERROR_BACKUP/.regression && touch -d "20 days ago" ~shell/ERROR_BACKUP/.regression'
su shell -c "$(sed -n 's/^15 5 \* \* \* shell //p' /etc/cron.d/qahome-regression)"
su jun2 -c "$(sed -n 's/^25 5 \* \* \* jun2 //p' /etc/cron.d/qahome-regression-logs)"
is "the nightly job for the logs" "$(cat $bt/log/seen)" "jun2 $bt -s log/logrotate.state qahome/conf/logrotate.conf"
is "the nightly clean-up: an old time is not enough (tar gives it to what it unpacks now)" "$(ls -A /home/shell/ERROR_BACKUP | LC_ALL=C sort | tr '\n' ' ')" ".regression AUTO_new AUTO_old "
# its 3 days of change time cannot be set back in a test: the same line with 1 minute instead, after more than 2
sleep 125; su shell -c 'mkdir /home/shell/ERROR_BACKUP/AUTO_fresh'
line=$(sed -n 's/^15 5 \* \* \* shell //p' /etc/cron.d/qahome-regression)
is "the age is 3 days of change time" "$(grep -c -- ' -cmin +4320 ' <<< "$line")" 1
su shell -c "${line/-cmin +4320/-cmin +1}"
is "the nightly clean-up takes what was unpacked or written in before that only" "$(ls -A /home/shell/ERROR_BACKUP | LC_ALL=C sort | tr '\n' ' ')" ".regression AUTO_fresh "
# a host set up before F240 has the 15-day line: check names it, apply replaces it, undo still gives back the first content
sed -i 's/-cmin +4320/-mtime +15/' /etc/cron.d/qahome-regression
out=$($s check --tester-user jun2 --dir $bt 2>&1)
want "check: the 15-day line" "MISSING  /etc/cron.d/qahome-regression deletes what the analysis unpacked only after 15 days"
out=$($s apply --tester-user jun2 --dir $bt < /dev/null 2>&1)
is "apply: the 3-day line" "$(grep -c -- '-user shell -cmin +4320 -exec' /etc/cron.d/qahome-regression)" 1

out=$($s apply --new-tester --builder 10.1.2.3 --port 8091 < /dev/null 2>&1)
want "a new tester: huge pages" "done     huge pages: madvise \(was always\)"
want "a new tester: the firewall" "done     10.1.2.3 may use port 8091"
is "the rule" "$(grep -o 'address="10.1.2.3" port port="8091" protocol="tcp" accept' /s/rules)" 'address="10.1.2.3" port port="8091" protocol="tcp" accept'
want "a new tester: the account runs the tester" "done     shell is in the group docker"
out=$($s apply --new-tester --builder 10.1.2.4 --port 8091 < /dev/null 2>&1)
is "the Builder moved: a second rule" "$(grep -c accept /s/rules)" 2

: > /s/broken
out=$($s undo 2>&1); rc=$?
is "undo: the firewall does not answer" "$rc $(grep -c 'FAILED   firewall' <<< "$out")" "1 2"
want "undo: it can run again" "2 step\(s\) failed. /root/qahome-regression-setup stays"
rm /s/broken
out=$($s undo 2>&1); rc=$?
is "undo" $rc 0
want "undo names what stays: the group docker" "stays: jun2 is in the group docker"
want "undo names what stays: the package" "stays: dos2unix"
want "undo names what stays: the way into the home" "stays: others may pass through /home/shell"
want "undo names what stays: the login" "stays: CTP_HOME and JAVA_HOME in /home/shell/.bash_profile"
is "the core setting as before" "$(cat /s/kernel.core_pattern)" '|/usr/libexec/abrt-hook-ccpp %P'
is "huge pages as before" "$(cat /s/thp)" always
is "abrt-ccpp again, no rule, no files" "$(ls /s/abrt /etc/sysctl.d/99-zz* /etc/tmpfiles.d/qahome* /etc/cron.d/qahome* 2>/dev/null; cat /s/rules)" /s/abrt
is "the account stays" "$(id -un shell)" shell
is "no memory group, its program is outside" "$(ls /s/mem) $(cat /s/mem/cgroup.procs)" "cgroup.procs
memory.swappiness 4711"
out=$($s undo 2>&1); want "undo twice" "nothing to undo"
[ $bad = 0 ] && echo "ROOT SETUP PASSED"
exit $bad
