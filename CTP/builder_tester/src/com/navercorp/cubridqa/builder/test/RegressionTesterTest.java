package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.ResultText;
import com.navercorp.cubridqa.builder.regression.CaseCrashes;
import com.navercorp.cubridqa.builder.regression.CrashStore;
import com.navercorp.cubridqa.builder.regression.CubridConf;
import com.navercorp.cubridqa.builder.regression.DiskProbe;
import com.navercorp.cubridqa.builder.regression.RegressionAnswer;
import com.navercorp.cubridqa.builder.regression.RegressionConsole;
import com.navercorp.cubridqa.builder.regression.RegressionHealth;
import com.navercorp.cubridqa.builder.regression.RegressionRequest;
import com.navercorp.cubridqa.builder.regression.RegressionScript;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.TestResult;
import com.navercorp.cubridqa.builder.tester.stats.TestExecutionMetrics;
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
        queue();
        Path root = Files.createTempDirectory("regression_tester_test");
        try {
            script(root);
            ownCtp(root.resolve("own_ctp"));
            for (String mode : new String[] {"full", "stacks", "renamed", "inside"}) crash(root.resolve(mode), mode);
            containerGone(root.resolve("gone"));
            halfCore(root.resolve("half"));
            lateAnswer(root.resolve("late_answer"));
            notAsked(root.resolve("not_asked"));
            checkEnds(root.resolve("ends"));
            groupAndLateResult(root.resolve("group"));
            fullStack(root.resolve("full_stack"));
            snapshot(root.resolve("snapshot"));
            timeout(root.resolve("timeout"));
            leftBehind(root.resolve("left"));
            diskFull(root.resolve("full_disk"));
            longResult(root.resolve("long"));
        } finally {
            for (Container c : started) {
                if (c.process.isAlive()) c.gone();
            }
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

        // CTP writes the length of all of it into the row, counted as Java counts
        for (String unit : new String[] {"x", "\u00e9", "\uacb0\uacfc\n", "a\ud83d\ude00"}) {
            StringBuilder whole = new StringBuilder(" ");
            while (whole.length() < 200_000) whole.append(unit);
            for (String last : new String[] {"", "\n"}) {
                RegressionConsole w = read(out("", whole + last, 0, "", true), 50_001);
                check(w.consoleBytesLeftOut() > 0 && w.console().length() + w.consoleCharsLeftOut() == whole.length() + last.length(),
                    "the whole length: " + w.console().length() + " + " + w.consoleCharsLeftOut() + " of " + whole.length());
            }
        }
        check(read(out("", "short \uacb0", 0, "", true), 50_001).consoleCharsLeftOut() == 0, "nothing left out");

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

        // What the script itself prints, after something that left its line without an end
        String mark = null;
        for (String l : RegressionScript.body("x.sh", TOKEN, null).split("\n")) {
            if (l.startsWith("printf ") && l.contains("@@QDR-START ")) mark = l;
        }
        Process p = new ProcessBuilder("bash", "-c", "printf 'no end of line'; " + mark + "; echo x").start();
        c = new RegressionConsole(TOKEN, 1 << 20);
        c.readAll(p.getInputStream());
        check(c.started() && "x\n".equals(c.console()), "an unfinished line hides the start of the case: " + mark);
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

        // The longest wait for the disk while the case ran, from the tester's probe
        DiskProbe probe = new DiskProbe(n -> sleep(n == 1 ? 300 : 1), "/work", 1, 200, 10_000, 4, 200, 0, System::nanoTime);
        probe.probe();
        RegressionHealth waits = new RegressionHealth(Collections.emptyList(), 20, () -> -1, probe);
        waits.start();
        probe.probe();
        waits.stop();
        check(waits.diskSyncMaxMs() >= 300 && waits.diskSyncMaxMs() < 5_000, "the longest wait while the case ran: " + waits.diskSyncMaxMs());
        RegressionHealth later = new RegressionHealth(Collections.emptyList(), 20, () -> -1, probe);
        later.start();
        probe.probe();
        later.stop();
        check(later.diskSyncMaxMs() < 200, "the next case did not see it: " + later.diskSyncMaxMs());
        // in how much of the time the disk was slow; the write of this one waits for ever
        check(later.diskSlowPercent() == 0, "a fast disk: " + later.diskSlowPercent());
        DiskProbe hangs = new DiskProbe(n -> sleep(600_000), "/work", 1, 10_000, 60_000, 4, 1, 0, System::nanoTime);
        hangs.start();
        for (int i = 0; i < 1000 && hangs.slowTotalMs() == 0; i++) sleep(10);
        RegressionHealth slow = new RegressionHealth(Collections.emptyList(), 20, () -> -1, hangs);
        slow.start();
        sleep(200);
        slow.stop();
        check(slow.diskSlowPercent() >= 50 && slow.diskSlowPercent() <= 100, "slow all the time: " + slow.diskSlowPercent());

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
        a.finalCheckExit = 0;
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

        // a disk that hung: no judgement of the product, unless the case passed or left a crash
        RegressionAnswer stalled = ran("x : NOK\n");
        stalled.diskStallMs = 10_000;
        stalled.diskSyncMaxMs = 9_999;
        for (String text : new String[] {"x : OK\n", "x : NOK\n", "x : NOK found core file on host\n", ""}) {
            RegressionAnswer refused = ran(text);
            refused.scratch = true;
            check(refused.fault() == null, "files in RAM are no fault");
            refused.refusedWrites = 2;
            check(refused.fault().equals("the RAM device under the case's files refused 2 write(s) while it ran"), "whatever it says, a crash too: " + refused.fault());
            check(refused.toJson().getJSONObject("health").getLong("refusedWrites") == 2 && refused.toJson().getJSONObject("health").getBoolean("scratch"), "the answer has both");
            RegressionAnswer lost = ran(text);
            lost.scratch = true;
            check(!lost.toJson().getJSONObject("health").getBoolean("scratchLost"), "a device that stayed is no fault");
            lost.scratchLost = true;
            check("the RAM device under the case's files was gone or made anew when it ended".equals(lost.fault()), "whatever it says, a device that went: " + lost.fault());
            check(lost.toJson().getJSONObject("health").getBoolean("scratchLost"), "the answer says so");
        }
        check(stalled.fault() == null, "a slow disk is no fault");
        stalled.diskSyncMaxMs = 42_000;
        check(stalled.fault().equals("the disk hung while the case ran (a synced 4 KB write took 42 s), and it failed"), stalled.fault());
        check(stalled.toJson().getJSONObject("health").getLong("diskSyncMaxMs") == 42_000
            && stalled.toJson().getJSONObject("health").getLong("diskStallMs") == 10_000, "the answer has the time and the limit");
        stalled.timedOut = true;
        check(stalled.fault().endsWith("and it timed out"), stalled.fault());
        stalled.coresFound = 1;
        check(stalled.fault() == null, "a core counts whatever the disk did");
        stalled.coresFound = -1;
        stalled.result = "x : OK\n: NOK found core file on host 10.0.0.7(~/ERROR_BACKUP/x)\n";
        check(stalled.fault() == null, "and one found inside a case that did not end");
        stalled.result = "x : NOK\n";
        stalled.coresFound = 0;
        stalled.timedOut = false;
        stalled.passed = true;
        check(stalled.fault() == null, "a pass counts");
        stalled.passed = false;
        // the failure of a run alone is recorded: a shorter wait excuses it, but nothing else
        stalled.diskStallMs = 60_000;
        check(stalled.fault() == null, "42 s beside a case of a suite: its failure counts, and it runs again alone");
        stalled.diskAloneStallMs = 10_000;
        check("the disk hung while the case ran alone (a synced 4 KB write took 42 s), and it failed".equals(stalled.fault()), "a failure alone: " + stalled.fault());
        stalled.passed = true;
        check(stalled.fault() == null, "a pass alone counts");
        stalled.passed = false;
        stalled.coresFound = 1;
        check(stalled.fault() == null, "a crash alone counts");
        stalled.coresFound = 0;
        stalled.timedOut = true;
        check(stalled.fault() == null, "42 s in an hour say nothing about a timeout");
        stalled.timedOut = false;
        stalled.diskSyncMaxMs = 9_999;
        check(stalled.fault() == null, "nor less than 10 s about a failure");
        stalled.diskStallMs = 5_000;
        check("the disk hung while the case ran (a synced 4 KB write took 9 s), and it failed".equals(stalled.fault()),
            "a lower limit for all cases holds alone too: " + stalled.fault());
        stalled.diskStallMs = stalled.diskAloneStallMs = 0;
        check(stalled.fault() == null, "no probe, no such fault");

        // a timeout beside many shorter waits: when the disk was slow in half of the time
        RegressionAnswer slow = ran("");
        slow.timedOut = true;
        slow.diskStallMs = 60_000;
        slow.diskSyncMaxMs = 42_000;
        slow.diskSlowPercent = 49;
        check(slow.fault() == null && !slow.toJson().getBoolean("diskFault"), "slow in 49% of the time: a timeout: " + slow.fault());
        slow.diskSlowPercent = 50;
        check("the disk was slow in 50% of the time (a synced 4 KB write took up to 42 s), and the case timed out".equals(slow.fault()), "in 50%: " + slow.fault());
        check(slow.toJson().getBoolean("diskFault") && slow.toJson().getJSONObject("health").getInt("diskSlowPercent") == 50, "the answer says whose fault it is");
        slow.oomKills = 1;
        check(slow.fault().contains("memory") && !slow.toJson().getBoolean("diskFault"), "not the disk's alone when memory was short, too");
        slow.oomKills = 0;
        slow.coresFound = 1;
        check(slow.fault() == null && !slow.toJson().getBoolean("diskFault"), "a crash counts");
        slow.coresFound = 0;
        slow.timedOut = false;
        check(slow.fault() == null, "a failure in the suite runs again anyway");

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

        // A crash in the result counts, however far the container came after it; no other line does
        for (RegressionAnswer cut : new RegressionAnswer[] {died, hung}) {
            for (String line : new String[] {": NOK found core file on host h(~/ERROR_BACKUP/a)", ": NOK found fatal error on host h(a)",
                    " : NOK found SERVER-START error on host h (a)", ": NOK found core file (CTP's check of it did not finish)"}) {
                cut.result = "x-1 : OK\n" + line + "\n";
                check(cut.fault() == null && cut.caseRan(), line + ": " + cut.fault());
            }
            for (String line : new String[] {"", "x-1 : NOK", "x-1 : NOK found core", "x-1 : NOK found 3 rows"}) {
                cut.result = line;
                check(cut.fault() != null && !cut.caseRan(), "no crash: " + line);
            }
            cut.result = ": NOK found core file on host h(a)";
            cut.floorMb = 1024;
            cut.diskFreeMinMb = 10;
            check(cut.fault().contains("free disk space"), "but not on a full disk: " + cut.fault());
        }

        // Nobody knows what a check that did not come to its end would have found
        RegressionAnswer noCtp = ran("x : OK\n");
        noCtp.finalCheckExit = 9;
        noCtp.finalCheck = "regression: CTP's shell_utils.sh cannot be read\n";
        check(noCtp.fault().equals("CTP's after-case check ended with exit code 9: regression: CTP's shell_utils.sh cannot be read"), noCtp.fault());
        noCtp.finalCheckExit = 137;
        noCtp.finalCheck = null;
        check(noCtp.fault().equals("CTP's after-case check ended with exit code 137: no output"), noCtp.fault());
        noCtp.finalCheckExit = null;
        check(noCtp.fault().equals("CTP's after-case check ended with no exit code: no output"), noCtp.fault());
        noCtp.result = "x : OK\n: NOK found core file (CTP's check of it did not finish)\n";
        check(noCtp.fault() == null, "but a crash counts: " + noCtp.fault());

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

        // ... and what the case took, for the Builder's profile
        TestResult.Builder run = TestResult.builder().testName("t").status("pass").regression(failed.toJson());
        JSONObject took = TestOrchestrator.convertToJSONObject(run.executionMetrics(TestExecutionMetrics.builder().durationMs(1234)
            .cpuPctMean(50).memMbMean(300).memMbPeak(500).bytesReadMb(7).bytesWriteMb(8).build()).build()).getJSONObject("executionMetrics");
        check(took.getLong("duration_ms") == 1234 && took.getDouble("cpu_pct_mean") == 50 && took.getDouble("mem_mb_mean") == 300
            && took.getDouble("mem_mb_peak") == 500 && took.getDouble("bytes_read_mb") == 7 && took.getDouble("bytes_write_mb") == 8, "what it took: " + took);
        reply = TestOrchestrator.convertToJSONObject(run.executionMetrics(TestExecutionMetrics.builder().durationMs(1234)
            .cpuPctMean(Double.NaN).memMbMean(300).memMbPeak(Double.POSITIVE_INFINITY).build()).build());
        check(reply.getJSONObject("executionMetrics").getDouble("mem_mb_mean") == 300 && !reply.getJSONObject("executionMetrics").has("cpu_pct_mean")
            && !reply.toString().contains("mem_mb_peak"), "a figure that is no number does not cost the answer: " + reply);
    }

    // ------------------------------------------------------------------ the tester's queue

    /** Whose turn it is, and what a slow disk changes. */
    static void queue() {
        TestOrchestrator.QueueToken longCase = new TestOrchestrator.QueueToken("1", "long", true, false, 900_000);
        TestOrchestrator.QueueToken shortCase = new TestOrchestrator.QueueToken("2", "short", true, false, 1_000);
        TestOrchestrator.QueueToken devLong = new TestOrchestrator.QueueToken("3", "dev", false, false, 60_000);
        TestOrchestrator.QueueToken devShort = new TestOrchestrator.QueueToken("4", "dev2", false, false, 500);
        TestOrchestrator.QueueToken alone = new TestOrchestrator.QueueToken("5", "alone", true, true, 1_800_000);
        check(TestOrchestrator.head(Arrays.asList(shortCase, longCase), t -> false) == longCase, "the longest first");
        check(TestOrchestrator.head(Arrays.asList(shortCase, devShort, longCase), t -> false) == devShort, "the shortest test of a developer before the longest case of a suite");
        check(TestOrchestrator.head(Arrays.asList(devShort, longCase, devLong), t -> false) == devLong, "the longest of theirs first");
        java.util.concurrent.PriorityBlockingQueue<TestOrchestrator.QueueToken> q =
            new java.util.concurrent.PriorityBlockingQueue<>(Arrays.asList(shortCase, devShort, longCase, alone, devLong));
        check(q.poll() == alone && q.poll() == devLong && q.poll() == devShort && q.poll() == longCase && q.poll() == shortCase, "the same order in the queue itself");
        check(TestOrchestrator.head(Arrays.asList(shortCase, devShort, longCase, devLong), t -> true) == devLong,
            "a slow disk: the longest of the others does not wait behind regression cases");
        check(TestOrchestrator.head(Arrays.asList(shortCase, longCase), t -> true) == null, "only regression cases: they wait");
        check(TestOrchestrator.head(Arrays.asList(shortCase, devLong), t -> { throw new IllegalStateException(); }) == devLong,
            "the disk is asked only when it is a regression case's turn");
        check(TestOrchestrator.head(Arrays.asList(shortCase, alone, devLong), t -> false) == alone, "a case that runs alone, on a fast disk");
        check(TestOrchestrator.head(Arrays.asList(shortCase, alone, longCase), t -> t == alone) == longCase,
            "a slow disk with few tests: it waits, the cases of a suite do not");
        check(TestOrchestrator.head(Arrays.asList(shortCase, alone, longCase, devLong), t -> t == alone) == devLong, "nor does a developer's test");
        check(TestOrchestrator.head(Arrays.asList(shortCase, alone, longCase, devLong), t -> true) == devLong, "with many: neither starts");
        check(TestOrchestrator.head(Collections.<TestOrchestrator.QueueToken>emptyList(), t -> true) == null, "nothing waits");

        // The Builder gives a case up that has no answer for hours, so nobody may go first for ever
        long now = System.nanoTime();
        long minute = 60_000_000_000L;
        TestOrchestrator.QueueToken waits = new TestOrchestrator.QueueToken("6", "waits", true, false, 900_000, now - 110 * minute);
        TestOrchestrator.QueueToken tooLong = new TestOrchestrator.QueueToken("7", "too long", true, false, 900, now - 121 * minute);
        TestOrchestrator.QueueToken longest = new TestOrchestrator.QueueToken("8", "longest", true, false, 800, now - 130 * minute);
        check(TestOrchestrator.head(Arrays.asList(longCase, waits, devShort), t -> false) == devShort, "after 110 minutes a case of a suite still lets the others go");
        check(TestOrchestrator.head(Arrays.asList(longCase, tooLong, alone, devLong), t -> false) == tooLong, "after two hours it goes first, short as it is");
        check(TestOrchestrator.head(Arrays.asList(tooLong, longCase, longest, devLong), t -> false) == longest, "of two the one that waits longer");
        check(TestOrchestrator.head(Arrays.asList(tooLong, devLong, longCase), t -> true) == devLong, "a slow disk holds it as before, and nobody waits behind it");
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ script

    /** The script's run part, by bash, with /workspace in a temporary directory and stand-ins for the case and CTP. */
    static void script(Path root) throws Exception {
        Path ws = root.resolve("workspace");
        Path cases = ws.resolve("testcases/shell/_01/x/cases");
        Path initPath = ws.resolve("CTP/shell/init_path");
        Path home = root.resolve("home");
        Path account = root.resolve("account");   // the home of the account QAHome logs in to; not there in a container
        Files.createDirectories(cases);
        Files.createDirectories(initPath);
        Files.createDirectories(home);
        Files.write(cases.resolve("x.result"), "x : OK committed to the repository\n".getBytes(StandardCharsets.UTF_8));
        Files.write(ws.resolve("x.result"), "left over\n".getBytes(StandardCharsets.UTF_8));
        Path conf = Files.createDirectories(root.resolve("CUBRID/conf"));
        for (String f : new String[] {"cubrid.conf", "cubrid.conf.org", "cubrid_broker.conf.org", "cubrid_gateway.conf.org", "cubrid_ha.conf.org", "own.conf.org"}) {
            Files.write(conf.resolve(f), new byte[1]);
        }
        for (String f : new String[] {"var/CUBRID_SOCK/old", "log/server/old.err", "log/old.log"}) {
            Files.createDirectories(root.resolve("CUBRID").resolve(f).getParent());
            Files.write(root.resolve("CUBRID").resolve(f), new byte[1]);
        }
        Path made = Files.createDirectories(ws.resolve("regression").resolve(CubridConf.DIR));
        Files.write(made.resolve("cubrid.conf"), "cubrid_port_id = 1568\n".getBytes(StandardCharsets.UTF_8));
        Files.write(made.resolve("cubrid_ha.conf"), "ha_port_id = 19909\n".getBytes(StandardCharsets.UTF_8));
        // A case: its console without a last newline, its environment, a fake marker, its result
        Files.write(cases.resolve("x.sh"), ("echo \"big=$TEST_BIG_SPACE charset=$CUBRID_CHARSET quote=$QUOTED\"\n"
            + "echo \"ssh=[$TEST_SSH_HOST]\"\n"
            + "echo $(ls $CUBRID/conf) $(cat $CUBRID/conf/cubrid.conf $CUBRID/conf/cubrid_ha.conf)\n"
            + "echo $(cd $CUBRID; find var log | sort) $(umask)\n"
            + "echo \"@@QDR-END " + TOKEN + "x 0@@\"\n"
            + "echo 'to stderr' >&2\n"
            + "echo 'x-1 : OK' >> x.result\n"
            + "printf 'no newline at the end'\n"
            + "exit 4\n").getBytes(StandardCharsets.UTF_8));
        // CTP's check, stood in: as do_check_more_errors, it appends to the result and names the host
        Files.write(initPath.resolve("shell_utils.sh"), ("function do_check_more_errors {\n"
            + "  d=${1%/cases*}; n=${d##*/}\n"
            + "  echo \" : NOK found core file on host $(hostname -i)(~/ERROR_BACKUP) port $TEST_SSH_PORT user $USER skip=$SKIP_CHECK_FATAL_ERROR\" >> $d/cases/$n.result\n"
            + "  echo checked in $(pwd) excludes=[$CTP_CORE_EXCLUDE_FILE]\n"
            + "}\nfunction do_save_snapshot_by_type { :; }\n").getBytes(StandardCharsets.UTF_8));
        CaseCrashes.install(initPath, ws.resolve("regression"), ws.resolve("regression").toString(), "10.0.0.7", 2222, "qa", account.toString(), "");
        Files.write(cases.resolve("x.sh"), ("SKIP_CHECK_FATAL_ERROR=TRUE\n" + new String(Files.readAllBytes(cases.resolve("x.sh")),
            StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));

        TreeMap<String, String> env = new TreeMap<>();
        env.put("TEST_BIG_SPACE", root.resolve("big").toString());
        env.put("CUBRID_CHARSET", "en_US");
        env.put("QUOTED", "it's \"so\" $HOME");
        String body = RegressionScript.body("x.sh", TOKEN, env);
        String script = "export TESTCASE_DIR=" + cases + "\nexport init_path=" + initPath + "\n"
            + body.replace("/workspace", ws.toString());
        Files.createDirectories(root.resolve("big"));
        Files.write(root.resolve("big/old"), new byte[1]);
        Path file = root.resolve("run.sh");
        Files.write(file, script.getBytes(StandardCharsets.UTF_8));

        ProcessBuilder pb = new ProcessBuilder("bash", file.toString()).redirectErrorStream(true);
        pb.environment().put("HOME", home.toString());
        pb.environment().put("CUBRID", root.resolve("CUBRID").toString());
        pb.environment().remove("TEST_SSH_HOST");
        Process p = pb.start();
        RegressionConsole c = new RegressionConsole(TOKEN, 1 << 20);
        c.readAll(p.getInputStream());
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, "the script ends well");
        check(c.done() && c.exitCode() == 4, "markers and the case's exit code: " + c.exitCode());
        String expected = "big=" + root.resolve("big") + " charset=en_US quote=it's \"so\" $HOME\n"
            + "ssh=[]\n"
            + "cubrid.conf cubrid_ha.conf own.conf.org cubrid_port_id = 1568 ha_port_id = 19909\n"
            + "log log/server var 0002\n"
            + "@@QDR-END " + TOKEN + "x 0@@\n"
            + "to stderr\n"
            + "no newline at the end";
        check(expected.equals(c.console()), "the case's console exactly, stderr in it; the request's configuration files in place, the set-up's four "
            + "*.conf.org gone, nothing in var and log, the umask of an account of its own:\n" + c.console());
        check(!Files.exists(root.resolve("big/old")), "TEST_BIG_SPACE emptied before the case, as CTP does");

        Path out = ws.resolve("regression");
        String result = new String(Files.readAllBytes(out.resolve(RegressionScript.RESULT_FILE)), StandardCharsets.UTF_8);
        check(result.startsWith("\nx-1 : OK\n"), "the result starts empty, as CTP's 'echo >': " + result);
        check(!result.contains("committed") && !result.contains("left over"), "no old result counts");
        check(result.contains(" : NOK found core file on host 10.0.0.7(~/ERROR_BACKUP) port 2222 user qa skip=TRUE"),
            "the check names the tester's account and reads SKIP_CHECK_FATAL_ERROR: " + result);
        String check = new String(Files.readAllBytes(out.resolve(RegressionScript.FINAL_CHECK_FILE)), StandardCharsets.UTF_8);
        check(check.contains("checked in " + account + " excludes=[]"), "the check runs from the account's home directory: " + check);
        check("0".equals(text(out.resolve(RegressionScript.CORES_FILE)).trim()), "no core files");
        check("0".equals(new String(Files.readAllBytes(out.resolve(RegressionScript.FINAL_CHECK_EXIT_FILE)), StandardCharsets.UTF_8).trim()),
            "the check's exit code");
        String pid = new String(Files.readAllBytes(out.resolve(RegressionScript.CASE_PID_FILE)), StandardCharsets.UTF_8).trim();
        check(pid.matches("[0-9]+"), "the case's pid: " + pid);
        String exported = new String(Files.readAllBytes(out.resolve(RegressionScript.ENV_FILE)), StandardCharsets.UTF_8);
        check(exported.contains("TEST_BIG_SPACE") && exported.contains("TESTCASE_DIR"), "the case's environment for a timeout");
        check(Files.exists(out.resolve(RegressionScript.COUNTERS_FILE)), "counters file written");

        // Without CTP the check cannot run: a fault, not a pass
        Files.delete(out.resolve("shell_utils.sh"));
        Process p2 = pb.start();
        RegressionConsole c2 = new RegressionConsole(TOKEN, 1 << 20);
        c2.readAll(p2.getInputStream());
        p2.waitFor(60, TimeUnit.SECONDS);
        check("9".equals(new String(Files.readAllBytes(out.resolve(RegressionScript.FINAL_CHECK_EXIT_FILE)), StandardCharsets.UTF_8).trim()),
            "no CTP: exit 9");
        // The case's shell is killed: its console has what it printed, and not what the shell around it says about that
        byte[] script1 = Files.readAllBytes(cases.resolve("x.sh"));
        Files.write(cases.resolve("x.sh"), "echo to stdout; echo to stderr >&2\nkill -9 $$\n".getBytes(StandardCharsets.UTF_8));
        Process p4 = pb.start();
        RegressionConsole c4 = new RegressionConsole(TOKEN, 1 << 20);
        c4.readAll(p4.getInputStream());
        check(p4.waitFor(60, TimeUnit.SECONDS) && c4.done() && c4.exitCode() == 137 && "to stdout\nto stderr\n".equals(c4.console())
            && !c4.afterText().contains("Killed"), "a killed case: " + c4.exitCode() + " [" + c4.console() + "] [" + c4.afterText() + "]");
        Files.write(cases.resolve("x.sh"), script1);
        // The configuration files cannot be written: the case does not run with others
        Files.delete(conf.resolve("cubrid.conf"));
        Files.createDirectories(conf.resolve("cubrid.conf/x"));
        Process p3 = pb.start();
        RegressionConsole c3 = new RegressionConsole(TOKEN, 1 << 20);
        c3.readAll(p3.getInputStream());
        check(p3.waitFor(60, TimeUnit.SECONDS) && p3.exitValue() == 3 && !c3.done(), "no configuration files, no case");
        // Bad input never reaches the script
        for (String bad : new String[] {"home", "/home/$(id)", "/home/a b"}) {
            try {
                CaseCrashes.install(initPath, out, RegressionScript.OUT, "h", 22, "u", bad, "");
                check(false, "accepted " + bad);
            } catch (java.io.IOException expectedFailure) {
                check(true, "refused");
            }
        }
        for (String[] bad : new String[][]{{"x y.sh", TOKEN}, {"x.sh", "short"}, {"x';rm.sh", TOKEN}}) {
            try {
                RegressionScript.body(bad[0], bad[1], null);
                check(false, "accepted " + String.join(" ", bad));
            } catch (IllegalArgumentException expectedFailure) {
                check(true, "refused");
            }
        }
        check(RegressionScript.body("a,b=c@d~e%f:g#h^i+j-k.sh", TOKEN, null).contains(" 'a,b=c@d~e%f:g#h^i+j-k.sh' "), "a name with all that CTP can run");
        check(RegressionScript.timeoutScript().contains("cubrid service stop") && !RegressionScript.timeoutScript().contains("\\.sh"),
            "the timeout ends CUBRID as CTP does, but not by killing every .sh");
        endsOnALine(root);
    }

    /**
     * A line on its standard input ends the container's script at once, the end of that input does not. Never run as it is: outside
     * of a container it would end everything of this account.
     */
    private static void endsOnALine(Path root) throws Exception {
        String first = RegressionScript.endsOnALine();
        check(first.contains("[ ! -f /.dockerenv ] || (") && first.contains("&& kill -9 -1)"), "only in a container: " + first);
        String harmless = first.replace("kill -9 -1", "kill -9 $$");
        check(!harmless.contains("-9 -1"), "the script's own process only");
        Path dir = Files.createDirectories(root.resolve("line"));
        write(dir.resolve("inside"), "");
        for (String[] c : new String[][] {{"inside", "\n", "137 begun, input empty\n"}, {"inside", "", "0 begun, input empty\nover\n"}, {"outside", "\n", "0 begun, input empty\nover\n"}}) {
            Path script = dir.resolve("line.sh");
            write(script, "#!/bin/bash\n" + harmless.replace("/.dockerenv", dir.resolve(c[0]).toString())
                + "read -r x; echo \"begun, input ${x:-empty}\"\nfor i in {1..20}; do sleep 0.1; done\necho over\n");
            Path out = dir.resolve("line.out");
            Process p = new ProcessBuilder("bash", script.toString()).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            for (int i = 0; i < 500 && !text(out).startsWith("begun"); i++) Thread.sleep(10);
            try {
                if (!c[1].isEmpty()) p.getOutputStream().write(c[1].getBytes(StandardCharsets.US_ASCII));
                if (c[1].isEmpty()) p.getOutputStream().close();
                else p.getOutputStream().flush();
                check(c[0].equals("inside"), "somebody reads it");
            } catch (java.io.IOException e) {
                check(c[0].equals("outside"), "nobody reads it: " + e);
            }
            check(p.waitFor(60, TimeUnit.SECONDS), "it ends");
            String said = p.exitValue() + " " + text(out);
            check(said.equals(c[2]), c[0] + (c[1].isEmpty() ? ", the end of the input: " : ", a line: ") + said);
        }
    }

    /** The case's own layer above the CTP of all cases, with stand-ins for mount and umount. */
    static void ownCtp(Path root) throws Exception {
        Path ws = root.resolve("workspace");
        Path bin = root.resolve("bin");
        for (Path d : new Path[] {ws.resolve("CTP/bin"), ws.resolve("runtime/x"), bin}) Files.createDirectories(d);
        write(ws.resolve("CTP/bin/f"), "ctp\n");
        String log = root.resolve("log").toString();
        script(bin.resolve("mount"), "echo \"mount $*\" >> " + log + "\ncase \"$*\" in $FAILS) echo no such mount >&2; exit 1;; esac\n");
        script(bin.resolve("umount"), "echo \"umount $*\" >> " + log + "\n[ \"$1\" = -l ] || [ -z \"$BUSY\" ]\n");
        write(root.resolve("run.sh"), "PATH=" + bin + ":$PATH TEST_RUNTIME_DIR=" + ws + "/runtime/x\ncleanup_runtime() { echo clean >> " + log + "; }\n"
            + "trap cleanup_runtime EXIT\n" + RegressionScript.ownCtp().replace("/workspace", ws.toString()) + "echo case\nexit 5\n");
        String d = ws + "/runtime/x/ctp";
        String at = " " + ws + "/CTP\n";
        String overlay = "mount -t overlay overlay -o lowerdir=" + ws + "/CTP,upperdir=" + d + "/upper,workdir=" + d + "/work" + at;
        String quick = overlay.replace("-o ", "-o volatile,");
        String bind = "mount --bind " + d + "/copy" + at;
        String end = "umount" + at + "clean\n";
        String[][] runs = {   // shell_overlay_volatile, mounts that fail, busy at the end, what is called, what the script prints
            {"", "", "", overlay + end, "case\n"},
            {"1", "", "", quick + end, "case\n"},
            {"1", "*volatile*", "", quick + overlay + end, "case\n"},
            {"", "*overlay*", "1", overlay + bind + "umount" + at + "umount -l" + at + "clean\n", "case\n"},
            {"", "*", "", overlay + bind + "clean\n", "regression: the case cannot get a CTP of its own: no such mount\nno such mount\n"}};
        for (String[] r : runs) {
            SafeIo.deleteDirectory(new java.io.File(d));
            Files.deleteIfExists(root.resolve("log"));
            ProcessBuilder pb = new ProcessBuilder("bash", root.resolve("run.sh").toString()).redirectErrorStream(true).redirectOutput(root.resolve("out").toFile());
            pb.environment().put("BT_OVERLAY_VOLATILE", r[0]);
            pb.environment().put("FAILS", r[1]);
            pb.environment().put("BUSY", r[2]);
            int exit = pb.start().waitFor();
            check(text(root.resolve("log")).equals(r[3]) && text(root.resolve("out")).equals(r[4]) && exit == (r[1].equals("*") ? 3 : 5),
                "own CTP, " + String.join("|", r[0], r[1], r[2]) + ": exit " + exit + "\n" + text(root.resolve("log")) + text(root.resolve("out")));
            check(r[3].contains("--bind") == Files.exists(java.nio.file.Paths.get(d, "copy/bin/f")), "a copy only when there is no overlay");
        }
    }

    static String text(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** What CTP's analyzer prints of a core (AnalyzerMain, Analyzer.showCoreInformation), for printf: without "-f" (and without conf/common.conf) and with it. */
    static final String BRIEF_STACK = "=================================== CORE ANALYZER ===================================\\n"
        + "\\tCORE FILE   : [core.77]\\n\\tPROCESS NAME: [cub_server]\\n\\tSUMMARY     : [Core dumped in f() at src/a.c:1]\\n\\tDETAIL STACK:\\n"
        + "--------------------------------------------------------\\n#0  f() at src/a.c:1\\n#1  main() at src/m.c:2\\n"
        + "--------------------------------------------------------\\n\\tSTACK DIGEST:\\nf()\\nmain()\\n<END>\\n\\n==> Skip common properties initialization\\n";
    static final String FULL_STACK = "SUMMARY:Core dumped in f() at src/a.c:1\\n#0  f() at src/a.c:1\\n        x = 1\\n#1  main() at src/m.c:2\\nNo locals.\\n";

    /** A container's directories below root, and its script; CTP's shell_utils.sh and the case are stand-ins. */
    static final class Container {
        final Path root, ws, cases, initPath, cubrid, account, out;
        Process process;

        Container(Path root) throws Exception {
            this.root = root;
            ws = root.resolve("workspace");
            cases = ws.resolve("testcases/shell/_01/x/cases");
            initPath = ws.resolve("CTP/shell/init_path");
            cubrid = root.resolve("CUBRID");
            account = root.resolve("account");
            out = ws.resolve("regression");
            for (Path d : new Path[] {cases, initPath, root.resolve("bin"), cubrid.resolve("log/server"), cubrid.resolve("conf"),
                    cubrid.resolve("databases/db")}) {
                Files.createDirectories(d);
            }
            write(initPath.resolve("init.sh"), "true\n");
            write(cubrid.resolve("conf/cubrid.conf"), "[common]\n");
            Files.write(cubrid.resolve("databases/db/volume"), new byte[1 << 20]);
        }

        /** What CTP's check does with cores and the backup; while $CUBRID/gdb_hangs is there, it does not end reading the stacks. */
        void ctp(String coreExcludes) throws Exception {
            write(initPath.resolve("shell_utils.sh"), "function do_check_more_errors {\n"
                + "  test_case_dir=${1%/cases*}; case_name=${test_case_dir##*/}\n"
                + "  result_file_full_name=${test_case_dir}/cases/${case_name}.result\n"
                + "  [ ! -f \"$CTP_CORE_EXCLUDE_FILE\" ] || cat $CTP_CORE_EXCLUDE_FILE\n"
                + "  find $init_path $CUBRID $test_case_dir -name \"core*\" -type f>temp_log\n"
                + "  [ -s temp_log ] || return 0\n"
                + "  cub_build_id=11.5.0.2856-1b26459; current_datetime=20261224_100000\n"
                + "  backup_name=AUTO_${cub_build_id}_${current_datetime}; backup_dir=~/ERROR_BACKUP/${backup_name}\n"
                + "  mkdir -p $backup_dir; echo \"PACKAGE $backup_name\" > $backup_dir/readme.txt; host_ip=`hostname -i`\n"
                + "  echo \" : NOK found core file on host \"$host_ip\"(\"$backup_dir\")\" | tee -a $result_file_full_name\n"
                + "  while [ -f $CUBRID/gdb_hangs ]; do sleep 0.1; done\n"
                + "  while read core; do\n"
                + "    echo \"<a class=SHELLCORE href=\\\"javascript:reportShellCoreIssue('${core}', '${backup_name}', '${host_ip}', '${TEST_SSH_PORT}', '${USER}', '${cub_build_id}', 'SUMMARY: [f() at a.c:1]' ) \\\">\" >> $result_file_full_name\n"
                + "    echo \"all frames\" > $CUBRID/`basename $core | sed 's/core/fullstack/g'`\n"
                + "  done < temp_log\n"
                + "  cp -rfp $CUBRID $backup_dir/CUBRID\n"
                + "  cp -rfp $test_case_dir $backup_dir\n"
                + "  cp -rfp $init_path $backup_dir/init_path\n"
                + "  cd ~/ERROR_BACKUP\n"
                + "  tar zcvf AUTO_${cub_build_id}_${current_datetime}.tar.gz AUTO_${cub_build_id}_${current_datetime}\n"
                + "  rm -rf AUTO_${cub_build_id}_${current_datetime}\n"
                + "  cd -\n"
                + "  cat temp_log | xargs -i rm -rf {}\n"
                + "  rm temp_log -f\n"
                + "}\n"
                + "function do_save_snapshot_by_type { :; }\n");
            CaseCrashes.install(initPath, out, out.toString(), "10.0.0.7", 22, "qa", account.toString(), coreExcludes);
        }

        /**
         * CTP's own functions, with stand-ins for what they call. While $CUBRID/gdb_hangs is there, the stacks of a core do
         * not end; $CUBRID/gdb_dies: gdb dies when it prints variables, always or on static members;
         * $CUBRID/killed_at_rel: the check's shell is killed in the middle.
         */
        void ctpsOwn(String coreExcludes) throws Exception {
            Path jar = Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator)).filter(p -> p.endsWith("json.jar"))
                .map(java.nio.file.Paths::get).findFirst().get();
            Files.copy(jar.toAbsolutePath().resolve("../../../shell/init_path/shell_utils.sh").normalize(), initPath.resolve("shell_utils.sh"));
            script(root.resolve("bin/cubrid_rel"), "[ ! -f $CUBRID/killed_at_rel ] || pkill -9 -f " + out + "/crash_check.sh\n"
                + "echo 'CUBRID 11.5 (11.5.0.2856-1b26459) (64bit release build for Linux)'\n");
            script(root.resolve("bin/convert_to_git_url.sh"), "echo a case\n");
            script(root.resolve("bin/analyzer.sh"), "touch $CUBRID/reads_stacks\nwhile [ -f $CUBRID/gdb_hangs ]; do sleep 0.1; done\n"
                + "if [ \"$1\" != -f ]; then\n    printf '" + BRIEF_STACK + "'\n    exit\nfi\n"
                + "case $(cat $CUBRID/gdb_dies 2> /dev/null) in\n    always) exit 1;;\n"
                + "    static) grep -qsx 'set print static-members off' $HOME/.gdbinit || exit 1;;\nesac\nprintf '" + FULL_STACK + "'\n");
            CaseCrashes.install(initPath, out, out.toString(), "10.0.0.7", 22, "qa", account.toString(), coreExcludes);
        }

        /** The tester's side of its crashes, as in the executor. */
        CaseCrashes crashes(int maxFull) {
            return new CaseCrashes(new CrashStore(root.resolve("host/ERROR_BACKUP"), "8090", 15, 0, LOG), "run", maxFull,
                "shell/_01/x/cases/x.sh", out, LOG);
        }

        /** Starts the script, in a process group of its own; commands in bin come before the system's. */
        Process start() throws Exception {
            write(root.resolve("run.sh"), "echo $$ > " + root.resolve("pid") + "\nexport PATH=" + root.resolve("bin") + ":$PATH TESTCASE_DIR="
                + cases + "\nexport init_path=" + initPath + " CUBRID=" + cubrid + " QDR_PROC=" + root.resolve("proc") + "\n"
                + RegressionScript.body("x.sh", TOKEN, null).replace("/workspace", ws.toString()));
            ProcessBuilder pb = new ProcessBuilder("setsid", "bash", root.resolve("run.sh").toString()).redirectErrorStream(true)
                .redirectOutput(root.resolve("console").toFile());
            pb.environment().put("HOME", root.toString());
            pb.environment().put("OUT", "a variable of the case");
            process = pb.start();
            started.add(this);
            return process;
        }

        /** The container goes, with every process in it: the script's group first, then that of the case, its child. */
        void gone() throws Exception {
            new ProcessBuilder("bash", "-c", "P=$(cat " + root.resolve("pid") + "); kill -9 -- -$P $(ps -o pid= --ppid $P | sed 's/ *//; s/^/-/') 2> /dev/null")
                .start().waitFor();
        }

        /** What the tester answers, from the files the container left. */
        RegressionAnswer answer(CaseCrashes crashes) throws Exception {
            RegressionAnswer a = new RegressionAnswer();
            a.console = new RegressionConsole(TOKEN, 1 << 20);
            try (InputStream in = Files.newInputStream(root.resolve("console"))) {
                a.console.readAll(in);
            }
            a.floorMb = 1024;
            crashes.close();
            a.crashes = crashes.toJson();
            Path result = out.resolve(RegressionScript.RESULT_FILE);
            a.result = Files.exists(result) ? crashes.relink(text(result)) : null;
            Path cores = out.resolve(RegressionScript.CORES_FILE);
            a.coresFound = Files.exists(cores) ? Integer.parseInt(text(cores).trim()) : -1;
            Path exit = out.resolve(RegressionScript.FINAL_CHECK_EXIT_FILE);
            a.finalCheckExit = Files.exists(exit) ? Integer.valueOf(text(exit).trim()) : null;
            return a;
        }
    }

    private static final java.util.List<Container> started = new java.util.ArrayList<>();
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger("regression-tester-test");

    static void write(Path file, String text) throws Exception {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    static void script(Path file, String text) throws Exception {
        write(file, "#!/bin/bash\n" + text);
        file.toFile().setExecutable(true);
    }

    interface Condition {
        boolean met() throws Exception;
    }

    static void await(String what, Condition c) throws Exception {
        long limit = System.nanoTime() + 60_000_000_000L;
        while (!c.met()) {
            if (System.nanoTime() > limit) throw new AssertionError("not within a minute: " + what);
            Thread.sleep(20);
        }
    }

    static boolean has(Path file, String text) throws Exception {
        return Files.exists(file) && text(file).contains(text);
    }

    /** What QAHome shows of an answer, by the runner's rules. */
    static ResultText shown(RegressionAnswer a) {
        return new ResultText("cubrid-testcases-private-ex/shell/_01/x/cases/x.sh", a.result, "", a.timedOut, new java.util.Date());
    }

    /** The container goes before its script ends (killed, Docker restarted, over its time): a crash found by then counts. */
    static void containerGone(Path root) throws Exception {
        LOG.setLevel(java.util.logging.Level.WARNING);
        String core = "echo core-bytes > $CUBRID/core.77\n";
        String inside = "echo 'x-1 : OK' >> x.result\n" + core + ". $init_path/shell_utils.sh\ndo_check_more_errors $(pwd) > /dev/null 2>&1\n"
            + "echo 'x-2 : OK' >> x.result\ntouch $CUBRID/goes_on\nsleep 600\n";
        String after = core + "echo 'x-1 : OK' >> x.result\n";

        // while the archive is written
        for (String theCase : new String[] {after, inside}) {
            Container c = new Container(root.resolve(theCase == after ? "archive" : "archive_inside"));
            write(c.cases.resolve("x.sh"), theCase);
            script(c.root.resolve("bin/gzip"), "sleep 600\n");
            c.ctp("some_function\n");
            CaseCrashes crashes = c.crashes(3);
            Process p = c.start();
            await("an archive", () -> {
                crashes.poll();
                try (java.util.stream.Stream<Path> s = Files.list(c.out.resolve(CrashStore.DIR_NAME))) {
                    return s.anyMatch(f -> f.toString().endsWith(".part"));
                }
            });
            c.gone();
            p.waitFor();
            RegressionAnswer a = c.answer(crashes);
            check(a.console.ended() == (theCase == after) && !a.console.done(), "gone in the middle");
            check(a.fault() == null && a.caseRan() && a.result.contains("x-1 : OK")
                && a.result.contains(": NOK found core file on host 10.0.0.7(" + c.account + "/ERROR_BACKUP/AUTO_11.5.0.2856-1b26459_20261224_100000)")
                && a.result.contains("reportShellCoreIssue("), "CTP's text of the crash is in the answer: " + a.fault() + "\n" + a.result);
            check(!shown(a).passed() && shown(a).hasCore(), "QAHome shows a crash: " + a.result);
            check(a.crashes.length() == 1 && a.crashes.getJSONObject(0).getString("kept").equals("none"), "without an archive: " + a.crashes);
        }

        // while the whole result is written down once more, after the check
        Container last = new Container(root.resolve("last"));
        write(last.cases.resolve("x.sh"), after);
        script(last.root.resolve("bin/cat"), "if [[ $1 = *x.result ]] && [ -f " + last.out + "/crash.1.archived ]; then touch " + last.root
            + "/saving; sleep 600; fi\nexec /bin/cat \"$@\"\n");
        last.ctp("");
        CaseCrashes archived = last.crashes(3);
        Process ending = last.start();
        await("the last words", () -> {
            archived.poll();
            return Files.exists(last.root.resolve("saving"));
        });
        last.gone();
        ending.waitFor();
        RegressionAnswer l = last.answer(archived);
        check(l.console.ended() && !l.console.done() && l.fault() == null && l.crashes.getJSONObject(0).getString("kept").equals("full")
            && shown(l).hasCore() && l.result.contains("x-1 : OK"), "the text from before stays: " + l.fault() + " [" + l.result + "]");

        // after a crash inside the case, in the rest of the case
        Container rest = new Container(root.resolve("rest"));
        write(rest.cases.resolve("x.sh"), inside);
        rest.ctp("");
        CaseCrashes found = rest.crashes(3);
        Process running = rest.start();
        await("the case goes on", () -> {
            found.poll();
            return Files.exists(rest.cubrid.resolve("goes_on"));
        });
        rest.gone();
        running.waitFor();
        RegressionAnswer r = rest.answer(found);
        check(!r.console.ended() && r.fault() == null && r.caseRan() && r.crashes.getJSONObject(0).getString("kept").equals("full")
            && r.result.contains("reportShellCoreIssue("), "a crash inside the case: " + r.fault() + "\n" + r.result);
        check(!shown(r).passed() && shown(r).hasCore(), "QAHome shows it: " + r.result);

        // while the stacks are read. With an exclusion list CTP has written nothing of the crash yet, and excluded nothing
        for (String theCase : new String[] {after, inside}) {
            for (String excludes : new String[] {"", "f\\(\\)\n"}) {
                Container c = new Container(root.resolve("stacks" + theCase.length() + "_" + excludes.length()));
                write(c.cases.resolve("x.sh"), theCase);
                write(c.cubrid.resolve("gdb_hangs"), "");
                c.ctpsOwn(excludes);
                CaseCrashes crashes = c.crashes(3);
                Process p = c.start();
                await("the stacks", () -> Files.exists(c.cubrid.resolve("reads_stacks")));
                check(!crashes.poll(), "nothing asked yet");
                c.gone();
                p.waitFor();
                RegressionAnswer a = c.answer(crashes);
                check(a.fault() == null && a.caseRan() && a.crashes == null && a.result.contains("x-1 : OK"), "a core counts: " + a.fault());
                check(!shown(a).passed() && shown(a).hasCore() && shown(a).items().get(1).equals(": NOK found core file (CTP's check of it did not finish)"),
                    "QAHome shows a crash: " + shown(a).items());
            }
        }
    }

    /** On a busy disk a core takes minutes to be written: it counts as soon as its file is there, and CTP's check gets the whole one. */
    static void halfCore(Path root) throws Exception {
        String line = ": NOK found core file (CTP's check of it did not finish)";
        // a wait ends after a minute, or with the test's directory: the process must not outlive a test that fails
        String until = "until_() { for i in $(seq 1200); do [ ! -f $1 ] && [ -d $CUBRID ] || return 0; sleep 0.05; done; }\n";
        String dies = until + "echo 'x-1 : OK' >> x.result\nmkdir -p $QDR_PROC/77\nprintf 'Name:\\tcub_server\\nCoreDumping:\\t1\\n' > $QDR_PROC/77/status\n"
            + "(until_ ../file; echo half > $CUBRID/core.77; until_ ../end; echo whole >> $CUBRID/core.77\n"
            + "printf 'CoreDumping:\\t0\\n' > $QDR_PROC/77/status) < /dev/null > /dev/null 2>&1 &\n";
        for (String mode : new String[] {"after", "inside", "gone", "never"}) {
            Container c = new Container(root.resolve(mode));
            boolean inside = mode.equals("inside"), never = mode.equals("never");
            write(c.cases.resolve("x.sh"), dies + (inside ? ". $init_path/shell_utils.sh\ndo_check_more_errors $(pwd)\ncat $CUBRID/seen\n" : ""));
            write(c.initPath.resolve("shell_utils.sh"), "function do_check_more_errors { cat $CUBRID/core.* > $CUBRID/seen; }\nfunction do_save_snapshot_by_type { :; }\n");
            CaseCrashes.install(c.initPath, c.out, c.out.toString(), "10.0.0.7", 22, "qa", c.account.toString(), "");
            if (never) {
                Path check = c.out.resolve("crash_check.sh");
                String text = text(check);
                write(check, text.replace("$SECONDS -lt 1200 ", "$SECONDS -lt 4 "));
                check(!text(check).equals(text), "its limit");
            }
            // what else is read at the case's end can take minutes, too
            script(c.root.resolve("bin/grep"), until + "case \"$*\" in *'No space left'*) until_ " + c.root + "/read;; esac\nexec /bin/grep \"$@\"\n");
            script(c.root.resolve("bin/sleep"), "[ $1 != 0.2 ] || touch $CUBRID/waits\nexec /bin/sleep \"$@\"\n");
            Path result = c.out.resolve(RegressionScript.RESULT_FILE), cores = c.out.resolve(RegressionScript.CORES_FILE), seen = c.cubrid.resolve("seen");
            Process p = c.start();
            if (!inside) await("the cores are counted first", () -> has(cores, "0\n"));
            if (never) {
                write(c.cases.resolveSibling("file"), "");
                await("half a core", () -> has(c.cubrid.resolve("core.77"), "half\n"));
            }
            write(c.root.resolve("read"), "");
            if (!never) {
                // the kernel says that it writes a core before the file is there
                await("the check waits", () -> Files.exists(c.cubrid.resolve("waits")));
                check(!has(result, line), mode + ": there is no core yet");
                write(c.cases.resolveSibling("file"), "");
            }
            await("half a core counts", () -> has(result, line));
            check(text(result).contains("x-1 : OK") && !Files.exists(seen), mode + ": and is waited for: " + text(result));
            if (mode.equals("gone")) c.gone();
            else if (!never) write(c.cases.resolveSibling("end"), "");
            check(p.waitFor(60, TimeUnit.SECONDS), "the script ends");
            RegressionAnswer a = c.answer(c.crashes(3));
            if (mode.equals("gone")) {
                check(!a.console.done() && a.fault() == null && shown(a).hasCore(), "it counts when the container goes meanwhile: " + a.fault() + " " + a.result);
            } else {
                check(text(seen).equals(never ? "half\n" : "half\nwhole\n") && (!inside || a.console.console().equals("half\nwhole\n")), mode + ": CTP's check gets " + text(seen));
                check(a.console.done() && a.fault() == null && a.coresFound == 1, mode + ": the cores are counted once more: " + a.coresFound + " " + a.fault());
            }
            write(c.cases.resolveSibling("end"), "");
            await("the core's writer goes", () -> has(c.root.resolve("proc/77/status"), "CoreDumping:\t0"));
        }
    }

    /** The tester's answer to a crash may take half an hour: 0.2 s are nothing here. */
    static void lateAnswer(Path root) throws Exception {
        Container c = new Container(root);
        write(c.cases.resolve("x.sh"), "echo 'x-1 : OK' >> x.result\necho core-bytes > $CUBRID/core.77\n");
        Path naps = c.root.resolve("naps");
        script(c.root.resolve("bin/sleep"), "echo >> " + naps + "\n");
        c.ctp("");
        Process p = c.start();
        for (int some : new int[] {500, 1000, 1600}) await(some + " naps", () -> Files.exists(naps) && Files.size(naps) >= some);
        CaseCrashes crashes = c.crashes(3);
        await("its end", () -> {
            crashes.poll();
            return !p.isAlive();
        });
        RegressionAnswer a = c.answer(crashes);
        check(a.fault() == null && a.crashes.getJSONObject(0).getString("kept").equals("full"), "it waits longer than five minutes: " + a.crashes);
    }

    /** A crash found in the case whose question is never written: the check was killed before it, or the disk was full. Nobody waits for it. */
    static void notAsked(Path root) throws Exception {
        for (boolean killed : new boolean[] {true, false}) {
            Container c = new Container(root.resolve(killed ? "killed" : "full_disk"));
            write(c.cases.resolve("x.sh"), "echo 'x-1 : OK' >> x.result\necho core-bytes > $CUBRID/core.77\n. $init_path/shell_utils.sh\n"
                + "do_check_more_errors $(pwd)\necho 'x-2 : OK' >> x.result\necho core-bytes > $CUBRID/core.99\n");
            script(c.root.resolve("bin/mv"), "case \"$*\" in *crash.1.ask) " + (killed ? "pkill -9 -f " + c.out + "/crash_check.sh; " : "")
                + "exit 1;; esac\nexec /bin/mv \"$@\"\n");
            c.ctp("");
            CaseCrashes crashes = c.crashes(3);
            Process p = c.start();
            await("its end", () -> {
                crashes.poll();
                return !p.isAlive();
            });
            RegressionAnswer a = c.answer(crashes);
            check(a.console.done() && a.fault() == null && shown(a).hasCore() && a.result.contains("x-2 : OK"), "it counts, and the case goes on: " + a.fault() + " " + a.result);
            check(a.crashes.length() == 1 && a.crashes.getJSONObject(0).getString("kept").equals("full"), "the next crash is answered: " + a.crashes);
        }
    }

    /** How CTP's own after-case check ends, and what an answer says of it. */
    static void checkEnds(Path root) throws Exception {
        String ok = "echo 'x-1 : OK' >> x.result\n";
        String core = ok + "echo core-bytes > $CUBRID/core.77\n";
        String checked = core + ". $init_path/shell_utils.sh\ndo_check_more_errors $(pwd) > /dev/null 2>&1\ntouch $CUBRID/goes_on\n";
        String fatal = ok + "echo 'FATAL ERROR *** x' > $CUBRID/log/server/db_2.err\n";
        // the case, the exclusion list, the cores left at the case's end, and what the result has of a crash
        for (String[] m : new String[][] {{ok, "", "0", ""}, {ok, "f\\(\\)\n", "0", ""}, {fatal, "", "0", "fatal error"}, {core, "", "1", "core file"},
                {core, "g\\(\\)\n", "1", "core file"}, {core, "f\\(\\)\n", "1", ""}, {checked, "f\\(\\)\n", "0", ""}}) {
            Container c = new Container(root.resolve("m" + checks));
            write(c.cases.resolve("x.sh"), m[0]);
            c.ctpsOwn(m[1]);
            CaseCrashes crashes = c.crashes(3);
            Process p = c.start();
            await("its end", () -> {
                crashes.poll();
                return !p.isAlive();
            });
            RegressionAnswer a = c.answer(crashes);
            check(a.console.done() && a.finalCheckExit == 0 && a.fault() == null && a.coresFound == Integer.parseInt(m[2]), "a check that comes to its end: "
                + a.finalCheckExit + " " + a.fault());
            check(m[3].isEmpty() ? a.result.equals("\nx-1 : OK\n") && a.crashes == null : a.result.contains(": NOK found " + m[3] + " on host 10.0.0.7(")
                && shown(a).hasCore() && a.crashes.length() == 1, m[3] + " expected: " + a.result);
        }

        // its shell is killed, by a job of the case for example
        for (boolean crashed : new boolean[] {true, false}) {
            Container c = new Container(root.resolve("killed" + crashed));
            write(c.cases.resolve("x.sh"), (crashed ? core : ok) + "touch $CUBRID/killed_at_rel\n");
            c.ctpsOwn("");
            check(c.start().waitFor(60, TimeUnit.SECONDS), "the script goes on");
            RegressionAnswer a = c.answer(c.crashes(3));
            check(a.console.done() && a.finalCheckExit == 137, "killed: " + a.finalCheckExit);
            check(crashed ? a.fault() == null && shown(a).hasCore() && a.result.contains("x-1 : OK") : a.fault().startsWith("CTP's after-case check ended with exit code 137: "),
                "a crash it found counts, else nobody knows: " + a.fault() + " " + a.result);
        }

        // the container goes after a check in the case that excluded its core
        Container c = new Container(root.resolve("excluded"));
        write(c.cases.resolve("x.sh"), checked + "sleep 600\n");
        c.ctpsOwn("f\\(\\)\n");
        Process p = c.start();
        await("the case goes on", () -> Files.exists(c.cubrid.resolve("goes_on")));
        c.gone();
        p.waitFor();
        RegressionAnswer a = c.answer(c.crashes(3));
        check(!a.caseRan() && "the container ended while the case ran".equals(a.fault()) && a.result.equals("\nx-1 : OK\n"), "no crash: " + a.fault() + " " + a.result);
    }

    /** As under CTP: a case can end its whole process group, and a .result counts that comes when the case is over. */
    static void groupAndLateResult(Path root) throws Exception {
        for (String signal : new String[] {"KILL", "TERM"}) {
            Container c = new Container(root.resolve(signal));
            write(c.cases.resolve("x.sh"), "echo 'x-1 : OK' >> x.result\necho to stdout\nkill -" + signal + " 0\nsleep 600\n");
            c.ctp("");
            check(c.start().waitFor(60, TimeUnit.SECONDS), "the script ends");
            RegressionAnswer a = c.answer(c.crashes(3));
            check(a.fault() == null && a.console.done() && a.console.exitCode() == (signal.equals("KILL") ? 137 : 143) && "to stdout\n".equals(a.console.console())
                && "\nx-1 : OK\n".equals(a.result), "kill -" + signal + " 0: " + a.fault() + ", exit " + a.console.exitCode() + " [" + a.console.console() + "] ["
                + a.result + "]");
        }
        // A case that ignores the signal goes on, and is waited for: what it writes later counts
        for (String signal : new String[] {"TERM", "HUP"}) {
            Container c = new Container(root.resolve("ignores_" + signal));
            write(c.cases.resolve("x.sh"), "trap '' " + signal + "\necho 'x-1 : OK' >> x.result\nkill -" + signal + " 0\nsleep 1\necho 'x-2 : NOK' >> x.result\n");
            c.ctp("");
            check(c.start().waitFor(60, TimeUnit.SECONDS), "the script ends");
            RegressionAnswer a = c.answer(c.crashes(3));
            check(a.fault() == null && a.console.done() && a.console.exitCode() == 0 && "\nx-1 : OK\nx-2 : NOK\n".equals(a.result),
                "ignores " + signal + ": " + a.fault() + ", exit " + a.console.exitCode() + " [" + a.result + "]");
        }
        // An image without what the session needs is a fault of the system, not of its cases
        Container old = new Container(root.resolve("old"));
        write(old.cases.resolve("x.sh"), "echo 'x-1 : OK' >> x.result\n");
        old.ctp("");
        script(old.root.resolve("bin/setsid"), "echo \"setsid: invalid option -- 'w'\" >&2\nexit 1\n");
        check(old.start().waitFor(60, TimeUnit.SECONDS), "the script ends");
        String fault = old.answer(old.crashes(3)).fault();
        check(fault != null && fault.startsWith("the case did not start: ") && fault.contains("this image's setsid cannot wait"), "an old setsid: " + fault);
        // The case had removed its .result, and what it left running writes a new one while the after-case check runs
        Container c = new Container(root.resolve("late"));
        write(c.cases.resolve("x.sh"), "rm -f x.result\n(sleep 0.5; echo 'x-1 : OK' > x.result) > /dev/null 2>&1 &\n");
        write(c.initPath.resolve("shell_utils.sh"), "function do_check_more_errors { sleep 1.5; }\nfunction do_save_snapshot_by_type { :; }\n");
        CaseCrashes.install(c.initPath, c.out, c.out.toString(), "10.0.0.7", 22, "qa", c.account.toString(), "");
        check(c.start().waitFor(60, TimeUnit.SECONDS), "the script ends");
        RegressionAnswer a = c.answer(c.crashes(3));
        check(a.fault() == null && "x-1 : OK\n".equals(a.result), "a late .result: " + a.fault() + " [" + a.result + "]");
    }

    /** The full stack in the archive, the title and the text of an issue in QAHome's analysis: also there when gdb dies on a variable. */
    static void fullStack(Path root) throws Exception {
        String full = FULL_STACK.replace("\\n", "\n");
        String frames = "SUMMARY:Core dumped in f() at src/a.c:1\n#0  f() at src/a.c:1\n#1  main() at src/m.c:2\n\n"
            + "(Without variables: gdb ends when it prints those of this core.)\n";
        for (String[] m : new String[][] {{"never", full}, {"static", full}, {"always", frames}}) {
            Container c = new Container(root.resolve(m[0]));
            write(c.cases.resolve("x.sh"), "echo 'x-1 : OK' >> x.result\necho core-bytes > $CUBRID/core.77\n");
            write(c.cubrid.resolve("gdb_dies"), m[0]);
            c.ctpsOwn("");
            CaseCrashes crashes = c.crashes(3);
            Process p = c.start();
            await("its end", () -> {
                crashes.poll();
                return !p.isAlive();
            });
            RegressionAnswer a = c.answer(crashes);
            check(a.fault() == null && a.crashes.length() == 1 && a.result.contains("Core dumped in f() at src/a.c:1"), "a crash: " + a.fault() + " " + a.result);
            // as in the rows of the VMs, word for word
            check(a.result.replace("\n\n", "\n").contains("main()\n<END>\n--------------------------------------------------------\n\tISSUE RESULT: NEW ISSUE\n"
                + "\tDESCRIPTION : Please report it to BTS.\n"), "the end of a stack: " + a.result);
            String name = a.crashes.getJSONObject(0).getString("archive");
            Process t = new ProcessBuilder("tar", "xzf", c.root.resolve("host/ERROR_BACKUP/" + name + ".tar.gz").toString(), "-C", c.root.toString())
                .inheritIO().start();
            check(t.waitFor() == 0, "tar opens it");
            check(text(c.root.resolve(name + "/CUBRID/fullstack.77")).equals(m[1]), "gdb dies: " + m[0] + ", the full stack: "
                + text(c.root.resolve(name + "/CUBRID/fullstack.77")));
            try (java.util.stream.Stream<Path> left = Files.list(c.out)) {
                check(left.noneMatch(f -> f.getFileName().toString().matches("(fullstack|gdb)[.].*")), "nothing of it is left");
            }
        }
    }

    /** A server start that failed inside the case: CTP names it in the result only when its archive is made. */
    static void snapshot(Path root) throws Exception {
        for (boolean made : new boolean[] {false, true}) {
            Container c = new Container(root.resolve(made ? "made" : "cut_off"));
            write(c.cases.resolve("x.sh"), "echo 'x-1 : OK' >> x.result\n. $init_path/shell_utils.sh\ndo_save_snapshot_by_type $(pwd) SERVER-START > /dev/null 2>&1\n"
                + "touch $CUBRID/goes_on\nsleep 600\n");
            if (!made) script(c.root.resolve("bin/gzip"), "touch $CUBRID/packs\nsleep 600\n");
            c.ctpsOwn("");
            CaseCrashes crashes = c.crashes(3);
            Process p = c.start();
            await("its archive", () -> {
                crashes.poll();
                return Files.exists(c.cubrid.resolve(made ? "goes_on" : "packs"));
            });
            c.gone();
            p.waitFor();
            RegressionAnswer a = c.answer(crashes);
            check(!a.console.ended() && a.fault() == null && a.caseRan() && a.crashes.getJSONObject(0).getString("kept").equals(made ? "full" : "none"),
                "it counts: " + a.fault() + " " + a.crashes);
            check(!shown(a).passed() && a.result.contains("x-1 : OK") && shown(a).items().get(1).trim().startsWith(made ? ": NOK found SERVER-START error on host 10.0.0.7 ("
                : ": NOK found SERVER-START error (CTP's snapshot of it did not finish)"), "QAHome shows it: " + shown(a).items());
        }
    }

    /** The case's time is up: what its servers leave when they are stopped is there before the after-case check looks. */
    static void timeout(Path root) throws Exception {
        String script = RegressionScript.timeoutScript();
        check(script.contains("\ntimeout -k 5 60 cubrid service stop "), "CUBRID's stop has a limit of its own");
        for (boolean hangs : new boolean[] {false, true}) {
            Container c = new Container(root.resolve(hangs ? "hangs" : "stops"));
            write(c.cases.resolve("x.sh"), "echo 'x-1 : OK' >> x.result\n"
                + "(exec -a cub_server_stand_in sleep 700) & echo $! > " + c.root.resolve("server") + "\nsleep 600\necho 'x-2 : OK' >> x.result\nsleep 600\n");
            // a server that dies with a core when it is told to stop, or a stop that hangs whatever it is told
            script(c.root.resolve("bin/cubrid"), "[ \"$1 $2\" = 'service stop' ] || exit 1\necho >> " + c.root.resolve("stops") + "\n"
                + (hangs ? "trap '' TERM\nwhile :; do sleep 1; done\n" : "pkill -P $(cat " + c.out + "/case.pid) -f 'sleep 600'\nsleep 1\necho core > $CUBRID/core.77\n"));
            c.ctpsOwn(hangs ? "" : "g\\(\\)\n");
            CaseCrashes crashes = c.crashes(3);
            Process p = c.start();
            await("the case", () -> Files.exists(c.root.resolve("server")) && !text(c.root.resolve("server")).trim().isEmpty());
            // This host's processes and shared memory are none of the test's: the kills by name see one process only
            String t = script.replace("/workspace", c.ws.toString()).replace("ps -e -o pid=,comm=", "sed 's/$/ cub_server/' " + c.root.resolve("server"))
                .replace("ipcs -m", "true").replace("-k 5 60", hangs ? "-k 1 1" : "-k 5 60");
            if (t.contains("ps -e") || t.contains("ipcs -m")) throw new AssertionError("this would end processes of this host");
            Process k = new ProcessBuilder("bash", "-c", t).redirectErrorStream(true).redirectOutput(c.root.resolve("timeout").toFile()).start();
            Process beside = new ProcessBuilder("bash", "-c", t).redirectErrorStream(true).redirectOutput(c.root.resolve("beside").toFile()).start();
            await("the end of the script", () -> {
                crashes.poll();
                return !p.isAlive();
            });
            check(k.waitFor(20, TimeUnit.SECONDS) && text(c.root.resolve("timeout")).endsWith("timeout-handled\n"), "the timeout is handled");
            check(beside.waitFor(20, TimeUnit.SECONDS) && text(c.root.resolve("beside")).endsWith("timeout-handled\n") && text(c.root.resolve("stops")).equals("\n"),
                "of two at the same time one waits, and finds the case over: " + text(c.root.resolve("beside")) + text(c.root.resolve("stops")).length());
            RegressionAnswer a = c.answer(crashes);
            a.timedOut = true;
            check(a.console.done() && a.finalCheckExit == 0 && a.fault() == null, "the after-case check ran: " + a.fault());
            check(!a.result.contains("x-2"), "the case did not go on when its command ended: " + a.result);
            check(!Files.exists(java.nio.file.Paths.get("/proc", text(c.root.resolve("server")).trim(), "stat")), "its server is gone");
            check(hangs ? a.coresFound == 0 && a.result.equals("\nx-1 : OK\n") : a.coresFound == 1 && shown(a).hasCore(),
                "what the stop left is found: " + a.coresFound + " " + a.result);

            // once more, for Docker was late: what runs now is the check
            Process later = new ProcessBuilder("bash", "-c", "echo $$ > " + c.root.resolve("server") + "; exec sleep 60").start();
            await("its pid", () -> later.isAlive() && !text(c.root.resolve("server")).trim().isEmpty());
            Process twice = new ProcessBuilder("bash", "-c", t).redirectErrorStream(true).redirectOutput(c.root.resolve("timeout").toFile()).start();
            check(twice.waitFor(20, TimeUnit.SECONDS) && text(c.root.resolve("timeout")).equals("timeout-handled\n") && later.isAlive(), "a case that is over is left alone");
            later.destroyForcibly();
        }
    }

    /** The disk was full for a moment, less than a sample is apart from the next: the error's text tells it, wherever it is. */
    static void diskFull(Path root) throws Exception {
        String error = "dd: error writing 'big.dat': No space left on device";
        String fault = "the disk was full while the case ran: " + error + " (least free space seen 394 MB)";
        for (String console : new String[] {"+ dd\n" + error + "\n+ rm big.dat\n", error}) {
            RegressionAnswer a = ran("time=3\n");
            a.console = read(out("", console, 0, "", true), 1 << 20);
            a.passed = true;
            a.diskFreeMinMb = 394;
            a.floorMb = 100;
            check(fault.equals(a.fault()), "a pass, but its NOK may have been lost: " + a.fault());
            a.diskFreeMinMb = 11 * 1024;
            check(a.fault() == null, "with so much room the case ran into a limit of its own: " + a.fault());
        }

        // every message, in the result as well; and in the part of the console that is not kept, on any place of a long line
        for (String text : new String[] {"No space left on device", "ERROR: failed due to insufficient space.", "Insufficient space in operating system device"}) {
            RegressionAnswer a = ran("x-1 : NOK\n" + text + "\nx-2 : OK\n");
            a.diskFreeMinMb = 10_000;
            check(a.fault().equals("the disk was full while the case ran: " + text + " (least free space seen 10000 MB)"), a.fault());
            a.diskFreeMinMb = 15 * 1024;   // room for what cases write, but not for a volume of 20 GB, which CUBRID then refuses
            check(text.contains("due to") ? a.fault().endsWith("(least free space seen 15360 MB)") : a.fault() == null, text + ": " + a.fault());
            a.diskFreeMinMb = 41 * 1024;
            check(a.fault() == null, "room for everything: " + a.fault());
        }
        StringBuilder words = new StringBuilder();
        while (words.length() < 20_000) words.append("there is space left, and more ");
        for (int at = 0; at < 9_000; at += at > 3_900 && at < 4_200 ? 1 : 100) {
            RegressionConsole c = read(out("", words + "\n" + words.substring(0, at) + error + words + "\n" + words, 0, "", true), 1024);
            if (c.diskFullLine() == null || !c.diskFullLine().contains(error) || c.console().contains(error)) {
                check(false, "not found at " + at + ": " + c.diskFullLine());
            }
        }
        check(read(out("", words.toString(), 0, "", true), 1024).diskFullLine() == null, "other words are none");

        // only a server knows
        Container c = new Container(root);
        write(c.cases.resolve("x.sh"), "mkdir -p $CUBRID/log/server\necho 'Time: 12/24/26 - ERROR *** ERROR CODE = -9' > $CUBRID/log/server/db_1.err\n"
            + "echo 'Cannot extend volume \"/a/db\" due to insufficient space.' >> $CUBRID/log/server/db_1.err\necho 'x-1 : OK' >> x.result\n");
        c.ctp("");
        CaseCrashes crashes = c.crashes(3);
        check(c.start().waitFor(60, TimeUnit.SECONDS), "the script ends");
        RegressionAnswer a = c.answer(crashes);
        a.diskFreeMinMb = 2_000;
        check(a.console.done() && shown(a).passed() && a.fault().endsWith("/log/server/db_1.err:Cannot extend volume \"/a/db\" due to insufficient space."
            + " (least free space seen 2000 MB)"), "a server's log: " + a.fault());
    }

    /** Of a .result too long for an answer CTP would see all: a failure or a crash counts wherever it stands. */
    static void longResult(Path root) throws Exception {
        Path file = Files.createDirectories(root).resolve("x.result");
        check(RegressionAnswer.readResult(file) == null, "no result");
        byte[] ok = new byte[9 << 20];
        byte[] line = "x-1 : OK\n".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < ok.length; i++) ok[i] = line[i % line.length];
        int part = 2 << 20;
        Files.write(file, Arrays.copyOf(ok, 2 * part));
        check(Arrays.equals(RegressionAnswer.readResult(file).getBytes(StandardCharsets.UTF_8), Arrays.copyOf(ok, 2 * part)), "4 MB are not too long");
        Files.write(file, ok);
        RegressionAnswer a = new RegressionAnswer();
        a.console = read("@@QDR-START " + TOKEN + "@@\n", 1 << 20);   // gone while the case ran
        a.result = RegressionAnswer.readResult(file);
        check(shown(a).passed() && a.fault() != null && a.result.length() < 2 * part + 100 && a.result.contains("\n... " + (5 << 20) + " bytes left out ...\n")
            && a.result.endsWith(new String(ok, ok.length - part, part, StandardCharsets.UTF_8)), "without a failure it passes");
        java.util.List<Integer> places = new java.util.ArrayList<>(Arrays.asList(part - 10, part, ok.length - part - 10, ok.length - 40));
        for (int at = 3 * part - 80; at < 3 * part; at += 7) places.add(at);   // the text is read in pieces of 4 MB
        for (int at : places) {
            for (String nok : new String[] {"x-2 : NOK found nothing", ": NOK found core file on host h", ": NOK found fatal error on host h"}) {
                byte[] text = ok.clone();
                System.arraycopy(nok.getBytes(StandardCharsets.UTF_8), 0, text, at, nok.length());
                Files.write(file, text);
                a.result = RegressionAnswer.readResult(file);
                boolean crash = nok.contains("on host");
                if (shown(a).passed() || shown(a).hasCore() != crash || (a.fault() == null) != crash) check(false, nok + " at " + at + ": " + a.fault());
            }
        }

        // the text of a crash is at the end
        Container c = new Container(root.resolve("crash"));
        c.ctp("");
        Files.createDirectory(c.out.resolve("crash.1"));
        write(c.out.resolve("crash.1.result"), new String(ok, StandardCharsets.UTF_8) + ": NOK found core file on host h(a)reportShellCoreIssue('/c/core.5', "
            + "'AUTO_11.5.0.2856-1b26459_20261224_100000', '10.0.0.7', '22', 'qa', '11.5.0.2856-1b26459', 'SUMMARY: [f() at a.c:1]' )\n");
        write(c.out.resolve("crash.1.ask"), "AUTO_11.5.0.2856-1b26459_20261224_100000 1\n");
        CaseCrashes crashes = c.crashes(3);
        crashes.close();
        check(crashes.toJson().getJSONObject(0).getJSONArray("keys").toString().equals("[\"f() at a.c:1\"]"), "its SUMMARY: " + crashes.toJson());
    }

    /** A process the case left behind goes on printing, no whole lines: the script's last marker is seen all the same. */
    static void leftBehind(Path root) throws Exception {
        Container c = new Container(root);
        // It writes until the check has seen four more of its dots, however slow this machine is at the moment
        write(c.cases.resolve("x.sh"), "touch $CUBRID/dots\n(for i in $(seq 3000); do printf .; echo >> $CUBRID/dots; [ ! -f $CUBRID/enough ] || break; "
            + "sleep 0.02; done) &\necho 'x-1 : OK' >> x.result\n");
        write(c.initPath.resolve("shell_utils.sh"), "function do_check_more_errors {\n  n=$(wc -l < $CUBRID/dots)\n"
            + "  while [ $(wc -l < $CUBRID/dots) -lt $((n + 4)) ]; do sleep 0.02; done\n  touch $CUBRID/enough\n}\n"
            + "function do_save_snapshot_by_type { :; }\n");
        CaseCrashes.install(c.initPath, c.out, c.out.toString(), "10.0.0.7", 22, "qa", c.account.toString(), "");
        Process p = c.start();
        check(p.waitFor(60, TimeUnit.SECONDS), "the script ends");
        RegressionAnswer a = c.answer(c.crashes(3));
        check(a.console.afterText().contains("..") && a.console.done() && a.fault() == null && shown(a).passed(),
            "a pass: " + a.fault() + " [" + a.console.afterText() + "]");
    }

    /**
     * A case that leaves a core, with a stand-in for CTP's shell_utils.sh that does what CTP's does with cores and
     * the backup. The tester's side is CaseCrashes with a CrashStore, as in the executor. Modes: a "full" archive;
     * "stacks" of a repeat; "renamed", because the host has an archive of that second; "inside": found by a check in
     * the case (CTP's cubrid wrapper, before deletedb), and a second one after the case.
     */
    static void crash(Path root, String mode) throws Exception {
        Container container = new Container(root);
        Path cubrid = container.cubrid;
        Path account = container.account;
        Path out = container.out;
        String core = "echo 'server log' > $CUBRID/log/server/db_1.err; echo core-bytes > $CUBRID/core.77; echo core-bytes > ../core.88\n";
        boolean inside = mode.equals("inside");
        write(container.cases.resolve("x.sh"), inside ? ". $init_path/shell_utils.sh\n" + core + "echo 'x-1 : OK' >> x.result\n"
            + "cp() { echo the case has its own cp; }\ndo_check_more_errors $(pwd) > /dev/null 2>&1\ncp\n"
            + "echo core-bytes > $CUBRID/core.99\necho 'x-2 : OK' >> x.result\n" : core + "echo 'x-1 : OK' >> x.result\n");
        container.ctp("some_function\n");

        // The tester's store: a first archive of the SUMMARY is there for the mode that needs a repeat
        LOG.setLevel(java.util.logging.Level.WARNING);
        Path backup = root.resolve("host/ERROR_BACKUP");
        CrashStore store = new CrashStore(backup, "8090", 15, 0, LOG);
        String first = "AUTO_11.5.0.2856-1b26459_20261224_090000";
        if (mode.equals("stacks")) {
            CrashStore.Claim c = store.ask("run", 1, first, 1, "reportShellCoreIssue('/opt/cubrid/core.5', '" + first
                + "', '10.0.0.7', '22', 'qa', '11.5.0.2856-1b26459', 'SUMMARY: [f() at a.c:1]' )", out, "first");
            Files.write(out.resolve(first + ".tar.gz"), new byte[1]);
            check("full".equals(store.finish(c, out, true).getString("kept")), "a first archive");
        }
        if (mode.equals("renamed")) {
            Files.createDirectories(backup);
            Files.write(backup.resolve("AUTO_11.5.0.2856-1b26459_20261224_100000.tar.gz"), new byte[1]);
        }
        CaseCrashes crashes = new CaseCrashes(store, "run", mode.equals("stacks") ? 1 : 3, "shell/_01/x/cases/x.sh", out, LOG);
        check(!crashes.poll() && !crashes.any() && crashes.toJson() == null, "no crash yet");
        Process p = container.start();
        long limit = System.nanoTime() + 60_000_000_000L;
        int asks = 0;
        while (p.isAlive() && System.nanoTime() < limit) {
            if (crashes.poll()) asks++;
            Thread.sleep(20);
        }
        String console = text(root.resolve("console"));
        check(!p.isAlive() && p.exitValue() == 0, mode + ": the script ends well: " + console);
        crashes.close();
        check(asks == (inside ? 2 : 1) && crashes.toJson().length() == asks && crashes.any(), mode + ": " + crashes.toJson());
        check(!inside || console.contains("the case has its own cp"), "the check inside the case leaves the case's shell alone: " + console);
        check(text(out.resolve(RegressionScript.CORES_FILE)).trim().equals(inside ? "1" : "2"), mode + ": cores counted before the after-case check");
        String finalCheck = text(out.resolve(RegressionScript.FINAL_CHECK_FILE));
        check(finalCheck.startsWith("some_function\n"), mode + ": the exclusion list reaches the check: " + finalCheck);
        String asked = "AUTO_11.5.0.2856-1b26459_20261224_100000";
        String next = "AUTO_11.5.0.2856-1b26459_20261224_100001";
        String name = mode.equals("renamed") ? next : asked;
        JSONObject crash = crashes.toJson().getJSONObject(0);
        check(crash.getString("kept").equals(mode.equals("stacks") ? "stacks" : "full") && crash.getString("archive").equals(name)
            && crash.getJSONArray("crashes").length() == 2, mode + ": " + crash + "\n" + finalCheck);
        String result = crashes.relink(text(out.resolve(RegressionScript.RESULT_FILE)));
        check(result.contains("x-1 : OK") && result.contains(" : NOK found core file on host 10.0.0.7(" + account + "/ERROR_BACKUP/" + name + ")")
            && (mode.equals("stacks") ? result.contains("'/opt/cubrid/core.5', '" + first + "', '10.0.0.7', '22', 'qa'")
            : result.contains("/core.77', '" + name + "', '10.0.0.7', '22', 'qa'")), mode + ": the result names account and archive: " + result);
        check(!mode.equals("renamed") || !result.contains(asked), "the old name is nowhere: " + result);
        if (inside) {
            check(result.contains("/core.99', '" + next + "'") && result.indexOf("x-2 : OK") > result.indexOf("/core.77'")
                && crashes.toJson().getJSONObject(1).getString("archive").equals(next), "the second crash, of the same second, apart: " + result);
        }
        try (java.util.stream.Stream<Path> left = Files.list(out.resolve(CrashStore.DIR_NAME))) {
            check(left.count() == 0, mode + ": nothing left in the work directory");
        }
        check(Files.exists(cubrid.resolve("log/server/db_1.err")) && !Files.exists(cubrid.resolve("core.77")), mode + ": CUBRID untouched, its core gone as CTP does");

        // What an analysis finds in it
        Path un = Files.createDirectories(root.resolve("unpacked"));
        Process t = new ProcessBuilder("tar", "xzf", backup.resolve(name + ".tar.gz").toString(), "-C", un.toString()).inheritIO().start();
        check(t.waitFor() == 0, mode + ": tar opens it");
        Path top = un.resolve(name);
        check(text(top.resolve("readme.txt")).equals("PACKAGE " + name + "\n"), mode + ": the readme names it: " + text(top.resolve("readme.txt")));
        check(text(top.resolve("CUBRID/fullstack.77")).equals("all frames\n") && Files.exists(top.resolve("CUBRID/log/server/db_1.err"))
            && Files.exists(top.resolve("CUBRID/conf/cubrid.conf")) && Files.exists(top.resolve("x/cases/x.sh"))
            && Files.exists(top.resolve("x/cases/x.result")), mode + ": stacks, logs, configuration, the case");
        boolean full = !mode.equals("stacks");
        check(full == Files.exists(top.resolve("CUBRID/databases/db/volume")) && full == Files.exists(top.resolve("init_path/init.sh")),
            mode + ": volumes and init_path only in a full archive");
        for (String c : new String[] {"CUBRID/core.77", "x/core.88"}) {
            String bytes = text(top.resolve(c));
            check(full ? bytes.equals("core-bytes\n") : bytes.startsWith("The core file is not kept: ") && bytes.contains("see " + first), mode + ": " + c + ": " + bytes);
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
        checks++;
    }
}
