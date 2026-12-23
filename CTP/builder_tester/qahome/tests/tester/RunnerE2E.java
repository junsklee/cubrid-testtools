import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The runner end to end on this machine (check_runner.sh): run_shell_docker.sh with the runner's jar, a real
 * Builder, fake testers, the local CUBRID 9.3 database and the local QAHome's import. A normal run; runs whose
 * runner is killed with SIGKILL mid-run and goes on because the script starts it again, in the consumer's continue
 * mode after the script died too, and with --resume by hand; and the first message once more (nothing new may happen).
 *
 * <p>args: builderPort runScript ctpHome workDir dbUrl qahomeUrl jar tcCommit
 */
public class RunnerE2E {
    static final String BUILD = "11.5.0.9990-0e2e0e2";
    static int failures;
    static String builderUrl, runScript, ctpHome, dbUrl, qahomeUrl, jar, tcCommit;
    static File work;
    static String pkgUrl;
    static final List<FakeTester> testers = new ArrayList<>();

    /** Outcome by the case's name and its attempt in the run: [first attempt, later attempts]. */
    static String outcome(String name, int attempt) {
        switch (name) {
            case "flaky": return attempt == 1 ? "NOK" : "OK";
            case "fail": return "NOK";
            case "core": return "CORE";
            case "fault": return attempt == 1 ? "FAULT" : "OK";
            default: return "OK";
        }
    }

    static final Map<String, String> EXPECTED = new TreeMap<>();
    static {
        for (String c : new String[]{"c1", "c2", "c3", "c4"}) EXPECTED.put(c, "OK/0/N/N");
        EXPECTED.put("flaky", "OK/1/N/N");
        EXPECTED.put("fail", "NOK/1/N/N");
        EXPECTED.put("core", "NOK/0/N/Y");
        EXPECTED.put("fault", "OK/0/N/N");
        EXPECTED.put("mac", "skipped 1");
        EXPECTED.put("listed", "skipped 2");
        EXPECTED.put("u1", "skipped 2");
    }

    static final class FakeTester {
        final HttpServer server;
        final String node;
        volatile long caseMs = 1_200;
        final Map<String, AtomicInteger> attempts;
        final AtomicInteger cases = new AtomicInteger();

