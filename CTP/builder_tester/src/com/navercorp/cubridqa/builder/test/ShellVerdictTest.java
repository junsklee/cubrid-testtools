package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.exec.EnvScriptFactory;
import com.navercorp.cubridqa.builder.exec.ShellVerdict;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.logging.Logger;

/**
 * Docker shell verdicts match CTP's: the .result rule (a NOK or a blank result fails, words such as "internal
 * error" do not), CTP's check for cores and fatal errors after the case, and the CTP parts a case can call.
 */
public class ShellVerdictTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        verdicts();
        Path root = Files.createTempDirectory("shell_verdict_test");
        try {
            finalCheck(root);
            stagedCtp(root);
        } finally {
            com.navercorp.cubridqa.builder.tester.SafeIo.deleteDirectory(root.toFile());
        }
        corePattern();
        System.out.println("ShellVerdictTest: " + checks + " checks passed");
    }

    static void verdicts() {
        is(ShellVerdict.PASS, "a-1 : OK\na-2 : OK\n");
        is(ShellVerdict.FAIL, "a-1 : OK\na-2 : NOK\n");
        is(ShellVerdict.PASS, "cbrd_27325-6 : OK  [errlog] no FATAL or internal error in the server error log\n");
        is(ShellVerdict.FAIL, "a-1 : NOK\n/root/CUBRID/log/server/a.err:9:Internal Error\n");
        is(ShellVerdict.FAIL, "a-1 : OK\n: NOK found fatal error on host 172.17.0.2(/root/ERROR_BACKUP/x)\n");
        is(ShellVerdict.FAIL, "a-1 : OK\na-2 NOK\n");
        is(ShellVerdict.PASS, "a-1 : OK broker_start_fail\n");
        // only "NOK" counts, as in CTP: these two pass there
        is(ShellVerdict.PASS_WITHOUT_OK, "a-1 : FAIL\n");
        is(ShellVerdict.PASS, "a-1 : OK\na-2 : nok\n");
        is(ShellVerdict.BLANK, " \n\n");
        is(ShellVerdict.BLANK, null);
        is(ShellVerdict.PASS_WITHOUT_OK, "07:12:17----/x/cases--- time=19\n");
        // The reply the Tester really sends, not TestResult.toJson(), which it does not use
        org.json.JSONObject marked = com.navercorp.cubridqa.builder.tester.TestOrchestrator.convertToJSONObject(
            com.navercorp.cubridqa.builder.tester.TestResult.builder().testName("t").status("pass").passWithoutOk(true).build());
        check("pass".equals(marked.getString("status")) && marked.optBoolean("passWithoutOk"), "a pass, marked for PASS*");
        check(!com.navercorp.cubridqa.builder.tester.TestOrchestrator.convertToJSONObject(
            com.navercorp.cubridqa.builder.tester.TestResult.builder().testName("t").status("pass").build())
            .has("passWithoutOk"), "an ordinary pass has no mark");
    }

    /** The check's own block, cut from the generated script and run by bash with a stand-in for CTP's function. */
    static void finalCheck(Path root) throws Exception {
        String script = EnvScriptFactory.createDockerOptimizedScript("x.sh", "x", null, "shell/x/cases", "/workspace/CTP", null);
        int run = script.indexOf("\nsh x.sh\n"), exit = script.indexOf("TEST_EXIT=$?", run);
        int from = script.indexOf("\n(\n", exit) + 1, to = script.indexOf("\n)\n", from) + 3;
        int copy = script.indexOf("cp \"$RESULT_SRC\" /workspace/");
        check(run > 0 && exit > run && from > exit && to < copy, "the check runs after the case, before its result is read");
        check(script.indexOf("do_check_more_errors") == script.lastIndexOf("do_check_more_errors"), "one check per case");

        Path cases = Files.createDirectories(root.resolve("x/cases"));
        Files.write(cases.resolve("x.sh"), "export SKIP_CHECK_FATAL_ERROR=TRUE\n".getBytes(StandardCharsets.UTF_8));
        Path init = Files.createDirectories(root.resolve("init"));
        Files.write(init.resolve("shell_utils.sh"), ("function do_check_more_errors {\n"
            + "  tar zcvf backup.tar.gz nothing; cp -rfp nothing elsewhere\n"
            + "  out=\" : NOK found fatal error on host h(b)\"; echo $out >> $1/x.result; echo $out; echo \"skip=$SKIP_CHECK_FATAL_ERROR\" >> $1/seen\n"
            + "}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(Files.createDirectories(root.resolve("cubrid/log")).resolve("s.err"), "FATAL ERROR *** boom\n".getBytes(StandardCharsets.UTF_8));
        String out = bash(root, "set -x\n" + script.substring(from, to) + "echo after=$?\n", cases);
        check(out.contains("[final check] : NOK found fatal error"), "a hit is printed: " + out);
        check(out.contains("FATAL ERROR *** boom"), "with the server log line");
        check(read(cases.resolve("x.result")).contains("NOK"), "and is in the case's result");
        check(read(cases.resolve("seen")).contains("skip=TRUE"), "the case's SKIP_CHECK_FATAL_ERROR is honoured");
        check(!Files.exists(root.resolve("backup.tar.gz")), "no backup is written");

        out = bash(root, script.substring(from, to) + "echo after=$?\n", Files.createDirectories(root.resolve("x/case_copy")));
        check(out.contains("[final check] skipped") && out.contains("after=0"), "a directory CTP's function cannot map is skipped");
    }

    static void stagedCtp(Path root) throws Exception {
        Path src = root.resolve("CTP"), dst = root.resolve("staged");
        for (String d : new String[]{"shell", "bin", "common", "conf", "isolation", "sql"}) {
            Files.write(Files.createDirectories(src.resolve(d)).resolve("f"), d.getBytes(StandardCharsets.UTF_8));
        }
        EnvScriptFactory.stageCtpResources(src, dst, Logger.getLogger("test"));
        for (String d : new String[]{"shell", "sql"}) check(Files.exists(dst.resolve(d).resolve("f")), "a case can use CTP/" + d);
        check(Arrays.asList(EnvScriptFactory.CTP_STAGED_DIRS).contains("sql"), "ctp.sh sql works inside a case");
    }

    static void corePattern() {
        check(EnvScriptFactory.coreFilesHiddenReason("core.%p") == null, "core files in the case's directory: no warning");
        String r = EnvScriptFactory.coreFilesHiddenReason("|/usr/lib/systemd/systemd-coredump %P %u");
        check(r != null && r.contains("/usr/lib/systemd/systemd-coredump,"), "piped core dumps are reported: " + r);
    }

    private static String bash(Path root, String text, Path caseDir) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", text).directory(root.toFile()).redirectErrorStream(true);
        pb.environment().put("HOME", root.toString());
        pb.environment().put("TESTCASE_DIR", caseDir.toString());
        pb.environment().put("init_path", root.resolve("init").toString());
        pb.environment().put("CUBRID", root.resolve("cubrid").toString());
        Process p = pb.start();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        }
        p.waitFor();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String read(Path p) throws Exception {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private static void is(ShellVerdict want, String result) {
        check(ShellVerdict.of(result) == want, want + " expected for: " + result);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
