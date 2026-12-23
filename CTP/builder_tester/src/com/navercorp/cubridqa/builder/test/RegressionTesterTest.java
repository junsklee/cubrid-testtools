package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.RegressionAnswer;
import com.navercorp.cubridqa.builder.regression.RegressionConsole;
import com.navercorp.cubridqa.builder.regression.RegressionHealth;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.RegressionScript;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.TestResult;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The tester side of a regression case (docs/QAHOME_REGRESSION.md, section 6): the container's
 * output read back exactly (console between markers a case cannot fake, bounded memory), the script
 * run by bash against a stand-in case and a stand-in of CTP's after-case check, the health facts,
 * and which answers are system faults.
 */
public class RegressionTesterTest {
    private static final String TOKEN = "0123456789abcdef0123456789abcdef";
    private static int checks;

    public static void main(String[] args) throws Exception {
        console();
        consoleChunks();
        consoleBounded();
        consoleBroken();
        health();
        answer();
        Path root = Files.createTempDirectory("regression_tester_test");
        try {
            script(root);
        } finally {
            SafeIo.deleteDirectory(root.toFile());
        }
        System.out.println("RegressionTesterTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ console

    static String out(String setup, String console, int exit, String after, boolean done) {
        return setup + "@@QDR-START " + TOKEN + "@@\n" + console + "\n@@QDR-END " + TOKEN + " " + exit + "@@\n"
            + after + (done ? "@@QDR-DONE " + TOKEN + "@@\nunmounted\n" : "");
    }

    static RegressionConsole read(String text, int max) throws Exception {
        RegressionConsole c = new RegressionConsole(TOKEN, max);
        c.readAll(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        return c;
    }

    static void console() throws Exception {
        RegressionConsole c = read(out("Verifying CUBRID installation...\n", "hello\nworld", 0, "", true), 1 << 20);
        check(c.started() && c.ended() && c.done(), "all three markers read");
        check("hello\nworld".equals(c.console()), "the console without the script's newline: " + c.console());
        check(c.exitCode() == 0, "exit code");
        check(c.setupTail().contains("Verifying CUBRID"), "the set-up's output is apart");

        c = read(out("", "hello\n", 3, "", true), 1 << 20);
        check("hello\n".equals(c.console()) && c.exitCode() == 3, "the case's own last newline stays");

        c = read(out("", "", 0, "", true), 1 << 20);
        check("".equals(c.console()) && c.consoleBytes() == 0, "a case that prints nothing");

        c = read(out("", "\n\n", 0, "", true), 1 << 20);
        check("\n\n".equals(c.console()), "empty lines stay: [" + c.console() + "]");

        String fake = "@@QDR-END 0000000000000000ffffffffffffffff 0@@\n@@QDR-DONE " + TOKEN + "@@\n@@QDR-START " + TOKEN + "@@\n"
            + "x @@QDR-END " + TOKEN + " 0@@\n@@QDR-END " + TOKEN + " zero@@\n@@QDR-END " + TOKEN + " 0@@ trailing";
        c = read(out("", fake, 1, "", true), 1 << 20);
        check(fake.equals(c.console()) && c.exitCode() == 1 && c.done(), "lines that only look like markers are console");

        String korean = "한글 결과 : OK";
        c = read(out("", korean, 0, "", true), 1 << 20);
        check(korean.equals(c.console()), "UTF-8 text");

        c = read(out("", "a\r\nb\r", 0, "after-case words\n", true), 1 << 20);
        check("a\r\nb\r".equals(c.console()) && c.afterText().contains("after-case words"), "carriage returns, and the text after the case");
    }

    /** Any split of the stream gives the same reading. */
    static void consoleChunks() throws Exception {
        String text = out("set-up\n", "line 1\n@@QDR-\nline 3 @@QDR-END\nlast", 7, "x\n", true);
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        RegressionConsole whole = read(text, 1 << 20);
        java.util.Random r = new java.util.Random(4);
        for (int round = 0; round < 300; round++) {
            RegressionConsole c = new RegressionConsole(TOKEN, 1 << 20);
            int i = 0;
            while (i < b.length) {
                int n = round == 0 ? 1 : 1 + r.nextInt(12);
                n = Math.min(n, b.length - i);
                c.feed(b, i, n);
                i += n;
            }
            c.close();
            if (!whole.console().equals(c.console()) || !c.done() || c.exitCode() != 7 || !c.afterText().equals(whole.afterText())) {
                check(false, "split " + round + " read differently: " + c.console());
            }
        }
        check("line 1\n@@QDR-\nline 3 @@QDR-END\nlast".equals(whole.console()), "partial markers are console");
    }

    static void consoleBounded() throws Exception {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 100_000; i++) big.append("line ").append(i).append('\n');
        String text = out("", big.toString() + "THE END", 0, "", true);
        RegressionConsole c = read(text, 64 * 1024);
        String s = c.console();
        long all = big.length() + "THE END".length();
        check(c.consoleBytes() == all, "every byte counted: " + c.consoleBytes() + " of " + all);
        check(c.consoleBytesLeftOut() == all - 64 * 1024, "the middle left out: " + c.consoleBytesLeftOut());
        check(s.startsWith("line 0\nline 1\n") && s.endsWith("line 99999\nTHE END"), "head and tail kept");
        check(s.contains("bytes of console left out by the tester"), "the gap is marked");
        check(s.length() < 70 * 1024, "memory is bounded: " + s.length());

        // A line of 10 MB without a newline, then the end marker
        RegressionConsole c2 = new RegressionConsole(TOKEN, 1024);
        byte[] head = ("@@QDR-START " + TOKEN + "@@\n").getBytes(StandardCharsets.US_ASCII);
        c2.feed(head, 0, head.length);
        byte[] chunk = new byte[1 << 20];
        Arrays.fill(chunk, (byte) 'x');
        for (int i = 0; i < 10; i++) c2.feed(chunk, 0, chunk.length);
        byte[] end = ("\n@@QDR-END " + TOKEN + " 0@@\n@@QDR-DONE " + TOKEN + "@@\n").getBytes(StandardCharsets.US_ASCII);
        c2.feed(end, 0, end.length);
        c2.close();
        check(c2.done() && c2.consoleBytes() == 10L << 20, "a 10 MB line: " + c2.consoleBytes());
    }

    static void consoleBroken() throws Exception {
        RegressionConsole c = read("docker: Error response from daemon: no space left on device.\n", 1 << 20);
        check(!c.started() && c.setupTail().contains("no space left"), "docker run failed: no start");

        c = read("@@QDR-START " + TOKEN + "@@\nhalf of it\n", 1 << 20);
        check(c.started() && !c.ended() && "half of it\n".equals(c.console()), "the container died during the case");

        c = read(out("", "all of it", 0, "", false), 1 << 20);
        check(c.ended() && !c.done(), "the after-case check did not finish");

        c = read("@@QDR-START " + TOKEN.replace('0', '1') + "@@\nx\n", 1 << 20);
        check(!c.started(), "another token does not start the case");
    }

    // ------------------------------------------------------------------ health

    static void health() throws Exception {
        check(RegressionHealth.fault(5000, 1024, 0, 0) == null, "healthy");
        check(RegressionHealth.fault(-1, 1024, 0, 0) == null, "no disk sample is no fault");
        check(RegressionHealth.fault(1023, 1024, 0, 0).contains("free disk space fell to 1023 MB"), "disk below the floor");
        check(RegressionHealth.fault(5000, 1024, 2, 0).contains("killed 2 process(es) for memory"), "memory");
        check(RegressionHealth.fault(5000, 1024, 0, 1).contains("process limit"), "pids");

        long[] v2 = RegressionHealth.containerCounters("memory oom_kill 3\npids max 2\n");
        check(v2[0] == 3 && v2[1] == 2, "counters");
        long[] none = RegressionHealth.containerCounters(null);
        check(none[0] == 0 && none[1] == 0, "no counters file");
        long[] junk = RegressionHealth.containerCounters("memory oom_kill x\nfoo\n");
        check(junk[0] == 0, "junk is no counter");

        Path dir = Files.createTempDirectory("regression_health");
        try {
            AtomicLong oom = new AtomicLong(10);
            RegressionHealth h = new RegressionHealth(Arrays.asList(dir, null, dir.resolve("gone")), 20, oom::get);
            h.start();
            oom.addAndGet(2);
            Thread.sleep(80);
            h.stop();
            check(h.diskFreeMinMb() >= 0 && dir.toString().equals(h.diskFreeMinPath()), "free space sampled");
            check(h.hostOomKills() == 2, "host oom kills while the case ran: " + h.hostOomKills());
            RegressionHealth unknown = new RegressionHealth(Collections.singletonList(dir), 20, () -> -1);
            unknown.start();
            unknown.stop();
            check(unknown.hostOomKills() == 0, "unknown oom count is no kill");
        } finally {
            SafeIo.deleteDirectory(dir.toFile());
        }
        check(RegressionHealth.vmstatOomKills() >= -1, "vmstat read");

        // The host setting that decides whether a crash leaves a core file CTP's check finds
        check(com.navercorp.cubridqa.builder.exec.RegressionExecutor.coreSettingProblem("core") == null, "core");
        check(com.navercorp.cubridqa.builder.exec.RegressionExecutor.coreSettingProblem("core.%e.%p") == null, "core.%e.%p");
        check(com.navercorp.cubridqa.builder.exec.RegressionExecutor.coreSettingProblem(
            "|/usr/lib/systemd/systemd-coredump %P %u").contains("systemd-coredump"), "a pipe hides cores");
        check(com.navercorp.cubridqa.builder.exec.RegressionExecutor.coreSettingProblem("/var/crash/core.%p").contains("does not look"),
            "an absolute path hides cores");
        check(com.navercorp.cubridqa.builder.exec.RegressionExecutor.coreSettingProblem("%e.dump").contains("core*"), "other names");
        check(com.navercorp.cubridqa.builder.exec.RegressionExecutor.coreSettingProblem(null) != null, "unreadable");
    }

    // ------------------------------------------------------------------ answer

    static RegressionAnswer ran(String result) throws Exception {
        RegressionAnswer a = new RegressionAnswer();
        a.console = read(out("", "console text", 0, "", true), 1 << 20);
        a.result = result;
        a.floorMb = 1024;
        a.diskFreeMinMb = 50_000;
        a.sshHost = "192.168.2.154";
        a.sshPort = 22;
        a.sshUser = "qa";
        a.tester = "func45:8090";
        return a;
    }

    static void answer() throws Exception {
        RegressionAnswer ok = ran("x : OK\n");
        JSONObject j = ok.toJson();
        check(ok.fault() == null && j.getBoolean("caseRan") && "".equals(j.getString("fault")), "a case that ran is no fault");
        check("console text".equals(j.getString("console")) && "x : OK\n".equals(j.getString("result")), "texts");
        check(j.getJSONObject("address").getString("host").equals("192.168.2.154") && j.getJSONObject("address").getInt("port") == 22,
            "the account QAHome logs in to");
        check(!RegressionRequest.isFault(new JSONObject().put("regression", j)), "the Builder sees no fault");

        RegressionAnswer failed = ran("x : NOK\n");
        check(failed.fault() == null, "a failed case is no fault");

        RegressionAnswer timedOut = ran("");
        timedOut.timedOut = true;
        check(timedOut.fault() == null && timedOut.toJson().getBoolean("timedOut"), "a timeout after which the check ran is no fault");

        RegressionAnswer disk = ran("x : NOK\n");
        disk.diskFreeMinMb = 100;
        check(disk.fault().contains("free disk space"), "a failure on a full disk is a fault");
        check(RegressionRequest.isFault(new JSONObject().put("regression", disk.toJson())), "the Builder sees the fault");

        RegressionAnswer oom = ran("x : OK\n");
        oom.oomKills = 1;
        check(oom.fault().contains("memory"), "even a pass while the kernel killed for memory");

        RegressionAnswer noStart = new RegressionAnswer();
        noStart.console = read("ERROR: CUBRID verification failed\n", 1 << 20);
        check(noStart.fault().startsWith("the case did not start: ERROR: CUBRID verification failed"), noStart.fault());
        check(!noStart.toJson().getBoolean("caseRan"), "not run");

        RegressionAnswer died = new RegressionAnswer();
        died.console = read("@@QDR-START " + TOKEN + "@@\nx\n", 1 << 20);
        check(died.fault().contains("ended while the case ran"), died.fault());
        died.timedOut = true;
        check(died.fault().contains("could not be ended after its timeout"), died.fault());

        RegressionAnswer hung = new RegressionAnswer();
        hung.console = read(out("", "x", 0, "", false), 1 << 20);
        check(hung.fault().contains("after-case check did not finish"), hung.fault());

        RegressionAnswer noCtp = ran("x : OK\n");
        noCtp.finalCheckExit = 9;
        check(noCtp.fault().contains("shell_utils.sh"), noCtp.fault());

        RegressionAnswer image = new RegressionAnswer();
        image.fault = "no image of the build: download failed";
        check(image.fault().equals("no image of the build: download failed") && !image.caseRan(), "the executor's own fault");
        check(new RegressionAnswer().fault().equals("no container ran"), "nothing ran");

        // The tester's reply carries the answer to the Builder
        JSONObject reply = TestOrchestrator.convertToJSONObject(TestResult.builder().testName("t").status("fail")
            .regression(failed.toJson()).build());
        check(reply.getJSONObject("regression").getString("result").equals("x : NOK\n"), "the reply has the answer");
        check(!TestOrchestrator.convertToJSONObject(TestResult.builder().testName("t").status("pass").build()).has("regression"),
            "other replies are as before");
    }

    // ------------------------------------------------------------------ script

    /** The script's run part, by bash, with /workspace in a temporary directory and stand-ins for the case and CTP. */
    static void script(Path root) throws Exception {
        Path ws = root.resolve("workspace");
        Path cases = ws.resolve("testcases/shell/_01/x/cases");
        Path initPath = ws.resolve("CTP/shell/init_path");
        Path home = root.resolve("home");
        Files.createDirectories(cases);
        Files.createDirectories(initPath);
        Files.createDirectories(home);
        Files.write(cases.resolve("x.result"), "x : OK committed to the repository\n".getBytes(StandardCharsets.UTF_8));
        Files.write(ws.resolve("x.result"), "left over\n".getBytes(StandardCharsets.UTF_8));
        // A case: its console without a last newline, its environment, a fake marker, its result
        Files.write(cases.resolve("x.sh"), ("echo \"big=$TEST_BIG_SPACE charset=$CUBRID_CHARSET quote=$QUOTED\"\n"
            + "echo \"ssh=[$TEST_SSH_HOST]\"\n"
            + "echo \"@@QDR-END " + TOKEN + "x 0@@\"\n"
            + "echo 'to stderr' >&2\n"
            + "echo 'x-1 : OK' >> x.result\n"
            + "printf 'no newline at the end'\n"
            + "exit 4\n").getBytes(StandardCharsets.UTF_8));
        // CTP's check, stood in: as do_check_more_errors, it appends to the result and names the host
        Files.write(initPath.resolve("shell_utils.sh"), ("function do_check_more_errors {\n"
            + "  d=${1%/cases*}; n=${d##*/}\n"
            + "  echo \" : NOK found core file on host $(hostname -i)(~/ERROR_BACKUP) port $TEST_SSH_PORT user $USER skip=$SKIP_CHECK_FATAL_ERROR\" >> $d/cases/$n.result\n"
            + "  echo checked in $(pwd)\n"
            + "  cp a b; tar cf c d\n"
            + "}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(cases.resolve("x.sh"), ("SKIP_CHECK_FATAL_ERROR=TRUE\n" + new String(Files.readAllBytes(cases.resolve("x.sh")),
            StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));

        TreeMap<String, String> env = new TreeMap<>();
        env.put("TEST_BIG_SPACE", root.resolve("big").toString());
        env.put("CUBRID_CHARSET", "en_US");
        env.put("QUOTED", "it's \"so\" $HOME");
        String body = RegressionScript.body("x.sh", TOKEN, env, "10.0.0.7", 2222, "qa");
        String script = "export TESTCASE_DIR=" + cases + "\nexport init_path=" + initPath + "\n"
            + body.replace("/workspace", ws.toString());
        Files.createDirectories(root.resolve("big"));
        Files.write(root.resolve("big/old"), new byte[1]);
        Path file = root.resolve("run.sh");
        Files.write(file, script.getBytes(StandardCharsets.UTF_8));

        ProcessBuilder pb = new ProcessBuilder("bash", file.toString()).redirectErrorStream(true);
        pb.environment().put("HOME", home.toString());
        pb.environment().remove("TEST_SSH_HOST");
        Process p = pb.start();
        RegressionConsole c = new RegressionConsole(TOKEN, 1 << 20);
        c.readAll(p.getInputStream());
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, "the script ends well");
        check(c.done() && c.exitCode() == 4, "markers and the case's exit code: " + c.exitCode());
        String expected = "big=" + root.resolve("big") + " charset=en_US quote=it's \"so\" $HOME\n"
            + "ssh=[]\n"
            + "@@QDR-END " + TOKEN + "x 0@@\n"
            + "to stderr\n"
            + "no newline at the end";
        check(expected.equals(c.console()), "the case's console exactly, stderr in it:\n" + c.console());
        check(!Files.exists(root.resolve("big/old")), "TEST_BIG_SPACE emptied before the case, as CTP does");

        Path out = ws.resolve("regression");
        String result = new String(Files.readAllBytes(out.resolve(RegressionScript.RESULT_FILE)), StandardCharsets.UTF_8);
        check(result.startsWith("\nx-1 : OK\n"), "the result starts empty, as CTP's 'echo >': " + result);
        check(!result.contains("committed") && !result.contains("left over"), "no old result counts");
        check(result.contains(" : NOK found core file on host 10.0.0.7(~/ERROR_BACKUP) port 2222 user qa skip=TRUE"),
            "the check names the tester's account and reads SKIP_CHECK_FATAL_ERROR: " + result);
        String check = new String(Files.readAllBytes(out.resolve(RegressionScript.FINAL_CHECK_FILE)), StandardCharsets.UTF_8);
        check(check.contains("checked in " + home), "the check runs from the home directory: " + check);
        check("0".equals(new String(Files.readAllBytes(out.resolve(RegressionScript.FINAL_CHECK_EXIT_FILE)), StandardCharsets.UTF_8).trim()),
            "the check's exit code");
        String pid = new String(Files.readAllBytes(out.resolve(RegressionScript.CASE_PID_FILE)), StandardCharsets.UTF_8).trim();
        check(pid.matches("[0-9]+"), "the case's pid: " + pid);
        String exported = new String(Files.readAllBytes(out.resolve(RegressionScript.ENV_FILE)), StandardCharsets.UTF_8);
        check(exported.contains("TEST_BIG_SPACE") && exported.contains("TESTCASE_DIR"), "the case's environment for a timeout");
        check(Files.exists(out.resolve(RegressionScript.COUNTERS_FILE)), "counters file written");

        // Without CTP the check cannot run: a fault, not a pass
        Files.delete(initPath.resolve("shell_utils.sh"));
        Process p2 = pb.start();
        RegressionConsole c2 = new RegressionConsole(TOKEN, 1 << 20);
        c2.readAll(p2.getInputStream());
        p2.waitFor(60, TimeUnit.SECONDS);
        check("9".equals(new String(Files.readAllBytes(out.resolve(RegressionScript.FINAL_CHECK_EXIT_FILE)), StandardCharsets.UTF_8).trim()),
            "no CTP: exit 9");

        // Bad input never reaches the script
        for (String[] bad : new String[][]{{"x y.sh", TOKEN}, {"x.sh", "short"}, {"x';rm.sh", TOKEN}}) {
            try {
                RegressionScript.body(bad[0], bad[1], null, "h", 22, "u");
                check(false, "accepted " + bad[0] + " " + bad[1]);
            } catch (IllegalArgumentException expectedFailure) {
                check(true, "refused");
            }
        }
        check(RegressionScript.timeoutScript().contains("cubrid service stop") && !RegressionScript.timeoutScript().contains("\\.sh"),
            "the timeout ends CUBRID as CTP does, but not by killing every .sh");
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
        checks++;
    }
}