        FakeTester(Map<String, AtomicInteger> attempts) throws IOException {
            this.attempts = attempts;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            node = "127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/health", ex -> send(ex, 200, new JSONObject()
                .put("nodeId", node).put("status", "healthy").put("executionMode", "docker")
                .put("concurrency", new JSONObject().put("max", 4).put("maxWhileHeavy", 4).put("maxAfterHeavy", 4).put("activeLimit", 4)
                    .put("running", 0).put("queued", 0))
                .put("capacity", new JSONObject().put("cpu_millicores", 8_000L).put("mem_bytes", 16L << 30)
                    .put("io_read_bytes_per_sec", 500L << 20).put("io_write_bytes_per_sec", 500L << 20).put("iops", 20_000L).put("net_bytes_per_sec", 125L << 20))
                .put("utilization_reserved", new JSONObject().put("cpu_millicores", 0L).put("mem_bytes", 0L).put("io_read_bytes_per_sec", 0L)
                    .put("io_write_bytes_per_sec", 0L).put("iops", 0L).put("net_bytes_per_sec", 0L))
                .put("regression", new JSONObject().put("tester", node).put("diskOk", true).put("cores", new JSONObject().put("ok", true))
                    .put("address", new JSONObject().put("host", "127.0.0.1").put("port", 22).put("user", "qdr")))));
            server.createContext("/test", ex -> {
                JSONObject req = new JSONObject(body(ex));
                String test = req.optString("testName", req.optString("testKey"));
                String name = test.replaceAll(".*/", "").replaceAll("\\.sh$", "");
                String run = req.optJSONObject("regression") == null ? "?" : req.getJSONObject("regression").optString("run");
                int attempt = attempts.computeIfAbsent(run + " " + name, k -> new AtomicInteger()).incrementAndGet();
                cases.incrementAndGet();
                try {
                    Thread.sleep(caseMs);
                } catch (InterruptedException e) {
                    return;
                }
                String o = outcome(name, attempt);
                JSONObject seen = new JSONObject().put("caseRan", true).put("console", "console of " + name + " attempt " + attempt)
                    .put("timedOut", false).put("elapseMs", caseMs).put("exitCode", 0).put("fault", "").put("tester", node)
                    .put("address", new JSONObject().put("host", "127.0.0.1").put("port", 22).put("user", "qdr"));
                JSONObject reply = new JSONObject().put("test", test);
                switch (o) {
                    case "FAULT":
                        reply.put("status", "execution_error").put("message", "System fault: docker run failed")
                            .put("regression", new JSONObject().put("caseRan", false).put("fault", "docker run failed (exit 125)"));
                        break;
                    case "CORE":
                        reply.put("status", "fail").put("regression", seen.put("result", name + "-1 : OK\n : NOK found core file on host 127.0.0.1(AUTO_"
                            + BUILD + "_qdr.tar.gz)\n"));
                        break;
                    default:
                        reply.put("status", "OK".equals(o) ? "pass" : "fail").put("regression", seen.put("result", name + "-1 : " + o + "\n"));
                }
                send(ex, 200, reply);
            });
            server.createContext("/cancel-request", ex -> {
                body(ex);
                send(ex, 200, new JSONObject().put("status", "ok"));
            });
            server.createContext("/finalize-request", ex -> {
                body(ex);
                send(ex, 200, new JSONObject().put("status", "ok"));
            });
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-tester");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable t) {
            t.printStackTrace();
            failures++;
        }
        System.out.println(failures == 0 ? "RUNNER E2E PASSED" : "RUNNER E2E FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    static void run(String[] args) throws Exception {
        builderUrl = "http://127.0.0.1:" + args[0];
        runScript = args[1];
        ctpHome = args[2];
        work = new File(args[3]);
        dbUrl = args[4];
        qahomeUrl = args[5];
        jar = args[6];
        tcCommit = args[7];
        HttpServer store = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        store.createContext("/", ex -> {
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        store.start();
        pkgUrl = "http://127.0.0.1:" + store.getAddress().getPort() + "/CUBRID-" + BUILD + "-Linux.x86_64.tar.gz";
        Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
        testers.add(new FakeTester(attempts));
        testers.add(new FakeTester(attempts));
        prepareDb();

        String stamp = String.valueOf(System.currentTimeMillis() % 1_000_000_000L);
        String m1 = "qdr-e2e-" + stamp + "-1";
        String m2 = "qdr-e2e-" + stamp + "-2";
        String m4 = "qdr-e2e-" + stamp + "-4";
        String m5 = "qdr-e2e-" + stamp + "-5";

        // Two at a time: a normal run beside one whose runner alone is killed, then one whose controller dies
        // beside one that is resumed by hand
        both(() -> {
            int rc = start(m1, "", "").waitFor();
            check(rc == 0, "run 1: exit 0 (imported): " + rc + tail(m1));
            rows(m1, "run 1");
        }, () -> {
            // 4. the runner's java dies, run_shell_docker.sh lives: it starts the runner again and tells the owner
            Process p = start(m4, "", "runner_restart_pause_seconds=1\nowner_email=owner@localhost\n");
            midRun(m4, "run 4");
            killRunner(m4, "run 4");
            int rc = p.waitFor();
            check(rc == 0, "run 4: the script starts the runner again, exit 0: " + rc + tail(m4));
            rows(m4, "run 4 after the runner's death");
            String mail = read(new File(work, "mail.txt"));
            check(mail.contains("stopped with work left (runner exit 137)") && mail.contains("needs a look (runner exit 0, started again 1 time(s))")
                && mail.contains("-to owner@localhost") && mail.contains("Outcome: IMPORTED"), "run 4: the owner gets both mails with the report: " + mail);
        });
        both(() -> {
            // 2. the controller dies: runner and script killed with SIGKILL while cases run, then continue mode
            Process p = start(m2, "", "");
            int main2 = midRun(m2, "run 2");
            new ProcessBuilder("kill", "-STOP", String.valueOf(pid(p))).start().waitFor();   // it must not start the runner again first
            killRunner(m2, "run 2");
            p.destroyForcibly().waitFor();
            check(count("select count(*) from verify_main where src_id=? and src_tb='shell_main'", main2) == 0, "run 2: not imported before the kill");
            int rc = start(m2, "YES", "").waitFor();
            check(rc == 0, "run 2 in continue mode: exit 0: " + rc + tail(m2));
            rows(m2, "run 2 after the kill");
            check(log(m2).contains("going on with shell_main " + main2), "run 2: the restarted runner goes on with the same shell_main");
        }, () -> {
            // 5. the runner dies and may not be started again: --resume by hand, without the message's environment
            Process p = start(m5, "", "runner_restarts=0\n");
            midRun(m5, "run 5");
            killRunner(m5, "run 5");
            int rc = p.waitFor();
            check(rc == 137 && log(m5).contains("run_shell_docker.sh --resume " + m5), "run 5: given up, with the command to go on: " + rc);
            rc = start(m5, "--resume", "").waitFor();
            check(rc == 0, "run 5 resumed by hand: exit 0: " + rc + tail(m5));
            rows(m5, "run 5 after --resume");
        });

        // 3. the first message again: nothing new, no second import
        int before = count("select count(*) from shell_items where main_id=?", mainId(m1));
        int casesBefore = testers.get(0).cases.get() + testers.get(1).cases.get();
        int rc = start(m1, "YES", "").waitFor();
        check(rc == 0, "run 1 again: exit 0");
        check(count("select count(*) from shell_items where main_id=?", mainId(m1)) == before
            && testers.get(0).cases.get() + testers.get(1).cases.get() == casesBefore, "run 1 again: no new row, no case run");
        check(count("select count(*) from verify_main where src_id=? and src_tb='shell_main'", mainId(m1)) == 1, "run 1 again: one import");
        store.stop(0);
    }

    private interface Scenario {
        void run() throws Exception;
    }

    private static void both(Scenario... all) throws Exception {
        List<Thread> threads = new ArrayList<>();
        for (Scenario s : all) {
            Thread t = new Thread(() -> {
                try {
                    s.run();
                } catch (Throwable e) {
                    e.printStackTrace();
                    check(false, "a scenario failed: " + e);
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) t.join();
    }

    /** Waits until the run has a few rows, not all; returns its main_id. */
    static int midRun(String msg, String what) throws Exception {
        long t0 = System.currentTimeMillis();
        int main = 0;
        int items = 0;
        while (System.currentTimeMillis() - t0 < 60_000 && items < 3) {
            Thread.sleep(200);
            main = mainId(msg);
            items = main == 0 ? 0 : count("select count(*) from shell_items where main_id=? and is_skipped='0'", main);
        }
        check(items >= 3 && items < 8, what + ": some rows before the kill: " + items);
        return main;
    }

    static long pid(Process p) throws Exception {
        java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
        f.setAccessible(true);
        return f.getLong(p);
    }

    static String read(File f) throws IOException {
        return f.isFile() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
    }

    static String log(String msg) throws IOException {
        return read(new File(work, "logs/" + msg + ".log"));
    }

    /** The rows of a finished run against EXPECTED, its retry log, and QAHome's import. */
    static void rows(String msg, String what) throws Exception {
        int main = mainId(msg);
        check(main > 0, what + ": shell_main " + main);
        Map<String, String> got = new TreeMap<>();
        try (Connection c = db(); PreparedStatement st = c.prepareStatement(
            "select case_file, test_result, retry_count, is_timeout, has_core, is_skipped from shell_items where main_id=?")) {
            st.setInt(1, main);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    String file = rs.getString(1);
                    if (!file.startsWith("cubrid-testcases-private-ex/shell/")) got.put("BAD case_file " + file, "");
                    String name = file.replaceAll(".*/", "").replaceAll("\\.sh$", "");
                    String v = "0".equals(rs.getString(6)) ? rs.getString(2) + "/" + rs.getInt(3) + "/" + rs.getString(4) + "/" + rs.getString(5)
                        : "skipped " + rs.getString(6);
                    if (got.containsKey(name)) v = "TWICE " + got.get(name) + " " + v;
                    got.put(name, v);
                }
            }
        }
        check(got.equals(EXPECTED), what + ": the rows of section 4: " + got);
        List<String> retry = new ArrayList<>();
        try (Connection c = db(); PreparedStatement st = c.prepareStatement("select case_file from shell_retry_log where main_id=?")) {
            st.setInt(1, main);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) retry.add(rs.getString(1).replaceAll(".*/", ""));
            }
        }
        Collections.sort(retry);
        check(retry.toString().equals("[fail.sh, flaky.sh]"), what + ": first failures in shell_retry_log: " + retry);
        try (Connection c = db(); PreparedStatement st = c.prepareStatement(
            "select total_scenario, executed_scenario, skipped_macro, skipped_temp, success_num, fail_num, test_error from shell_main where main_id=?")) {
            st.setInt(1, main);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                String m = rs.getInt(1) + "/" + rs.getInt(2) + "/" + rs.getInt(3) + "/" + rs.getInt(4) + "/" + rs.getInt(5) + "/" + rs.getInt(6) + "/" + String.valueOf(rs.getString(7)).trim();
                check(m.equals("11/8/1/2/6/2/Y"), what + ": shell_main total/executed/macro/temp/success/fail/test_error: " + m);
            }
        }
        check(count("select count(*) from verify_main where src_id=? and src_tb='shell_main'", main) == 1, what + ": imported once (verify_main)");
        int vm = count("select id from verify_main where src_id=? and src_tb='shell_main'", main);
        check(count("select count(*) from verify_item where main_id=?", vm) == 2, what + ": QAHome made 2 verify items (fail, core)");
        String page = get(qahomeUrl + "/viewShellTestResult.nhn?resultType=NOK&shellTestId=" + main);
        int marks = page.split(java.util.regex.Pattern.quote("<span class=\"fail\">[NOK]</span>"), -1).length - 1;
        check(marks == 2, what + ": QAHome's failure page lists 2 cases: " + marks);
    }

