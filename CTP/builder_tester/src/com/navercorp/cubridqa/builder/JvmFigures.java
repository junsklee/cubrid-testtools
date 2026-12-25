package com.navercorp.cubridqa.builder;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;

import org.json.JSONObject;

/**
 * What this JVM's heap costs it, for /health: jstat cannot see the two programs, because their start scripts switch off
 * Java's own file of statistics.
 */
public final class JvmFigures {
    private JvmFigures() {}

    /** Collections since the start, in which the whole program stood still, and the heap now. */
    public static JSONObject json() {
        long young = 0;
        long youngMs = 0;
        long full = 0;
        long fullMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            // Java 8's collectors of the old generation: PS MarkSweep, MarkSweepCompact, ConcurrentMarkSweep, G1 Old Generation
            boolean old = gc.getName().contains("MarkSweep") || gc.getName().contains("Old");
            long count = Math.max(0, gc.getCollectionCount());
            long ms = Math.max(0, gc.getCollectionTime());
            if (old) {
                full += count;
                fullMs += ms;
            } else {
                young += count;
                youngMs += ms;
            }
        }
        Runtime r = Runtime.getRuntime();
        return new JSONObject()
            .put("youngCollections", young).put("youngCollectionMs", youngMs)
            .put("fullCollections", full).put("fullCollectionMs", fullMs)
            .put("heapUsedMb", (r.totalMemory() - r.freeMemory()) >> 20)
            .put("heapMb", r.totalMemory() >> 20).put("heapMaxMb", r.maxMemory() >> 20);
    }
}
