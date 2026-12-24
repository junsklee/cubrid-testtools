import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The Java side of check_ctp.sh: compares the rows that CTP's shell runner and ours wrote for the same cases.
 *
 * <pre>
 * import PORT                                  an import page that says "[Success]" to everything (the import is not the subject)
 * finished MSG_ID MINUTES                       waits until the consumer is through with the message
 * show MAIN_ID CASE                            what the database has of a case
 * compare CTP_MAIN_ID OUR_MAIN_ID KNOWN [LOG]  KNOWN: known.txt; LOG: the lab's hub.log, which says how often a case ran
 * </pre>
 *
 * Every column of shell_main, shell_items, shell_retry_log and shell_last_pass counts, but ids, times and names of the
 * machine (java/WriterVsCtp.java compares what the two write of the same results). Text is compared byte by byte, with what must
 * differ taken out ({@link #plain}). With -Dreal=true, for real cases, the console output in it does not count: it is full of times.
 */
public final class CtpCheck {
    private static final String REPO = "cubrid-testcases-private-ex/";
    private static final String NODE = "EnvId=\\S+\\[\\S+@\\S+:\\d+\\]";

    /** What a side has of one case. */
    private static final class Case {
        Map<String, Object> last;
        final Map<String, Map<String, Object>> failed = new TreeMap<>();
        Map<String, Object> pass;
        Map<String, Object> passBefore;
        int runs;

        /** OK or NOK/retry_count/is_timeout/has_core, or why the case was skipped. */
        String outcome() {
            return last == null ? "no row" : outcome(last);
        }

        static String outcome(Map<String, Object> r) {
            String skipped = text(r, "is_skipped");
            return !"0".equals(skipped) ? "skipped " + skipped
                : text(r, "test_result") + "/" + text(r, "retry_count") + "/" + text(r, "is_timeout") + "/" + text(r, "has_core");
        }
    }

    /** A line of known.txt: the outcomes of both sides, or "text", and why. */
    private static final class Known {
        String ctp;
        String ours;
        String why;
        boolean seen;
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("import")) {
            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[1])), 0);
            http.createContext("/", ex -> {
                byte[] b = ("[Success] Data Import Complete! srcId=" + String.valueOf(ex.getRequestURI().getQuery()).replaceAll(".*main_id=", "")).getBytes();
                System.out.println(ex.getRequestURI());
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            http.start();
            return;
        }
        if (args[0].equals("finished")) {
            long end = System.currentTimeMillis() + Integer.parseInt(args[2]) * 60_000L;
            while (!"FINISHED".equals(text(one("select consume_flag from msg_sended where msg_id=?", args[1]), "consume_flag"))) {
                if (System.currentTimeMillis() > end) {
                    System.out.println("the run did not end in " + args[2] + " minutes");
                    System.exit(1);
                }
                Thread.sleep(3000);
            }
            return;
        }
        if (args[0].equals("show")) {
            show(Integer.parseInt(args[1]), args[2]);
            return;
        }
        System.exit(compare(Integer.parseInt(args[1]), Integer.parseInt(args[2]), known(new File(args[3])), args.length > 4 ? new File(args[4]) : null) ? 0 : 1);
    }

    private static void show(int main, String name) throws Exception {
        Case c = cases(main, "", null).get(name);
        if (c == null) throw new IllegalStateException("no row of " + name + " in run " + main);
        java.io.PrintStream out = new java.io.PrintStream(System.out, true, "ISO-8859-1");   // as Db reads it
        List<Map<String, Object>> rows = new ArrayList<>(c.failed.values());
        rows.add(c.last);
        if (c.pass != null) rows.add(c.pass);
        for (Map<String, Object> r : rows) {
            Map<String, Object> other = new LinkedHashMap<>(r);
            other.remove("result_cont");
            out.println((r == c.last ? "shell_items " : r == c.pass ? "shell_last_pass " : "shell_retry_log ") + other + "\n" + text(r, "result_cont") + "\n");
        }
    }

    private static boolean compare(int ctpMain, int ourMain, Map<String, Known> known, File log) throws Exception {
        Map<String, Case> ctp = cases(ctpMain, "ctp.", log);
        Map<String, Case> ours = cases(ourMain, "docker.", log);
        int equal = 0;
        int expected = 0;
        int bad = 0;
        TreeSet<String> names = new TreeSet<>(ctp.keySet());
        names.addAll(ours.keySet());
        for (String name : names) {
            Case a = ctp.getOrDefault(name, new Case());
            Case b = ours.getOrDefault(name, new Case());
            List<String> differences = differences(a, b, log != null);
            Known k = known.get(name);
            if (k != null) k.seen = true;
            if (differences.isEmpty() && k == null) {
                equal++;
                continue;
            }
            boolean asKnown = k != null && !differences.isEmpty() && (k.ctp.equals("text") ? a.outcome().equals(b.outcome())
                : a.outcome().equals(k.ctp) && b.outcome().equals(k.ours));
            if (asKnown) {
                expected++;
            } else {
                bad++;
            }
            System.out.println((asKnown ? "  known " : "  WRONG ") + name + ": CTP " + a.outcome() + ", ours " + b.outcome()
                + (asKnown ? ": " + k.why : k == null ? "" : differences.isEmpty() ? ": equal now, take it out of known.txt" : ": not as in known.txt"));
            if (!asKnown || Boolean.getBoolean("all")) {
                for (String d : differences) System.out.println("          " + d);
            }
        }
        Map<String, Object> m = one("select * from shell_main where main_id=?", ctpMain);
        Map<String, Object> n = one("select * from shell_main where main_id=?", ourMain);
        List<String> main = new ArrayList<>();
        for (String column : m.keySet()) {
            if (Arrays.asList("main_id", "category", "start_time", "end_time", "elapse_time", "msg_id", "comment").contains(column)) continue;
            if (!String.valueOf(m.get(column)).equals(String.valueOf(n.get(column)))) main.add(column + " " + m.get(column) + "/" + n.get(column));
        }
        System.out.println("shell_main " + ctpMain + " (CTP) and " + ourMain + ", where they differ: " + main);
        System.out.println("  CTP:  " + numbers(m) + "\n  ours: " + numbers(n));
        System.out.println(names.size() + " cases: " + equal + " with equal rows, " + expected + " known differences, " + bad + " others");
        return bad == 0;
    }

    private static String numbers(Map<String, Object> m) {
        StringBuilder s = new StringBuilder();
        for (String c : new String[] {"total_scenario", "executed_scenario", "skipped_macro", "skipped_temp", "success_num", "fail_num", "test_rate", "success_rate", "test_error"}) {
            s.append(c).append('=').append(m.get(c)).append(' ');
        }
        return s.toString().trim();
    }

    private static List<String> differences(Case a, Case b, boolean counted) {
        List<String> out = new ArrayList<>();
        if (a.last == null || b.last == null) {
            out.add(a.last == null ? "CTP has no row" : "no row of ours");
            return out;
        }
        row(out, "", a.last, b.last);
        TreeSet<String> retries = new TreeSet<>(a.failed.keySet());
        retries.addAll(b.failed.keySet());
        for (String r : retries) {
            if (a.failed.get(r) == null || b.failed.get(r) == null) {
                out.add("shell_retry_log: retry_count " + r + " is only in " + (a.failed.get(r) == null ? "ours" : "CTP's"));
            } else {
                row(out, "shell_retry_log " + r + ": ", a.failed.get(r), b.failed.get(r));
            }
        }
        if ((a.pass == null) != (b.pass == null)) {
            out.add("shell_last_pass: only " + (a.pass == null ? "ours" : "CTP's") + " has a row");
        } else if (a.pass != null) {
            text(out, "shell_last_pass: ", text(a.pass, "result_cont"), text(b.pass, "result_cont"));
        }
        if ((a.passBefore == null) != (b.passBefore == null)) {
            out.add("shell_last_pass_snapshot: only " + (a.passBefore == null ? "ours" : "CTP's") + " has a row");
        }
        if (counted && a.runs != b.runs) out.add("runs: " + a.runs + "/" + b.runs);
        // A run without a row, or a row without a run, is wrong on either side, whatever the other has
        for (Case c : new Case[] {a, b}) {
            int rows = c.outcome().startsWith("skipped") ? 0 : 1 + c.failed.size();
            if (counted && c.runs != 0 && c.runs != rows) out.add((c == a ? "CTP" : "ours") + ": " + c.runs + " runs and " + rows + " rows");
        }
        return out;
    }

    private static void row(List<String> out, String what, Map<String, Object> a, Map<String, Object> b) {
        for (String column : a.keySet()) {
            String x = text(a, column);
            String y = text(b, column);
            if (Arrays.asList("item_id", "main_id", "end_time", "case_file").contains(column)) continue;
            if (column.equals("result_cont")) {
                text(out, what, x, y);
            } else if (column.equals("env_node")) {
                if (!(x.equals(y) || x.matches(NODE) && y.matches(NODE))) out.add(what + "env_node " + x + "/" + y);
            } else if (column.equals("elapse_time")) {
                if (Double.parseDouble(x) < 0 != Double.parseDouble(y) < 0) out.add(what + "elapse_time " + x + "/" + y);
            } else if (!x.equals(y)) {
                out.add(what + column + " " + x + "/" + y);
            }
        }
    }

    private static void text(List<String> out, String what, String x, String y) {
        if (Boolean.getBoolean("real")) {
            x = x.replaceFirst("(?s)=+ CONSOLE OUTPUT =+\n.*", "");
            y = y.replaceFirst("(?s)=+ CONSOLE OUTPUT =+\n.*", "");
        }
        String[] a = linksSorted(plain(x)).split("\n", -1);
        String[] b = linksSorted(plain(y)).split("\n", -1);
        if (Arrays.equals(a, b)) return;
        out.add(what + "text of " + x.length() + "/" + y.length() + " bytes, " + a.length + "/" + b.length + " lines");
        // the lines between the common beginning and the common end
        int from = 0;
        while (from < a.length && from < b.length && a[from].equals(b[from])) from++;
        int endA = a.length;
        int endB = b.length;
        while (endA > from && endB > from && a[endA - 1].equals(b[endB - 1])) {
            endA--;
            endB--;
        }
        int most = Integer.getInteger("lines", 4);
        for (int i = from; i < Math.min(endA, from + most); i++) out.add("  line " + (i + 1) + " CTP:  " + Db.brief(a[i]));
        for (int i = from; i < Math.min(endB, from + most); i++) out.add("  line " + (i + 1) + " ours: " + Db.brief(b[i]));
    }

    /** Without times, addresses, process numbers and the places where the two sides have CUBRID, CTP and the archives. */
    static String plain(String s) {
        s = s.replaceAll("[A-Z][a-z]{2} [A-Z][a-z]{2} [ 0-9]\\d \\d\\d:\\d\\d:\\d\\d [A-Z]{3,4} \\d{4}", "<date>")
            .replaceAll("/home/shell/CUBRID|/root/CUBRID", "<CUBRID>")
            .replaceAll("/home/shell/CTP|/workspace/CTP", "<CTP>")
            // CTP names the case's directory from the home directory on; of the path in a crash link QAHome takes the file name only
            .replaceAll("/home/shell/" + REPO, REPO)
            .replaceAll("(?m)^(\tHOME +: )\\[[^\\]\n]*\\]", "$1[<home>]")
            .replaceAll("[^ '(\n]{0,99}/ERROR_BACKUP/", "<archives>/")
            .replaceAll("AUTO_([A-Z_-]*[0-9.]+-[0-9a-f]+)_\\d{8}_\\d{6}", "AUTO_$1_<time>")
            .replaceAll("on host [0-9.]+ ?\\(", "on host <host>(")
            .replaceAll("(<time>'), '[0-9.]+', '\\d+', '[^']*'", "$1, <account>")
            .replaceAll("core\\.\\d+", "core.<pid>")
            .replaceAll("\\b0x[0-9a-f]{8,16}\\b", "0x<address>")
            .replaceAll("\\bpid \\d+", "pid <pid>")
            .replaceAll("\\d\\d:\\d\\d:\\d\\d", "<time>")
            .replaceAll("\\b1[789]\\d{8}\\b", "<seconds>")   // what date +%s prints
            .replaceAll("time=\\d+", "time=<seconds>")
            .replaceAll("\\d{4}-\\d\\d-\\d\\d", "<day>")
            .replaceAll("_\\d{8}_\\d{4}\\.", "_<minute>.")   // a server's log names the minute it started
            // CTP's $CUBRID/log keeps the directories that the cases before made; here every case begins with a fresh one
            .replaceAll("(?m)^\\+ rm -rf <CUBRID>/log/\\w+( <CUBRID>/log/\\w+)*$", "+ rm -rf <CUBRID>/log/*")
            // init.sh adds to the PATH and LD_LIBRARY_PATH that the case inherits, and those are the machine's (known.txt, b_env): the
            // image puts /opt/cubrid first, the same directory as $CUBRID (bind mount); CTP's account has its own .bash_profile
            .replaceAll("(?m)^(\\++ (?:export )?(?:PATH|LD_LIBRARY_PATH)=).*$", "$1<inherited>");
        return pipelines(s);
    }

    /**
     * Adjacent lines of set -x of the same depth in one order: the commands of a pipeline ("cat F | grep -v X", "awk ... | sed ...")
     * are processes of their own, and each traces itself when it starts, in an order that changes from run to run on both sides.
     * What they are is still compared, and so is the order of everything else.
     */
    static String pipelines(String s) {
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < lines.length) {
            String depth = traceDepth(lines[i]);
            int j = i + 1;
            if (depth != null) while (j < lines.length && depth.equals(traceDepth(lines[j]))) j++;
            String[] run = Arrays.copyOfRange(lines, i, j);
            if (run.length > 1) Arrays.sort(run);
            for (String l : run) out.append(l).append('\n');
            i = j;
        }
        return out.substring(0, Math.max(0, out.length() - 1));
    }

    /** The "+" of a line of set -x ("++ " in a command substitution), or null. */
    static String traceDepth(String line) {
        int n = 0;
        while (n < line.length() && line.charAt(n) == '+') n++;
        return n > 0 && n < line.length() && line.charAt(n) == ' ' ? line.substring(0, n) : null;
    }

    /**
     * Links in a row without a stack between them (files whose names begin with "core" but are no cores, such as the logs of a
     * database "coredb") in one order: CTP writes them in the order "find" meets them, the order of their making in a small
     * directory, and that differs from run to run on both sides.
     */
    static String linksSorted(String s) {
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; ) {
            int j = i;
            while (j < lines.length && lines[j].startsWith("<!--HTMLESCAPESTART--><a class=SHELLCORE ")) j++;
            if (j - i > 1) {
                String[] group = Arrays.copyOfRange(lines, i, j);
                Arrays.sort(group);
                for (String l : group) out.append(l).append('\n');
                i = j;
            } else {
                out.append(lines[i]).append('\n');
                i++;
            }
        }
        return out.substring(0, out.length() - 1);
    }

    private static Map<String, Case> cases(int main, String side, File log) throws Exception {
        Map<String, Case> all = new TreeMap<>();
        for (Map<String, Object> r : Db.rows("select * from shell_items where main_id=?", main)) {
            Case c = all.computeIfAbsent(name(r), x -> new Case());
            if (c.last != null) throw new IllegalStateException("two rows of " + r.get("case_file") + " in run " + main);
            c.last = r;
        }
        Map<String, String> whole = new HashMap<>();   // shell_retry_log cuts a long path
        for (Case c : all.values()) {
            String file = text(c.last, "case_file");
            whole.put(file.substring(0, Math.min(200, file.length())), name(c.last));
        }
        for (Map<String, Object> r : Db.rows("select * from shell_retry_log where main_id=?", main)) {
            if (all.computeIfAbsent(whole.computeIfAbsent(text(r, "case_file"), x -> name(r)), x -> new Case()).failed.put(text(r, "retry_count"), r) != null) {
                throw new IllegalStateException("two rows of " + r.get("case_file") + " with retry_count " + r.get("retry_count") + " in run " + main);
            }
        }
        for (Map<String, Object> r : Db.rows("select case_file, version_id, build_id, build_wid, result_cont from shell_last_pass where main_id=?", main)) {
            all.computeIfAbsent(name(r), x -> new Case()).pass = r;
        }
        for (Map<String, Object> r : Db.rows("select i.case_file, s.last_pass_build_id from shell_last_pass_snapshot s, shell_items i where s.item_id=i.item_id and i.main_id=?", main)) {
            all.get(name(r)).passBefore = r;
        }
        if (log != null) {
            for (String line : Files.readAllLines(log.toPath(), StandardCharsets.UTF_8)) {
                String[] w = line.split(" ");
                if (w.length == 4 && w[0].equals("count") && w[2].startsWith(side)) {
                    Case c = all.get(w[2].substring(side.length()));
                    if (c != null) c.runs = Integer.parseInt(w[3]);
                }
            }
        }
        return all;
    }

    private static String name(Map<String, Object> r) {
        String file = text(r, "case_file");
        if (!file.startsWith(REPO + "shell/")) throw new IllegalStateException("case_file " + file);
        return file.replaceAll(".*/", "").replaceAll("\\.sh$", "");
    }

    private static Map<String, Object> one(String sql, Object arg) throws Exception {
        List<Map<String, Object>> rows = Db.rows(sql, arg);
        if (rows.size() != 1) throw new IllegalStateException(rows.size() + " rows: " + sql + " " + arg);
        return rows.get(0);
    }

    private static String text(Map<String, Object> r, String column) {
        Object v = r.get(column);
        return v == null ? "null" : v.toString();
    }

    /** Lines "NAME CTP'S OURS WHY", with "text" and "-" for a difference in the text alone. */
    private static Map<String, Known> known(File file) throws Exception {
        Map<String, Known> all = new LinkedHashMap<>();
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty() || line.startsWith("#")) continue;
            String[] w = line.trim().split("\\s+", 4);
            Known k = new Known();
            k.ctp = w[1].replace('_', ' ');
            k.ours = w[2].replace('_', ' ');
            k.why = w[3];
            all.put(w[0], k);
        }
        return all;
    }
}
