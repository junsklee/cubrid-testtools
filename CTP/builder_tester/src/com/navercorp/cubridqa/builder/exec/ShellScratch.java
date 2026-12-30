package com.navercorp.cubridqa.builder.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * shell_scratch_dir: a host directory, usually on another filesystem (for example a compressed
 * RAM block device), that holds each Docker shell run's scratch layer instead of the tester's
 * work directory. One subdirectory per run, mounted at /workspace/runtime and removed after the
 * run. When the directory is missing or not writable the run stays on the work directory, and so
 * does a run that starts while a compressed RAM device under the directory is close to its
 * memory limit (a full device fails writes for every run on it).
 */
public final class ShellScratch {
    /** Where the kernel shows its block devices; another directory in tests. */
    private static final Path SYS_BLOCK = Paths.get(System.getProperty("shell.scratch.sys.block", "/sys/block"));

    private ShellScratch() {}

    /** The run's scratch directory under {@code root}, or null to stay on the work directory. */
    public static Path create(String root, String runName, Logger logger) {
        return create(root, runName, 0, logger);
    }

    /**
     * As {@link #create(String, String, Logger)}; with {@code maxUsedPercent} above 0, also null
     * when the compressed RAM device under {@code root} uses that share of its memory limit or more.
     */
    public static Path create(String root, String runName, int maxUsedPercent, Logger logger) {
        if (root == null || root.trim().isEmpty() || runName == null || runName.isEmpty()
                || runName.contains("/") || runName.contains("..")) {
            return null;
        }
        Path base = Paths.get(root.trim());
        if (!Files.isDirectory(base) || !Files.isWritable(base)) {
            logger.warning("shell_scratch_dir " + base + " is missing or not writable; the run's scratch layer stays on the work directory");
            return null;
        }
        if (maxUsedPercent > 0) {
            int used = percentUsed(deviceMemoryStat(base));
            if (used >= maxUsedPercent) {
                logger.warning("shell_scratch_dir " + base + ": its RAM device uses " + used + "% of its memory limit (threshold "
                        + maxUsedPercent + "%); the run's scratch layer stays on the work directory");
                return null;
            }
        }
        try {
            return Files.createDirectories(base.resolve(runName));
        } catch (IOException | RuntimeException e) {
            logger.warning("Could not create a scratch directory under " + base + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * shell_scratch_max_case_write_mb: predicted write volume of a run in MiB, from its predicted
     * write rate and duration; -1 when either is missing.
     */
    public static long predictedWriteMb(long writeBytesPerSec, long durationMs) {
        if (writeBytesPerSec <= 0 || durationMs <= 0) return -1;
        double mb = (writeBytesPerSec / (1024.0 * 1024.0)) * (durationMs / 1000.0);
        return mb >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) mb;
    }

    /**
     * True when a run with this predicted write volume must stay on the work directory: the
     * threshold is on ({@code maxCaseWriteMb} above 0), the volume is known and it is above it.
     */
    public static boolean writesTooMuch(long predictedWriteMb, long maxCaseWriteMb, Logger logger) {
        if (maxCaseWriteMb <= 0 || predictedWriteMb < 0 || predictedWriteMb <= maxCaseWriteMb) return false;
        logger.info("shell_scratch_max_case_write_mb: predicted write volume " + predictedWriteMb + " MiB is above "
                + maxCaseWriteMb + " MiB; the run's scratch layer stays on the work directory");
        return true;
    }

    /**
     * True when the container's own block I/O counters (docker stats BlockIO) miss what the run
     * writes: its scratch layer is on {@code shell_scratch_dir}, or the overlay was asked to skip
     * sync ({@code shell_overlay_volatile}; background writeback is charged to the host, not to
     * the container). Such a run must not update the case's learned I/O rate: it would record
     * about 0 and the prediction behind shell_scratch_max_case_write_mb would decay.
     */
    public static boolean hidesWrites(Path scratchDir, boolean overlayVolatile) {
        return scratchDir != null || overlayVolatile;
    }

    /**
     * Removes the run's scratch directory. A killed container can leave files of another owner
     * behind; those are removed through a short container of {@code dockerImage} (null: not tried).
     * What still cannot be removed is reported, not fatal.
     */
    public static void remove(Path dir, String dockerImage, Logger logger) {
        if (dir == null || !Files.exists(dir)) return;
        deleteTree(dir);
        if (Files.exists(dir) && dockerImage != null && !dockerImage.isEmpty()) {
            try {
                Process p = new ProcessBuilder("docker", "run", "--rm", "--network", "none", "--entrypoint", "/bin/sh",
                        "-v", dir.toString() + ":/scratch", dockerImage, "-c", "find /scratch -mindepth 1 -delete")
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(new java.io.File("/dev/null"))).start();
                if (!p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly();
            } catch (IOException | RuntimeException e) {
                logger.fine("Scratch cleanup through a container failed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            deleteTree(dir);
        }
        if (Files.exists(dir)) {
            logger.warning("Scratch directory not fully removed: " + dir);
        }
    }

    /**
     * Share of its memory limit a compressed RAM device uses, from its mm_stat line (fields:
     * stored bytes, compressed bytes, memory used, memory limit, ...). -1 when the line is
     * missing or malformed, or the device has no limit.
     */
    public static int percentUsed(String mmStat) {
        if (mmStat == null) return -1;
        String[] f = mmStat.trim().split("\\s+");
        if (f.length < 4) return -1;
        try {
            long used = Long.parseLong(f[2]);
            long limit = Long.parseLong(f[3]);
            if (limit <= 0 || used < 0) return -1;
            return (int) Math.min(1000L, used * 100L / limit);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Writes a compressed RAM device has refused since it was made, from its io_stat line (fields: failed reads, failed
     * writes, ...). A device at its memory limit refuses writes while its filesystem still shows free space, so this is
     * the only sure sign. -1 when the line is missing or malformed.
     */
    public static long refusedWrites(String ioStat) {
        String[] f = ioStat == null ? new String[0] : ioStat.trim().split("\\s+");
        try {
            return f.length < 2 ? -1 : Long.parseLong(f[1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** As {@link #refusedWrites(String)}, of the device {@code dir} is on; -1 when that is no RAM device or there is no such directory. */
    public static long refusedWrites(Path dir) {
        return refusedWrites(deviceStat(dir, "io_stat"));
    }

    /**
     * The name of the block device {@code dir} is on (for example {@code zram0}), or null. A run takes it before its case starts: a filesystem
     * that shut itself down when the device was full can no longer be asked which device it is on, the device's counters can still be read (F238).
     */
    public static String deviceName(Path dir) {
        try {
            String device = Files.getFileStore(dir).name();
            return device != null && device.startsWith("/dev/") && device.length() > "/dev/".length() ? device.substring("/dev/".length()) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** As {@link #refusedWrites(String)}, of the block device of this name; -1 when it is null, gone or no RAM device. */
    public static long refusedWritesOfDevice(String device) {
        return device == null ? -1 : refusedWrites(sysStat(device, "io_stat"));
    }

    /**
     * Whether a regression case may have its files on {@code shell_scratch_dir}; why not goes to the log. Stricter than for
     * other requests, for no failure may come from the device: a case whose write volume is not known stays on the disk
     * like a large one, a failed case that runs again alone does so on the disk, and a device that ever refused a write
     * (its filesystem may be damaged) is not used until it was made anew.
     *
     * @param writeMb what the case writes in MiB, -1 when not known
     */
    public static boolean fitsRegression(Path root, boolean alone, long writeMb, long maxCaseWriteMb, Logger logger) {
        String why = null;
        long refused = refusedWrites(root);
        if (alone) {
            why = "a failed case runs again on the disk";
        } else if (refused > 0) {
            why = "the RAM device under " + root + " has refused " + refused + " write(s); it has to be made anew";
        } else if (maxCaseWriteMb > 0 && writeMb < 0) {
            why = "nobody knows how much the case writes";
        } else if (maxCaseWriteMb > 0 && writeMb > maxCaseWriteMb) {
            why = "the case writes about " + writeMb + " MiB, over " + maxCaseWriteMb;
        }
        if (why != null) logger.info("The case's files stay on the disk: " + why);
        return why == null;
    }

    /** The mm_stat line of the block device {@code dir} is on, or null when it has none (not zram). */
    public static String deviceMemoryStat(Path dir) {
        return deviceStat(dir, "mm_stat");
    }

    private static String deviceStat(Path dir, String name) {
        try {
            String device = Files.getFileStore(dir).name();   // for example /dev/zram0
            if (device == null || !device.startsWith("/dev/")) return null;
            return sysStat(device.substring("/dev/".length()), name);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String sysStat(String device, String name) {
        try {
            if (device.isEmpty() || device.startsWith("/") || device.contains("..")) return null;
            Path stat = SYS_BLOCK.resolve(device).resolve(name);
            if (!Files.isReadable(stat)) return null;
            return new String(Files.readAllBytes(stat), java.nio.charset.StandardCharsets.US_ASCII);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException | RuntimeException ignore) {
                    // the caller checks what is left
                }
            });
        } catch (IOException | RuntimeException ignore) {
            // the caller checks what is left
        }
    }
}
