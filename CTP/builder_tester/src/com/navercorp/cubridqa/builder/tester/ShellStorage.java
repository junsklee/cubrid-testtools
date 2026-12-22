package com.navercorp.cubridqa.builder.tester;

import java.nio.file.*;
import java.io.IOException;
import java.util.concurrent.Semaphore;

/** Per-tester budget for short-lived 2 GiB tmpfs mounts. No waiting while holding test capacity. */
public final class ShellStorage {
    private final Semaphore slots;
    public ShellStorage(int count) {
        if (count < 0 || count > 2) throw new IllegalArgumentException("shell_ram_slots must be 0, 1 or 2");
        slots = new Semaphore(count);
    }
    public static String validate(String mode, boolean dockerShell) {
        if (!"disk".equals(mode) && !"auto".equals(mode) && !"ramdisk".equals(mode)) {
            throw new IllegalArgumentException("shellStorage must be disk, auto or ramdisk");
        }
        if (!dockerShell && !"disk".equals(mode)) {
            throw new IllegalArgumentException("RAM storage requires Docker shell execution");
        }
        return mode;
    }
    public boolean acquire() {
        if (!slots.tryAcquire()) return false;
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/meminfo"))) {
                if (line.startsWith("MemAvailable:") && Long.parseLong(line.split("\\s+")[1]) >= 10L * 1024 * 1024)
                    return true; // 4 GiB container and 6 GiB host reserve
            }
        } catch (IOException | RuntimeException ignored) {
            // Without a headroom estimate, admit no new RAM work.
        }
        slots.release();
        return false;
    }
    public void release() { slots.release(); }
    public static boolean confirm(String mode, String status) {
        return "auto".equals(mode) && !"pass".equals(status) && !"cancelled".equals(status);
    }
}
