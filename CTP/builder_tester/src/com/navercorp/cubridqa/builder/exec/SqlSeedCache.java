package com.navercorp.cubridqa.builder.exec;

import com.navercorp.cubridqa.builder.tester.SafeIo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

/** Only the unused, offline createdb output is cached. Never mount a cache entry in a case. */
public final class SqlSeedCache {
    public interface Creator { void prepare(Path stage) throws Exception; }
    private final ReentrantLock lock = new ReentrantLock();
    private long retryAfter;

    public static String key(String imageId, String ctpSha, String script) {
        if (!imageId.matches("sha256:[a-f0-9]{64}") || !ctpSha.matches("[a-f0-9]{40}")) {
            throw new IllegalArgumentException("SQL seed requires exact image and CTP identities");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String data = "offline-v1\n" + imageId + "\n" + ctpSha + "\n" + script;
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest(data.getBytes(StandardCharsets.UTF_8))) {
                hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean copy(Path root, String key, Path workspace, Creator creator, Logger log)
            throws InterruptedException {
        if (!key.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid cache key");
        Path source = root.resolve(key);
        Path target = workspace.resolve("offline");
        lock.lockInterruptibly();
        try {
            if (retryAfter != 0 && System.nanoTime() - retryAfter < 0) return false;
            Files.createDirectories(root);
            if (!Files.exists(source)) {
                Path stage = Files.createTempDirectory(root, ".prepare-");
                try {
                    creator.prepare(stage);
                    Path seed = stage.resolve("offline");
                    for (String name : Arrays.asList("databases/databases.txt", "settings", "conf/cubrid.conf")) {
                        if (!Files.isRegularFile(seed.resolve(name)) || Files.size(seed.resolve(name)) == 0)
                            throw new IOException("Incomplete SQL seed " + name);
                    }
                    Files.move(seed, source, StandardCopyOption.ATOMIC_MOVE);
                    log.info("Created offline SQL seed " + key);
                } finally {
                    SafeIo.deleteDirectory(stage.toFile());
                }
            }
            // cp must fail on filesystems without copy-on-write. A full copy would amplify writes.
            ProcessIO.runOrThrow(new ProcessBuilder(), new String[]{"cp", "-aT", "--reflink=always", "--",
                source.toString(), target.toString()});
            Files.setLastModifiedTime(source, FileTime.fromMillis(System.currentTimeMillis()));
            prune(root, source);
            log.info("Cloned private SQL database from " + key);
            return true;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            SafeIo.deleteDirectory(target.toFile());
            retryAfter = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
            log.warning("SQL seed unavailable, using regular setup for five minutes: " + e);
            return false;
        } finally {
            lock.unlock();
        }
    }

    private static void prune(Path root, Path active) throws IOException {
        List<Path> old = new ArrayList<>();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root)) {
            for (Path dir : dirs) {
                if (!dir.equals(active) && dir.getFileName().toString().matches("[0-9a-f]{64}")
                        && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) old.add(dir);
            }
        }
        old.sort(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed());
        for (int i = 2; i < old.size(); i++) SafeIo.deleteDirectory(old.get(i).toFile());
    }
}
