package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.Builder;
import com.navercorp.cubridqa.builder.BuilderConfig;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Which requests the Builder runs side by side (max_concurrent_requests), and that the
 * performance switches are opt-in: an unchanged configuration behaves as before.
 */
public class RequestAdmissionTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== RequestAdmissionTest Suite ===\n");
        heavyAndLight();
        oneAtATimeIsTheOldRule();
        lightBesideHeavy();
        defaultsAreTheOldBehaviour();
        System.out.println("\n=== All RequestAdmissionTest tests passed! ===");
    }

    private static JSONObject request(int builds, int tests) {
        JSONArray b = new JSONArray();
        for (int i = 0; i < builds; i++) {
            b.put("sha" + i);
        }
        JSONArray t = new JSONArray();
        for (int i = 0; i < tests; i++) {
            t.put("shell/_01/c" + i + "/cases/c" + i + ".sh");
        }
        return new JSONObject().put("commits", b).put("tests", t);
    }

    static void heavyAndLight() {
        check(!Builder.isHeavyRequest(request(1, 1), 20), "one test on one build is light");
        check(!Builder.isHeavyRequest(request(2, 9), 20), "18 build x test units are light");
        check(Builder.isHeavyRequest(request(2, 10), 20), "20 units are heavy");
        check(Builder.isHeavyRequest(request(1, 3861), 20), "a full shell suite is heavy");
        check(Builder.isHeavyRequest(new JSONObject().put("sqlFullSuite", true)
            .put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d")), 20), "a full SQL suite is heavy");
        check(!Builder.isHeavyRequest(new JSONObject().put("officialBuilds", new JSONArray().put("a").put("b"))
            .put("tests", new JSONArray().put("custom_script_test")), 20), "an ad-hoc script on two official builds is light");
    }

    static void oneAtATimeIsTheOldRule() {
        for (boolean heavy : new boolean[] {false, true}) {
            check(Builder.canStart(heavy, 0, 0, 1, false), "max 1: an idle Builder starts a " + (heavy ? "heavy" : "light") + " request");
            check(!Builder.canStart(heavy, 1, 0, 1, false), "max 1: nothing starts beside a light request");
            check(!Builder.canStart(heavy, 1, 1, 1, false), "max 1: nothing starts beside a heavy request");
        }
    }

    static void lightBesideHeavy() {
        check(Builder.canStart(false, 1, 1, 4, false), "a light request starts beside a running suite");
        check(!Builder.canStart(true, 1, 1, 4, false), "a second suite waits for the running one");
        check(Builder.canStart(true, 2, 0, 4, false), "a suite starts beside light requests");
        check(!Builder.canStart(false, 4, 1, 4, false), "nothing starts when every slot is taken");
        check(!Builder.canStart(false, 3, 0, 4, true), "the last slot is kept for a suite that waits and could start");
        check(Builder.canStart(false, 2, 0, 4, true), "light requests still start while a slot remains for that suite");
        check(Builder.canStart(false, 3, 1, 4, true), "a waiting suite that cannot start anyway keeps no slot");
    }

    static void defaultsAreTheOldBehaviour() throws Exception {
        File dir = Files.createTempDirectory("request_admission_test").toFile();
        File conf = new File(dir, "builder.conf");
        File src = new File(dir, "cubrid_src");
        File tc = new File(dir, "shell_tc");
        src.mkdirs();
        tc.mkdirs();
        String base = "listen_port=18089\ncubrid_src_dir=" + src.getAbsolutePath() + "\nshell_tc_dir=" + tc.getAbsolutePath() + "\n";
        try {
            Files.write(conf.toPath(), base.getBytes(StandardCharsets.UTF_8));
            BuilderConfig config = new BuilderConfig(conf.getAbsolutePath());
            check(config.getMaxConcurrentRequests() == 1, "one request at a time unless max_concurrent_requests says otherwise");
            check(config.getAttemptParallelism() == 1, "runs of a test are sequential unless attempt_parallelism says otherwise");
            check(!config.isRequestSlotSharingFair(), "requests do not share slots unless request_slot_sharing=fair");
            check(!config.isTcCheckoutShared(), "a checkout per request unless tc_checkout_mode=shared");
            Files.write(conf.toPath(), (base + "max_concurrent_requests=4\nattempt_parallelism=3\n"
                + "tc_checkout_mode=shared\nheavy_request_units=50\n").getBytes(StandardCharsets.UTF_8));
            BuilderConfig on = new BuilderConfig(conf.getAbsolutePath());
            check(on.getMaxConcurrentRequests() == 4 && on.getAttemptParallelism() == 3 && on.isTcCheckoutShared()
                && on.getHeavyRequestUnits() == 50, "each switch is read from the configuration");
        } finally {
            conf.delete();
            src.delete();
            tc.delete();
            dir.delete();
        }
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError("FAILED: " + what);
        }
        System.out.println("  ok: " + what);
    }
}
