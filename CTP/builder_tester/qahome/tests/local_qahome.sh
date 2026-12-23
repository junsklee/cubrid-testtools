#!/bin/bash
# A local QAHome for tests, on the database that make_qaresu.sh created.
#
#   local_qahome.sh build | start | stop | status | url
#
# Everything that names another machine in QAHome's settings is replaced, so this instance cannot reach production:
# the database, the message broker, single sign-on, JIRA, Jenkins, build store, monitors.
#
# Needs (environment or local.env):
#   QDR_QAHOME_SRC     QAHome source tree (qaresult_enhance)
#   QDR_TOMCAT         Tomcat 8.5 (only read)
#   QDR_EXTRA_LIB      directory with the jars that QAHome's ant build downloads (xalan, serializer, dom4j)
#   QDR_QAHOME_DIR     where the instance goes
#   QDR_QAHOME_PORT    HTTP port on 127.0.0.1 (the next port is Tomcat's shutdown port)
#   QDR_DB_URL         JDBC URL of the test database, without a charset
#   QDR_BROKER_URL     tcp://... of the local message broker
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -f "${QDR_LOCAL_ENV:-$here/local.env}" ] && . "${QDR_LOCAL_ENV:-$here/local.env}"
: "${QDR_QAHOME_DIR:?}" "${QDR_QAHOME_PORT:?}"
inst=$QDR_QAHOME_DIR
port=$QDR_QAHOME_PORT
java_home=${JAVA_HOME:-/usr/lib/jvm/java-1.8.0}

alive() { local p; p=$(cat "$inst/tomcat.pid" 2>/dev/null) && [ -n "$p" ] && kill -0 "$p" 2>/dev/null; }

