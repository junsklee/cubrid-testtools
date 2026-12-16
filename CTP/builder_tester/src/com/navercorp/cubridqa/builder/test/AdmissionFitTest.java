package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.tester.AdmissionFit;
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

    public static void main(String[] args) {
        System.out.println("=== AdmissionFitTest ===");
        sameAsBefore();
        countOnFunc45();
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

    private static PredictedDemand demand(long memMb, double cpuPct, double confidence) {
        return PredictedDemand.fromRequest(new JSONObject().put("predicted", new JSONObject()
            .put("memMb", memMb).put("cpuPct", cpuPct).put("confidence", confidence)), null);
    }
}
