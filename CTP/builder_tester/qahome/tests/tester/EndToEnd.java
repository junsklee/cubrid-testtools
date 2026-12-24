import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A small daily run from the queue message to QAHome's pages, then QAHome's rerun button (check_e2e.sh). Everything is
 * real: CTP's consumer, the runner, the Builder, two testers, the build's package, containers, CTP's functions in the
 * cases, QAHome and its import. The cases (lab/cases.sh) have one known outcome each.
 *
 * <p>args: lab.sh labDir dbUrl qahomeUrl qahomeDir build category
 */
public class EndToEnd extends LabClient {
    static final String MARKER = "============================= CONSOLE OUTPUT =============================";
    /** OK/retry_count/is_timeout/has_core of the small cases; all others pass at once. */
    static final Map<String, String> KNOWN = new HashMap<>();
    static {
        KNOWN.put("wrong", "NOK/2/N/N");
        KNOWN.put("flaky", "OK/1/N/N");
        KNOWN.put("flaky2", "OK/2/N/N");
        KNOWN.put("flaky3", "NOK/2/N/N");
        KNOWN.put("silent", "NOK/2/N/N");
        KNOWN.put("mute", "OK/0/N/N");
        KNOWN.put("hang", "NOK/0/Y/N");
        KNOWN.put("fatal", "NOK/0/N/Y");
        KNOWN.put("crash", "NOK/0/N/Y");
        KNOWN.put("macro", "skipped 1");
        KNOWN.put("listed", "skipped 2");
        KNOWN.put("x", "skipped 2");
    }
    static String category, msg, commit;
    static int main;

