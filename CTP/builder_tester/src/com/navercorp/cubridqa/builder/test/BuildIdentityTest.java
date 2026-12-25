package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.navercorp.cubridqa.builder.docker.DockerImageBuilder;

import java.net.URL;

/**
 * Release and debug builds (or other baselines) of one commit must not share a tester image or
 * a cached package, while one build must map to the same image whether the tester got it as a
 * local path or a download URL.
 */
public class BuildIdentityTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== BuildIdentityTest Suite ===\n");

        String local = "/home/qa/tmp/builder_work/build_abc1234_1700000000000/cubrid_abc1234.tar.gz";
        String remote = "http://10.0.0.5:8089/download/build/build_abc1234_1700000000000/cubrid_abc1234.tar.gz";
        String debug = "http://10.0.0.5:8089/download/build/build_abc1234_1700000999999/cubrid_abc1234.tar.gz";

        String a = DockerImageBuilder.imageVariant("history", "release", local);
        String b = DockerImageBuilder.imageVariant("history", "release", remote);
        String c = DockerImageBuilder.imageVariant("history", "debug", debug);
        String d = DockerImageBuilder.imageVariant("history", "debug", local);
        check(a.equals(b), "same build via path and URL shares an image: " + a);
        check(!a.equals(c), "debug build gets its own image: " + c);
        check(!a.equals(d), "build type alone separates images: " + d);
        check(a.matches("[A-Za-z0-9_.-]+"), "variant is a valid docker tag fragment");
        check(DockerImageBuilder.buildDirectoryOf("/x/cubrid.tar.gz") == null, "no build dir -> null");

        // The base image is part of the image's identity: switching docker_test_image (or the tag
        // being republished) must not reuse an image provisioned on the previous base.
        String shellBase = "sha256:c4d9a0986b60aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String rl810Base = "sha256:017c06130cebbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        String k1 = DockerImageBuilder.imageKey("abc1234", a, shellBase);
        String k2 = DockerImageBuilder.imageKey("abc1234", a, rl810Base);
        check(!k1.equals(k2), "another base image gets its own image: " + k2);
        check(k1.equals(DockerImageBuilder.imageKey("abc1234", a, shellBase)), "same base, same image");
        check(k2.equals("abc1234_" + a + "_017c06130ceb"), "key ends with the base image id: " + k2);
        check(!k1.equals("abc1234_" + a), "never the pre-base-id name an old image may still carry");
        check(k1.matches("[A-Za-z0-9_.-]+") && k1.length() <= 128, "key is a valid docker tag");
        check(DockerImageBuilder.imageKey("abc1234", a, "017c06130ceb").equals(k2), "bare id without the sha256: prefix");
        boolean refused = false;
        try {
            DockerImageBuilder.imageKey("abc1234", a, "");
        } catch (IllegalArgumentException e) {
            refused = true;
        }
        check(refused, "no base id -> refused, never a name without one");

        String n1 = BuildCache.localFileName(new URL(remote));
        String n2 = BuildCache.localFileName(new URL(debug));
        check(n1.equals("build_abc1234_1700000000000__cubrid_abc1234.tar.gz"), "cache name includes build dir: " + n1);
        check(!n1.equals(n2), "two builds of a commit cache to different files");
        check("cubrid_abc1234.tar.gz".equals(BuildCache.localFileName(new URL("http://h:8089/download/build/cubrid_abc1234.tar.gz"))),
            "legacy URL keeps its file name");
        oldPackages();

        System.out.println("\n=== All BuildIdentityTest tests passed! ===");
    }

    /** The tester keeps the ten packages used last, whatever kind they are; nothing deleted the daily builds (74 of them, 23 GB, on one tester). */
    private static void oldPackages() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("packages");
        long hour = 3_600_000L, now = System.currentTimeMillis();
        String[] names = new String[16];
        for (int i = 0; i < names.length; i++) {
            names[i] = i % 4 == 0 ? "CUBRID-11.5.0.37" + (10 + i) + "-61f306a-Linux.x86_64-debug.tar.gz" : i % 4 == 1 ? "CUBRID-10.2.19.90" + (10 + i) + "-0a1b2c3-Linux.x86_64.tar.gz"
                : i % 4 == 2 ? "build_abc1234_17000000000" + (10 + i) + "__cubrid_abc1234.tar.gz" : "cubrid_abc12" + (10 + i) + ".tar.gz";
            for (String name : new String[] {names[i], names[i] + ".meta.json"}) {
                java.nio.file.Files.write(dir.resolve(name), new byte[] {1});
                java.nio.file.Files.setLastModifiedTime(dir.resolve(name), java.nio.file.attribute.FileTime.fromMillis(now - (i + 1) * hour));
            }
        }
        for (String other : new String[] {"CUBRID-notes.tar.gz", "tester.conf", "results.tar.gz"}) {
            java.nio.file.Files.write(dir.resolve(other), new byte[] {1});
            java.nio.file.Files.setLastModifiedTime(dir.resolve(other), java.nio.file.attribute.FileTime.fromMillis(now - 900 * hour));
        }
        // delete_daily_packages=false: the eight daily ones stay and do not count; of the twelve others the two used longest ago go
        java.nio.file.Path[] older = new java.nio.file.Path[4];
        for (int i = 0; i < older.length; i++) {
            older[i] = java.nio.file.Files.write(dir.resolve("cubrid_def12" + (10 + i) + ".tar.gz"), new byte[] {1});
            java.nio.file.Files.setLastModifiedTime(older[i], java.nio.file.attribute.FileTime.fromMillis(now - (17 + i) * hour));
        }
        BuildCache stay = new BuildCache(dir);
        stay.dailyStay(true);
        stay.cleanOld();
        for (String name : names) if (!java.nio.file.Files.exists(dir.resolve(name))) check(false, "the daily builds' packages stay: " + name + " is gone");
        for (int i = 0; i < older.length; i++) check(java.nio.file.Files.exists(older[i]) == i < 2, "the daily builds' packages stay, of the others ten: the one used " + (17 + i) + " hours ago");
        new BuildCache(dir).cleanOld();
        for (int i = 0; i < names.length; i++) {
            boolean kept = java.nio.file.Files.exists(dir.resolve(names[i])), meta = java.nio.file.Files.exists(dir.resolve(names[i] + ".meta.json"));
            if (kept != i < 10 || meta != kept) check(false, names[i] + ", used " + (i + 1) + " hours ago: " + kept + " " + meta);
        }
        for (String other : new String[] {"CUBRID-notes.tar.gz", "tester.conf", "results.tar.gz"}) check(java.nio.file.Files.exists(dir.resolve(other)), other + " is no package and stays");
        for (int i = 0; i < names.length; i++) java.nio.file.Files.setLastModifiedTime(java.nio.file.Files.write(dir.resolve(names[i]), new byte[] {1}), java.nio.file.attribute.FileTime.fromMillis(now - i * 60_000L));
        new BuildCache(dir).cleanOld();
        for (String name : names) if (!java.nio.file.Files.exists(dir.resolve(name))) check(false, name + " was used less than two hours ago");
        check(true, "the ten packages used last stay, and all of the last two hours");
        try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.list(dir)) {
            for (java.nio.file.Path f : (Iterable<java.nio.file.Path>) all::iterator) java.nio.file.Files.delete(f);
        }
        java.nio.file.Files.delete(dir);
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        System.out.println("  ok  " + label);
    }
}
