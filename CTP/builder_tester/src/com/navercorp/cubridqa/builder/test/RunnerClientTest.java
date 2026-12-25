package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.BuilderClient;
import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.qahome.RunnerConfig;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The runner's Builder calls (BuilderClient) against a fake Builder, and the checks of its configuration
 * (RunnerConfig): a bad value stops the run before anything is written.
 */
public class RunnerClientTest {
    private static int checks;
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    public static void main(String[] args) throws Exception {
        client();
        config();
        System.out.println("RunnerClientTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ BuilderClient

    static void client() throws Exception {
        AtomicReference<String> lastBody = new AtomicReference<>();
        AtomicReference<String> lastQuery = new AtomicReference<>();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/shell-plan", ex -> {
            JSONObject b = new JSONObject(body(ex));
            lastBody.set(b.toString());
            if (!b.getString("tcCommit").matches("[0-9a-f]{40}")) {
                send(ex, 400, new JSONObject().put("status", "error").put("message", "tcCommit must be 40 hex digits"));
            } else {
                send(ex, 200, new JSONObject().put("run", new JSONArray().put("shell/a/cases/a.sh"))
                    .put("skippedByMacro", new JSONArray()).put("skippedByList", new JSONArray()).put("tcCommit", b.getString("tcCommit")));
            }
        });
        s.createContext("/build", ex -> {
            JSONObject b = new JSONObject(body(ex));
            lastBody.set(b.toString());
            if (b.getJSONArray("tests").length() == 0) {
                send(ex, 400, new JSONObject().put("status", "error").put("message", "no tests"));
            } else {
                send(ex, 200, new JSONObject().put("status", "accepted").put("taskId", "req_1"));
            }
        });
        s.createContext("/results", ex -> {
            String q = ex.getRequestURI().getRawQuery();
            lastQuery.set(q);
            if (q.contains("taskId=bad")) {
                send(ex, 500, new JSONObject().put("status", "error").put("message", "disk"));
                return;
            }
            if (q.contains("taskId=gap")) {
                send(ex, 200, new JSONObject().put("taskId", "gap").put("state", "running")
                    .put("entries", new JSONArray().put(new JSONObject().put("test", "x"))).put("next", 9).put("more", false));
                return;
            }
            int after = Integer.parseInt(q.replaceAll(".*after=(\\d+).*", "$1"));
            JSONArray all = new JSONArray().put(new JSONObject().put("test", "t1")).put(new JSONObject().put("test", "t2"))
                .put(new JSONObject().put("end", "done").put("message", "all ran"));
            JSONArray page = new JSONArray();
            int upTo = Math.min(all.length(), after + 2);
            for (int i = after; i < upTo; i++) page.put(all.get(i));
            JSONObject a = new JSONObject().put("taskId", "req_1").put("state", upTo == 3 ? "done" : "running")
                .put("entries", page).put("next", upTo).put("more", upTo < 3 && after > 0);
            if (upTo < 3) a.put("testers", new JSONArray().put(new JSONObject().put("node", "n1").put("results", 2)));
            send(ex, 200, a);
        });
        s.createContext("/testers", ex -> {
            lastQuery.set(ex.getRequestURI().getRawQuery());
            send(ex, 200, new JSONObject().put("testers", new JSONObject()
                .put("10.0.0.1:8090", new JSONObject().put("status", "healthy").put("regression", new JSONObject().put("diskOk", true)
                    .put("cores", new JSONObject().put("ok", false).put("problem", "piped to systemd-coredump"))))
                .put("10.0.0.2:8090", new JSONObject().put("error", "java.net.ConnectException"))));
        });
        s.createContext("/queue/remove", ex -> {
            String id = new JSONObject(body(ex)).getString("taskId");
            if (id.equals("req_1")) send(ex, 200, new JSONObject().put("status", "cancelled"));
            else send(ex, 404, new JSONObject().put("status", "not_found"));
        });
        s.createContext("/pkg/", ex -> {
            int code = ex.getRequestURI().getPath().endsWith("there.tar.gz") ? 200 : 404;
            ex.sendResponseHeaders(code, -1);
            ex.close();
        });
        s.start();
        String base = "http://127.0.0.1:" + s.getAddress().getPort();
        try {
            BuilderClient c = new BuilderClient(base + "/", 2_000, 5_000);
            check(c.url().equals(base), "a trailing slash is dropped");

            JSONObject plan = c.plan(COMMIT, "LINUX_NOT_SUPPORTED", "shell/config/x.conf", Collections.singletonList("shell/_25_unstable"), null);
            check(plan.getJSONArray("run").length() == 1, "plan: the cases");
            JSONObject sent = new JSONObject(lastBody.get());
            check(sent.getString("excludeMacro").equals("LINUX_NOT_SUPPORTED") && sent.getJSONArray("extraExcludes").getString(0).equals("shell/_25_unstable"),
                "plan: macro, list and extra excludes are sent: " + sent);
            try {
                c.plan("nope", "", "", Collections.emptyList(), null);
                check(false, "plan of a bad commit throws");
            } catch (BuilderClient.Refused e) {
                check(e.permanent() && e.getMessage().contains("40 hex"), "plan of a bad commit: a permanent refusal with the Builder's reason: " + e.getMessage());
            }

            check(c.submit(new JSONObject().put("tests", new JSONArray().put("a"))).equals("req_1"), "submit: the taskId");
            try {
                c.submit(new JSONObject().put("tests", new JSONArray()));
                check(false, "a refused request throws");
            } catch (BuilderClient.Refused e) {
                check(e.code == 400, "a refused request: HTTP 400");
            }

            BuilderClient.Page p1 = c.results("req_1", 0, 100);
            check(p1.entries.size() == 2 && p1.numbers.equals(Arrays.asList(1, 2)) && p1.next == 2 && p1.end == null && !p1.over(),
                "results: a page with numbers, not over");
            check(p1.testers != null && p1.testers.length() == 1, "results: the testers while held");
            check(lastQuery.get().contains("waitMs=100"), "results: waitMs is sent");
            BuilderClient.Page p2 = c.results("req_1", 2, 0);
            check(p2.entries.isEmpty() && p2.end != null && "done".equals(p2.end.getString("end")) && p2.over() && p2.next == 3,
                "results: the end entry is apart, not a result; the request is over");
            BuilderClient.Page p3 = c.results("req_1", 1, 0);
            check(p3.entries.size() == 1 && p3.numbers.get(0) == 2 && p3.end != null, "results: a result and the end on one page");
            try {
                c.results("bad", 0, 0);
                check(false, "results of a Builder error throws");
            } catch (BuilderClient.Refused e) {
                check(!e.permanent(), "results: a 500 is a passing trouble");
            }
            try {
                c.results("gap", 0, 0);
                check(false, "a page whose next does not fit throws");
            } catch (BuilderClient.Refused e) {
                check(e.getMessage().contains("next 9"), "results: a page whose next does not fit its entries is refused");
            }

            Map<String, JSONObject> t = c.testers(Arrays.asList("10.0.0.1:8090", "10.0.0.2:8090", "10.0.0.3:8090"));
            check(lastQuery.get().equals("ips=10.0.0.1%3A8090%2C10.0.0.2%3A8090%2C10.0.0.3%3A8090"), "testers: the list is sent: " + lastQuery.get());
            check(BuilderClient.testerProblem(t.get("10.0.0.1:8090")) == null, "testers: a healthy one is usable");
            check(BuilderClient.testerWarning(t.get("10.0.0.1:8090")).contains("FATAL ERROR"), "testers: hidden cores are a warning, not a problem");
            JSONObject noStore = new JSONObject().put("regression", new JSONObject().put("cores", new JSONObject().put("ok", true))
                .put("crashes", new JSONObject().put("ok", false).put("problem", "cannot write to /home/qa/ERROR_BACKUP")));
            check(BuilderClient.testerProblem(noStore) == null && BuilderClient.testerWarning(noStore).contains("cannot write to"),
                "testers: crash archives that cannot be kept are a warning: " + BuilderClient.testerWarning(noStore));
            check(BuilderClient.testerProblem(t.get("10.0.0.2:8090")).startsWith("does not answer"), "testers: one that does not answer");
            check(BuilderClient.testerProblem(t.get("10.0.0.3:8090")) != null, "testers: one the Builder did not report");
            check(BuilderClient.testerProblem(new JSONObject().put("status", "healthy")).contains("without regression"), "testers: an old tester");
            check(BuilderClient.testerProblem(new JSONObject().put("regression", new JSONObject().put("diskOk", false)
                .put("workDirFreeMb", 10).put("diskFreeMinMb", 1024))).contains("10 MB"), "testers: a full disk");
            check(BuilderClient.testerProblem(new JSONObject().put("status", "degraded").put("regression", new JSONObject())).contains("degraded"),
                "testers: not healthy");

            check(c.remove("req_1"), "remove: a running request is cancelled");
            check(!c.remove("req_9"), "remove: an unknown one is no error");

            check(c.packageProblem(base + "/pkg/there.tar.gz") == null, "package: HEAD 200");
            check("HTTP 404".equals(c.packageProblem(base + "/pkg/gone.tar.gz")), "package: HEAD 404");
            check(c.packageProblem("http://127.0.0.1:1/x.tar.gz") != null, "package: no server");
        } finally {
            s.stop(0);
        }
        try {
            new BuilderClient("http://127.0.0.1:1", 1_000, 1_000).results("req_1", 0, 0);
            check(false, "a Builder that is away throws");
        } catch (BuilderClient.Refused e) {
            check(false, "a Builder that is away is no refusal");
        } catch (IOException e) {
            check(true, "a Builder that is away: an IOException to wait on");
        }
        try {
            new BuilderClient("http://x/;rm -rf");
            check(false, "a bad Builder address throws");
        } catch (IllegalArgumentException e) {
            check(true, "a bad Builder address is refused");
        }
    }

