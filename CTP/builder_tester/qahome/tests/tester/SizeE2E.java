import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A run of full size on this machine (check_runner.sh size): every case of the real testcase repository, about 3,800,
 * through run_shell_docker.sh, a real Builder, the database and QAHome's import. The testers only pretend to run the
 * cases: a third of a second each instead of half a minute, 80 at once. What a case answers follows from its path, like a
 * real run on a bad day: failures, passes at the second attempt, crashes, system faults, and output of up to 3 MB.
 * On the way the runner and then the Builder are killed with SIGKILL. Checked: every case has the row it must have,
 * once; the retry log; the totals; QAHome's import and pages. Told: how long each step took, and the memory.
 *
 * <p>args: as RunnerE2E, then a file with the paths of all cases, one per line
 */
public class SizeE2E extends RunnerE2E {
    private static final long[] PEAK_MB = new long[2];   // runner, Builder
    /** Cases whose answer may have died with the Builder: one that passes at its second run may have only that one. */
    private static final Set<String> MAY_FORGET = new HashSet<>();

    /** The case's lot: a number from 0 to 999 that depends on its path only. */
    private static int lot(String path) {
        return Math.floorMod(path.hashCode() * 0x9E3779B1, 1_000_000) / 1_000;
    }

    private static String outcomeOf(String path, int attempt) {
        int n = lot(path);
        if (n < 20) return "NOK";
        if (n < 35) return attempt == 1 ? "NOK" : "OK";
        if (n < 40) return "CORE";
        if (n < 50) return attempt == 1 ? "FAULT" : "OK";
        return "OK";
    }

    private static String expected(String path) {
        int n = lot(path);
        return n < 20 ? "NOK/2/N/N" : n < 35 ? "OK/1/N/N" : n < 40 ? "NOK/0/N/Y" : "OK/0/N/N";
    }

    /** 1 KB to 20 KB, for one case in 50 300 KB, for one in 500 3 MB. */
    private static String text(String path) {
        int n = lot(path + " text");
        int bytes = n < 2 ? 3 << 20 : n < 20 ? 300 << 10 : 1024 + n * 20;
        String line = "a line of the console of " + path + ", 가나다 <tag> & \"quotes\" \\ back\n";
        StringBuilder b = new StringBuilder(bytes + line.length());
        while (b.length() < bytes) b.append(line);
        return b.toString();
    }

