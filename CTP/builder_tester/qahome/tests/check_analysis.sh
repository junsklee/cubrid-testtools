#!/bin/bash
# QAHome's crash analysis on archives made by the regression path (docs/QAHOME_REGRESSION.md, section 8).
#
#   check_analysis.sh IMAGE DIR
#
# DIR: what "QDR_KEEP=DIR check_tester.sh crash IMAGE" left: ERROR_BACKUP and the testers' replies.
# A container with sshd stands in for the tester host: the account of the crash link, its ~/ERROR_BACKUP, CTP, and the
# password QAHome uses for every node. The local QAHome (local_qahome.sh, running) opens the link of each crash and
# presses "Analyze Failure". "Submit To Jira" is never called.
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
image=$1 dir=$2
[ -d "$dir/ERROR_BACKUP" ] || { sed -n 2,11p "$0"; exit 2; }
: "${QDR_CTP:?}" "${QDR_QAHOME_DIR:?}" "${QDR_QAHOME_PORT:?}"
name=qdr-tester-host-$$
trap 'docker rm -f $name > /dev/null 2>&1' EXIT
docker run -d --name $name --memory 2g --entrypoint sleep "$image" 1800 > /dev/null
docker cp "$QDR_CTP" $name:/ctp
docker cp "$dir/ERROR_BACKUP" $name:/archives
pwd=$(sed -n 's/^default_ssh_pwd=//p' "$QDR_QAHOME_DIR/webapps/qaresult/WEB-INF/classes/constant.properties")
printf 'qa:%s\n' "$pwd" | docker exec -i $name bash -c '
    set -e
    id qa > /dev/null 2>&1 || useradd -m qa
    usermod -s /bin/bash qa; chpasswd
    h=$(getent passwd qa | cut -d: -f6)
    # as the runbook asks for the real account: CTP, and Java and CTP in the environment of a shell without a login
    mkdir -p $h; rm -rf $h/CTP $h/ERROR_BACKUP; mv /ctp $h/CTP; mv /archives $h/ERROR_BACKUP
    printf "export JAVA_HOME=/usr/lib/jvm/java-1.8.0\nexport CTP_HOME=\$HOME/CTP\nexport PATH=\$JAVA_HOME/bin:\$CTP_HOME/common/script:\$CTP_HOME/bin:\$PATH\n" >> $h/.bashrc
    chown -R qa: $h
    ssh-keygen -A > /dev/null
    /usr/sbin/sshd -o UsePAM=no -o PasswordAuthentication=yes'
ip=$(docker inspect --format '{{.NetworkSettings.IPAddress}}' $name)
QDR_IP=$ip QDR_NAME=$name QDR_URL=http://127.0.0.1:$QDR_QAHOME_PORT/qaresult python3 - "$dir"/*.reply.json <<'PY'
import html, io, json, os, re, subprocess, sys
from urllib.parse import urlencode
from urllib.request import urlopen
url, bad = os.environ['QDR_URL'] + '/reportShellCoreIssue.nhn', 0
def check(ok, what):
    global bad
    bad += not ok
    print('  %s %s' % ('ok   ' if ok else 'WRONG', what))
def analyze(core, pkg, port, user, build, summary):
    form = dict(buildId=build, coreFilename=core, issuePackageName='$HOME/ERROR_BACKUP/%s.tar.gz' % pkg, sshIp=os.environ['QDR_IP'],
                sshPort=port, sshUser=user, summary=summary)
    page = urlopen(url + '?' + urlencode(form), timeout=60).read().decode('utf-8', 'replace')
    key = html.unescape(re.search(r'name=summaryKey value="([^"]*)"', page).group(1))
    text = re.search(r'\[(.*)\]', summary).group(1).strip()
    check(key == text, 'the page takes the SUMMARY: ' + key)
    form.update(coreFilename=core.rsplit('/', 1)[1], summaryKey=key, jiraUser='nobody', jiraPwd='none', m='doAnalyzeFailure')
    page = html.unescape(urlopen(url, urlencode(form).encode(), timeout=120).read().decode('utf-8', 'replace'))
    out = page[page.find('Output:'):page.find('Reference:')]
    made = re.search(r'JSON FOR CREATING: (\S+_CREATE\.json)', out)
    check(bool(made), 'the analysis made the text of an issue')
    if not made:
        print(out[:3000].encode('ascii', 'replace').decode())
        return
    issue = subprocess.check_output(['docker', 'exec', os.environ['QDR_NAME'], 'cat', made.group(1)]).decode('utf-8', 'replace')
    check('[Regression] ' + text in issue, 'its title has the SUMMARY')
    check('(%s)' % build in issue and '#0  ' in issue and '#1  ' in issue, 'its text has the build and the full stack')
for f in sys.argv[1:]:
    r = json.load(io.open(f, encoding='utf-8'))['regression']
    # what the page's script does with the link (shellDetail.jsp)
    m = re.search(r"reportShellCoreIssue\('([^']*)', '([^']*)', '([^']*)', '([^']*)', '([^']*)', '([^']*)', '([^']*)'", r['result'])
    if not m:
        continue
    core, pkg, host, port, user, build, summary = m.groups()
    print('%s: the link opens %s in %s' % (os.path.basename(f), core, pkg))
    analyze(core, pkg, port, user, build, summary)
    own = r['crashes'][0]
    if own['archive'] != pkg:
        print('%s: its own archive, %s: %s' % (os.path.basename(f), own['kept'], own['archive']))
        analyze(own['crashes'][0]['core'], own['archive'], port, user, build, summary)
print('ANALYSIS CHECK ' + ('FAILED' if bad else 'PASSED'))
sys.exit(1 if bad else 0)
PY