    public static void main(String[] args) {
        try {
            connect(args);
            build = args[5];
            category = args[6];
            daily();
            texts();
            crash();
            leftovers();
            rerun();
            secrets();
        } catch (Throwable t) {
            t.printStackTrace();
            failures++;
        }
        System.out.println(failures == 0 ? "END TO END PASSED (" + category + ")" : "END TO END FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ from the message to the import

    static void daily() throws Exception {
        commit = sh("git", "-C", lab + "/git/cubrid-testcases-private-ex.git", "rev-parse", "develop").trim();
        Map<String, String> expected = new TreeMap<>();
        for (String f : sh("git", "-C", lab + "/git/cubrid-testcases-private-ex.git", "ls-tree", "-r", "--name-only", "develop", "shell").split("\n")) {
            Matcher m = Pattern.compile("/([^/]+)/cases/\\1\\.sh$").matcher(f);
            if (m.find()) expected.put(m.group(1), KNOWN.getOrDefault(m.group(1), "OK/0/N/N"));
        }
        resetCounter();
        msg = field(lab("send", category, build), "MSG_ID (\\S+)");
        lab("consumer", "start");
        waitFor("the run's row in shell_main", 60, () -> mainId(msg) > 0);
        main = mainId(msg);
        // QAHome shows a run's progress: rows come one by one, not at the end
        waitFor("the first case's row", 300, () -> count("select count(*) from shell_items where is_skipped='0' and main_id=" + main) > 0);
        check(!"FINISHED".equals(one("select consume_flag from msg_sended where msg_id=?", msg)), "rows arrive while the run goes on");
        waitFor("the daily run", 600, () -> one("select consume_flag from msg_sended where msg_id=?", msg).equals("FINISHED"));

        Map<String, String> got = outcomes(main);
        for (Map.Entry<String, String> e : expected.entrySet()) {
            if (!e.getValue().equals(got.get(e.getKey()))) check(false, e.getKey() + ": expected " + e.getValue() + ", got " + got.get(e.getKey()) + text(e.getKey()));
        }
        check(got.keySet().equals(expected.keySet()), got.size() + " rows, one for each case of the scope: " + got);
        int skipped1 = 0, skipped2 = 0, ok = 0;
        List<String> again = new ArrayList<>();   // a case once for each failed run that was followed by another
        for (Map.Entry<String, String> e : expected.entrySet()) {
            if (e.getValue().equals("skipped 1")) skipped1++;
            else if (e.getValue().equals("skipped 2")) skipped2++;
            else if (e.getValue().startsWith("OK")) ok++;
            for (int i = 0; i < repeats(e.getValue()); i++) again.add(e.getKey());
        }
        int run = expected.size() - skipped1 - skipped2;
        String numbers = expected.size() + "/" + run + "/" + skipped1 + "/" + skipped2 + "/" + ok + "/" + (run - ok) + "/Y 100";
        check(numbers(main).startsWith(numbers), "shell_main total/executed/macro/temp/success/fail/test_error test_rate: " + numbers(main));
        check(one("select category || ' ' || test_build || ' ' || os || ' ' || version from shell_main where msg_id=?", msg).equals(category + " " + build + " linux 64bits"),
            "shell_main " + main + " is " + category + " of " + build);
        String comment = one("select comment from shell_main where msg_id=?", msg);
        check(comment.contains("tester 127.0.0.1:18191: ") && comment.replaceAll("(?m)^tester 127\\.0\\.0\\.1:1819([12]): core files are not found there \\(.*\\): "
                + "crashes only through FATAL ERROR lines; QAHome may not find its crash archives \\(127\\.0\\.0\\.\\1 is a loopback address; .*\\)$", "").trim().isEmpty(),
            "shell_main's comment says that this machine hides core files and the lab's links lead nowhere, and nothing else: " + comment);
        check(retried(main).equals(again), "failed runs in shell_retry_log: " + retried(main));
        check(imports(main) == 1, "imported once");
        String verify = one("select id from verify_main where src_tb='shell_main' and src_id=?", String.valueOf(main));
        check(count("select count(*) from verify_item where main_id=" + verify) == run - ok, "QAHome has " + (run - ok) + " failures to verify");

        // every case ran once, those that failed without a crash or a timeout up to twice more, alone
        Map<String, Integer> asked = asked();
        for (String c : KNOWN.keySet()) {
            if (!expected.containsKey(c)) continue;
            int n = KNOWN.get(c).startsWith("skipped") ? 0 : 1 + repeats(KNOWN.get(c));
            check(asked.getOrDefault(c, 0) == n, c + " ran " + asked.getOrDefault(c, 0) + " time(s)");
        }
        String report = report(msg);
        check(report.contains("Outcome: IMPORTED (exit 0)") && report.contains("Not tested: 0") && !report.contains("Accounting"), "the report is clean:\n" + report.trim());
        check(report.contains("On 127.0.0.1:18191: ") && report.contains("On 127.0.0.1:18192: "), "both testers took part");
        // this machine hides core files from containers, so the owner is told; nothing else may be wrong
        List<String> odd = new ArrayList<>();
        for (String line : report.split("\n")) {
            if (line.matches("(Not tested: [1-9]|Not run alone: |Write given up|Accounting problem|Crash on a tester|Crash without an archive|Tester |Left out |Configuration: ).*")
                && !line.contains("kernel.core_pattern")) odd.add(line);
        }
        check(odd.isEmpty(), "nothing in the report needs a look but this machine's core_pattern: " + odd);
    }

    /** The retry_count of "OK/retry_count/is_timeout/has_core". */
    static int repeats(String outcome) {
        return outcome.startsWith("skipped") ? 0 : Integer.parseInt(outcome.split("/")[1]);
    }

    static String text(String name) throws Exception {
        String t = one("select result_cont from shell_items where main_id=" + main + " and case_file like ?", "%/" + name + ".sh");
        return t.length() > 3000 ? "\n" + t.substring(0, 1500) + "\n[...]\n" + t.substring(t.length() - 1500) : "\n" + t;
    }

    static String full(String name) throws Exception {
        return one("select result_cont from shell_items where main_id=" + main + " and case_file like ?", "%/" + name + ".sh");
    }

    static String report(String msg) throws Exception {
        return read(new File(lab, "ctp/result/shell_docker/" + msg + "/report.txt"));
    }

    // ------------------------------------------------------------------ what a reader of QAHome sees of them

    static void texts() throws Exception {
        String wrong = full("wrong");
        check(wrong.startsWith("wrong-1 : NOK\ndiff out.log wrong.answer failed\n") && wrong.contains("한글 결과") && wrong.contains("한글 정답"), "a failure starts with its result lines, Korean text intact");
        check(wrong.indexOf(MARKER) > 0 && wrong.indexOf(MARKER) == wrong.lastIndexOf(MARKER) && wrong.indexOf("+ compare_result_between_files out.log wrong.answer") > wrong.indexOf(MARKER),
            "then the marker once, then the console with the case's trace");
        check(full("plain").contains("plain-1 : OK") && !full("plain").contains(MARKER), "a passed case has no console text");
        check(full("silent").contains(MARKER) && full("silent").contains("nothing is compared"), "a case that ends without a word failed, with its console");
        check(full("hang").contains("now it hangs"), "a case that hung shows how far it came");
        check(full("fatal").contains("FATAL ERROR"), "a fatal error is quoted");
        String env = one("select env_node from shell_items where main_id=" + main + " and case_file like ?", "%/plain.sh");
        check(env.matches("EnvId=[12]\\[" + System.getProperty("user.name") + "@127\\.0\\.0\\.[12]:22\\]"), "the node of a case: " + env);
        String verifyItem = one("select i.id from verify_item i, verify_main m where i.main_id=m.id and m.src_tb='shell_main' and m.src_id=" + main + " and i.sce_id like ?", "%/wrong.sh");
        String page = http("GET", "showfile.nhn?m=showCaseFile&statid=" + main + "&itemid=" + verifyItem + "&tc=" + category + "&buildId=" + build
            + "&filePath=" + DIR + "wrong/cases/wrong.sh&isSuccessFul=false", null);
        // QAHome serves this page as ISO-8859-1: Korean text comes out as question marks, for CTP's rows too
        check(page.contains("wrong-1 : NOK") && page.contains("+ compare_result_between_files out.log wrong.answer"), "QAHome's case page shows the text (" + page.length() + " characters)");
    }

    // ------------------------------------------------------------------ the crash and its archive

    static void crash() throws Exception {
        for (String name : new String[] {"crash", "fatal"}) {
            String t = full(name);
            Matcher m = Pattern.compile("(?m)^ ?: NOK (?:found core file|found fatal error) on host (127\\.0\\.0\\.([12]))\\s*\\(([^)]+)\\)").matcher(t);
            if (!m.find()) {
                check(false, name + " names its archive as CTP does:" + text(name));
                continue;
            }
            // QAHome's link: this host, this account, this path
            // (the text names it without .tar.gz)
            File there = new File(lab, "tester" + m.group(2) + "/home/ERROR_BACKUP/" + m.group(3).replaceAll(".*/", "") + ".tar.gz");
            check(new File(m.group(3) + ".tar.gz").getCanonicalPath().equals(there.getCanonicalPath()), name + ": the text has its whole path: " + m.group(3));
            check(there.isFile(), name + ": the archive of " + m.group(1) + " is there after the container is gone: " + there.getName() + " (" + there.length() / 1024 + " KB)");
            String list = sh("tar", "tzf", there.getPath());
            if (name.equals("crash")) {
                check(Pattern.compile("(?m)/core\\.\\d+$").matcher(list).find(), "crash: the archive holds the core");
                check(t.contains("', '" + m.group(3).replaceAll(".*/", "") + "', '" + m.group(1) + "', "), "crash: the link names this archive and this host");
            }
            check(list.contains("CUBRID/") && list.contains(name + ".sh"), name + ": and CUBRID with its logs, and the case");
        }
        check(full("crash").contains("REPORT ISSUE FOR BELOW CRASH") && full("crash").contains("reportShellCoreIssue"), "the crash has the link that files an issue");
        String page = http("GET", "viewShellTestResult.nhn?resultType=NOK&shellTestId=" + main, null);
        String link = field(full("crash"), "(<a class=SHELLCORE href=[^>]*reportShellCoreIssue[^>]*>)");
        check(page.contains(link), "QAHome's result page has the same link: " + link);
    }

    // ------------------------------------------------------------------ after the run

    static void leftovers() throws Exception {
        waitFor("no container of the lab", 30, () -> containers().isEmpty());
        for (int n = 1; n <= 2; n++) {
            String dirs = sh("bash", "-c", "ls -d " + lab + "/tester" + n + "/work/test_* 2>/dev/null || true");
            check(dirs.trim().isEmpty(), "tester " + n + " keeps no case directory: " + dirs.trim());
        }
        waitFor("the consumer is back at its queues", 30, () -> !new File(lab, "ctp/common/sched/status/STATUS.TXT").exists());
    }

    static String containers() throws Exception {
        return sh("docker", "ps", "-a", "--filter", "name=^qdr-lab[1-9]_", "--format", "{{.Names}}").trim();
    }

    // ------------------------------------------------------------------ QAHome's rerun button

    static void rerun() throws Exception {
        login();
        String verify = one("select id from verify_main where src_tb='shell_main' and src_id=?", String.valueOf(main));
        Map<String, String> items = new TreeMap<>();
        for (String[] r : rows("select sce_id, id from verify_item where main_id=" + verify)) items.put(caseName(r[0]), r[1]);
        JSONObject asked = json(http("POST", "rerun.nhn?m=requestRerun", "scope=SELECTED&verifyItemIds=" + items.get("flaky3") + "," + items.get("wrong")));
        check(asked.optBoolean("success") && asked.optInt("count") == 2, "the button takes two failed cases: " + asked);
        int batch = asked.getInt("batchId");
        // the page of an AI fix writes such a request: the case once more with another answer file
        int fix = fix(items.get("wrong"), "wrong", DIR + "wrong/cases/wrong.answer", "a line\n한글 결과\nthe end\n");
        int fixBatch = batch(verify, "FIX", null, commit, new String[][] {{items.get("wrong"), "wrong", String.valueOf(fix)}});
        lab("producer");
        for (int b : new int[] {batch, fixBatch}) {
            waitFor("request " + b, 180, () -> one("select status from verify_rerun_batch where id=?", String.valueOf(b)).matches("DONE|ERROR|CANCELLED"));
        }
        batchEnded(batch, "[flaky3 PASS, wrong FAIL]", commit);
        batchEnded(fixBatch, "[wrong PASS]", commit);
        check(one("select verify_status from verify_item where id=?", items.get("flaky3")).equals("1"), "the pass verifies the open failure of flaky3");
        check(one("select verify_status from verify_item where id=?", items.get("wrong")).equals("0"), "wrong stays open");
        JSONObject cells = json(http("GET", "rerun.nhn?m=rerunStatus&verifyMainId=" + verify, null)).getJSONObject("items");
        String log = http("GET", field(cells.getJSONObject(items.get("wrong")).getString("html"), "href=\"([^\"]+case\\.log)\""), null);
        for (String part : new String[] {"+ compare_result_between_files out.log wrong.answer", "wrong-1 : NOK", "한글 정답", "==================== captured files of the cases directory"}) {
            check(log.contains(part), "the log behind the Rerun column has: " + part);
        }
        Map<String, Integer> n = asked();
        check(n.get("flaky3") == 4 && n.get("wrong") == 5, "each request ran its case once: " + n);
        check(imports(main) == 1 && outcomes(main).get("flaky3").equals(KNOWN.get("flaky3")), "the daily run's rows are as they were");
        waitFor("no container of the lab", 30, () -> containers().isEmpty());
    }

    static void secrets() throws Exception {
        String everything = sh("bash", "-c", "cat $(find " + lab + "/ctp/result " + lab + "/tester1/log " + lab + "/tester2/log " + lab + "/builder/home -type f) "
            + lab + "/log/builder.log " + lab + "/log/tester1.log " + lab + "/log/tester2.log " + lab + "/log/mail.txt; ps -ef");
        check(!everything.contains("lab-ssh-secret") && !everything.contains("lab-upload-secret"), "no password in any log or process list (" + everything.length() / 1024 + " KB read)");
        Files.write(new File(lab, "main_id").toPath(), String.valueOf(main).getBytes(StandardCharsets.UTF_8));
    }
}
