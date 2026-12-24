import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.exec.RegressionExecutor;
import com.navercorp.cubridqa.builder.git.ShellTcSync;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import com.navercorp.cubridqa.builder.tester.TestResult;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.logging.Logger;

/**
 * Runs cases through the real RegressionExecutor in real containers (check_tester.sh). Only the image
 * builder (a given image) and the checkout (a given directory) are stand-ins.
 *
 * <p>args: tester.conf casesRoot image timeoutMinutes expect testPath... ; expect is "ran" (every case ran,
 * no fault), "standins", "crash", "cut" or "rerun" (the stand-in cases of check_tester.sh behave as designed), "killed"
 * (says when the case runs, for a kill), "leftovers" (nothing of a killed tester is left after removeLeftovers).
 */
public class TesterCheck {
    public static class Images {
        private final String image;
        Images(String image) { this.image = image; }
        public Boolean hasImage(String commit, String variant) { return Boolean.TRUE; }
        public String getOrBuildImage(String commit, String variant, Path pkg) { return image; }
    }

    /** As in conf/shell_docker.conf. */
    private static final String CONF = "{'cubrid': {'cubrid_port_id': '1568', 'inquire_on_exit': '3'}, 'ha': {'ha_port_id': '19909'},"
        + " 'broker1': {'BROKER_PORT': '10090', 'APPL_SERVER_SHM_ID': '10090'}, 'broker2': {'BROKER_PORT': '13091', 'APPL_SERVER_SHM_ID': '13091'}}";
    private static int failures;

