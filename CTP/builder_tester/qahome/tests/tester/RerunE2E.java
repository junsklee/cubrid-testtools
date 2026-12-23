import com.navercorp.cubridqa.builder.regression.RerunCase;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * QAHome's rerun button through the whole chain on this machine (check_rerun.sh): a daily run from the message queue,
 * then its failures once more by the button, for a pull request and with the files of a fix, and a rerun that is
 * cancelled. Real: QAHome, CTP's producer, consumer and run_rerun.sh, the runner, the Builder. The testers are
 * fakes; for a rerun they run the case with bash in a directory of its own, with the fix and the log capture put in
 * place by the tester's own code (RerunCase, rerun_case.sh).
 *
 * <p>args: lab.sh labDir dbUrl qahomeUrl qahomeDir build prCommit category
 */
public class RerunE2E {
    static final String DIR = "shell/_qdr/";
    static int failures;
    static String labSh, dbUrl, qahomeUrl, qahomeDir, build, prCommit, category, developCommit;
    static File lab;
    static String cookie;
    static final List<FakeTester> testers = new ArrayList<>();
    /** The daily run: all but these fail there. */
    static final List<String> GOOD = Arrays.asList("ok1", "ok2");

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable t) {
            t.printStackTrace();
            failures++;
        }
        System.out.println(failures == 0 ? "RERUN E2E PASSED" : "RERUN E2E FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    static void run(String[] args) throws Exception {
        labSh = args[0];
        lab = new File(args[1]);
        dbUrl = args[2];
        qahomeUrl = args[3];
        qahomeDir = args[4];
        build = args[5];
        prCommit = args[6];
        category = args[7];
        developCommit = sh("git", "-C", lab + "/git/cubrid-testcases-private-ex.git", "rev-parse", "develop").trim();
        Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
        for (int i = 0; i < 2; i++) {
            FakeTester t = new FakeTester(attempts, 400, (name, attempt, request) -> rerun(request)
                ? (name.equals("faulty") ? "FAULT" : "OK") : GOOD.contains(name) ? "OK" : "NOK");
            t.extra = (name, request, regression) -> {
                if (rerun(request) && !name.equals("faulty")) runCase(t, name, request, regression);
            };
            testers.add(t);
        }
        lab("conf", "testers=" + testers.get(0).node + "," + testers.get(1).node, "infra_wait_minutes=2", "lease_minutes=5",
            "case_timeout_minutes=5", "runner_restart_pause_seconds=1", "tester_wait_minutes=1", "infra_max_tries=2");

        // ---------------------------------------------------------------- the daily run, from the queue to the import
        String msg = field(lab("send", category, build), "MSG_ID (\\S+)");
        lab("consumer", "start");
        waitFor("the daily run", 90, () -> one("select consume_flag from msg_sended where msg_id=?", msg).equals("FINISHED"));
        int main = Integer.parseInt(one("select main_id from shell_main where msg_id=?", msg));
        check(one("select category || ' ' || test_build from shell_main where msg_id=?", msg).equals(category + " " + build), "daily run: shell_main " + main);
        String pin = one("select tc_pin from msg_sended where msg_id=?", msg);
        check(pin.contains("TC_PIN_CUBRID_TESTCASES_PRIVATE_EX:" + developCommit) && pin.contains("TC_PIN_STATE:final") && pin.contains("TC_PIN_BRANCH:develop"),
            "daily run: the consumer read the testcase pin table and recorded it");
        String verifyMain = one("select id from verify_main where src_tb='shell_main' and src_id=?", String.valueOf(main));
        check(!verifyMain.isEmpty(), "daily run: imported as verify_main " + verifyMain);
        Map<String, String> items = new TreeMap<>();
        for (String[] r : rows("select sce_id, id from verify_item where main_id=" + verifyMain)) items.put(r[0].replaceAll(".*/|\\.sh$", ""), r[1]);
        check(items.keySet().toString().equals("[broken, faulty, gone, inpr, later, slow, still]"), "daily run: QAHome lists its failures: " + items.keySet());

        // ---------------------------------------------------------------- the button, a pull request and a fix at once
        login();
        String page = http("GET", "showFailResult.nhn?m=showFailVerifyItem&statid=" + main + "&srctb=shell_main&failType=" + category, null);
        check(page.contains("still.sh") && page.contains("[rerun]"), "the failure page offers [rerun] (" + page.length() + " characters)");
        JSONObject asked = json(http("POST", "rerun.nhn?m=requestRerun", "scope=SELECTED&verifyItemIds="
            + String.join(",", items.get("later"), items.get("still"), items.get("broken"), items.get("inpr"), items.get("faulty"))));
        check(asked.optBoolean("success") && asked.optInt("count") == 5, "the button takes the request: " + asked);
        int normal = asked.getInt("batchId");
        int pr = batch(verifyMain, "PR", "refs/pull/7/head", prCommit, new String[][] {{items.get("inpr"), "inpr", null}, {items.get("gone"), "gone", null}});
        String fixed = "right answer of broken\n";
        int fix = fix(items.get("broken"), "broken", DIR + "broken/cases/broken.answer", fixed);
        int fixBatch = batch(verifyMain, "FIX", null, developCommit, new String[][] {{items.get("broken"), "broken", String.valueOf(fix)}});
        String sent = lab("producer");
        check(sent.split("cloned from " + msg + " \\(the run's own message\\)", -1).length == 4, "the producer sends the three requests, cloned from the run's own message:\n" + sent.trim());
        // the runner dies in the first of them: the script starts it again and it goes on from its ledger
        waitFor("a case of request " + normal + " at a tester", 60, () -> ran("rerun_" + normal + "_") > 0);
        check(sh("bash", "-c", "pkill -9 -f '[q]ahome_runner.jar rerun' && echo killed").contains("killed"), "the runner's java killed with SIGKILL");
        for (int b : new int[] {normal, pr, fixBatch}) {
            waitFor("request " + b, 90, () -> one("select status from verify_rerun_batch where id=?", String.valueOf(b)).matches("DONE|ERROR|CANCELLED"));
        }
        batchEnded(normal, "[broken FAIL, faulty ERROR, inpr FAIL, later PASS, still FAIL]", developCommit);
        batchEnded(pr, "[gone ERROR, inpr PASS]", prCommit);
        batchEnded(fixBatch, "[broken PASS]", developCommit);
        String runnerLog = log(normal, "harness/harness.log") + log(normal, "runner.log");
        check(runnerLog.contains("runner: start 2") && runnerLog.contains("runner: exit status 0"), "request " + normal + ": the runner was started again and ended well");
        check(message(normal, "faulty").contains("not tested") && message(normal, "faulty").contains("docker run failed"),
            "a system fault is an ERROR that names it: " + message(normal, "faulty"));
        Set<String> faultyAt = new TreeSet<>();
        for (FakeTester t : testers) for (JSONObject r : t.requests) if (rerun(r) && name(r).startsWith("faulty")) faultyAt.add(t.node);
        check(faultyAt.size() == 2, "it was tried on both testers: " + faultyAt);
        check(message(pr, "gone").contains("case not found at pull request #7"), "a case the pull request does not have: " + message(pr, "gone"));

        // what QAHome's page shows of them
        JSONObject cells = json(http("GET", "rerun.nhn?m=rerunStatus&verifyMainId=" + verifyMain, null)).getJSONObject("items");
        check(state(cells, items, "later").equals("PASS") && state(cells, items, "still").equals("FAIL") && state(cells, items, "faulty").equals("ERROR")
            && state(cells, items, "broken").equals("FAIL") && !cells.has(items.get("gone")), "the Rerun column shows the button's request only: " + cells.keySet());
        check(one("select verify_status from verify_item where id=?", items.get("later")).equals("1")
            && one("select auto_verified from verify_rerun where verify_item_id=? and status='PASS'", items.get("later")).equals("Y"), "a pass verifies the open failure");
        check(one("select verify_status from verify_item where id=?", items.get("broken")).equals("0"), "the fix's pass verifies nothing");

        // the case logs behind the links
        String html = cells.getJSONObject(items.get("still")).getString("html");
        String link = field(html, "href=\"([^\"]+case\\.log)\"");
        String caseLog = http("GET", link, null);
        for (String part : new String[] {"==================== how the case ran ====================", "==================== result items ====================",
            "==================== worker log " + "127.0.0.1:", "[TESTCASE] /home/shell/cubrid-testcases-private-ex/" + DIR + "still/cases/still.sh",
            "+ compare_result_between_files out.log still.answer", "still-1 : NOK", "==================== feedback.log ====================",
            "==================== captured files of the cases directory"}) {
            check(caseLog.contains(part), "the case log of still has: " + part);
        }
        String shown = link.replaceAll("case\\.log$", "capture/");
        check(http("GET", shown + "INDEX.tsv", null).contains("out.log") && http("GET", shown + "out.log", null).equals("what still wrote\n"),
            "the file the case removed is kept: " + http("GET", shown + "INDEX.tsv", null).trim().replace('\t', ' '));
        JSONObject detail = json(http("GET", "rerun.nhn?m=rerunDetail&rerunId=" + one("select id from verify_rerun where batch_id=? and sce_id like '%faulty%'", String.valueOf(normal)), null));
        check(detail.optBoolean("success") && !detail.optString("runnerLogUrl").isEmpty() && !http("GET", detail.getString("runnerLogUrl"), null).isEmpty(),
            "the details of the ERROR link to the runner's log: " + detail.optString("runnerLogUrl"));

        // what reached the testers
        List<JSONObject> withFix = requests("rerun_" + fixBatch + "_");
        check(withFix.size() == 1 && withFix.get(0).getJSONObject("regression").getJSONArray("files").getJSONObject(0).getString("path").equals(DIR + "broken/cases/broken.answer"),
            "the fix's file went to the tester with the case");
        List<JSONObject> withPr = requests("rerun_" + pr + "_");
        check(withPr.size() == 1 && withPr.get(0).toString().contains(prCommit), "the pull request's case ran from its commit");
        for (JSONObject r : requests("rerun_" + normal + "_")) {
            check(r.toString().contains(developCommit) && !r.getJSONObject("regression").has("files"), "the button's case ran from the run's commit: " + name(r));
        }

        // ---------------------------------------------------------------- a rerun that is cancelled while it runs
        asked = json(http("POST", "rerun.nhn?m=requestRerun", "verifyItemId=" + items.get("slow")));
        check(asked.optBoolean("success"), "one case by its row's [rerun]: " + asked);
        int slow = asked.getInt("batchId");
        lab("producer");
        waitFor("case slow at a tester", 60, () -> ran("rerun_" + slow + "_") > 0);
        String rerunId = one("select id from verify_rerun where batch_id=?", String.valueOf(slow));
        long t0 = System.currentTimeMillis();
        JSONObject c = json(http("POST", "rerun.nhn?m=rerunCancel", "rerunId=" + rerunId));
        check(c.optBoolean("success"), "Cancel rerun: " + c);
        waitFor("the tester is told to stop", 40, () -> testers.get(0).cancelled.size() + testers.get(1).cancelled.size() > 0);
        waitFor("the runner log of the cancelled rerun", 40, () -> !log(slow, "runner.log").isEmpty());
        System.out.println("        (" + (System.currentTimeMillis() - t0) + " ms after the click)");
        check(one("select status from verify_rerun where id=?", rerunId).equals("CANCELLED"), "the case is cancelled, no verdict");
        waitFor("the consumer is back at its queues", 30, () -> read(new File(lab, "log/consumer.log")).contains("END_RERUN_TIME")
            && !new File(lab, "ctp/common/sched/status/STATUS.TXT").exists());
        check(sh("bash", "-c", "pgrep -f '[q]ahome_runner.jar rerun' || echo none").contains("none"), "no runner is left");
        JSONObject builder = json(get("http://127.0.0.1:" + System.getProperty("builder.port") + "/health"));
        waitFor("the Builder's end of the request", 30, () -> json(get("http://127.0.0.1:" + System.getProperty("builder.port") + "/health")).getInt("activeTasks") == 0);
        check(builder.has("activeTasks"), "the Builder has no request left");

        // ---------------------------------------------------------------- secrets, leftovers
        String everything = sh("bash", "-c", "cat $(find " + qahomeDir + "/webapps/qaresult/test_error/rerun/{" + normal + "," + pr + "," + fixBatch + "," + slow
            + "} -type f) $(find " + lab + "/ctp/result -type f)")
            // start_consumer.sh traces how CTP's init.sh reads common.conf, passwords included: that is so on the VMs too
            + sh("bash", "-c", "grep -vE '^[+]+ (export )?DAILYQA_[A-Z_]*PWD[A-Z_]*=' " + lab + "/log/consumer.log");
        check(!everything.contains("lab-ssh-secret") && !everything.contains("lab-upload-secret"),
            "no password in the published logs, in CTP's result directory, or in what the runs add to the consumer's log");
        String token = field(sh("bash", "-c", "grep -h '^MKEY_RERUN_TOKEN' " + lab + "/ctp/common/sched/result/consumerMsg.info || echo MKEY_RERUN_TOKEN:none"), "MKEY_RERUN_TOKEN:(\\S+)");
        check(token.equals("none") || !everything.contains(token), "the batch's token is in none of them");
        check(sh("bash", "-c", "ls " + lab + "/ctp/result/rerun/batch_*/").contains("results.tsv")
            && !sh("bash", "-c", "ls -d " + lab + "/ctp/result/rerun/batch_*/shell_docker 2>/dev/null || true").contains("shell_docker"), "the runner's work directories are gone");
        String done = one("select count(*) from shell_main where msg_id=?", msg);
        check(done.equals("1") && one("select count(*) from verify_main where src_tb='shell_main' and src_id=?", String.valueOf(main)).equals("1"),
            "the daily run's rows are as they were");
        Files.write(new File(lab, "rerun.properties").toPath(), ("item=" + items.get("still") + "\nbuild=" + build + "\n").getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ the testers

    static boolean rerun(JSONObject request) {
        JSONObject r = request.optJSONObject("regression");
        return r != null && r.optString("run").startsWith("rerun_");
    }

    /** Runs the case with bash, as a container would: its directory from the asked commit, the fix and the capture in place. */
    static void runCase(FakeTester t, String name, JSONObject request, JSONObject regression) {
        try {
            if (name.equals("slow")) {
                for (int i = 0; i < 600 && testers.get(0).cancelled.isEmpty() && testers.get(1).cancelled.isEmpty(); i++) Thread.sleep(100);
                return;
            }
            Path dir = Files.createTempDirectory(new File(lab, "run").toPath(), "case");
            Path root = Files.createDirectories(dir.resolve("cubrid-testcases-private-ex"));
            Path home = Files.createDirectories(dir.resolve("home"));
            Path out = Files.createDirectories(dir.resolve("out"));
            String commit = request.toString().contains(prCommit) ? prCommit : developCommit;
            sh("bash", "-c", "git -C " + lab + "/git/cubrid-testcases-private-ex.git archive " + commit + " | tar x -C " + root);
            JSONObject asked = request.getJSONObject("regression");
            RerunCase.install(asked, out);
            String script = root + "/" + DIR + name + "/cases/" + name + ".sh";
            String console = sh("bash", "-c", "export HOME=" + home + "; cd " + root + "/" + DIR + name + "/cases && bash " + out + "/rerun_case.sh before " + root + " " + script
                + " && sh " + name + ".sh 2>&1; bash " + out + "/rerun_case.sh after");
            regression.put("console", console).put("result", read(new File(root + "/" + DIR + name + "/cases/" + name + ".result")));
            JSONObject capture = RerunCase.captured(out);
            if (capture != null) regression.put("capture", capture);
            sh("rm", "-rf", dir.toString());
        } catch (Exception e) {
            e.printStackTrace();
            regression.put("console", "the check's tester failed: " + e);
        }
    }

    static String name(JSONObject request) {
        return request.optString("testName", request.optString("testKey")).replaceAll(".*/", "");
    }

    static List<JSONObject> requests(String run) {
        List<JSONObject> l = new ArrayList<>();
        for (FakeTester t : testers) for (JSONObject r : t.requests) if (r.optJSONObject("regression") != null
            && r.getJSONObject("regression").optString("run").startsWith(run)) l.add(r);
        return l;
    }

    static int ran(String run) {
        return requests(run).size();
    }

    // ------------------------------------------------------------------ QAHome

    /** A request of the AI fix page, as RerunBatches.createBatch writes it: the page itself needs a GitHub sign-in. */
    static int batch(String verifyMain, String scope, String ref, String sha, String[][] cases) throws Exception {
        try (Connection c = db()) {
            int id;
            try (PreparedStatement st = c.prepareStatement("insert into verify_rerun_batch(verify_main_id, build_id, sce_cat, env_os, env_bit, src_tb, src_id, scope, status,"
                + " token, feedback_url, log_dir, requested_by, tc_ref, tc_sha, ai_pr_id, build_pick) select id, build_id, sce_cat, env_os, env_bit, src_tb, src_id, ?, 'NEW',"
                + " '', ?, './qaresult_en/web/test_error/rerun', 'qdrlab', ?, ?, ?, 'FAILED' from verify_main where id=" + verifyMain)) {
                st.setString(1, scope);
                st.setString(2, qahomeUrl + "/rerun.nhn");
                st.setString(3, ref);
                st.setString(4, sha);
                st.setObject(5, scope.equals("PR") ? 1 : null);
                st.executeUpdate();
            }
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("select max(id) from verify_rerun_batch")) {
                rs.next();
                id = rs.getInt(1);
            }
            for (String[] one : cases) {
                try (PreparedStatement st = c.prepareStatement("insert into verify_rerun(batch_id, verify_item_id, sce_id, status, ai_fix_id) values(?, ?, ?, 'REQUESTED', ?)")) {
                    st.setInt(1, id);
                    st.setInt(2, Integer.parseInt(one[0]));
                    st.setString(3, DIR + one[1] + "/cases/" + one[1] + ".sh");
                    st.setObject(4, one[2] == null ? null : Integer.valueOf(one[2]));
                    st.executeUpdate();
                }
            }
            try (Statement st = c.createStatement()) {
                st.executeUpdate("update verify_rerun_batch set status='REQUESTED' where id=" + id);
            }
            return id;
        }
    }

    static int fix(String item, String name, String path, String content) throws Exception {
        try (Connection c = db()) {
            try (PreparedStatement st = c.prepareStatement("insert into verify_ai_fix(analysis_id, verify_item_id, build_id, case_file, fix_kind, status, outcome, repo, base_branch,"
                + " input_files_json, proposal_json, created_by) values(0, ?, ?, ?, 'answer', 'COMPLETED', 'changed', 'CUBRID/cubrid-testcases-private-ex', 'develop', ?, ?, 'qdrlab')")) {
                st.setInt(1, Integer.parseInt(item));
                st.setString(2, build);
                st.setString(3, DIR + name + "/cases/" + name + ".sh");
                st.setString(4, new JSONArray().put(new JSONObject().put("path", path).put("encoding", "")).toString());
                st.setString(5, new JSONArray().put(new JSONObject().put("path", path).put("content", content)).toString());
                st.executeUpdate();
            }
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("select max(id) from verify_ai_fix")) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    static void batchEnded(int id, String expected, String commit) throws Exception {
        List<String> got = new ArrayList<>();
        for (String[] r : rows("select sce_id, status from verify_rerun where batch_id=" + id + " order by sce_id")) got.add(r[0].replaceAll(".*/|\\.sh$", "") + " " + r[1]);
        String why = "";
        if (!got.toString().equals(expected)) {
            for (String[] r : rows("select sce_id, message from verify_rerun where batch_id=" + id)) why += "\n      " + r[0] + ": " + r[1];
            why += "\n" + log(id, "runner.log") + log(id, "harness/harness.log");
        }
        check(got.toString().equals(expected), "request " + id + ": " + got + why);
        String[] b = rows("select status, node, tc_commit, orig_msg_id from verify_rerun_batch where id=" + id).get(0);
        check(b[0].equals("DONE") && b[1].contains("@") && commit.equals(b[2]), "request " + id + " is " + b[0] + " on " + b[1] + ", testcases " + b[2].substring(0, 10));
    }

    static String message(int batch, String name) throws Exception {
        return one("select message from verify_rerun where sce_id like '%/" + name + ".sh' and batch_id=?", String.valueOf(batch));
    }

    static String log(int batch, String file) throws IOException {
        return read(new File(qahomeDir, "webapps/qaresult/test_error/rerun/" + batch + "/" + file));
    }

    static String state(JSONObject cells, Map<String, String> items, String name) {
        JSONObject c = cells.optJSONObject(items.get(name));
        return c == null ? "none" : c.getString("state");
    }

    static void login() throws Exception {
        try (Connection c = db(); Statement st = c.createStatement()) {
            st.executeUpdate("delete from qauser where emp_no='qdrlab'");
            st.executeUpdate("insert into qauser(id, emp_no, emp_name, email, password, login_yn, login_fail_count) values(900001, 'qdrlab', 'lab', 'lab@localhost', 'lab', 1, 0)");
        }
        HttpURLConnection c = (HttpURLConnection) new URL(qahomeUrl + "/user.nhn?m=login&user_id=qdrlab&pwd=lab").openConnection();
        c.setInstanceFollowRedirects(false);
        c.getResponseCode();
        StringBuilder b = new StringBuilder();
        for (String s : c.getHeaderFields().getOrDefault("Set-Cookie", new ArrayList<>())) b.append(b.length() == 0 ? "" : "; ").append(s.split(";")[0]);
        cookie = b.toString();
        check(c.getResponseCode() == 302 && !cookie.isEmpty(), "login: HTTP " + c.getResponseCode());
    }

    /** path below QAHome's address; body: a form, or null. "" when the answer is not 200. */
    static String http(String method, String path, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(qahomeUrl + "/" + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5_000);
        c.setReadTimeout(60_000);
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        c.setRequestProperty("X-Requested-With", "XMLHttpRequest");
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        return c.getResponseCode() == 200 ? FakeTester.read(c.getInputStream()) : "";
    }

    static String get(String url) throws IOException {
        return FakeTester.read(new URL(url).openStream());
    }

    static JSONObject json(String text) {
        try {
            return new JSONObject(text);
        } catch (RuntimeException e) {
            return new JSONObject().put("notJson", text.length() > 500 ? text.substring(0, 500) : text);
        }
    }

    // ------------------------------------------------------------------ database, processes

    static Connection db() throws Exception {
        Class.forName("cubrid.jdbc.driver.CUBRIDDriver");
        Connection c = DriverManager.getConnection(dbUrl + "?charset=utf-8", "dba", "");
        c.setAutoCommit(true);
        return c;
    }

    static List<String[]> rows(String sql) throws Exception {
        List<String[]> l = new ArrayList<>();
        try (Connection c = db(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                String[] r = new String[n];
                for (int i = 0; i < n; i++) r[i] = rs.getString(i + 1) == null ? "" : rs.getString(i + 1).trim();
                l.add(r);
            }
        }
        return l;
    }

    static int count(String sql) throws Exception {
        return Integer.parseInt(rows(sql).get(0)[0]);
    }

    static String one(String sql, String arg) throws Exception {
        try (Connection c = db(); PreparedStatement st = c.prepareStatement(sql)) {
            st.setString(1, arg);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() && rs.getString(1) != null ? rs.getString(1).trim() : "";
            }
        }
    }

    interface Condition {
        boolean met() throws Exception;
    }

    static void waitFor(String what, int seconds, Condition c) throws Exception {
        long t0 = System.currentTimeMillis();
        while (!c.met()) {
            if (System.currentTimeMillis() - t0 > seconds * 1000L) {
                check(false, "waited " + seconds + " s for " + what);
                throw new IllegalStateException("no " + what);
            }
            Thread.sleep(200);
        }
        System.out.println("        " + what + ": " + (System.currentTimeMillis() - t0) + " ms");
    }

    static String lab(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(Arrays.asList("bash", labSh));
        cmd.addAll(Arrays.asList(args));
        return sh(cmd.toArray(new String[0]));
    }

    static String sh(String... cmd) throws Exception {
        // to a file: a process started in the background keeps the output open
        File out = File.createTempFile("cmd", ".out", new File(lab, "run"));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out).start();
            int rc = p.waitFor();
            String text = read(out);
            if (rc != 0 && cmd[0].equals("bash") && cmd[1].equals(labSh)) check(false, String.join(" ", cmd) + ": exit " + rc + "\n" + text);
            return text;
        } finally {
            out.delete();
        }
    }

    static String read(File f) throws IOException {
        return f.isFile() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
    }

    static String field(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        if (!m.find()) {
            check(false, "no " + regex + " in: " + text);
            return "";
        }
        return m.group(1);
    }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  ok    " : "  WRONG ") + what);
        if (!ok) failures++;
    }
}
