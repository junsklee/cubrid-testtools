package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.exec.MemoryLimit;

/** Peak-based container memory limit: factor, floor, missing peak. */
public class MemoryLimitTest {
    static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
        System.out.println("  ok: " + what);
    }

    public static void main(String[] args) {
        System.out.println("=== MemoryLimitTest Suite ===");
        long mib = 1024L * 1024L;
        check(MemoryLimit.peakBytes(7162.88, 2.0, 512) == 14326 * mib, "2 x 7,162.88 MiB peak, rounded up");
        check(MemoryLimit.peakBytes(100, 2.0, 512) == 512 * mib, "floor for small peaks");
        check(MemoryLimit.peakBytes(-1, 2.0, 512) == 0, "no observed peak: no limit from the peak");
        check(MemoryLimit.peakBytes(Double.NaN, 2.0, 512) == 0, "NaN peak: no limit from the peak");
        check(MemoryLimit.peakBytes(1000, 0.5, 512) == 0, "factor below 1 refused");
        check(MemoryLimit.peakBytes(1000, 1.5, 0) == 1500 * mib, "factor 1.5, no floor");
        System.out.println("All MemoryLimit tests passed");
    }
}