    public static void main(String[] a) throws Exception {
        Config config = new Config(a[0]);
        final Path repo = Paths.get(a[1]);
        ShellTcSync sync = new ShellTcSync(config) {
            @Override public Path prepareSharedCheckout(Logger l, String r, String b, String c) { return repo; }
            @Override public Path prepareRequestWorkspace(Logger l, String r, String b, String c) { return repo; }
        };
        RegressionExecutor ex = new RegressionExecutor(config, new BuildCache(Paths.get(config.getWorkDir())), sync, new Images(a[2]),
            config.isShellCtpFromRepo() ? new CtpProvisioner(config) : null);
        Logger log = Logger.getLogger("tester-check");
        int timeout = Integer.parseInt(a[3]);
        String expect = a[4];
        if ("leftovers".equals(expect)) {
            leftovers(config, ex, log);
            return;
        }
        check(ex.removeLeftovers(log), "Docker answers");
        if ("killed".equals(expect)) {
            Thread t = new Thread(() -> {
                try {
                    while (containers(config, "qdr_killed").isEmpty()) Thread.sleep(100);
                    System.out.println("case is running");
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
            t.setDaemon(true);
            t.start();
        }
        String first = null;
        for (int i = 5; i < a.length; i++) {
            String testPath = a[i];
            String script = testPath.substring(testPath.lastIndexOf('/') + 1);
            JSONObject req = new JSONObject()
                .put("testName", testPath).put("testPath", testPath).put("testScript", script)
                .put("requestId", "check-" + System.currentTimeMillis()).put("commit", "unknown").put("commitShort", "unknown")
                .put("buildType", "release").put("buildPackage", "http://localhost/CUBRID-stand-in-Linux.x86_64.tar.gz")
                .put("regression", new JSONObject().put("run", "tester-check").put("build", "stand-in")
                    .put("caseTimeoutMinutes", timeout).put("scratch", "disk").put("crashFullArchives", 1)
                    .put("cubridConf", new JSONObject(CONF)).put("caseEnv", new JSONObject().put("TEST_BIG_SPACE", "/workspace/runtime/big")));
            if ("rerun".equals(expect)) asRerun(req.getJSONObject("regression"), testPath);
            if (script.contains("exclude")) req.getJSONObject("regression").put("coreExcludes", script.equals("qdr_excluded.sh") ? "cub_master\n" : "no_such_function\n");
            Path work = Files.createTempDirectory(Paths.get(config.getWorkDir()), "test_");
            if (script.startsWith("qdr_gone")) removeContainer(config, work, script);
            long t0 = System.currentTimeMillis();
            TestResult r = ex.execute(new TestRequest(req), work, log);
            long wall = System.currentTimeMillis() - t0;
            JSONObject reply = TestOrchestrator.convertToJSONObject(r);
            Files.write(Paths.get(config.getWorkDir(), script + ".reply.json"), reply.toString(2).getBytes(StandardCharsets.UTF_8));
            JSONObject g = reply.getJSONObject("regression");
            System.out.println("CASE " + script + " status=" + reply.getString("status") + " fault=[" + g.optString("fault")
                + "] caseRan=" + g.optBoolean("caseRan") + " timedOut=" + g.optBoolean("timedOut") + " elapseMs=" + g.optLong("elapseMs")
                + " exit=" + g.opt("exitCode") + " consoleBytes=" + g.optLong("consoleBytes")
                + " diskMinMb=" + g.getJSONObject("health").optLong("diskFreeMinMb") + " wall=" + wall + "ms");
            System.out.println("RESULT " + script + ": " + g.optString("result").replace("\n", " | "));
            String result = g.optString("result");
            boolean noFault = g.optString("fault").isEmpty() && g.optBoolean("caseRan");
            if ("ran".equals(expect)) {
                check(noFault, script + " ran without a system fault");
            } else if (script.startsWith("qdr_core")) {
                first = crash(config, script, g, reply.getString("status"), result, first);
            } else if ("cut".equals(expect)) {
                cut(config, script, g, reply.getString("status"), result);
            } else if ("rerun".equals(expect)) {
                rerun(repo, script, g, reply.getString("status"));
            } else if (script.equals("qdr_conf.sh")) {
                check(noFault && "pass".equals(reply.getString("status")), "nothing is left in var and log, and the umask is an account's: " + result.trim());
                String console = g.optString("console");
                check(console.matches("(?s).*\ncubrid.conf:cubrid_port_id = 1568\n.*\ncubrid_ha.conf:ha_port_id = 19909\n.*"
                    + "\ncubrid_broker.conf:MASTER_SHM_ID = 1568\n.*:BROKER_PORT = 10090\n.*:APPL_SERVER_SHM_ID = 10090\n.*:SESSION_TIMEOUT = 300\n"
                    + ".*:BROKER_PORT = 13091\n.*:APPL_SERVER_SHM_ID = 13091\n.*") && console.contains("\ncubrid.conf:inquire_on_exit = 3\n"),
                    "the configuration files are those of a CTP node");
            } else if (script.startsWith("qdr_ctp")) {
                check(noFault && "pass".equals(reply.getString("status")), "it finds CTP as it was, and can write there: " + result.trim());
                check(g.optString("console").contains("\nCTP on overlayfs\n") == config.isShellCtpFromRepo(), "one CTP for all cases: " + config.isShellCtpFromRepo());
            } else if (script.equals("qdr_fatal.sh")) {
                check(noFault && "fail".equals(reply.getString("status")), "the fatal error fails the case");
                check(result.contains(": NOK found fatal error on host " + config.getRegressionSshHost() + "("),
                    "CTP's check names the tester's account");
                check("full".equals(g.getJSONArray("crashes").getJSONObject(0).getString("kept")), "its archive is kept: " + g.opt("crashes"));
            } else if (script.equals("qdr_late.sh")) {
                check(noFault && "pass".equals(reply.getString("status")) && result.contains(" : OK"), "a result that comes seconds after the case's end counts: " + result.trim());
            } else if (script.equals("qdr_blank.sh")) {
                check(noFault && "fail".equals(reply.getString("status")) && result.trim().isEmpty(), "no result is a failure: [" + result.trim() + "]");
            } else if (script.equals("qdr_sleepy.sh")) {
                check(noFault && g.optBoolean("timedOut") && "fail".equals(reply.getString("status")), "a timeout, no fault");
                check(g.optString("console").contains("now hanging") && !g.optString("console").contains("never printed")
                    && !g.optString("console").contains("Killed"), "the console up to the timeout, and not a word of the shell that was killed");
                check(wall < (timeout + 2) * 60_000L, "ended soon after its timeout: " + wall + " ms");
            }
            com.navercorp.cubridqa.builder.tester.SafeIo.deleteDirectory(work.toFile());
        }
        end();
    }

    private static void end() {
        System.out.println(failures == 0 ? "TESTER CHECK PASSED" : "TESTER CHECK FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    /** One of two crashes with the same SUMMARY; returns the first one's archive. */
    private static String crash(Config config, String script, JSONObject g, String status, String result, String first) throws Exception {
        String home = System.getProperty("user.home");
        System.out.println("CRASH " + script + ": " + g.opt("crashes") + " coresFound=" + g.opt("coresFound"));
        check(g.optString("fault").isEmpty() && g.optBoolean("caseRan") && "fail".equals(status), "the case ran and failed");
        check(g.optInt("coresFound") == (first == null ? 0 : 1), first == null ? "its core was found inside the case" : "its core was found after the case");
        if (g.optJSONArray("crashes") == null || g.getJSONArray("crashes").length() != 1) {
            check(false, "the answer has one crash");
            return first;
        }
        JSONObject crash = g.getJSONArray("crashes").getJSONObject(0);
        String name = crash.getString("archive");
        String core = crash.getJSONArray("crashes").getJSONObject(0).getString("core");
        core = core.substring(core.lastIndexOf('/') + 1);
        check(name.matches("AUTO_11\\.[0-9.]+-[0-9a-z]+_[0-9]{8}_[0-9]{6}"), "CTP's archive name: " + name);
        check(result.contains(" : NOK found core file on host " + config.getRegressionSshHost() + "(" + home + "/ERROR_BACKUP/" + name + ")"),
            "the text names the archive in the account's home");
        check(result.contains("PROCESS NAME: [cub_") && result.contains("ISSUE RESULT: NEW ISSUE"), "the brief stack as CTP prints it");
        check(!crash.getJSONArray("crashes").getJSONObject(0).getString("summary").isEmpty(), "a SUMMARY: " + crash.getJSONArray("crashes"));
        Path archive = Paths.get(home, "ERROR_BACKUP", name + ".tar.gz");
        String list = run("tar", "tzf", archive.toString());
        String stack = name + "/CUBRID/" + core.replace("core", "fullstack");
        check(list.contains(stack) && list.contains(name + "/CUBRID/" + core) && list.contains(name + "/readme.txt")
            && list.contains(name + "/CUBRID/conf/cubrid.conf") && list.contains("/cases/" + script), "the archive has readme, stacks, core, configuration and case");
        String frames = run("tar", "xzOf", archive.toString(), stack);
        check(frames.startsWith("SUMMARY:") && frames.contains("#0  ") && frames.contains("#1  "), "the full stack is in it");
        String link = "reportShellCoreIssue('";
        String opens = result.substring(result.indexOf(link) + link.length(), result.indexOf(" ) ", result.indexOf(link)));
        System.out.println("  size " + Files.size(archive) / 1024 + " KB, link: " + opens);
        if (first == null) {
            check("full".equals(crash.getString("kept")) && list.contains("/CUBRID/bin/cub_server") && list.contains("/init_path/shell_utils.sh"), "kept in full");
            check(run("tar", "tzvf", archive.toString()).matches("(?s).* [0-9]{8,} [^\n]*/CUBRID/" + core.replace(".", "\\.") + "\n.*"), "with its core");
            check(opens.contains("/" + core + "', '" + name + "', '" + config.getRegressionSshHost() + "', '22', '" + config.getRegressionSshUser() + "'"), "the link opens it");
            return name;
        }
        check("stacks".equals(crash.getString("kept")) && !list.contains("/CUBRID/bin/cub_server") && Files.size(archive) < 1 << 20, "a repeat keeps its stacks only");
        check(run("tar", "xzOf", archive.toString(), name + "/CUBRID/" + core).contains("see " + first), "a text in the core's place names the first archive");
        check(opens.contains("', '" + first + "', '"), "the link opens the first archive");
        return first;
    }

    private static volatile boolean archived;

    /**
     * Removes the case's container once the case goes on after its crash (qdr_gone_inside) or its failed server start
     * (qdr_gone_start), or while the archive of the crash is written (qdr_gone_after).
     */
    private static void removeContainer(Config config, Path work, String script) {
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(20);
                    java.io.File[] dirs = work.toFile().listFiles((d, n) -> n.startsWith("regression_"));
                    if (dirs == null || dirs.length == 0) continue;
                    Path out = dirs[0].toPath().resolve("regression");
                    Path text = out.resolve("result");
                    if (!Files.exists(text) || !new String(Files.readAllBytes(text), StandardCharsets.UTF_8).contains(
                        script.equals("qdr_gone_start.sh") ? "NOK found SERVER-START error on host" : "NOK found core file on host")) continue;
                    if (!Files.exists(out.resolve(script.equals("qdr_gone_after.sh") ? "crash.1.answer" : "crash.1.archived"))) continue;
                    run("docker", "rm", "-f", containers(config, script.replace(".sh", "")).split("\n")[0]);
                    archived = Files.exists(out.resolve("crash.1.archived"));
                    return;
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static void cut(Config config, String script, JSONObject g, String status, String result) {
        String fault = g.optString("fault");
        boolean ran = fault.isEmpty() && g.optBoolean("caseRan");
        JSONArray crashes = g.optJSONArray("crashes");
        String kept = crashes == null ? "no crash" : crashes.getJSONObject(0).getString("kept");
        String line = ": NOK found core file on host " + config.getRegressionSshHost() + "(";
        switch (script) {
            case "qdr_gone_inside.sh":
            case "qdr_gone_after.sh":
                boolean inside = script.equals("qdr_gone_inside.sh");
                check(archived == inside, "the container went " + (inside ? "after the archive was made" : "while the archive was written"));
                check(ran && "fail".equals(status) && !g.optBoolean("timedOut"), "it is a crash, not a fault");
                check(result.contains(" : OK") && result.contains(line) && result.contains("PROCESS NAME: [cub_master]") && result.contains("reportShellCoreIssue('"),
                    "with all of CTP's text");
                check(kept.equals(inside ? "full" : "none"), "its archive: " + kept);
                break;
            case "qdr_gone_start.sh":
                check(ran && "fail".equals(status) && result.contains(" : OK") && kept.equals("full")
                    && result.contains(": NOK found SERVER-START error on host " + config.getRegressionSshHost() + " ("),
                    "a failed server start inside the case counts, though the container went after it: " + kept);
                break;
            case "qdr_killed_check.sh":
            case "qdr_gdb.sh":
            case "qdr_gdb_excludes.sh":
                check(ran && "fail".equals(status) && g.optInt("coresFound") == 1 && result.contains(" : OK")
                    && result.contains(": NOK found core file (CTP's check of it did not finish)"), "a core counts though its "
                    + (script.contains("killed") ? "check is killed" : "stacks never end" + (script.contains("excludes") ? ", also with an exclusion list" : "")));
                break;
            case "qdr_excluded.sh":
                check(ran && "pass".equals(status) && g.optInt("coresFound") == 1 && !result.contains("NOK"), "a core that the list excludes is none");
                break;
            case "qdr_stop.sh":
                check(ran && g.optBoolean("timedOut") && "fail".equals(status), "a timeout");
                check(g.optInt("coresFound") == 1 && result.contains(line) && kept.equals("full"), "the core that came with the stop is found: " + g.opt("coresFound") + ", " + kept);
                break;
            default:
                check(ran && "pass".equals(status) && g.optString("console").contains(".."), "a job that goes on printing changes nothing");
        }
    }

    /** What a re-run adds: CTP's capture script ($QDR_CAPTURE), a changed answer file and a new file. */
    private static void asRerun(JSONObject regression, String testPath) throws Exception {
        String cases = testPath.substring(0, testPath.lastIndexOf('/') + 1);
        regression.put("capture", new JSONObject().put("dir", "ctp_rerun_work/check")
            .put("script", new String(Files.readAllBytes(Paths.get(System.getenv("QDR_CAPTURE"))), StandardCharsets.UTF_8)));
        JSONArray files = new JSONArray();
        for (String[] f : new String[][] {{"the.answer", "right answer\n"}, {"new.txt", "the fix adds this file\n"}}) {
            byte[] data = f[1].getBytes(StandardCharsets.UTF_8);
            StringBuilder sum = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) sum.append(String.format("%02x", b));
            files.put(new JSONObject().put("path", cases + f[0]).put("sha256", sum.toString()).put("data", Base64.getEncoder().encodeToString(data)));
        }
        regression.put("files", files);
    }

    private static void rerun(Path repo, String script, JSONObject g, String status) throws Exception {
        boolean slow = script.equals("qdr_rerun_slow.sh");
        String console = g.optString("console");
        check(g.optString("fault").isEmpty() && g.optBoolean("caseRan") && g.optBoolean("timedOut") == slow, "ran, no fault, timed out: " + slow);
        check((slow ? "fail" : "pass").equals(status), slow ? "the timeout fails it" : "it passes with the fix's answer: " + g.optString("result").trim());
        check(console.contains("the fix adds this file") && console.contains("line 5 of 13 says so"), "the new file is there, and the script's lines keep their numbers");
        check(console.contains("+ rm ") && !console.replace("+ rerun_cap_exit\n", "").contains("rerun_cap"),
            "the console has the case's trace, nothing of the capture's but its call at the end, as on the VMs");
        JSONObject capture = g.optJSONObject("capture");
        check(capture != null && capture.has("tgz"), "the answer has the captured files: " + (capture == null ? null : capture.optString("problem")));
        if (capture == null || !capture.has("tgz")) return;
        Path tgz = Files.write(repo.resolveSibling(script + ".capture.tgz"), Base64.getDecoder().decode(capture.getString("tgz")));
        String dir = "capture/_home_shell_cubrid-testcases-private-ex_shell__qdr_" + script.replace(".sh", "") + "_cases/";
        String list = run("tar", "tzf", tgz.toString());
        String index = run("tar", "xzOf", tgz.toString(), dir + "index");
        System.out.println("  " + index.trim().replace('\t', ' ').replace("\n", "\n  "));
        check(index.matches("(?s)(.*\n)?rm\t[0-9:]+\t[0-9]+\tout\\.log\tout\\.log\n.*") && list.contains(dir + "files/out.log"), "a file the case removed is kept");
        check(run("tar", "xzOf", tgz.toString(), dir + "files/out.log").contains("what the case wrote"), "with its text");
        if (slow) {
            check(!index.contains("left\t"), "a killed case says nothing of what it leaves, as on the VMs");
        } else {
            check(index.matches("(?s).*left\t[0-9:]+\t[0-9]+\tleft\\.txt\tleft\\.txt\n.*") && index.contains("\ttracked.txt\n"), "files it leaves too, new and changed ones");
            check(!index.contains("binary.bin") && !index.contains("the.answer") && !index.contains("new.txt") && !index.contains(script),
                "no binary file, no input, not the script");
        }
        check(run("git", "-C", repo.toString(), "status", "--porcelain", "--ignored").isEmpty(), "the checkout the testers share is as it was");
    }

    private static String containers(Config config, String name) throws Exception {
        return run("docker", "ps", "-aq", "--filter", "name=" + config.getRegressionContainerPrefix() + "_.*" + name).trim();
    }

    private static void leftovers(Config config, RegressionExecutor ex, Logger log) throws Exception {
        check(!containers(config, "qdr_killed").isEmpty(), "the killed tester left its container");
        String[] dirs = Paths.get(config.getWorkDir()).toFile().list((d, n) -> n.startsWith("test_"));
        check(dirs.length == 1, "and a work directory");
        check(sharedCtps(config) == (config.isShellCtpFromRepo() ? 1 : 0), "and the CTP of its cases: " + sharedCtps(config));
        check(ex.removeLeftovers(log), "the next tester looks");
        check(containers(config, "qdr_killed").isEmpty(), "the container is gone");
        dirs = Paths.get(config.getWorkDir()).toFile().list((d, n) -> n.startsWith("test_"));
        check(dirs.length == 0, "the work directory too, with root's files in it");
        check(sharedCtps(config) == 0, "and the CTP: " + sharedCtps(config));
        end();
    }

    private static int sharedCtps(Config config) {
        return Paths.get(config.getWorkDir()).toFile().list((d, n) -> n.startsWith("ctp_regression_")).length;
    }

    private static String run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        while ((n = p.getInputStream().read(b)) >= 0) {
            if (out.size() < 1 << 26) out.write(b, 0, n);
        }
        p.waitFor();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  ok    " : "  WRONG ") + what);
        if (!ok) failures++;
    }
}