    // ------------------------------------------------------------------ the runner

    /** @param mode "", YES (continue mode) or --resume; moreConf: lines for its shell_docker.conf, once per message */
    static Process start(String msg, String mode, String moreConf) throws IOException {
        File conf = new File(work, "conf/" + msg + ".conf");
        conf.getParentFile().mkdirs();
        String host = dbUrl.split(":")[2], port = dbUrl.split(":")[3], name = dbUrl.split(":")[4];
        StringBuilder t = new StringBuilder();
        StringBuilder ips = new StringBuilder();
        for (FakeTester f : testers) ips.append(ips.length() == 0 ? "" : ",").append(f.node);
        t.append("builder_url=").append(builderUrl).append('\n')
            .append("testers=").append(ips).append('\n')
            .append("runner_jar=").append(jar).append('\n')
            // runs side by side: with one state directory, one would take the other for a dead earlier run
            .append("state_dir=").append(new File(work, "state-" + msg)).append('\n')
            .append("feedback_db_host=").append(host).append('\n')
            .append("feedback_db_port=").append(port).append('\n')
            .append("feedback_db_name=").append(name).append('\n')
            .append("feedback_db_user=dba\nfeedback_db_pwd=\n")
            .append("feedback_notice_qahome_url=").append(qahomeUrl).append("/shellImportAction.nhn?main_id=<MAINID>\n")
            .append("infra_wait_minutes=2\nalone_budget_minutes=10\nlease_minutes=5\ncase_timeout_minutes=5\nmax_per_tester=1\n")
            .append("case_env.TEST_BIG_SPACE=/tmp/qdr_big\n").append(moreConf);
        Files.write(conf.toPath(), t.toString().getBytes(StandardCharsets.UTF_8));
        File log = new File(work, "logs/" + msg + ".log");
        log.getParentFile().mkdirs();
        ProcessBuilder pb = new ProcessBuilder("bash", runScript);
        if (!mode.isEmpty()) pb.command().add(mode);
        Map<String, String> env = pb.environment();
        env.put("CTP_HOME", ctpHome);
        env.put("SHELL_DOCKER_CONF", conf.getPath());
        pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        if (mode.equals("--resume")) {
            pb.command().add(msg);
            return pb.start();
        }
        env.put("BUILD_ID", BUILD);
        env.put("BUILD_SCENARIOS", "shell");
        env.put("url", pkgUrl);
        env.put("MSG_ID", msg);
        env.put("TC_PIN_BRANCH", "develop");
        env.put("TC_PIN_CUBRID_TESTCASES_PRIVATE_EX", tcCommit);
        env.remove("TC_PIN_ERROR");
        return pb.start();
    }