    // ------------------------------------------------------------------ RunnerConfig

    static Properties conf() {
        Properties p = new Properties();
        p.setProperty("builder_url", "http://192.168.2.154:8089");
        p.setProperty("testers", "192.168.2.154:8090, 192.168.2.155:8090");
        p.setProperty("feedback_db_host", "db");
        p.setProperty("feedback_db_port", "33000");
        p.setProperty("feedback_db_name", "qaresu");
        p.setProperty("feedback_db_user", "dba");
        p.setProperty("feedback_db_pwd", "secret-pwd");
        p.setProperty("case_env.TEST_BIG_SPACE", "/home/qa/big_space");
        return p;
    }

    static Map<String, String> env() {
        Map<String, String> e = new HashMap<>();
        e.put("BUILD_ID", "11.5.0.3390-d0cfb4d");
        e.put("BUILD_SCENARIOS", "shell_debug");
        e.put("url", "http://store/CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64-debug.tar.gz");
        e.put("MSG_ID", "261223-193000-012-000001");
        e.put("TC_PIN_BRANCH", "develop");
        e.put(RunnerConfig.TC_PIN_VAR, COMMIT);
        e.put("CTP_HOME", "/home/qa/CTP");
        return e;
    }

    static void config() throws IOException {
        RunnerConfig c = RunnerConfig.of(conf(), env());
        check(c.buildType().equals("debug") && c.testers.size() == 2, "config: shell_debug is a debug build; two testers");
        check(c.runDir().getPath().equals("/home/qa/CTP/result/shell_docker/261223-193000-012-000001"), "config: the run's directory " + c.runDir());
        check(c.infraMaxTries == 4 && c.aloneBudgetMinutes == 240 && c.infraWaitMinutes == 120 && c.aloneMaxPerTester == 1
            && c.repeats == 2 && !c.aloneTimeouts && c.extraExcludes.equals(Collections.singletonList("shell/_25_unstable")), "config: the defaults of section 4");
        check(!c.toString().contains("secret-pwd"), "config: no password in its text");
        check(c.toString().contains("a failed case again 2 time(s), a timeout never, 60 minutes for a case (3 times what it usually takes, if that is more, 120 at most), at once on a tester as many as it takes"),
            "config: the values that decide verdicts are in the log " + c);
        JSONObject sent = c.request("k", Collections.singletonList("shell/a.sh"), c.testers, false).getJSONObject("regression");
        check(sent.getInt("caseTimeoutMinutes") == 60 && sent.getInt("caseTimeoutFactor") == 3, "config: the limits are in the request " + sent);
        Properties old = conf();
        old.setProperty("alone_timeouts", "yes");
        old.setProperty("max_per_tester", "16");
        check(RunnerConfig.of(old, env()).toString().contains("a timeout once, 60 minutes for a case (3 times what it usually takes, if that is more, 120 at most), at once on a tester 16,"), "config: ... as they are set");

        JSONObject r = c.request("s1", Arrays.asList("shell/a/cases/a.sh"), c.testers, false);
        JSONObject reg = r.getJSONObject("regression");
        check(r.getString("tcSource").equals("commit") && r.getString("tcCommit").equals(COMMIT) && r.getString("shellTcBranch").equals("develop")
            && r.getJSONArray("officialBuilds").length() == 1 && r.getString("buildType").equals("debug") && !r.has("callbackUrl"),
            "request: one build at the pinned commit, no callback");
        check(QahomeRunner.Timing.of(c).stuckMs == RegressionOptions.of(r).readTimeoutMs() + 60 * 60_000L,
            "request: without a result it is given up an hour after the Builder gave up its last case");
        check(reg.getString("run").equals("261223-193000-012-000001") && reg.getString("key").equals("s1") && !reg.has("maxPerTester")
            && !reg.has("testerMaxTests") && !reg.has("coreExcludes")
            && reg.getJSONObject("caseEnv").getString("TEST_BIG_SPACE").equals("/home/qa/big_space"),
            "request: run and key, no limits by default, caseEnv: " + reg);
        JSONObject alone = c.request("s2", Arrays.asList("x"), c.testers, true).getJSONObject("regression");
        check(alone.getInt("maxPerTester") == 1 && alone.getInt("testerMaxTests") == 4, "request alone: one per tester, few tests of anybody there");
        Properties loud = conf();
        loud.setProperty("alone_tester_max_tests", "0");
        check(!RunnerConfig.of(loud, env()).request("s2", Arrays.asList("x"), c.testers, true).getJSONObject("regression").has("testerMaxTests"),
            "request alone: alone_tester_max_tests=0 sets no limit");
        coreExcludes();
        cubridConf();
        keys();

        bad("TC_PIN_ERROR", "1", "TC_PIN_ERROR");
        bad(RunnerConfig.TC_PIN_VAR, "", RunnerConfig.TC_PIN_VAR + " is not set");
        bad(RunnerConfig.TC_PIN_VAR, "e027a9fb", "not valid");
        bad("BUILD_SCENARIOS", "sql", "BUILD_SCENARIOS");
        bad("url", "http://store/CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64.rpm", "url");
        bad("MSG_ID", "../x", "MSG_ID");
        bad("BUILD_ID", "11.5.0.3390-d0cfb4d;x", "BUILD_ID");
        badConf("testers", "", "testers");
        badConf("testers", "host:8090,evil host", "testers");
        badConf("builder_url", "ftp://x", "builder_url");
        badConf("infra_max_tries", "0", "infra_max_tries");
        badConf("alone_timeouts", "maybe", "alone_timeouts");
        badConf("feedback_db_host", "", "feedback_db_host");
        badConf("case_env.lower", "x", "case_env.lower");
        badConf("default.cubrid.a b", "1", "default.cubrid.a b");
        badConf("default.broker1.A", "1'; id", "default.broker1.A");

        Map<String, String> e = env();
        e.remove("url");
        e.put("BUILD_URLS", "http://store/p.tar.gz");
        check(RunnerConfig.of(conf(), e).packageUrl.equals("http://store/p.tar.gz"), "config: BUILD_URLS when url is not set");
        // as the producer's daily messages have it
        e.put("url", "http://192.0.2.1:8080/REPO_ROOT/store_01/11.4.0.1712-33bde29/drop/CUBRID-11.4.0.1712-33bde29-Linux.x86_64-debug.sh");
        check(RunnerConfig.of(conf(), e).packageUrl.equals(
            "http://192.0.2.1:8080/REPO_ROOT/store_01/11.4.0.1712-33bde29/drop/CUBRID-11.4.0.1712-33bde29-Linux.x86_64-debug.tar.gz"),
            "config: the installer's name stands for the package beside it: " + RunnerConfig.of(conf(), e).packageUrl);
        Properties p = conf();
        p.setProperty("max_per_tester", "12");
        check(RunnerConfig.of(p, env()).request("s1", Arrays.asList("x"), Arrays.asList("a:1"), false).getJSONObject("regression").getInt("maxPerTester") == 12,
            "request: max_per_tester");
    }