    public static void main(String[] args) {
        try {
            size(args);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            failures++;
        }
        System.out.println(failures == 0 ? "SIZE E2E PASSED" : "SIZE E2E FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void size(String[] args) throws Exception {
        connect(args);
        Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
        for (int i = 0; i < 2; i++) {
            FakeTester t = new FakeTester(attempts, 350, (name, attempt, request) -> outcomeOf(path(request), attempt));
            t.slots = 40;
            t.extra = (name, request, regression) -> {
                if (regression.optBoolean("caseRan")) regression.put("console", text(path(request)));
            };
            testers.add(t);
        }
        prepareDb();
        List<String> all = Files.readAllLines(Paths.get(args[8]), StandardCharsets.UTF_8);
        String msg = "qdr-size-" + System.currentTimeMillis() % 1_000_000_000L;
        watchMemory(msg);

        long t0 = System.currentTimeMillis();
        Process p = start(msg, "", "max_per_tester=40\nrunner_restart_pause_seconds=1\ntester_wait_minutes=0\n");
        int main = rowsAtLeast(msg, 1);
        System.out.println("        the plan of " + all.size() + " cases, shell_main and the first row: " + seconds(t0));
        // the testers are far ahead of the database here: first the Builder in the middle of the suite, then the runner
        while (testers.get(0).cases.get() + testers.get(1).cases.get() < 1_200) Thread.sleep(50);
        restartBuilder();
        long killed = System.currentTimeMillis();
        int before = testers.get(0).cases.get() + testers.get(1).cases.get();
        for (FakeTester t : testers) {
            for (Map.Entry<String, Long> e : t.answered.entrySet()) if (e.getValue() > killed - 3_000) MAY_FORGET.add(e.getKey());
        }
        while (testers.get(0).cases.get() + testers.get(1).cases.get() < before + 100) {
            if (System.currentTimeMillis() - killed > 120_000) throw new IOException("no case for 2 minutes after the Builder's death" + tail(msg));
            Thread.sleep(50);
        }
        System.out.println("        100 more cases after the Builder's death: " + seconds(killed));
        rowsAtLeast(msg, 1_500);
        killRunner(msg, "after 1,500 rows");
        killed = System.currentTimeMillis();
        before = rows(main);
        rowsAtLeast(msg, before + 1);
        System.out.println("        the next row after the runner's death: " + seconds(killed) + " (1 s of it is the script's pause)");
        int rc = p.waitFor();
        System.out.println("        the whole run: " + seconds(t0));
        check(rc == 0, "imported: exit " + rc + (rc == 0 ? "" : tail(msg)));

        checkRows(main, all);
        checkPages(main);
        String report = read(new File(work, "state-" + msg + "/" + msg + "/report.txt"));
        for (String l : report.split("\n")) {
            if (l.matches("(Outcome|Not tested|Suite|Alone|On |System fault|Accounting).*")) System.out.println("        " + l);
        }
        check(report.contains("\nNot tested: 0\n") && !report.contains("Accounting problem"), "the report: nothing is missing");
        System.out.println("        the ledger: " + (new File(work, "state-" + msg + "/" + msg + "/run.jsonl").length() >> 20) + " MB; most memory: runner "
            + PEAK_MB[0] + " MB, Builder " + PEAK_MB[1] + " MB");
        check(PEAK_MB[0] > 0 && PEAK_MB[0] < 1_100, "the runner stays within its 1 GB heap: " + PEAK_MB[0] + " MB");
    }

    private static String path(JSONObject request) {
        return request.optString("testKey");
    }

    private static String seconds(long since) {
        return String.format("%.1f s", (System.currentTimeMillis() - since) / 1000.0);
    }

    private static int rows(int main) throws Exception {
        return count("select count(*) from shell_items where main_id=? and is_skipped='0'", main);
    }

    /** Waits until the run has n rows of cases that ran; returns its main_id. */
    private static int rowsAtLeast(String msg, int n) throws Exception {
        long until = System.currentTimeMillis() + 180_000;
        while (System.currentTimeMillis() < until) {
            int main = mainId(msg);
            if (main > 0 && rows(main) >= n) return main;
            Thread.sleep(100);
        }
        throw new IOException("no " + n + " rows after 3 minutes" + tail(msg));
    }

    private static void restartBuilder() throws Exception {
        Process k = new ProcessBuilder("pkill", "-9", "-f", "builder.Builder " + new File(work, "builder.conf")).start();
        check(k.waitFor() == 0, "the Builder killed with SIGKILL");
        // check_runner.sh ends it, too
        new ProcessBuilder("setsid", "bash", new File(work, "start_builder.sh").getPath()).inheritIO().start();
    }

    private static void checkRows(int main, List<String> all) throws Exception {
        Map<String, Integer> kinds = new TreeMap<>();
        TreeSet<String> missing = new TreeSet<>(all);
        List<String> wrong = new ArrayList<>();
        int macro = 0, list = 0;
        try (Connection c = db(); PreparedStatement st = c.prepareStatement(
            "select case_file, test_result, retry_count, is_timeout, has_core, is_skipped, char_length(result_cont) from shell_items where main_id=?")) {
            st.setInt(1, main);
            st.setFetchSize(500);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    String path = rs.getString(1).replaceFirst("^cubrid-testcases-private-ex/", "");
                    if (!missing.remove(path)) wrong.add("twice or unknown: " + path);
                    if (!"0".equals(rs.getString(6))) {
                        if ("1".equals(rs.getString(6))) macro++;
                        else list++;
                        continue;
                    }
                    String got = rs.getString(2) + "/" + rs.getInt(3) + "/" + rs.getString(4) + "/" + rs.getString(5);
                    if (!got.equals(expected(path)) && !(got.equals("OK/0/N/N") && expected(path).equals("OK/1/N/N") && MAY_FORGET.contains(path))) wrong.add(path + ": " + got + " instead of " + expected(path));
                    // the console is in the row of a failure, cut at 128 KB
                    int length = rs.getInt(7);
                    if (got.startsWith("NOK") ? length < 1_000 || length > 140_000 : length > 1_000) wrong.add(path + ": " + length + " characters of result");
                    kinds.merge(got, 1, Integer::sum);
                }
            }
        }
        check(wrong.isEmpty(), "every row as it must be: " + kinds + ", " + macro + " skipped by macro, " + list + " by the list"
            + (wrong.isEmpty() ? "" : "; wrong: " + wrong.size() + ", " + wrong.subList(0, Math.min(5, wrong.size()))));
        check(missing.isEmpty(), "every case of the repository has a row: " + (missing.isEmpty() ? all.size() + " cases" : missing.size() + " have none, " + missing.first()));
        Map<String, Integer> tries = new HashMap<>();
        try (Connection c = db(); PreparedStatement st = c.prepareStatement("select case_file from shell_retry_log where main_id=?")) {
            st.setInt(1, main);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) tries.merge(rs.getString(1).replaceFirst("^cubrid-testcases-private-ex/", ""), 1, Integer::sum);
            }
        }
        int retried = kinds.getOrDefault("NOK/2/N/N", 0) + kinds.getOrDefault("OK/1/N/N", 0);
        check(tries.size() == retried && tries.entrySet().stream().allMatch(t -> t.getValue() == (expected(t.getKey()).equals("NOK/2/N/N") ? 2 : 1)),
            "shell_retry_log has each failed run but the last once: " + tries.size() + " cases of " + retried);
        int ran = kinds.values().stream().mapToInt(Integer::intValue).sum();
        int failed = kinds.getOrDefault("NOK/2/N/N", 0) + kinds.getOrDefault("NOK/0/N/Y", 0);
        try (Connection c = db(); PreparedStatement st = c.prepareStatement(
            "select total_scenario, executed_scenario, skipped_macro, skipped_temp, success_num, fail_num, test_error from shell_main where main_id=?")) {
            st.setInt(1, main);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                String got = rs.getInt(1) + "/" + rs.getInt(2) + "/" + rs.getInt(3) + "/" + rs.getInt(4) + "/" + rs.getInt(5) + "/" + rs.getInt(6) + "/" + String.valueOf(rs.getString(7)).trim();
                String want = all.size() + "/" + ran + "/" + macro + "/" + list + "/" + (ran - failed) + "/" + failed + "/Y";
                check(got.equals(want), "shell_main total/executed/macro/list/passed/failed/test_error: " + got + (got.equals(want) ? "" : " instead of " + want));
            }
        }
        check(count("select count(*) from verify_main where src_id=? and src_tb='shell_main'", main) == 1, "imported once");
        int verify = count("select id from verify_main where src_id=? and src_tb='shell_main'", main);
        int items = count("select count(*) from verify_item where main_id=?", verify);
        check(items == failed, "QAHome's verify items: " + items + " of " + failed + " failures");
    }

    private static void checkPages(int main) throws Exception {
        for (String type : Arrays.asList("NOK", "OK")) {
            long t = System.currentTimeMillis();
            String page = get(qahomeUrl + "/viewShellTestResult.nhn?resultType=" + type + "&shellTestId=" + main);
            check(page.length() > 10_000, "QAHome's page of the " + type + " cases: " + (page.length() >> 10) + " KB in " + seconds(t));
        }
    }

    /** Notes the most memory the runner and the Builder have held (VmHWM). */
    private static void watchMemory(String msg) {
        String[] who = {"qahome_runner.jar " + new File(work, "conf/" + msg + ".conf"), "builder.Builder " + new File(work, "builder.conf")};
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    for (int i = 0; i < who.length; i++) {
                        Process p = new ProcessBuilder("pgrep", "-f", who[i]).start();
                        List<String> pids = new ArrayList<>();
                        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.US_ASCII))) {
                            for (String l; (l = in.readLine()) != null; ) pids.add(l.trim());
                        }
                        for (String pid : pids) {
                            try {
                                for (String l : Files.readAllLines(Paths.get("/proc", pid, "status"), StandardCharsets.ISO_8859_1)) {
                                    if (l.startsWith("VmHWM:")) PEAK_MB[i] = Math.max(PEAK_MB[i], Long.parseLong(l.replaceAll("[^0-9]", "")) / 1024);
                                }
                            } catch (IOException gone) {
                                // it ended
                            }
                        }
                    }
                    TimeUnit.MILLISECONDS.sleep(700);
                } catch (IOException | InterruptedException e) {
                    return;
                }
            }
        }, "memory");
        t.setDaemon(true);
        t.start();
    }
}
