package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.tester.DevicePressure;

import java.util.concurrent.atomic.AtomicLong;

/** Device-pressure admission gate: floor, saturation, settle, stale samples, pause accounting. */
public class DevicePressureTest {
    static final AtomicLong now = new AtomicLong(1_000_000);
    // cumulative counters the fake device advances
    static long writes, writeMs, busyMs;
    static boolean readable = true;

    static DevicePressure gate(long settleMs) {
        writes = writeMs = busyMs = 0; readable = true;
        return new DevicePressure("vdx", 4, 90, 15, 5000, settleMs, 75, 10,
            () -> readable ? new DevicePressure.Sample(now.get(), writes, writeMs, busyMs) : null, now::get);
    }

    /** Advances one second with the given utilisation (%) and write await (ms) at 100 writes/s. */
    static void tick(DevicePressure g, int util, double await) {
        now.addAndGet(1000);
        writes += 100; writeMs += (long) (100 * await); busyMs += util * 10L;
        g.sample();
    }

    static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
        System.out.println("  ok: " + what);
    }

    public static void main(String[] args) {
        System.out.println("=== DevicePressureTest Suite ===");

        System.out.println("Test 1: no full window -> never holds");
        DevicePressure g = gate(0);
        tick(g, 100, 50);
        check(g.window() == null, "window needs 5 s of samples");
        check(!g.holds(8, "t"), "no hold without a window");

        System.out.println("Test 2: saturated device holds at and above the floor only");
        for (int i = 0; i < 6; i++) tick(g, 99, 30);
        double[] w = g.window();
        check(w != null && w[0] >= 98 && Math.abs(w[1] - 30) < 0.01, "window util 99%, await 30 ms");
        check(!g.holds(3, "t"), "below floor: no hold");
        check(g.holds(4, "t"), "at floor: hold");
        check(g.pauses() == 1, "one pause opened");
        check(g.holds(5, "t") && g.pauses() == 1, "still the same pause");

        System.out.println("Test 3: busy but fast (low await) does not hold; pause closes");
        for (int i = 0; i < 6; i++) tick(g, 99, 5);
        check(!g.holds(6, "t"), "util 99% at 5 ms: open");
        check(g.pausedMs() >= 6000, "pause lasted the 6 s it was held");

        System.out.println("Test 4: slow but idle (low util) does not hold");
        for (int i = 0; i < 6; i++) tick(g, 40, 40);
        check(!g.holds(6, "t"), "util 40% at 40 ms: open");

        System.out.println("Test 5: settle interval after an admission above the floor, only while warm");
        DevicePressure s = gate(10_000);
        for (int i = 0; i < 6; i++) tick(s, 80, 12);
        s.admitted(3);
        check(!s.holds(4, "t"), "admission below floor starts no settle");
        s.admitted(4);
        check(s.holds(5, "t"), "held while settling on a warm device");
        check(!s.holds(3, "t"), "below floor never settles");
        for (int i = 0; i < 10; i++) tick(s, 80, 12);
        check(!s.holds(5, "t"), "open after 10 s");
        s.admitted(5);
        for (int i = 0; i < 6; i++) tick(s, 95, 5);
        check(!s.holds(6, "t"), "busy but fast device: no settle");
        s.admitted(6);
        for (int i = 0; i < 6; i++) tick(s, 50, 30);
        check(!s.holds(7, "t"), "slow but not busy device: no settle");

        System.out.println("Test 6: stale or unreadable counters open the gate");
        DevicePressure u = gate(0);
        for (int i = 0; i < 6; i++) tick(u, 100, 50);
        check(u.holds(6, "t"), "saturated: hold");
        readable = false;
        for (int i = 0; i < 4; i++) tick(u, 100, 50);
        check(u.window() == null && !u.holds(6, "t"), "stale window: open");

        System.out.println("Test 7: unknown device fails at startup");
        boolean threw = false;
        try {
            new DevicePressure("vdx", 4, 90, 15, 5000, 0, 75, 10, () -> null, now::get);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "missing device rejected");
        threw = false;
        try {
            new DevicePressure("vdx", 0, 90, 15, 5000, 0, 75, 10, () -> new DevicePressure.Sample(0, 0, 0, 0), now::get);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "floor 0 rejected");

        System.out.println("All DevicePressure tests passed");
    }
}
