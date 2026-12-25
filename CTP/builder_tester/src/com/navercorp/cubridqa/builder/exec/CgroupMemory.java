package com.navercorp.cubridqa.builder.exec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The memory a container holds, from the kernel's own files. {@code docker stats} gives such a figure only every few
 * seconds and for none of the containers while Docker waits for the disk with one of them; these files answer at once,
 * whatever the disk and Docker do.
 *
 * <p>Held means what the end of the container gives back: anonymous and shared memory. Its file cache is not part of
 * it, for most of that counts as available on the host already.
 */
public final class CgroupMemory {
    /** Not known: no id yet, or a layout of control groups that is not known here. */
    public static final double UNKNOWN = -1;
    private static final String ROOT = "/sys/fs/cgroup";
    /** Where Docker makes a container's group, with cgroup v1 and v2 and each of its two drivers. */
    private static final String[] GROUPS = {"memory/docker/%s", "memory/system.slice/docker-%s.scope", "docker/%s", "system.slice/docker-%s.scope"};

    private volatile String id;
    private volatile Path stat;

    /** The container's full id, as docker run writes it to its --cidfile; anything else is ignored. */
    public void id(String text) {
        String s = text == null ? "" : text.trim();
        if (s.matches("[0-9a-f]{64}")) id = s;
    }

    public boolean hasId() {
        return id != null;
    }

    /** MiB the container holds now; 0 when it is gone; {@link #UNKNOWN}. */
    public double heldMb() {
        String of = id;
        if (of == null) return UNKNOWN;
        Path file = stat;
        if (file == null) {
            Path root = Paths.get(System.getProperty("bt.cgroup.root", ROOT));
            for (String group : GROUPS) {
                Path p = root.resolve(String.format(group, of)).resolve("memory.stat");
                if (Files.exists(p)) {
                    stat = file = p;
                    break;
                }
            }
            if (file == null) return UNKNOWN;
        }
        try {
            return parse(new String(Files.readAllBytes(file), StandardCharsets.US_ASCII));
        } catch (NoSuchFileException e) {
            return 0;
        } catch (IOException e) {
            // ENODEV: the group went away between open and read
            return Files.exists(file) ? UNKNOWN : 0;
        }
    }

    /** Anonymous and shared memory in a memory.stat (MiB): total_rss and total_shmem with cgroup v1, anon and shmem with v2. */
    static double parse(String text) {
        double v1 = 0, v2 = 0;
        boolean one = false, two = false;
        for (String line : text.split("\n")) {
            int space = line.indexOf(' ');
            if (space < 0) continue;
            String key = line.substring(0, space);
            boolean total = "total_rss".equals(key) || "total_shmem".equals(key);
            if (!total && !"anon".equals(key) && !"shmem".equals(key)) continue;
            double mb;
            try {
                mb = Long.parseLong(line.substring(space + 1).trim()) / (1024.0 * 1024.0);
            } catch (NumberFormatException e) {
                continue;
            }
            if (total) {
                v1 += mb;
                one = true;
            } else {
                v2 += mb;
                two |= "anon".equals(key);
            }
        }
        return one ? v1 : two ? v2 : UNKNOWN;
    }
}
