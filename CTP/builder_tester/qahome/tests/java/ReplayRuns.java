import com.navercorp.cubridqa.builder.qahome.CaseRow;
import com.navercorp.cubridqa.builder.qahome.QahomeDatabase;
import com.navercorp.cubridqa.builder.qahome.QahomeWriter;
import com.navercorp.cubridqa.builder.qahome.ResultText;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes finished CTP runs apart (their rows as exported from QAHome's database) into what a tester would
 * send, gives that to the runner's classes, and compares the rows that come out with CTP's, field by field.
 *
 * <p>Input: samples/run_*.jsonl, one JSON object per row, "_t" names the table, text as iso-8859-1 bytes.
 * Prints "RUN <old main_id> <new main_id>" for each run, for the import check that follows.
 */
public final class ReplayRuns {

    private static final Pattern TRIMMED =
            Pattern.compile("\n\\*{10} THE CONTENT LENGTH IS(\\d+)\\(TRIMMED\\) \\*{10}\n");
    private static final Pattern BLANK = Pattern.compile(" : NOK blank result - (.*?) - ");
    private static final int HALF = 64 * 1024;

    public static void main(String[] args) throws Exception {
        Db.run("delete from shell_last_pass_snapshot", "delete from shell_last_pass", "delete from shell_items",
                "delete from shell_retry_log", "delete from shell_main", "delete from verify_item", "delete from verify_main",
                "delete from cubrid_build");
        // by build within a category, as they ran; the two categories do not touch each other's rows
        Map<String, List<File>> byCategory = new TreeMap<>();
        File[] files = new File(System.getProperty("samples")).listFiles((d, n) -> n.matches("run_\\d+\\.jsonl"));
        if (files == null || files.length == 0) {
            throw new IllegalStateException("no samples in " + System.getProperty("samples"));
        }
        java.util.Arrays.sort(files);
        for (File f : files) {
            JSONObject main = table(f, "shell_main").get(0);
            byCategory.computeIfAbsent(main.getString("category"), k -> new ArrayList<>()).add(f);
            String build = main.getString("test_build");
            if (Db.rows("select id from cubrid_build where build_id=?", build).isEmpty()) {
                Db.run("insert into cubrid_build(build_id, version_id, build_type, got_time) values('" + build
                        + "', 'RB-11.5.0', 'general', datetime'" + main.getString("start_time") + "')");
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(byCategory.size());
        List<Future<Integer>> results = new ArrayList<>();
        for (List<File> runs : byCategory.values()) {
            results.add(pool.submit(() -> {
                int bad = 0;
                for (File f : runs) {
                    bad += replay(f);
                }
                return bad;
            }));
        }
        int bad = 0;
        for (Future<Integer> r : results) {
            bad += r.get();
        }
        pool.shutdown();
        System.out.println(bad == 0 ? "EQUAL" : "DIFFERENT: " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    private static List<JSONObject> table(File f, String name) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
            if (line.contains("\"_t\":\"" + name + "\"") || line.contains("\"_t\": \"" + name + "\"")) {
                JSONObject o = new JSONObject(line);
                if (name.equals(o.optString("_t"))) {
                    out.add(o);
                }
            }
        }
        return out;
    }

    private static int replay(File f) throws Exception {
        JSONObject main = table(f, "shell_main").get(0);
        List<JSONObject> items = table(f, "shell_items");
        items.sort((a, b) -> Long.compare(a.getLong("item_id"), b.getLong("item_id")));

        List<String> macro = new ArrayList<>();
        List<String> list = new ArrayList<>();
        List<JSONObject> ran = new ArrayList<>();
        for (JSONObject o : items) {
            String skipped = o.getString("is_skipped");
            (skipped.equals("1") ? macro : skipped.equals("2") ? list : new ArrayList<String>()).add(o.getString("case_file"));
            if (skipped.equals("0")) {
                ran.add(o);
            }
        }
        QahomeDatabase db = new QahomeDatabase(new File(System.getProperty("ctp.home"), "common/lib/cubrid_jdbc.jar"),
                Db.URL + "?charset=utf-8", "dba", "");
        QahomeWriter w = new QahomeWriter(db, new QahomeWriter.Run(main.getString("test_build"), main.getString("category"),
                main.getString("os"), main.getString("version"), "replay-" + main.getInt("main_id"), millis(main.getString("start_time"))));
        int id = w.create(ran.size(), macro, list);
        long t0 = System.currentTimeMillis();
        int rebuilt = 0;
        for (int i = 0; i < ran.size(); i++) {
            JSONObject o = ran.get(i);
            String text = new String(o.getString("result_cont").getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            boolean timedOut = "Y".equals(o.getString("is_timeout"));
            String[] parts = split(text, "Y".equals(o.getString("has_core")));
            rebuilt += TRIMMED.matcher(text).find() ? 1 : 0;
            String result = parts[0];
            Date when = new Date();
            Matcher m = BLANK.matcher(result);
            if (m.find()) {
                when = new SimpleDateFormat("EEE MMM dd HH:mm:ss zzz yyyy", Locale.US).parse(m.group(1));
                result = result.replaceAll(" : NOK blank result[^\n]*\n", "");
            }
            if (timedOut) {
                result = result.replaceFirst(" : NOK timeout\n", "");
            }
            long end = i == ran.size() - 1 ? millis(main.getString("end_time")) : millis(o.getString("end_time"));
            ResultText rt = new ResultText(o.getString("case_file"), result, parts[1], timedOut, when);
            w.record(CaseRow.ran(o.getString("case_file"), o.getString("env_node"), o.getLong("elapse_time"), rt, timedOut,
                    o.getInt("retry_count"), end), true);
        }
        long ms = System.currentTimeMillis() - t0;

        int bad = 0;
        Map<String, Object> newMain = Db.rows("select * from shell_main where main_id=?", id).get(0);
        for (String col : newMain.keySet()) {
            if (!col.equals("main_id") && !col.equals("msg_id")) {
                bad += differs("shell_main", main.getString("test_build"), col, main.opt(col), newMain.get(col));
            }
        }
        Map<String, Map<String, Object>> byCase = new HashMap<>();
        for (Map<String, Object> row : Db.rows("select * from shell_items where main_id=?", id)) {
            if (byCase.put((String) row.get("case_file"), row) != null) {
                System.out.println("DIFFERENT two rows for " + row.get("case_file"));
                bad++;
            }
        }
        int fields = 0;
        for (JSONObject o : items) {
            Map<String, Object> row = byCase.remove(o.getString("case_file"));
            if (row == null) {
                System.out.println("DIFFERENT no row for " + o.getString("case_file"));
                bad++;
                continue;
            }
            boolean last = o == ran.get(ran.size() - 1);
            for (String col : row.keySet()) {
                boolean skippedTime = col.equals("end_time") && (last || !o.getString("is_skipped").equals("0"));
                if (!col.equals("main_id") && !col.equals("item_id") && !skippedTime) {
                    bad += differs("shell_items", o.getString("case_file"), col, o.opt(col), row.get(col));
                    fields++;
                }
            }
        }
        if (!byCase.isEmpty()) {
            System.out.println("DIFFERENT rows CTP does not have: " + byCase.keySet());
            bad += byCase.size();
        }
        System.out.println("RUN " + main.getInt("main_id") + " " + id + "  " + main.getString("category") + " "
                + main.getString("test_build") + ": " + items.size() + " rows, " + fields + " fields compared, "
                + rebuilt + " shortened texts, " + (ran.isEmpty() ? 0 : ms / ran.size()) + " ms per case, " + w.count());
        return bad;
    }

    /** {text of x.result, console output} that give the stored text. */
    private static String[] split(String text, boolean core) {
        Matcher m = TRIMMED.matcher(text);
        if (m.find() && m.start() == HALF && text.length() - m.end() == HALF) {
            // the middle is gone: put something of the right length there, with the header and the line about
            // the core if the ends lack them
            int gap = Integer.parseInt(m.group(1)) - 2 * HALF;
            String head = text.substring(0, HALF);
            String tail = text.substring(m.end());
            String mark = ResultText.CONSOLE_HEADER + "\n";
            if (core && !head.contains("NOK found") && !tail.contains("NOK found")) {
                mark = " : NOK found core file\n" + mark;
            }
            if (head.contains(ResultText.CONSOLE_HEADER) || tail.contains(ResultText.CONSOLE_HEADER)) {
                text = head + fill(gap) + tail;
            } else {
                int before = (gap - mark.length()) / 2;
                text = head + fill(before - 1) + "\n" + mark + fill(gap - mark.length() - before) + tail;
            }
        }
        int p = text.indexOf(ResultText.CONSOLE_HEADER + "\n");
        return p < 0 ? new String[] {text, "console output of a passed case"}
                : new String[] {text.substring(0, p), text.substring(p + ResultText.CONSOLE_HEADER.length() + 1)};
    }

    private static String fill(int n) {
        StringBuilder sb = new StringBuilder(Math.max(n, 0));
        while (sb.length() < n) {
            sb.append('.');
        }
        return sb.toString();
    }

    private static long millis(String timestamp) {
        return Timestamp.valueOf(timestamp).getTime();
    }

    private static int differs(String table, String what, String col, Object old, Object now) {
        Object a = old == JSONObject.NULL ? null : old;
        boolean same;
        if (a == null || now == null) {
            same = a == null && now == null;
        } else if (now instanceof Timestamp) {
            same = Timestamp.valueOf(a.toString()).equals(now);
        } else if (now instanceof Float) {
            same = Float.parseFloat(a.toString()) == (Float) now;
        } else if (now instanceof Number) {
            same = Double.parseDouble(a.toString()) == ((Number) now).doubleValue();
        } else {
            same = a.toString().equals(now.toString());
        }
        if (!same) {
            System.out.println("DIFFERENT " + table + " " + what + " " + col + ": CTP " + Db.brief(a) + ", writer " + Db.brief(now));
        }
        return same ? 0 : 1;
    }
}
