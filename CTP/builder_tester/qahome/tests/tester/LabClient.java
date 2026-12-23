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
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the checks that drive a lab (lab.sh) share: the lab's commands, QAHome's pages, its database, waiting, counting. */
class LabClient {
    static int failures;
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