build() {
    local q=$QDR_QAHOME_SRC root=$inst/webapps/qaresult
    : "${QDR_TOMCAT:?}" "${QDR_EXTRA_LIB:?}" "${QDR_DB_URL:?}" "${QDR_BROKER_URL:?}"
    case "$QDR_DB_URL" in *127.0.0.1*|*localhost*) ;; *) echo "QDR_DB_URL is not local" >&2; exit 2;; esac
    case "$QDR_BROKER_URL" in *127.0.0.1*|*localhost*) ;; *) echo "QDR_BROKER_URL is not local" >&2; exit 2;; esac
    alive && { echo "running; stop it first" >&2; exit 2; }
    mkdir -p "$inst"/{conf,logs,temp,work,webapps,files}
    rm -rf "$root"
    mkdir -p "$root/WEB-INF/classes" "$root/WEB-INF/lib"
    find "$q/src/java" -name '*.java' > "$inst/temp/sources.txt"
    "$java_home/bin/javac" -nowarn -encoding UTF-8 -source 1.8 -target 1.8 \
        -cp "$(ls "$q"/lib/common/*.jar "$q"/lib/build/*.jar "$q"/lib/jfreechart/*.jar "$QDR_EXTRA_LIB"/*.jar | tr '\n' ':')" \
        -d "$root/WEB-INF/classes" @"$inst/temp/sources.txt" 2>&1 | grep -vE '^Note:|^warning: \[options\]|^1 warning' || true
    cp -a "$q/src/conf/." "$q/src/sqlmap/." "$root/WEB-INF/classes/"
    (cd "$q/src/java" && find . -type f ! -name '*.java' -exec cp --parents {} "$root/WEB-INF/classes/" \;)
    rsync -a --exclude 'WEB-INF/classes/' --exclude 'WEB-INF/lib/' "$q/web/" "$root/"
    ls "$q"/lib/common/*.jar "$q"/lib/build/*.jar "$q"/lib/jfreechart/*.jar "$QDR_EXTRA_LIB"/*.jar \
        | grep -vE '/(easymock|junit|servlet-api|spring-mock|dbunit)[^/]*\.jar$' | xargs -I{} cp {} "$root/WEB-INF/lib/"

    QDR_ROOT=$root QDR_INST=$inst python3 - <<'PY'
import io, os, re
root, inst, port = os.environ['QDR_ROOT'], os.environ['QDR_INST'], os.environ['QDR_QAHOME_PORT']
def edit(name, f, enc='latin-1'):
    p = os.path.join(root, 'WEB-INF/classes', name)
    s = io.open(p, encoding=enc, newline='').read().replace('\r\n', '\n')
    io.open(p, 'w', encoding=enc, newline='').write(f(s))
def setkey(s, k, v):
    s, n = re.subn(r'(?m)^%s\s*=.*$' % re.escape(k), lambda m: '%s=%s' % (k, v), s)
    return s if n else s.rstrip('\n') + '\n%s=%s\n' % (k, v)
def datasource(s):
    s = setkey(s, 'url', os.environ['QDR_DB_URL'] + '?charset=utf8')
    s = setkey(s, 'username', 'dba')
    return setkey(s, 'password', '')
def constants(s):
    s = s.replace('/home/qahome/', inst + '/files/')
    out = []
    for line in s.split('\n'):
        k = line.split('=', 1)[0].strip()
        if '=' in line and not line.startswith('#') and re.search(r'\d+\.\d+\.\d+\.\d+|cubrid\.org|navercorp|https?://', line):
            line = '%s=http://127.0.0.1:9/' % k          # nothing listens there
        out.append(line)
    s = '\n'.join(out)
    s = setkey(s, 'activemq_url', 'failover:(%s)?timeout=5000&maxReconnectAttempts=2' % os.environ['QDR_BROKER_URL'])
    s = setkey(s, 'baseUrl', 'http://127.0.0.1:%s/' % port)
    s = setkey(s, 'internal_port', port)
    s = setkey(s, 'mailReceiverList', 'nobody@localhost|nobody')
    s = setkey(s, 'mailFrom', 'nobody@localhost|nobody')
    s = setkey(s, 'ai.pr.test.docker.worker.ips', '127.0.0.1:9')
    s = setkey(s, 'default_ssh_pwd', 'not-used')
    # the rerun button is on (production sets the address its consumers reach)
    s = setkey(s, 'rerun.feedback.url', 'http://127.0.0.1:%s/qaresult/rerun.nhn' % port)
    return setkey(s, 'sso_yn', 'n')
edit('datasource/sql-map-qaresult.properties', datasource)
edit('constant.properties', constants)
# no loops at start: they collect result files of other suites
edit('applicationContext-bo.xml', lambda s: re.sub(r' init-method="(executeWithLoop|warmUp)"', '', s), 'utf-8')
edit('log4j.xml', lambda s: re.sub(r'(<param name="File" value=")[^"]*(")', lambda m: m.group(1) + inst + '/logs/web.log' + m.group(2), s), 'utf-8')
left = [l for l in io.open(os.path.join(root, 'WEB-INF/classes/constant.properties'), encoding='latin-1')
        if re.search(r'192\.168\.|cubrid\.org', l) and not l.startswith('#')]
if left:
    raise SystemExit('production addresses left: %r' % left)
PY

    # the error page names its cause
    sed -i -e '3a <%@ taglib prefix="ww" uri="/webwork"%>' \
        -e 's#^\(\s*\)${message}#\1${message}<pre id="cause"><ww:property value="exceptionStack"/></pre>#' "$root/WEB-INF/jsp/error.jsp"

    cp -a "$QDR_TOMCAT/conf/." "$inst/conf/"
    QDR_INST=$inst python3 - <<'PY'
import io, os, re
p = os.environ['QDR_INST'] + '/conf/server.xml'; port = int(os.environ['QDR_QAHOME_PORT'])
t = io.open(p, encoding='utf-8').read()
t = re.sub(r'<!--.*?-->', '', t, flags=re.S)
t, a = re.subn(r'<Server port="-?\d+"', '<Server port="%d"' % (port + 1), t, count=1)
t, b = re.subn(r'<Connector port="\d+"(\s+address="[^"]*")?(\s+protocol="HTTP/1\.1")',
               r'<Connector port="%d" address="127.0.0.1"\2' % port, t, count=1)
if a != 1 or b != 1 or 'AJP' in t:
    raise SystemExit('unexpected server.xml')
io.open(p, 'w', encoding='utf-8').write(t)
PY
    echo "built $(find "$root/WEB-INF/classes" -name '*.class' | wc -l) classes in $root"
}

start() {
    alive && { echo "already running"; return; }
    [ -d "$inst/webapps/qaresult/WEB-INF/classes" ] || build
    : > "$inst/logs/catalina.out"
    CATALINA_BASE=$inst CATALINA_HOME=$QDR_TOMCAT CATALINA_PID=$inst/tomcat.pid CATALINA_OUT=$inst/logs/catalina.out \
        JAVA_HOME=$java_home JAVA_OPTS="-Xms128m -Xmx640m -Dfile.encoding=UTF-8" LC_ALL=C.UTF-8 \
        "$QDR_TOMCAT/bin/catalina.sh" start > "$inst/logs/start.out" 2>&1 < /dev/null
    local i
    for i in $(seq 1 90); do
        grep -q 'Server startup in' "$inst/logs/catalina.out" && { echo "http://127.0.0.1:$port/qaresult/"; return; }
        alive || { echo "Tomcat ended, see $inst/logs/catalina.out" >&2; exit 1; }
        sleep 1
    done
    echo "no start after 90 s, see $inst/logs/catalina.out" >&2; exit 1
}

stop() {
    alive || { echo "not running"; return; }
    local p i; p=$(cat "$inst/tomcat.pid")
    kill "$p"
    for i in $(seq 1 30); do kill -0 "$p" 2>/dev/null || break; sleep 1; done
    kill -0 "$p" 2>/dev/null && kill -9 "$p"
    rm -f "$inst/tomcat.pid"
    echo "stopped"
}

export QDR_QAHOME_PORT QDR_DB_URL QDR_BROKER_URL
case "$1" in
    build) build;;
    start) start;;
    stop) stop;;
    status) if alive; then echo "running, pid $(cat "$inst/tomcat.pid"), http://127.0.0.1:$port/qaresult/"; else echo "not running"; fi;;
    url) echo "http://127.0.0.1:$port/qaresult";;
    *) sed -n '2,4p' "$0"; exit 2;;
esac
