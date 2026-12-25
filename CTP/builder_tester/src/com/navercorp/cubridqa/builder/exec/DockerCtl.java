package com.navercorp.cubridqa.builder.exec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public class DockerCtl {

    /** Docker did not end a command in time. */
    public static final class NoAnswer extends IOException {
        NoAnswer(int seconds) {
            super("docker did not answer in " + seconds + " s");
        }
    }

    /**
     * What a docker command prints. That must be little: it stays in the pipe until the command has ended.
     *
     * @throws IOException also when the command fails or does not end in time ({@link NoAnswer})
     */
    public static String output(int seconds, List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new NoAnswer(seconds);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = p.getInputStream().read(buf)) >= 0) out.write(buf, 0, n);
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        if (p.exitValue() != 0) {
            throw new IOException("docker ended with " + p.exitValue() + ": " + text);
        }
        return text;
    }

    /** Removes a container that may be gone already; false when Docker did not do it in that time. */
    public static boolean remove(int seconds, String containerName, Logger log) {
        long start = System.nanoTime();
        long pause = 200;
        try {
            while (true) {
                try {
                    output(seconds, Arrays.asList("docker", "rm", "-f", containerName));
                    log.info("Cleaned up container: " + containerName);
                    return true;
                } catch (IOException e) {
                    if (e.getMessage().contains("No such container")) {
                        return true;
                    }
                    // Its command has just ended, and Docker removes it by itself (--rm): soon it is gone
                    if (!e.getMessage().contains("already in progress") || System.nanoTime() - start > TimeUnit.SECONDS.toNanos(seconds)) {
                        log.warning("Could not remove container " + containerName + ": " + e.getMessage());
                        return false;
                    }
                }
                Thread.sleep(pause);
                pause = Math.min(2_000, pause * 3 / 2);   // on a busy disk this goes on for minutes, for many containers at once
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Kills a container's processes (SIGKILL) without removing it, which on busy storage can take
     * minutes; true when it is stopped or gone, false when Docker did not do it in that time.
     */
    public static boolean kill(int seconds, String containerName, Logger log) {
        try {
            output(seconds, Arrays.asList("docker", "kill", containerName));
            log.info("Killed container: " + containerName);
            return true;
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if (m.contains("No such container") || m.contains("is not running")) return true;
            log.warning("Could not kill container " + containerName + ": " + m);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static void safeKillAndRemove(String containerName, Logger log) {
        try {
            new ProcessBuilder("docker", "rm", "-f", containerName)
                .redirectErrorStream(true)
                .start()
                .waitFor();
            log.info("Cleaned up container: " + containerName);
        } catch (Exception e) {
            log.warning("Failed to cleanup container '" + containerName + "': " + e.getMessage());
        }
    }
}