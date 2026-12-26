import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opens the pages a reader of QAHome goes through for the imported runs, and compares what they say with the
 * rows: Function tab, failure list with its new/old marks, case pages, crash links.
 *
 * <p>args: the runs' main_id, or nothing for all imported runs
 */
public final class PageCheck {

    private static String base;
    private static int bad;

    public static void main(String[] args) throws Exception {
        base = System.getProperty("qahome.url");
        if (!base.startsWith("http://127.0.0.1:")) {
            throw new IllegalStateException("qahome.url must be local: " + base);
        }
        List<Map<String, Object>> runs = Db.rows("select s.*, v.id as verify_id, v.num_new_fail"
                + " from shell_main s, verify_main v where v.src_id=s.main_id and v.src_tb='shell_main' order by s.main_id");
        if (args.length > 0) {
            runs.removeIf(r -> !Arrays.asList(args).contains(r.get("main_id").toString()));
        }
        if (runs.isEmpty()) {
            throw new IllegalStateException("no imported runs in the database");
        }
        seed(runs);
        for (Map<String, Object> run : runs) {
            String name = run.get("category") + " " + run.get("test_build");
            int functionTab = functionTab(run);
            int failures = failureList(run);
            int[] cases = casePages(run);
            int links = resultPage(run);
            System.out.println("PAGES " + run.get("main_id") + "  " + name + ": Function tab " + functionTab
                    + " numbers, failure list " + failures + " cases, " + cases[0] + " case pages (" + cases[1]
                    + " with the last passed run), result page " + links + " crash links");
        }
        System.out.println(bad == 0 ? "EQUAL" : "DIFFERENT: " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    /** What the Function tab needs besides the run: the systems, its list of categories, the build in QAHome's tree. */
    private static void seed(List<Map<String, Object>> runs) throws Exception {
        Db.run("delete from info_os", "insert into info_os(id, os, order_num) values(1, 'linux', 1)",
                "delete from tree where id >= 900000", "insert into tree(id, pid, name) values(900000, 0, '11.5')",
                "delete from mail_policy where id >= 900000");
        int policy = 900000;
        for (String category : new String[] {"shell", "shell_debug"}) {
            Db.run("insert into mail_policy(id, group_key, main_version, kind, os, bits, category, is_valid, start_time, end_time)"
                    + " values(" + policy++ + ", 'mail', 'common', 'function', 'linux', '64bits', '" + category
                    + "', 'Y', datetime'2000-01-01 00:00:00', datetime'2099-01-01 00:00:00')");
        }
        Set<String> builds = new HashSet<>();
        for (Map<String, Object> run : runs) {
            if (builds.add(run.get("test_build").toString())) {
                Db.run("insert into tree(id, pid, name) values(" + (900000 + builds.size()) + ", 900000, '" + run.get("test_build") + "')");
            }
        }
    }

    private static int functionTab(Map<String, Object> run) throws Exception {
        String page = get("showFuntionRes.nhn?showAll=all&buildId=" + run.get("test_build"));
        int number = 0;
        for (String row : page.split("(?i)<tr[ >]")) {
            List<String> cells = new ArrayList<>();
            Matcher m = Pattern.compile("(?is)<td[^>]*>(.*?)</t[dh]>").matcher(row);
            while (m.find()) {
                cells.add(squeeze(m.group(1).replaceAll("(?s)<!--.*?-->|<[^>]*>", "").replaceAll("&nbsp;?|&#13;", " ")));
            }
            int at = cells.indexOf(run.get("category").toString());
            if (at < 0 || cells.size() < at + 8) {
                continue;
            }
            int total = ((Number) run.get("total_scenario")).intValue();
            int executed = ((Number) run.get("executed_scenario")).intValue();
            int ok = ((Number) run.get("success_num")).intValue();
            int nok = ((Number) run.get("fail_num")).intValue();
            List<String> expected = Arrays.asList(String.valueOf(total), String.valueOf(executed), String.valueOf(ok),
                    String.valueOf(nok), String.valueOf(run.get("num_new_fail")));
            List<String> got = cells.subList(at + 1, at + 6);
            same(run, "Function tab, total/test/success/fail/new", expected, got);
            String rate = String.format("%.2f", (ok + nok) * 100.0 / executed).replaceFirst("\\.?0+$", "") + "%";
            same(run, "Function tab, test rate", rate, cells.get(at + 6));
            number = expected.size() + 1;
        }
        if (number == 0) {
            differ(run, "the Function tab does not show the run");
        }
        return number;
    }

    private static int failureList(Map<String, Object> run) throws Exception {
        String page = get("showFailResult.nhn?m=showFailVerifyItem&statid=" + run.get("main_id")
                + "&srctb=shell_main&failType=" + run.get("category"));
        String text = page.replaceAll("(?is)<script.*?</script>|<[^>]*>", "").replaceAll("\\s+", "");
        List<Map<String, Object>> items = Db.rows("select sce_id, is_new from verify_item where main_id=?", run.get("verify_id"));
        for (Map<String, Object> item : items) {
            Matcher m = failureRow(item.get("sce_id").toString()).matcher(text);
            if (!m.find()) {
                differ(run, "the failure list lacks " + item.get("sce_id"));
            } else {
                same(run, "new mark of " + item.get("sce_id"), item.get("is_new"), m.group(3));
            }
        }
        same(run, "number of failures", ((Number) run.get("fail_num")).intValue(), items.size());
        return items.size();
    }

    /**
     * The row of one failure in the tag-free, space-free text of the failure list: name[retry count], the
     * row's links up to its own "[AI Analysis]" (never across into the next row: rows are listed by id, so
     * their order follows the order in which cases ended), "[rerun]" and "[verify]" for a logged-in user,
     * "fail num", once the run has been rerun the Rerun column's word (a finished rerun's badge is followed by
     * its "files" link), and "is new" (F176, F178).
     */
    static Pattern failureRow(String sceId) {
        return Pattern.compile(Pattern.quote(sceId) + "\\[(\\d+)\\](?:(?!\\[AIAnalysis\\]).)*?\\[AIAnalysis\\]"
                + "(?:(?:&nbsp;)*\\[(?:rerun|verify)\\])*(\\d+)(?:inprogress|cancelled|(?:pass|fail|error)(?:files)?)?([YN])");
    }

    /** @return pages looked at, pages that show the last passed run */
    private static int[] casePages(Map<String, Object> run) throws Exception {
        int withLastPass = 0;
        List<Map<String, Object>> items = Db.rows("select i.item_id, i.case_file, i.result_cont, s.last_pass_build_id as last_pass"
                + " from shell_items i left outer join shell_last_pass_snapshot s on s.item_id=i.item_id"
                + " where i.main_id=? and i.test_result='NOK'", run.get("main_id"));
        for (Map<String, Object> item : items) {
            String file = item.get("case_file").toString();
            Map<String, Object> verify = Db.rows("select id from verify_item where main_id=? and sce_id=?", run.get("verify_id"),
                    file.substring(file.indexOf('/') + 1)).get(0);
            String page = get("showfile.nhn?m=showCaseFile&statid=" + run.get("main_id") + "&itemid=" + verify.get("id")
                    + "&tc=" + run.get("category") + "&buildId=" + run.get("test_build") + "&filePath="
                    + URLEncoder.encode(file.substring(file.indexOf('/') + 1), "UTF-8") + "&isSuccessFul=false");
            String firstLine = item.get("result_cont").toString().trim().split("\n")[0].replaceAll("<[^>]*>", "").trim();
            if (!plain(page).contains(squeeze(firstLine))) {
                differ(run, "the page of " + file + " lacks its first line: " + firstLine);
            }
            if (item.get("last_pass") != null) {
                withLastPass++;
                if (!page.contains(item.get("last_pass").toString())) {
                    differ(run, "the page of " + file + " does not name the last passed build " + item.get("last_pass"));
                }
            }
        }
        return new int[] {items.size(), withLastPass};
    }

    private static int resultPage(Map<String, Object> run) throws Exception {
        String page = get("viewShellTestResult.nhn?resultType=NOK&shellTestId=" + run.get("main_id"));
        same(run, "cases on the result page", ((Number) run.get("fail_num")).intValue(),
                page.split(Pattern.quote("<span class=\"fail\">[NOK]</span>"), -1).length - 1);
        int links = 0;
        for (Map<String, Object> item : Db.rows("select result_cont from shell_items where main_id=? and has_core='Y'", run.get("main_id"))) {
            Matcher m = Pattern.compile("reportShellCoreIssue[^>]*>").matcher(item.get("result_cont").toString());
            while (m.find()) {
                links++;
                if (!page.contains(m.group())) {
                    differ(run, "the result page changes a crash link: " + m.group());
                }
            }
        }
        return links;
    }

    private static String plain(String html) {
        return squeeze(html.replaceAll("(?s)<[^>]*>", "").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&"));
    }

    private static String squeeze(String s) {
        return s.replaceAll("\\s+", " ").trim();
    }

    private static void same(Map<String, Object> run, String what, Object expected, Object got) {
        if (!expected.equals(got)) {
            differ(run, what + ": expected " + expected + ", page " + got);
        }
    }

    private static void differ(Map<String, Object> run, String what) {
        bad++;
        if (bad <= 30) {
            System.out.println("DIFFERENT " + run.get("main_id") + " " + run.get("category") + ": " + what);
        }
    }

    private static String get(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/" + path).openConnection();
        c.setReadTimeout(120_000);
        try (InputStream in = c.getInputStream(); Scanner s = new Scanner(in, "UTF-8").useDelimiter("\\A")) {
            String page = s.hasNext() ? s.next() : "";
            Matcher cause = Pattern.compile("(?s)<pre id=\"cause\">(.{0,600})").matcher(page);
            if (cause.find()) {
                throw new IllegalStateException("error page for " + path + ": " + cause.group(1));
            }
            return page;
        }
    }
}
