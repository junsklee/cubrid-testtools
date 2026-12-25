package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.exec.MemoryEviction;
import com.navercorp.cubridqa.builder.tester.AdmissionFit;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.demand.PredictedDemand;
import org.json.JSONObject;

import java.util.Random;

/**
 * AdmissionFit (work list 3a, 16 December): the tester's admission arithmetic moved out of
 * TestOrchestrator.hasLocalHeadroom so that /health can answer "how many more of this demand". Checks
 * that the moved arithmetic decides exactly as the old inline code did (a verbatim copy below, on
 * random rooms and demands), and the count on func45's numbers.
 */
public class AdmissionFitTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== AdmissionFitTest ===");
        sameAsBefore();
        countOnFunc45();
        suiteCases();
        suiteCpu();
        System.out.println("=== All AdmissionFitTest tests passed! ===");
    }

    /** The bookkeeping part of hasLocalHeadroom as it was in c179cadc, copied verbatim (free values given). */
    private static boolean oldFits(PredictedDemand pd, double freeCpuPct, double freeMem, double freeIoRead, double freeIoWrite,
                                   double freeIops, double freeNet, double keepFreeRead, double keepFreeWrite) {
        final double baseCpu = 0.10, baseMem = 0.20, baseIoRead = 0.35, baseIoWrite = 0.35;
        final double baseNet = 0.25, baseIops = 0.25;
        final double k = 0.50; // Confidence factor
        double conf = Math.max(0.0, Math.min(1.0, pd.getConfidence()));
        double mCpu = baseCpu + k * (1.0 - conf);
        double mMem = baseMem + k * (1.0 - conf);
        double mIoRead = baseIoRead + k * (1.0 - conf);
        double mIoWrite = baseIoWrite + k * (1.0 - conf);
        double mNet = baseNet + k * (1.0 - conf);
        double mIops = baseIops + k * (1.0 - conf);
        double reqCpuMillicores = pd.getCpuMillicores();
        double reqMemMb = pd.getMemBytes() / (1024.0 * 1024.0);
        double reqIoReadMbPerSec = pd.getIoReadBytesPerSec() / (1024.0 * 1024.0);
        double reqIoWriteMbPerSec = pd.getIoWriteBytesPerSec() / (1024.0 * 1024.0);
        double reqNetMbPerSec = pd.getNetBytesPerSec() / (1024.0 * 1024.0);
        long reqIops = pd.getIops();
        double requiredCpu = reqCpuMillicores * (1.0 + mCpu);
        double requiredMem = reqMemMb + Math.max(reqMemMb * mMem, 100.0);
        double requiredIoRead = reqIoReadMbPerSec * (1.0 + mIoRead);
        double requiredIoWrite = reqIoWriteMbPerSec * (1.0 + mIoWrite);
        double requiredIops = reqIops * (1.0 + mIops);
        double requiredNet = reqNetMbPerSec * (1.0 + mNet);
        return freeCpuPct >= requiredCpu
                && freeMem >= requiredMem
                && (requiredIoRead <= 0 || (freeIoRead - keepFreeRead >= requiredIoRead))
                && (requiredIoWrite <= 0 || (freeIoWrite - keepFreeWrite >= requiredIoWrite))
                && freeIops >= requiredIops
                && freeNet >= requiredNet;
    }

    private static void sameAsBefore() {
        System.out.println("Test: AdmissionFit.fits decides as the old inline arithmetic (200,000 random cases)");
        Random rnd = new Random(20261216L);
        int admitted = 0, refused = 0;
        for (int i = 0; i < 200_000; i++) {
            JSONObject p = new JSONObject()
                .put("cpuMillicores", rnd.nextInt(8000))
                .put("memMb", rnd.nextInt(8192))
                .put("ioReadMbPerSec", rnd.nextInt(4) == 0 ? 0 : rnd.nextInt(400))
                .put("ioWriteMbPerSec", rnd.nextInt(4) == 0 ? 0 : rnd.nextInt(400))
                .put("iops", rnd.nextInt(5000))
                .put("netMbPerSec", rnd.nextInt(50))
                .put("confidence", rnd.nextInt(5) == 0 ? (rnd.nextBoolean() ? 0.0 : 1.0) : rnd.nextDouble() * 1.4 - 0.2);
            PredictedDemand pd = PredictedDemand.fromRequest(new JSONObject().put("predicted", p), null);
            double cpu = rnd.nextDouble() * 30_000 - 2000, mem = rnd.nextDouble() * 30_000 - 2000;
            double ior = rnd.nextDouble() * 5000 - 200, iow = rnd.nextDouble() * 5000 - 200;
            double iops = rnd.nextDouble() * 60_000 - 1000, net = rnd.nextDouble() * 1200 - 50;
            double kr = rnd.nextDouble() * 800, kw = rnd.nextDouble() * 800;
            boolean before = oldFits(pd, cpu, mem, ior, iow, iops, net, kr, kw);
            boolean now = AdmissionFit.fits(new AdmissionFit.Room(cpu, mem, ior, iow, iops, net, kr, kw), pd);
            assert before == now : "case " + i + ": old " + before + ", new " + now + " for " + p;
            if (now) admitted++; else refused++;
        }
        assert admitted > 10_000 && refused > 10_000 : "both outcomes exercised: " + admitted + " / " + refused;
        System.out.println("  PASS (" + admitted + " admitted, " + refused + " refused, all as before)");
    }

    private static void countOnFunc45() {
        System.out.println("Test: AdmissionFit.count on func45 (16 cores x 1.5, 31,884 MiB x 0.80)");
        AdmissionFit.Room f45 = new AdmissionFit.Room(24_000, 31_884 * 0.80, 5000, 5000, 50_000, 1000, 750, 750);
        PredictedDemand shard0 = demand(4096, 200, 0.0);
        assert AdmissionFit.count(f45, shard0, 28) == 5 : "5 shards of 4,096 MiB at confidence 0 (the 16 Dec wait)";
        PredictedDemand shard1 = demand(4096, 200, 1.0);
        assert AdmissionFit.count(f45, shard1, 28) == 6;
        // CPU binds when memory is small: 2 cores declared x 1.6 at confidence 0 -> 24,000 room: (24,000 - 3,200) / 2,000 + 1 = 11
        assert AdmissionFit.count(f45, demand(256, 200, 0.0), 64) == 11 : AdmissionFit.count(f45, demand(256, 200, 0.0), 64);
        // Room already reserved by running tests
        AdmissionFit.Room busy = new AdmissionFit.Room(24_000 - 6000, 31_884 * 0.80 - 3 * 4096, 5000, 5000, 50_000, 1000, 750, 750);
        assert AdmissionFit.count(busy, shard0, 28) == 2 : AdmissionFit.count(busy, shard0, 28);
        assert AdmissionFit.count(f45, shard0, 0) == 0;
        System.out.println("  PASS");
    }

    /** 25 December 2026, 01:07: 24 cases of the debug suite may run on func45, 19.6 GB are free, and the books hold 11 of them back. */
    private static void suiteCases() throws Exception {
        System.out.println("Test: the cases of a regression suite count regression_reserve_percent in the books");
        PredictedDemand running = demand(1809, 134.5, 0.05), next = demand(1040, 96, 0.05), large = demand(3776, 97, 0.05);
        assert !AdmissionFit.fits(room(running, 13, 100), large) : "13 cases, booked in full: no room for the one whose turn it is";
        assert AdmissionFit.fits(room(running, 13, 75), large.withCpuAndMemoryAt(75)) : "booked at 75%: room for the largest";
        int more = AdmissionFit.count(room(running, 13, 75), next.withCpuAndMemoryAt(75), 28);
        assert more == 9 : "or for nine usual ones: " + more;
        assert AdmissionFit.count(room(next, 23, 75), demand(1024, 100, 0.0), 4) >= 1 : "a developer's test fits beside 23 usual ones";
        PredictedDemand less = large.withCpuAndMemoryAt(60);
        assert less.getMemBytes() / 1048576 == 2265 && less.getCpuMillicores() == 582 : less.getMemBytes() + " " + less.getCpuMillicores();
        assert less.getDurationMs() == large.getDurationMs() && less.getIops() == large.getIops() && less.getConfidence() == large.getConfidence();
        assert large.withCpuAndMemoryAt(100) == large;
        PredictedDemand phases = PredictedDemand.fromRequest(new JSONObject().put("predicted", new JSONObject().put("memMb", 1000)
            .put("phases", new org.json.JSONArray().put(new JSONObject().put("name", "run").put("memBytes", 1000L).put("cpuMillicores", 200)))), null)
            .withCpuAndMemoryAt(60);
        assert phases.getPhases().get(0).memBytes == 600 && phases.getPhases().get(0).cpuMillicores == 120;
        java.nio.file.Path file = java.nio.file.Files.createTempFile("tester", ".conf");
        java.nio.file.Files.write(file, "cubrid_src_dir=.\nshell_tc_dir=.\n".getBytes("UTF-8"));
        BuilderConfig config = new BuilderConfig(file.toString());
        java.nio.file.Files.delete(file);
        MemoryEviction stops = eviction(false), logs = eviction(true);
        assert TestOrchestrator.bookedPercent(true, false, stops, config) == 75 : "the default";
        assert TestOrchestrator.bookedPercent(true, true, stops, config) == 100 : "a case that runs alone";
        assert TestOrchestrator.bookedPercent(false, false, stops, config) == 100 : "every other test";
        assert TestOrchestrator.bookedPercent(true, false, null, config) == 100 && TestOrchestrator.bookedPercent(true, false, logs, config) == 100
            : "nothing would stop a case when memory gets short";
        System.out.println("  PASS");
    }

    /** 25 December 2026, 16:36: testers with 8 cores ran 2 of 12 cases; the CPU peaks come from func45's 16 cores (bug_bts_10238: 118% on average, 1040% at most). */
    private static void suiteCpu() {
        System.out.println("Test: the CPU books never hold back a case of a suite while a place is free");
        double cpu = 8_000 * 1.5;
        for (int places : new int[] {1, 8, 12, 16}) {
            int share = AdmissionFit.suiteCpuShare(cpu, places);
            for (double confidence : new double[] {0, 0.18, 1}) {
                PredictedDemand peaky = demand(1034, 506, confidence).withCpuAndMemoryAt(75), booked = peaky.withCpuAtMost(share);
                assert booked.getMemBytes() == peaky.getMemBytes() && booked.getDurationMs() == peaky.getDurationMs();
                assert AdmissionFit.fits(cpuRoom(cpu - (places - 1) * share), booked) : places + " places, confidence " + confidence;
            }
        }
        int share = AdmissionFit.suiteCpuShare(cpu, 12);
        assert share == 625 : "" + share;
        PredictedDemand peaky = demand(1034, 506, 0.18).withCpuAndMemoryAt(75);
        assert !AdmissionFit.fits(cpuRoom(cpu - 11 * share), peaky) : "today: it waits for 5.7 free cores, and everything waits behind it";
        PredictedDemand small = demand(400, 40, 0.18);
        assert small.withCpuAtMost(share) == small : "a case that expects less counts what it expects";
        PredictedDemand phases = PredictedDemand.fromRequest(new JSONObject().put("predicted", new JSONObject().put("cpuPct", 50)
            .put("phases", new org.json.JSONArray().put(new JSONObject().put("name", "run").put("memBytes", 1000L).put("cpuMillicores", 9000)))), null)
            .withCpuAtMost(share);
        assert phases.getPhases().get(0).cpuMillicores == 625 && phases.getPhases().get(0).memBytes == 1000 && phases.getCpuMillicores() == 500;
        System.out.println("  PASS");
    }

    private static AdmissionFit.Room cpuRoom(double freeCpu) {
        return new AdmissionFit.Room(freeCpu, 100_000, 5000, 5000, 50_000, 1000, 750, 750);
    }

    private static AdmissionFit.Room room(PredictedDemand of, int tests, int percent) {
        PredictedDemand d = of.withCpuAndMemoryAt(percent);
        return new AdmissionFit.Room(24_000 - tests * d.getCpuMillicores(), 31_884 * 0.80 - tests * (d.getMemBytes() / 1048576.0),
            5000, 5000, 50_000, 1000, 750, 750);
    }

    private static MemoryEviction eviction(boolean logOnly) {
        return new MemoryEviction(7168, 11264, 2, 1000, 1000, 1000, logOnly, () -> 20_000L, name -> { }, System::currentTimeMillis);
    }

    private static PredictedDemand demand(long memMb, double cpuPct, double confidence) {
        return PredictedDemand.fromRequest(new JSONObject().put("predicted", new JSONObject()
            .put("memMb", memMb).put("cpuPct", cpuPct).put("confidence", confidence)), null);
    }
}
