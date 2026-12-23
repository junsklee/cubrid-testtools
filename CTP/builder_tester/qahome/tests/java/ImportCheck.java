import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;

/**
 * Lets a local QAHome import the runs that ReplayRuns wrote, and compares what it makes of them
 * (verify_main, verify_item) with what production made of CTP's rows.
 */
public final class ImportCheck {

    public static void main(String[] args) throws Exception {
        String base = System.getProperty("qahome.url");
        if (!base.startsWith("http://127.0.0.1:")) {
            throw new IllegalStateException("qahome.url must be local: " + base);
        }
        File samples = new File(System.getProperty("samples"));
        List<JSONObject> expectedItems = lines(new File(samples, "verify_items.jsonl"));
        Db.run("delete from verify_item", "delete from verify_main", "delete from verify_assignee_default");
        int id = 1;
        for (String cat : new String[] {"shell", "shell_debug"}) {
            Db.run("insert into verify_assignee_default(id, env_os, env_bit, sce_mcat, sce_cat, assignee, charger) values("
                    + id++ + ", 'linux', '64bits', 'basic', '" + cat + "', 'sjkim', 'sjkim')");
        }
        List<Map<String, Object>> runs = Db.rows(
                "select main_id, msg_id, test_build, category from shell_main where msg_id like 'replay-%' order by test_build, main_id");
        if (runs.isEmpty()) {
            throw new IllegalStateException("no replayed runs in the database");
        }
        Map<String, Integer> seeded = new HashMap<>();
        int bad = 0;
        for (Map<String, Object> run : runs) {
            int old = Integer.parseInt(run.get("msg_id").toString().substring(7));
            JSONObject main = null;
            for (JSONObject o : lines(new File(samples, "run_" + old + ".jsonl"))) {
                main = "verify_main".equals(o.optString("_t")) ? o : main;
            }
            List<JSONObject> expected = new ArrayList<>();
            for (JSONObject o : expectedItems) {
                if (o.getInt("main_id") == main.getInt("id")) {
                    expected.add(o);
                }
            }
            String category = run.get("category").toString();
            if (!seeded.containsKey(category)) {
                seeded.put(category, 1);
                seedPrevious(category, expected);
            }
            String answer = get(base + "/shellImportAction.nhn?main_id=" + run.get("main_id"));
            boolean ok = answer.contains("[Success] Data Import Complete! srcId=" + run.get("main_id"));
            String second = get(base + "/shellImportAction.nhn?main_id=" + run.get("main_id"));
            Map<String, Object> got = Db.rows("select * from verify_main where src_id=? and src_tb='shell_main'", run.get("main_id")).get(0);
            for (String col : got.keySet()) {
                if (!col.equals("id") && !col.equals("src_id")) {
                    bad += differs(category + " " + run.get("test_build") + " verify_main", col, main.opt(col), got.get(col));
                }
            }
            Map<String, Map<String, Object>> items = new HashMap<>();
            for (Map<String, Object> i : Db.rows("select * from verify_item where main_id=?", got.get("id"))) {
                items.put(i.get("sce_id").toString(), i);
            }
            int fields = 0;
            for (JSONObject e : expected) {
                Map<String, Object> i = items.remove(e.getString("sce_id"));
                if (i == null) {
                    System.out.println("DIFFERENT not imported: " + e.getString("sce_id"));
                    bad++;
                    continue;
                }
                for (String col : new String[] {"is_new", "error_type", "verify_status", "retry_count"}) {
                    bad += differs(e.getString("sce_id"), col, e.opt(col), i.get(col));
                    fields++;
                }
            }
            if (!items.isEmpty()) {
                System.out.println("DIFFERENT production does not have: " + items.keySet());
                bad += items.size();
            }
            System.out.println("IMPORT " + old + " " + run.get("main_id") + "  " + category + " " + run.get("test_build") + ": "
                    + (ok ? "success" : "FAILED " + answer.trim()) + ", " + expected.size() + " failures, " + fields
                    + " fields compared, new failures " + got.get("num_new_fail") + "; second call: "
                    + second.replaceAll("<[^>]*>", " ").trim().replaceAll("\\s+", " "));
            bad += ok ? 0 : 1;
        }
        System.out.println(bad == 0 ? "EQUAL" : "DIFFERENT: " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    /** The run before the first sample is not in the samples: rebuild its failures from the old/new marks. */
    private static void seedPrevious(String category, List<JSONObject> first) throws Exception {
        Db.run("insert into verify_main(src_tb, src_id, env_os, env_bit, sce_mcat, sce_cat, imp_kind, build_bit, sce_title, build_id, build_wid, fail_total_num, fail_verified_num, verify_status, test_time, display) values('shell_main', "
                + (category.equals("shell") ? 1 : 2) + ", 'linux', '64bits', 'basic', '" + category
                + "', 1, '64bits', 'before', '11.5.0.1700-0000000', '011005000001700_11.5.0.1700-0000000', 0, 0, 0, sysdatetime, '1')");
        int id = ((Number) Db.rows("select max(id) as id from verify_main").get(0).get("id")).intValue();
        for (JSONObject e : first) {
            if (e.getString("is_new").equals("N")) {
                Db.run("insert into verify_item(main_id, sce_id, verify_status, is_new) values(" + id + ", '" + e.getString("sce_id") + "', 0, 'N')");
            }
        }
    }

    private static List<JSONObject> lines(File f) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
            if (line.contains("verify_")) {
                out.add(new JSONObject(line));
            }
        }
        return out;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setReadTimeout(120_000);
        try (InputStream in = c.getInputStream(); Scanner s = new Scanner(in, "UTF-8").useDelimiter("\\A")) {
            return s.hasNext() ? s.next() : "";
        }
    }

    private static int differs(String what, String col, Object old, Object now) {
        Object a = old == JSONObject.NULL ? null : old;
        boolean same = a == null || now == null ? a == null && now == null
                : now instanceof Timestamp ? Timestamp.valueOf(a.toString()).equals(now)
                : now instanceof Number ? Double.parseDouble(a.toString()) == ((Number) now).doubleValue()
                : a.toString().equals(now.toString());
        if (!same) {
            System.out.println("DIFFERENT " + what + " " + col + ": production " + Db.brief(a) + ", local " + Db.brief(now));
        }
        return same ? 0 : 1;
    }
}
