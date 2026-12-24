#!/bin/bash
# Runs inside a container of the test image, as root (check_ctp.sh): all cases of a tree through CTP's own shell runner,
# "ctp.sh shell", the way QAHome's shell nodes run them. A controller account (shell_ctrl) logs in to a worker account (shell)
# over SSH and writes the rows into a test database itself. Set-up as in doc/shell_guide.md, section 3.
#
# Mounts, read only: /in/CTP (a CTP with built jars), /in/tc (the testcases: shell/...), /in/conf (lines "default.*" for the
# controller's configuration, and core_excludes for CTP_CORE_EXCLUDE_FILE, may be empty). And /out.
# Environment: DB host:port:name of the database; CATEGORY; TIMEOUT seconds; RETRIES; HOST_UID, HOST_GID.
# Result: /out/logs (CTP's current_runtime_logs, with current_task_id = main_id), /out/ctp.txt (what ctp.sh printed)
B=/home/shell/cubrid-testcases-private-ex
IFS=: read -r db_host db_port db_name <<< "$DB"
t0=$(date +%s)
say() { echo "[$(( $(date +%s) - t0 ))s] $*"; }

ln -sf /usr/share/zoneinfo/Asia/Seoul /etc/localtime
echo 'LANG="en_US.UTF-8"' > /etc/locale.conf
useradd -m -s /bin/bash shell && useradd -m -s /bin/bash shell_ctrl || exit 1
pw=$(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')
echo "shell:$pw" | chpasswd || exit 1

# ---- the worker
cp -a /opt/cubrid /home/shell/CUBRID
cp -r /in/CTP /home/shell/CTP
mkdir -p "$B" /home/shell/do_not_delete_core /home/shell/ERROR_BACKUP /home/qa/big_space
cp -r /in/tc/. "$B/"
sed 's#^CUBRID=.*#CUBRID=/home/shell/CUBRID#' /root/.cubrid.sh > /home/shell/.cubrid.sh
# the crash analysis asks QAHome's database whether a crash is known
mkdir -p /home/shell/CTP/conf
printf '%s\n' 'qahome_db_driver=cubrid.jdbc.driver.CUBRIDDriver' "qahome_db_url=jdbc:cubrid:$db_host:$db_port:$db_name:::" \
    'qahome_db_user=dba' 'qahome_db_pwd=' > /home/shell/CTP/conf/common.conf
cat >> /home/shell/.bashrc <<X
export JAVA_HOME=$JAVA_HOME
export PATH=\$JAVA_HOME/bin:\$PATH
X
cat > /home/shell/.bash_profile <<'X'
# .bash_profile
# Get the aliases and functions
if [ -f ~/.bashrc ]; then
        . ~/.bashrc
fi
PATH=$PATH:$HOME/.local/bin:$HOME/bin
export CTP_HOME=$HOME/CTP
export init_path=$CTP_HOME/shell/init_path
export PATH=$CTP_HOME/bin:$CTP_HOME/common/script:$PATH
export CTP_BRANCH_NAME="develop"
export CTP_SKIP_UPDATE=1
. ~/.cubrid.sh
export GCOV_PREFIX=/home/shell
export GCOV_PREFIX_STRIP=2
ulimit -c unlimited
# not on a real node: the archives of crashes are made faster, nobody reads them here
export GZIP=-1
X
if [ -s /in/conf/core_excludes ]; then
    cp /in/conf/core_excludes /home/shell/core_excludes
    echo 'export CTP_CORE_EXCLUDE_FILE=$HOME/core_excludes' >> /home/shell/.bash_profile
fi
# CUBRID's installer makes demodb on a node; here only for cases that name it
if grep -rqsw demodb "$B/shell" --include='*.sh' --include='*.sql' --include='*.java' --include='*.c'; then
    (export CUBRID=/home/shell/CUBRID CUBRID_DATABASES=/home/shell/CUBRID/databases PATH=/home/shell/CUBRID/bin:$PATH \
        LD_LIBRARY_PATH=/home/shell/CUBRID/lib:/home/shell/CUBRID/cci/lib
     mkdir -p $CUBRID/databases/demodb && cd $CUBRID/databases/demodb && $CUBRID/demo/make_cubrid_demo.sh) > /dev/null 2>&1 < /dev/null
fi
chown -R shell:shell /home/shell /home/qa
chmod -R u+w /home/shell/CTP "$B"

# ---- the controller
cp -r /in/CTP /home/shell_ctrl/CTP
cat >> /home/shell_ctrl/.bashrc <<X
export JAVA_HOME=$JAVA_HOME
export PATH=\$JAVA_HOME/bin:\$PATH
export CTP_SKIP_UPDATE=1 CTP_BRANCH_NAME=develop
X
ip=$(hostname -i)
(umask 077; cat /in/conf/default.conf - > /home/shell_ctrl/shell_runtime.conf <<X
env.104.ssh.host=$ip
env.104.ssh.port=22
env.104.ssh.user=shell
env.104.ssh.pwd=$pw
scenario=\${HOME}/cubrid-testcases-private-ex/shell
test_continue_yn=false
testcase_exclude_from_file=\${HOME}/cubrid-testcases-private-ex/shell/config/daily_regression_test_excluded_list_linux.conf
testcase_exclude_by_macro=LINUX_NOT_SUPPORTED
testcase_update_yn=false
testcase_git_branch=develop
testcase_timeout_in_secs=$TIMEOUT
testcase_retry_num=$RETRIES
test_platform=linux
test_category=$CATEGORY
delete_testcase_after_each_execution_yn=false
enable_check_disk_space_yn=false
large_space_dir=/home/qa/big_space
feedback_type=database
feedback_db_host=$db_host
feedback_db_port=$db_port
feedback_db_name=$db_name
feedback_db_user=dba
feedback_db_pwd=
X
)
chown -R shell_ctrl:shell_ctrl /home/shell_ctrl
chmod -R u+w /home/shell_ctrl/CTP

env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin /usr/sbin/sshd || { echo "sshd did not start"; exit 1; }
for i in $(seq 100); do (exec 3<> "/dev/tcp/$ip/22") 2> /dev/null && break; sleep 0.2; done
say "node ready"
timeout -k 60 "${LIMIT:-7200}" su - shell_ctrl -c 'cd ~/CTP/bin && chmod u+x *.sh && ./ctp.sh shell -c ~/shell_runtime.conf' > /out/ctp.txt 2>&1
rc=$?
say "ctp.sh ended with $rc"
cp -rL /home/shell_ctrl/CTP/result/shell/current_runtime_logs /out/logs
# the password of the two accounts is in no file that leaves the container
grep -rl -- "$pw" /out 2> /dev/null | xargs -r sed -i "s/$pw/***/g"
chown -R "$HOST_UID:$HOST_GID" /out
exit $rc
