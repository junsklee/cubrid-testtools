package com.navercorp.cubridqa.builder.exec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public class DockerCtl {

    /**
     * What a docker command prints. That must be little: it stays in the pipe until the command has ended.
     *
     * @throws IOException also when the command fails or does not end in time
     */
    public static String output(int seconds, List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IOException("docker did not answer in " + seconds + " s");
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