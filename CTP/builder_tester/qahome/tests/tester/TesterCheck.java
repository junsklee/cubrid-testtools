import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.exec.RegressionExecutor;
import com.navercorp.cubridqa.builder.git.ShellTcSync;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import com.navercorp.cubridqa.builder.tester.TestResult;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.Logger;

/**
 * Runs cases through the real RegressionExecutor in real containers (check_tester.sh). Only the image
 * builder (a given image) and the checkout (a given directory) are stand-ins.
 *
 * <p>args: tester.conf casesRoot image timeoutMinutes expect testPath... ; expect is "ran" (every case ran,
 * no fault) or "standins" (the stand-in cases of check_tester.sh behave as designed).
 */
public class TesterCheck {
    public static class Images {
        private final String image;
        Images(String image) { this.image = image; }
        public Boolean hasImage(String commit, String variant) { return Boolean.TRUE; }
        public String getOrBuildImage(String commit, String variant, Path pkg) { return image; }
    }

    private static int failures;

    public static void main(String[] a) throws Exception {
        Config config = new Config(a[0]);
        final Path repo = Paths.get(a[1]);
        ShellTcSync sync = new ShellTcSync(config) {
            @Override public Path prepareSharedCheckout(Logger l, String r, String b, String c) { return repo; }
            @Override public Path prepareRequestWorkspace(Logger l, String r, String b, String c) { return repo; }
        };
        RegressionExecutor ex = new RegressionExecutor(config, new BuildCache(Paths.get(config.getWorkDir())), sync, new Images(a[2]), null);
        Logger log = Logger.getLogger("tester-check");
        ex.removeLeftovers(log);
        int timeout = Integer.parseInt(a[3]);
        String expect = a[4];
        for (int i = 5; i < a.length; i++) {
            String testPath = a[i];
            String script = testPath.substring(testPath.lastIndexOf('/') + 1);
            JSONObject req = new JSONObject()
                .put("testName", testPath).put("testPath", testPath).put("testScript", script)
                .put("requestId", "check-" + System.currentTimeMillis()).put("commit", "unknown").put("commitShort", "unknown")
                .put("buildType", "release").put("buildPackage", "http://localhost/CUBRID-stand-in-Linux.x86_64.tar.gz")
                .put("regression", new JSONObject().put("run", "tester-check").put("build", "stand-in")
                    .put("caseTimeoutMinutes", timeout).put("scratch", "disk")
                    .put("caseEnv", new JSONObject().put("TEST_BIG_SPACE", "/workspace/runtime/big")));
            Path work = Files.createTempDirectory(Paths.get(config.getWorkDir()), "test_");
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
            } else if (script.equals("qdr_fatal.sh")) {
                check(noFault && "fail".equals(reply.getString("status")), "the fatal error fails the case");
                check(result.contains(": NOK found fatal error on host " + config.getRegressionSshHost() + "("),
                    "CTP's check names the tester's account");
            } else if (script.equals("qdr_sleepy.sh")) {
                check(noFault && g.optBoolean("timedOut") && "fail".equals(reply.getString("status")), "a timeout, no fault");
                check(g.optString("console").contains("now hanging") && !g.optString("console").contains("never printed"),
                    "the console up to the timeout");
                check(wall < (timeout + 2) * 60_000L, "ended soon after its timeout: " + wall + " ms");
            }
            com.navercorp.cubridqa.builder.tester.SafeIo.deleteDirectory(work.toFile());
        }
        System.out.println(failures == 0 ? "TESTER CHECK PASSED" : "TESTER CHECK FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  ok    " : "  WRONG ") + what);
        if (!ok) failures++;
    }
}
