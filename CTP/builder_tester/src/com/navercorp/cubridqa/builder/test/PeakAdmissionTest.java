package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.tester.demand.PredictedDemand;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * admission_memory_source=peak: the tester reserves a test's observed peak memory instead of the
 * predicted mean. Checks the demand arithmetic and that the switch is off unless configured.
 */
public class PeakAdmissionTest {
    static final long MIB = 1024L * 1024L;

    public static void main(String[] args) throws Exception {
        System.out.println("=== PeakAdmissionTest Suite ===");
        raisesTotalAndPhases();
        neverLowers();
        defaultsAreTheOldBehaviour();
        System.out.println("All PeakAdmission tests passed");
    }

    static void raisesTotalAndPhases() {
        JSONObject predicted = new JSONObject().put("durationMs", 60000).put("cpuMillicores", 500)
            .put("memMb", 1755.4).put("confidence", 0.998)
            .put("phases", new JSONArray()
                .put(new JSONObject().put("name", "setup").put("durationMs", 10000).put("memBytes", 200 * MIB))
                .put(new JSONObject().put("name", "run").put("durationMs", 50000).put("memBytes", 1755 * MIB)));
        PredictedDemand mean = PredictedDemand.fromRequest(new JSONObject().put("predicted", predicted), null);
        PredictedDemand peak = mean.withMemBytesAtLeast(7163 * MIB);
        check(peak != mean && peak.getMemBytes() == 7163 * MIB, "the reservation is raised from the 1,755 MiB mean to the 7,163 MiB peak");
        check(peak.getPhases().size() == 2 && peak.getPhases().get(0).memBytes == 7163 * MIB
            && peak.getPhases().get(1).memBytes == 7163 * MIB, "every phase reserves the peak, because the tracker reserves by phase");
        check(peak.getDurationMs() == mean.getDurationMs() && peak.getCpuMillicores() == mean.getCpuMillicores()
            && peak.getIops() == mean.getIops() && peak.getConfidence() == mean.getConfidence()
            && peak.getPhases().get(1).durationMs == 50000, "nothing but memory changes");
        check(mean.getMemBytes() == (long) (1755.4 * MIB), "the original demand is untouched");
    }

    static void neverLowers() {
        PredictedDemand d = PredictedDemand.fromRequest(new JSONObject().put("predicted",
            new JSONObject().put("durationMs", 1000).put("memMb", 900)), null);
        check(d.withMemBytesAtLeast(500 * MIB) == d, "a peak below the prediction changes nothing");
        check(d.withMemBytesAtLeast(0) == d, "no observed peak changes nothing");
    }

    static void defaultsAreTheOldBehaviour() throws Exception {
        File dir = Files.createTempDirectory("peak_admission_test").toFile();
        File conf = new File(dir, "tester.conf");
        File src = new File(dir, "cubrid_src");
        File tc = new File(dir, "shell_tc");
        src.mkdirs();
        tc.mkdirs();
        String base = "listen_port=18090\ncubrid_src_dir=" + src.getAbsolutePath() + "\nshell_tc_dir=" + tc.getAbsolutePath() + "\n";
        try {
            Files.write(conf.toPath(), base.getBytes(StandardCharsets.UTF_8));
            BuilderConfig off = new BuilderConfig(conf.getAbsolutePath());
            check(!off.isAdmissionMemoryFromPeak(), "admission uses the prediction unless admission_memory_source=peak");
            check(off.getAdmissionMemoryPeakFactor() == 1.0, "the peak itself is reserved by default, not a multiple");
            Files.write(conf.toPath(), (base + "admission_memory_source=peak\nadmission_memory_peak_factor=1.1\n")
                .getBytes(StandardCharsets.UTF_8));
            BuilderConfig on = new BuilderConfig(conf.getAbsolutePath());
            check(on.isAdmissionMemoryFromPeak() && on.getAdmissionMemoryPeakFactor() == 1.1, "the switch and its factor are read from the configuration");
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
