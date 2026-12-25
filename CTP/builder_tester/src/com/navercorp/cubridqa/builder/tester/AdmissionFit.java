package com.navercorp.cubridqa.builder.tester;

import com.navercorp.cubridqa.builder.tester.demand.PredictedDemand;

/**
 * The tester's admission arithmetic ("elastic overcommit"), kept in one place so that admission
 * (TestOrchestrator.hasLocalHeadroom) and the answer to "how many more tests of this demand would be
 * admitted now" (/health?fitMemMb=..., read by the builder's full-SQL-suite shard count) can never
 * disagree.
 *
 * <p>A newcomer must find its demand plus a margin free (memory: + max(mem x (0.20 + 0.5 x (1 -
 * confidence)), 100 MB)); once admitted only its demand itself is reserved. So with a 4,096 MiB shard
 * at confidence 0 and 25,507 MiB of effective memory (func45: 31,884 MiB x
 * scheduling_overcommit_mem 0.80) the 6th shard needs 6,963 MiB free and finds 25,507 - 5 x 4,096
 * = 5,027: five fit.</p>
 */
public final class AdmissionFit {

    /** Free capacity after the reservations (effective capacity less reserved), in legacy units. */
    public static final class Room {
        public final double cpuMillicores, memMb, ioReadMbPerSec, ioWriteMbPerSec, iops, netMbPerSec;
        /** I/O kept free whatever the reservations (capacity x io_safety_headroom_ratio). */
        public final double keepFreeReadMbPerSec, keepFreeWriteMbPerSec;

        public Room(double cpuMillicores, double memMb, double ioReadMbPerSec, double ioWriteMbPerSec,
                    double iops, double netMbPerSec, double keepFreeReadMbPerSec, double keepFreeWriteMbPerSec) {
            this.cpuMillicores = cpuMillicores;
            this.memMb = memMb;
            this.ioReadMbPerSec = ioReadMbPerSec;
            this.ioWriteMbPerSec = ioWriteMbPerSec;
            this.iops = iops;
            this.netMbPerSec = netMbPerSec;
            this.keepFreeReadMbPerSec = keepFreeReadMbPerSec;
            this.keepFreeWriteMbPerSec = keepFreeWriteMbPerSec;
        }

        /** This room after one more test of the demand is reserved (its demand without margins). */
        Room less(PredictedDemand pd) {
            return new Room(cpuMillicores - pd.getCpuMillicores(), memMb - mb(pd.getMemBytes()),
                ioReadMbPerSec - mb(pd.getIoReadBytesPerSec()), ioWriteMbPerSec - mb(pd.getIoWriteBytesPerSec()),
                iops - pd.getIops(), netMbPerSec - mb(pd.getNetBytesPerSec()), keepFreeReadMbPerSec, keepFreeWriteMbPerSec);
        }
    }

    private AdmissionFit() {}

    private static double mb(long bytes) {
        return bytes / (1024.0 * 1024.0);
    }

    /** The memory a newcomer of this demand must find free (MiB): its demand plus the margin. */
    public static double requiredMemMb(PredictedDemand pd) {
        double conf = Math.max(0.0, Math.min(1.0, pd.getConfidence()));
        double reqMemMb = mb(pd.getMemBytes());
        return reqMemMb + Math.max(reqMemMb * (0.20 + 0.50 * (1.0 - conf)), 100.0);
    }

    private static final double BASE_CPU = 0.10, UNSURE = 0.50;

    /**
     * The most CPU (millicores) that a case of a suite counts in the books: its part of the machine when all places are taken, less
     * the largest margin that {@link #fits} asks for a newcomer. So the CPU books never hold such a case back while a place is free.
     * The expected CPU comes from peaks on another machine: with 16 cores there, a case "needed" 6 to 15 of the 12 cores in the books
     * of a tester with 8, and nine cases waited behind it while two ran.
     */
    public static int suiteCpuShare(double effectiveCpuMillicores, int places) {
        return (int) (effectiveCpuMillicores / Math.max(1, places) / (1.0 + BASE_CPU + UNSURE));
    }

    /** Whether a test of this demand fits the room (the bookkeeping only; no circuit breaker, no slots). */
    public static boolean fits(Room free, PredictedDemand pd) {
        final double baseCpu = BASE_CPU, baseIoRead = 0.35, baseIoWrite = 0.35;
        final double baseNet = 0.25, baseIops = 0.25;
        final double k = UNSURE; // Confidence factor
        double conf = Math.max(0.0, Math.min(1.0, pd.getConfidence()));
        double mCpu = baseCpu + k * (1.0 - conf);
        double mIoRead = baseIoRead + k * (1.0 - conf);
        double mIoWrite = baseIoWrite + k * (1.0 - conf);
        double mNet = baseNet + k * (1.0 - conf);
        double mIops = baseIops + k * (1.0 - conf);

        double requiredCpu = pd.getCpuMillicores() * (1.0 + mCpu);
        double requiredMem = requiredMemMb(pd);
        double requiredIoRead = mb(pd.getIoReadBytesPerSec()) * (1.0 + mIoRead);
        double requiredIoWrite = mb(pd.getIoWriteBytesPerSec()) * (1.0 + mIoWrite);
        double requiredIops = pd.getIops() * (1.0 + mIops);
        double requiredNet = mb(pd.getNetBytesPerSec()) * (1.0 + mNet);

        return free.cpuMillicores >= requiredCpu
                && free.memMb >= requiredMem
                && (requiredIoRead <= 0 || (free.ioReadMbPerSec - free.keepFreeReadMbPerSec >= requiredIoRead))
                && (requiredIoWrite <= 0 || (free.ioWriteMbPerSec - free.keepFreeWriteMbPerSec >= requiredIoWrite))
                && free.iops >= requiredIops
                && free.netMbPerSec >= requiredNet;
    }

    /** How many tests of this demand the room admits one after another (0..max). */
    public static int count(Room free, PredictedDemand pd, int max) {
        int n = 0;
        Room r = free;
        while (n < max && fits(r, pd)) {
            n++;
            r = r.less(pd);
        }
        return n;
    }
}
