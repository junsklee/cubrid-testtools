package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The performance switches are opt-in: an unchanged configuration behaves as before. (Which
 * requests run side by side is ConcurrentAdmissionTest's: the shipped SlotArbiter design.)
 */
public class RequestAdmissionTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== RequestAdmissionTest Suite ===\n");
        defaultsAreTheOldBehaviour();
        System.out.println("\n=== All RequestAdmissionTest tests passed! ===");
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
            check(!config.isTcCheckoutShared(), "a checkout per request unless tc_checkout_mode=shared");
            Files.write(conf.toPath(), (base + "max_concurrent_requests=4\nattempt_parallelism=3\n"
                + "tc_checkout_mode=shared\n").getBytes(StandardCharsets.UTF_8));
            BuilderConfig on = new BuilderConfig(conf.getAbsolutePath());
            check(on.getMaxConcurrentRequests() == 4 && on.getAttemptParallelism() == 3 && on.isTcCheckoutShared(),
                "each switch is read from the configuration");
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