    /** The lines of CTP's template for CUBRID's configuration files go with every request; its other default.* lines do not. */
    static void cubridConf() {
        check(!RunnerConfig.of(conf(), env()).request("s1", Arrays.asList("x"), Arrays.asList("a:1"), false).getJSONObject("regression").has("cubridConf"),
            "CUBRID's settings: none by default");
        Properties p = conf();
        String[] lines = {"cubrid.cubrid_port_id=1568", "ha.ha_port_id=19909", "broker1.BROKER_PORT=10090", "broker1.APPL_SERVER_SHM_ID=10090",
            "broker2.BROKER_PORT= 13091 ", "brokercommon.ADMIN_LOG_FILE=log/broker/x.log", "cm.cm_port=", "ssh.pwd=never-sent"};
        for (String l : lines) p.setProperty("default." + l.split("=", 2)[0], l.split("=", 2)[1]);
        RunnerConfig c = RunnerConfig.of(p, env());
        JSONObject expected = new JSONObject("{'cubrid':{'cubrid_port_id':'1568'},'ha':{'ha_port_id':'19909'},'broker2':{'BROKER_PORT':'13091'},"
            + "'broker1':{'BROKER_PORT':'10090','APPL_SERVER_SHM_ID':'10090'},'brokercommon':{'ADMIN_LOG_FILE':'log/broker/x.log'}}");
        for (JSONObject r : new JSONObject[] {c.request("s1", Arrays.asList("x"), c.testers, false), c.request("s1", Arrays.asList("x"), c.testers, true)}) {
            JSONObject reg = r.getJSONObject("regression");
            check(reg.getJSONObject("cubridConf").similar(expected), "CUBRID's settings: in the request " + reg);
            check(RegressionOptions.of(new JSONObject().put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d")).put("regression", reg))
                .forTester("shell/a.sh").getJSONObject("cubridConf").similar(expected), "CUBRID's settings: the Builder passes them on");
            check(!r.toString().contains("never-sent"), "CUBRID's settings: nothing else of the template");
        }
        check(c.toString().contains("cubrid_port_id=1568") && !c.toString().contains("never-sent"), "CUBRID's settings: in the log " + c);
    }

    /** A key spelled wrong is named, never its value; extra_excludes=none takes the default away. */
    static void keys() throws IOException {
        Properties p = conf();
        p.setProperty("extra_excludes", "none");
        check(RunnerConfig.of(p, env()).extraExcludes.isEmpty(), "extra_excludes=none: nothing more is excluded");
        p.setProperty("extra_excludes", "");
        check(RunnerConfig.of(p, env()).extraExcludes.size() == 1, "extra_excludes empty: the default");
        check(RunnerConfig.of(p, env()).notes.isEmpty(), "keys: no note without a reason " + RunnerConfig.of(p, env()).notes);
        String[] wrong = {"max_per_testr", "default.cubird.cubrid_port_id", "default.ssh.pwd"};
        for (String k : wrong) p.setProperty(k, "secret-pwd");
        List<String> notes = RunnerConfig.of(p, env()).notes;
        check(notes.size() == 1 && !notes.get(0).contains("secret-pwd"), "keys: one note, without values " + notes);
        for (String k : wrong) check(notes.get(0).contains(k), "keys: named: " + k);
        for (int i = 0; i < 30; i++) p.setProperty("x" + i, "1");
        check(RunnerConfig.of(p, env()).notes.get(0).endsWith(" and 13 more"), "keys: a whole foreign file is not listed " + RunnerConfig.of(p, env()).notes);

        Path shipped = null;
        String home = System.getProperty("builder.tester.home");
        for (Path d = Paths.get(home != null ? home : "").toAbsolutePath(); d != null && shipped == null; d = d.getParent()) {
            for (String sub : new String[]{"qahome/conf/shell_docker.conf", "CTP/builder_tester/qahome/conf/shell_docker.conf"}) {
                if (Files.isRegularFile(d.resolve(sub))) shipped = d.resolve(sub);
            }
        }
        if (shipped == null) {
            System.out.println("  - SKIPPED shipped shell_docker.conf check: not found (run with -Dbuilder.tester.home=<builder_tester>)");
            return;
        }
        Set<String> named = new TreeSet<>();
        for (String l : Files.readAllLines(shipped, StandardCharsets.UTF_8)) {
            if (l.matches("#?[a-z_]+=.*")) named.add(l.replaceFirst("^#", "").split("=", 2)[0]);
        }
        check(named.equals(RunnerConfig.KEYS), "keys: the shipped shell_docker.conf names exactly the known ones: " + named + " / " + RunnerConfig.KEYS);
    }

    /** core_exclude_file: sent with every request, without the empty lines that would hide every crash. */
    static void coreExcludes() throws IOException {
        Path f = Files.createTempFile("core_excludes", ".txt");
        try {
            Files.write(f, "css_master_loop\n\n  \nlogpb_.*recovery\n".getBytes(StandardCharsets.UTF_8));
            Properties p = conf();
            p.setProperty("core_exclude_file", f.toString());
            RunnerConfig c = RunnerConfig.of(p, env());
            JSONObject reg = c.request("s1", Arrays.asList("x"), c.testers, false).getJSONObject("regression");
            check(reg.getString("coreExcludes").equals("css_master_loop\nlogpb_.*recovery\n"), "core excludes: sent, empty lines left out: " + reg);
            check(c.notes.size() == 1 && c.notes.get(0).startsWith("2 blank line(s)"), "core excludes: and said so: " + c.notes);
            RegressionOptions o = RegressionOptions.of(new JSONObject().put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d")).put("regression", reg));
            check(o.coreExcludes.equals(c.coreExcludes) && o.key.equals("s1"), "the Builder reads the request as the runner wrote it");
        } finally {
            Files.delete(f);
        }
        badConf("core_exclude_file", f.toString(), "core_exclude_file cannot be read");
    }

    static void bad(String name, String value, String expect) {
        Map<String, String> e = env();
        e.put(name, value);
        try {
            RunnerConfig.of(conf(), e);
            check(false, name + "=" + value + " must stop the run");
        } catch (IllegalArgumentException x) {
            check(x.getMessage().contains(expect), "config refuses " + name + "='" + value + "': " + x.getMessage());
        }
    }

    static void badConf(String key, String value, String expect) {
        Properties p = conf();
        p.setProperty(key, value);
        try {
            RunnerConfig.of(p, env());
            check(false, key + "=" + value + " must stop the run");
        } catch (IllegalArgumentException x) {
            check(x.getMessage().contains(expect), "config refuses " + key + "='" + value + "': " + x.getMessage());
        }
    }

    // ------------------------------------------------------------------ plumbing

    static String body(HttpExchange ex) throws IOException {
        InputStream in = ex.getRequestBody();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void send(HttpExchange ex, int code, JSONObject o) throws IOException {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
    }
}
