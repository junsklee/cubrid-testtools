package com.navercorp.cubridqa.builder.tester;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/** What kind of machine this is, in one line: a test takes the same time on two of a kind ({@code CaseProfile}). */
public final class MachineKind {
    private static volatile String here;

    private MachineKind() {
    }

    /** The kind of this machine; empty when it cannot be read. */
    public static String here() {
        if (here == null) {
            try {
                here = of(new String(Files.readAllBytes(Paths.get("/proc/cpuinfo")), StandardCharsets.UTF_8),
                    new String(Files.readAllBytes(Paths.get("/proc/meminfo")), StandardCharsets.UTF_8), Runtime.getRuntime().availableProcessors());
            } catch (IOException | RuntimeException e) {
                here = "";
            }
        }
        return here;
    }

    /** The CPU's name, the number of CPUs, and the memory in whole GB, rounded up: the kernel keeps a little of it, not always the same. */
    static String of(String cpuinfo, String meminfo, int cpus) {
        String model = value(cpuinfo, "model name");
        if (model == null) model = "unknown CPU";
        String total = value(meminfo, "MemTotal");
        long gb = total == null ? 0 : (long) Math.ceil(Long.parseLong(total.replaceAll("[^0-9]", "")) / 1024.0 / 1024.0);
        return model.replaceAll("\\s+", " ") + ", " + cpus + " CPUs, " + gb + " GB";
    }

    private static String value(String text, String name) {
        for (String line : text.split("\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equals(name)) return line.substring(colon + 1).trim();
        }
        return null;
    }
}
