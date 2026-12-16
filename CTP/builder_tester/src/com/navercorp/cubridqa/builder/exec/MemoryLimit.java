package com.navercorp.cubridqa.builder.exec;

/**
 * Container memory limit from a test's observed peak (docker_memory_limit_source=peak): a
 * containment ceiling of max(floor, factor x peak), applied as --memory and an equal
 * --memory-swap. The predicted demand the builder sends is a mean (Predictor blends toward the
 * peak only at low confidence) and sits below the sampled RSS of most cases, so it is no limit.
 * Observed RSS+shmem reached at most 1.5x the profile peak in 944 benchmark case runs.
 */
public final class MemoryLimit {
    private MemoryLimit() {}

    /** Limit in bytes, or 0 when the test has no observed peak (the caller then decides). */
    public static long peakBytes(double peakMb, double factor, long floorMb) {
        if (!(peakMb > 0) || !(factor >= 1.0) || floorMb < 0) return 0;
        return Math.max(floorMb, (long) Math.ceil(peakMb * factor)) * 1024L * 1024L;
    }
}
