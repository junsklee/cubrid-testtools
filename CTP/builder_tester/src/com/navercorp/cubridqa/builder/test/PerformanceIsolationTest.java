package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.SqlFullSuite;
import com.navercorp.cubridqa.builder.exec.SqlSeedCache;
import com.navercorp.cubridqa.builder.git.EngineMerge;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.ShellStorage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

public class PerformanceIsolationTest {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("bt-isolation-");
        try {
            storage();
            history(dir);
            cutoff(dir);
            seeds(dir);
            System.out.println("PerformanceIsolationTest passed");
        } finally {
            SafeIo.deleteDirectory(dir.toFile());
        }
    }

    private static void storage() {
        assert !new ShellStorage(0).acquire();
        assert ShellStorage.confirm("auto", "fail");
        assert ShellStorage.confirm("auto", "execution_error");
        assert ShellStorage.confirm("auto", "environment_error");
        assert !ShellStorage.confirm("auto", "pass");
        assert !ShellStorage.confirm("auto", "cancelled");
        assert !ShellStorage.confirm("disk", "fail");
        assert !ShellStorage.confirm("ramdisk", "fail");
        for (String mode : Arrays.asList("invalid", "auto", "ramdisk")) {
            try {
                ShellStorage.validate(mode, false);
                throw new AssertionError("unexpected storage mode " + mode);
            } catch (IllegalArgumentException expected) { /* incompatible request */ }
        }
    }

    private static void history(Path dir) throws Exception {
        String a = "sql/_a/cases/a.sql", b = "sql/_b/cases/b.sql", c = "sql/_a/cases/c.sql";
        List<SqlFullSuite.Shard> plan = SqlFullSuite.planShards(Arrays.asList(b,c,a), 2);
        SqlFullSuite.Shard original = plan.get(0);
        assert SqlFullSuite.orderByHistory(plan, dir) == 0;
        assert original.cases.equals(Arrays.asList(a,c));
        Files.write(dir.resolve("first.cases.tsv"), Arrays.asList(a+"\tok\t2", c+"\tok\t3", b+"\tnok\t100"));
        assert SqlFullSuite.orderByHistory(plan, dir) == 3;
        assert plan.get(1) == original && original.index == 1 && original.cases.equals(Arrays.asList(a,c));
        Files.write(dir.resolve("second.cases.tsv"), Collections.singletonList(a+"\tok\t2"));
        try {
            SqlFullSuite.orderByHistory(plan, dir);
            throw new AssertionError("ambiguous timings");
        } catch (IllegalArgumentException expected) { assert plan.get(1) == original; }
    }

    private static String git(Path repo, int time, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(Arrays.asList("git", "-c", "user.name=Tester",
            "-c", "user.email=tester@example.invalid"));
        Collections.addAll(cmd, args);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repo.toFile());
        pb.environment().put("GIT_AUTHOR_DATE", "@1000000000 +0000");
        pb.environment().put("GIT_COMMITTER_DATE", "@" + time + " +0000");
        Process p = pb.start();
        String result = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream())).readLine();
        if (p.waitFor() != 0) throw new AssertionError(cmd);
        return result;
    }

    private static void cutoff(Path dir) throws Exception {
        int t = 1700000000;
        git(dir, t, "init", "-q");
        git(dir, t, "commit", "-qm", "merge", "--allow-empty");
        String merge = git(dir, t, "rev-parse", "HEAD");
        EngineMerge m = new EngineMerge(dir.toFile(), merge.substring(0, 8));
        git(dir, t + 1, "commit", "-qm", "later", "--allow-empty");
        String tip = git(dir, t, "rev-parse", "HEAD");
        assert m.engine.equals(merge) && m.epoch == t && m.at(dir.toFile(), tip).equals(merge);
        Files.write(dir.resolve(".git/shallow"), Collections.singletonList(tip));
        try {
            m.at(dir.toFile(), tip);
            throw new AssertionError("shallow history");
        } catch (IOException expected) { assert expected.getMessage().contains("full testcase history"); }
    }

    private static void seeds(Path dir) throws Exception {
        Path root = dir.resolve("seeds");
        Logger log = Logger.getAnonymousLogger();
        SqlSeedCache cache = new SqlSeedCache();
        String image = "sha256:" + String.join("", Collections.nCopies(64, "a"));
        String ctp = image.substring(7,47);
        String key = SqlSeedCache.key(image, ctp, "prepare");
        assert !SqlSeedCache.key(image, ctp, "other").equals(key);
        assert !SqlSeedCache.key("sha256:" + image.substring(7).replace('a','b'), ctp, "prepare").equals(key);
        AtomicInteger built = new AtomicInteger();
        SqlSeedCache.Creator creator = stage -> {
            built.incrementAndGet();
            Path offline = Files.createDirectory(stage.resolve("offline"));
            for (String path : Arrays.asList("settings","databases/databases.txt","conf/cubrid.conf")) {
                Files.createDirectories(offline.resolve(path).getParent());
                Files.write(offline.resolve(path), Collections.singletonList("fresh"));
            }
        };
        Path w1 = Files.createDirectory(dir.resolve("w1"));
        Path w2 = Files.createDirectory(dir.resolve("w2"));
        if (cache.copy(root, key, w1, creator, log)) {
            Files.write(w1.resolve("offline/settings"), Collections.singletonList("changed"));
            assert cache.copy(root, key, w2, creator, log);
            assert Files.readAllLines(w2.resolve("offline/settings")).equals(Collections.singletonList("fresh"));
            assert built.get() == 1;
        } else {
            assert !Files.exists(w1.resolve("offline"));
            System.out.println("No reflink support, verified fallback");
        }
        String bad = SqlSeedCache.key(image, ctp, "bad");
        assert !new SqlSeedCache().copy(root, bad, w1, stage -> {}, log);
        assert !Files.exists(root.resolve(bad));
    }
}