    /** SIGKILL to the runner's java, found by its conf file. */
    static void killRunner(String msg, String what) throws Exception {
        String conf = new File(work, "conf/" + msg + ".conf").getPath();
        Process p = new ProcessBuilder("pkill", "-9", "-f", "qahome_runner.jar " + conf).start();
        check(p.waitFor() == 0, what + ": the runner's java killed with SIGKILL");
    }

    static String tail(String msg) {
        try {
            List<String> l = Files.readAllLines(new File(work, "logs/" + msg + ".log").toPath(), StandardCharsets.UTF_8);
            return "\n  " + String.join("\n  ", l.subList(Math.max(0, l.size() - 25), l.size()));
        } catch (IOException e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ database

    static void prepareDb() throws Exception {
        try (Connection c = db()) {
            c.setAutoCommit(true);
            try (PreparedStatement st = c.prepareStatement("select count(*) from cubrid_build where build_id=?")) {
                st.setString(1, BUILD);
                try (ResultSet rs = st.executeQuery()) {
                    rs.next();
                    if (rs.getInt(1) == 0) {
                        try (PreparedStatement ins = c.prepareStatement(
                            "insert into cubrid_build(id, version_id, build_id, build_type, got_time) values(3999, 'RB-11.5.0', ?, 'general', sysdatetime)")) {
                            ins.setString(1, BUILD);
                            ins.executeUpdate();
                        }
                    }
                }
            }
        }
    }

    static Connection db() throws Exception {
        Class.forName("cubrid.jdbc.driver.CUBRIDDriver");
        return DriverManager.getConnection(dbUrl + "?charset=utf-8", "dba", "");
    }

    static int mainId(String msg) throws Exception {
        try (Connection c = db(); PreparedStatement st = c.prepareStatement("select main_id from shell_main where msg_id=?")) {
            st.setString(1, msg);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    static int count(String sql, int id) throws Exception {
        try (Connection c = db(); PreparedStatement st = c.prepareStatement(sql)) {
            st.setInt(1, id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    // ------------------------------------------------------------------ plumbing

    static String get(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5_000);
            c.setReadTimeout(60_000);
            if (c.getResponseCode() != 200) return "";
            return read(c.getInputStream());
        } catch (IOException e) {
            return "";
        }
    }

    static String body(HttpExchange ex) throws IOException {
        return read(ex.getRequestBody());
    }

    static String read(InputStream in) throws IOException {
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
        System.out.println((ok ? "  ok    " : "  WRONG ") + what);
        if (!ok) failures++;
    }
}
