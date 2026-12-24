import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the checks that drive a lab (lab.sh) share: the lab's commands, QAHome's pages, its database, waiting, counting. */
class LabClient {
    /** Where the small cases are. */
    static final String DIR = "shell/_qdr/";
    static int failures;
    static String build;
    static String labSh, dbUrl, qahomeUrl, qahomeDir;
    static File lab;
    static String cookie;

    /** The first five arguments: lab.sh labDir dbUrl qahomeUrl qahomeDir. */
    static void connect(String[] args) {
        labSh = args[0];
        lab = new File(args[1]);
        dbUrl = args[2];
        qahomeUrl = args[3];
        qahomeDir = args[4];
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

    // ------------------------------------------------------------------ QAHome's rerun requests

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

    // ------------------------------------------------------------------ a run's rows

    static int mainId(String msg) throws Exception {
        String id = one("select max(main_id) from shell_main where msg_id=?", msg);
        return id.isEmpty() ? 0 : Integer.parseInt(id);
    }

    static String caseName(String file) {
        return file.replaceAll(".*/", "").replaceAll("\\.sh$", "");
    }

    /** By the case's name: "OK/retry_count/is_timeout/has_core", or "skipped 1" (by macro), "skipped 2" (by a list). */
    static Map<String, String> outcomes(int main) throws Exception {
        Map<String, String> got = new TreeMap<>();
        for (String[] r : rows("select case_file, test_result, retry_count, is_timeout, has_core, is_skipped from shell_items where main_id=" + main)) {
            String v = r[5].equals("0") ? r[1] + "/" + r[2] + "/" + r[3] + "/" + r[4] : "skipped " + r[5];
            if (!r[0].startsWith("cubrid-testcases-private-ex/shell/")) v = "BAD case_file " + r[0] + " " + v;
            String before = got.put(caseName(r[0]), v);
            if (before != null) got.put(caseName(r[0]), "TWICE " + before + " " + v);
        }
        return got;
    }

    /** The cases with a first attempt in shell_retry_log, one name per attempt. */
    static List<String> retried(int main) throws Exception {
        List<String> l = new ArrayList<>();
        for (String[] r : rows("select case_file from shell_retry_log where main_id=" + main)) l.add(caseName(r[0]));
        Collections.sort(l);
        return l;
    }

    /** total/executed/macro/temp/success/fail/test_error, then QAHome's test_rate */
    static String numbers(int main) throws Exception {
        String[] r = rows("select total_scenario, executed_scenario, skipped_macro, skipped_temp, success_num, fail_num, test_error, test_rate from shell_main where main_id=" + main).get(0);
        return String.join("/", Arrays.asList(r).subList(0, 7)) + " " + r[7];
    }

    static int imports(int main) throws Exception {
        return count("select count(*) from verify_main where src_tb='shell_main' and src_id=" + main);
    }

    // ------------------------------------------------------------------ the lab's counter (lab.sh): how often a case ran

    static void resetCounter() throws Exception {
        sh("bash", "-c", "exec 3<>/dev/tcp/$(ip -4 -o addr show docker0 | awk '{sub(\"/.*\", \"\", $4); print $4}')/${QDR_COUNTER_PORT:-31618}"
            + " && printf 'GET /-reset HTTP/1.0\\r\\n\\r\\n' >&3 && cat <&3");
    }

    /** Since the last reset: how often each case asked, so how often it ran. */
    static Map<String, Integer> asked() throws IOException {
        Map<String, Integer> n = new TreeMap<>();
        for (String line : read(new File(lab, "log/hub.log")).split("\n")) {
            String[] w = line.split(" ");
            if (w.length != 4 || !w[0].equals("count")) continue;
            if (w[2].equals("-reset")) n.clear(); else n.put(w[2], Integer.valueOf(w[3]));
        }
        return n;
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

    /** For pkill -f and pgrep -f: the runner of this lab. Another one may be at work in this account. */
    static String runnerPattern() {
        return lab + "/ctp/common/lib/[q]ahome_runner.jar";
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
