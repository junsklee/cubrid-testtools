package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.exec.EnvScriptFactory;
import com.navercorp.cubridqa.builder.git.TcRepoSync;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * The shared read-only testcase checkout (docs/perf/PLAN.md, causes 3 and 4): one checkout per
 * (commit, branch) for all requests, leased per request and removed when unused; and the run
 * script that goes with it, which overlays the whole tree and no longer chowns through it.
 */
public class SharedCheckoutTest {
    private static final Logger LOG = Logger.getLogger(SharedCheckoutTest.class.getName());

    public static void main(String[] args) throws Exception {
        System.out.println("=== SharedCheckoutTest Suite ===\n");
        Path root = Files.createTempDirectory("shared_checkout_test");
        try {
            sharedCheckoutIsOnePerCommitAndBranch(root);
            leasesAndEviction(root);
            scriptForSharedCheckout();
            scriptForPerRequestCheckoutIsUnchanged();
            volumes(root);
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        System.out.println("\n=== All SharedCheckoutTest tests passed! ===");
    }

    private static TcRepoSync syncFor(Path base, Path requests) {
        return new TcRepoSync(new TcRepoSync.RepoSpec("shell testcases", base.toString(), "develop",
            "origin", TcRepoSync.SyncMode.PER_REQUEST, 0, requests.toString(), false, base.toString()));
    }

    /** origin.git with develop (commits c1..cN) cloned to base; returns the commits, oldest first. */
    private static List<String> seed(Path dir, int commits) throws Exception {
        Path origin = dir.resolve("origin.git");
        Files.createDirectories(dir);
        git(dir, "init", "-q", "--bare", origin.toString());
        Path seed = dir.resolve("seed");
        git(dir, "clone", "-q", origin.toString(), seed.toString());
        git(seed, "checkout", "-q", "-b", "develop");
        List<String> shas = new ArrayList<>();
        for (int i = 1; i <= commits; i++) {
            Path file = seed.resolve("shell/_01/case" + i + "/cases/case" + i + ".sh");
            Files.createDirectories(file.getParent());
            Files.write(file, ("echo " + i + "\n").getBytes(StandardCharsets.UTF_8));
            git(seed, "add", "-A");
            git(seed, "commit", "-q", "-m", "c" + i);
            shas.add(git(seed, "rev-parse", "HEAD"));
        }
        git(seed, "push", "-q", "origin", "develop");
        git(dir, "clone", "-q", "-b", "develop", origin.toString(), dir.resolve("base").toString());
        return shas;
    }

    static void sharedCheckoutIsOnePerCommitAndBranch(Path root) throws Exception {
        Path dir = root.resolve("one");
        List<String> shas = seed(dir, 2);
        TcRepoSync sync = syncFor(dir.resolve("base"), dir.resolve("requests"));
        String head = shas.get(1);
        String older = shas.get(0);

        Path a = sync.prepareSharedCheckout(LOG, "req_a", "develop", head);
        Path b = sync.prepareSharedCheckout(LOG, "req_b", "develop", head);
        check(a.equals(b), "two requests at the same commit and branch get the same checkout");
        check(Files.isRegularFile(a.resolve("shell/_01/case2/cases/case2.sh")), "the checkout holds the commit's tree");
        check(head.equals(git(a, "rev-parse", "HEAD")), "HEAD is the requested commit");
        check("develop".equals(git(a, "rev-parse", "--abbrev-ref", "HEAD")), "HEAD is a named branch, as cases expect");
        check(Files.isRegularFile(a.getParent().resolve(".ready")), "a finished checkout is marked ready");

        Path c = sync.prepareSharedCheckout(LOG, "req_c", "develop", older);
        check(!c.equals(a), "another commit gets another checkout");
        check(!Files.exists(c.resolve("shell/_01/case2")), "which holds that commit's tree");
        Path d = sync.prepareSharedCheckout(LOG, "req_d", "release/x", head);
        check(!d.equals(a), "the same commit on another branch gets another checkout");
        check("release_x".equals(git(d, "rev-parse", "--abbrev-ref", "HEAD")), "named CTP style (release/x -> release_x)");

        Path other = sync.prepareSharedCheckout(LOG, "req_d2", "release_x", head);
        check(!d.equals(other), "different source branches with identical local names stay separate");
        sync.cleanupRequestWorkspace(LOG, d.getParent().getFileName().toString());
        check(Files.isDirectory(d), "request IDs cannot remove shared workspaces");
        // a checkout whose creation did not finish is rebuilt, not reused
        Files.delete(a.getParent().resolve(".ready"));
        try {
            sync.prepareSharedCheckout(LOG, "req_e", "develop", head);
            throw new AssertionError("must never replace an active checkout");
        } catch (java.io.IOException expected) {
            check(expected.getMessage().contains("leased"), "held checkout protected");
        }
        sync.cleanupRequestWorkspace(LOG, "req_a");
        sync.cleanupRequestWorkspace(LOG, "req_b");
        Files.delete(a.resolve("shell/_01/case2/cases/case2.sh"));
        Path again = sync.prepareSharedCheckout(LOG, "req_e", "develop", head);
        check(again.equals(a) && Files.isRegularFile(a.resolve("shell/_01/case2/cases/case2.sh")),
            "an unfinished checkout is rebuilt");

        // per-request checkouts still exist beside it, for runners that write in place
        Path own = sync.prepareRequestWorkspace(LOG, "req_a", "develop", head);
        check(!own.equals(a) && own.toString().contains("req_a"), "prepareRequestWorkspace is still per request");
    }

    static void leasesAndEviction(Path root) throws Exception {
        Path dir = root.resolve("evict");
        int keep = Integer.getInteger("bt.tc.shared.keep", 3);
        int n = keep + 2;
        List<String> shas = seed(dir, n);
        TcRepoSync sync = syncFor(dir.resolve("base"), dir.resolve("requests"));
        List<Path> checkouts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Path p = sync.prepareSharedCheckout(LOG, "req_" + i, "develop", shas.get(i));
            checkouts.add(p);
            // oldest first by last use, whatever the clock's resolution
            p.getParent().toFile().setLastModified(System.currentTimeMillis() - (n - i) * 60_000L);
        }
        // a second request on the oldest checkout
        File oldest = checkouts.get(0).getParent().toFile();
        long before = oldest.lastModified();
        sync.prepareSharedCheckout(LOG, "req_0", "develop", shas.get(0));
        check(oldest.lastModified() == before, "a request's further cases write nothing to the disk");
        sync.prepareSharedCheckout(LOG, "req_other", "develop", shas.get(0));
        check(oldest.lastModified() > before, "another request's first case makes the checkout the last used");
        oldest.setLastModified(System.currentTimeMillis() - (n + 1) * 60_000L);

        sync.cleanupRequestWorkspace(LOG, "req_0");
        check(Files.isDirectory(checkouts.get(0)), "a checkout another request still holds is kept");
        for (Path p : checkouts) {
            check(Files.isDirectory(p), "nothing is removed while every checkout is held: " + p.getParent().getFileName());
        }

        for (int i = 1; i < n; i++) {
            File dirOfIt = checkouts.get(i).getParent().toFile();
            long last = dirOfIt.lastModified();
            sync.cleanupRequestWorkspace(LOG, "req_" + i);
            check(dirOfIt.lastModified() > last, "its age counts from the end of the last request that used it");
            dirOfIt.setLastModified(System.currentTimeMillis() - (n - i) * 60_000L);
        }
        check(Files.isDirectory(checkouts.get(0)), "the held checkout survives the others' release");
        int left = 0;
        for (int i = 1; i < n; i++) {
            if (Files.isDirectory(checkouts.get(i))) {
                left++;
            }
        }
        check(left == keep, "unheld checkouts beyond the newest " + keep + " are removed (left " + left + ")");
        check(!Files.exists(checkouts.get(1).getParent()), "the least recently used goes first");
        check(Files.isDirectory(checkouts.get(n - 1)), "the most recently used stays");

        sync.cleanupRequestWorkspace(LOG, "req_other");
        check(Files.isDirectory(checkouts.get(0)) && !Files.exists(checkouts.get(2).getParent()), "once released it is the last used, and the oldest of the others goes");

        // an evicted checkout comes back on demand
        Path back = sync.prepareSharedCheckout(LOG, "req_back", "develop", shas.get(1));
        check(Files.isRegularFile(back.resolve("shell/_01/case1/cases/case1.sh")), "an evicted checkout is created again");
    }

    static void scriptForSharedCheckout() {
        String script = EnvScriptFactory.createDockerOptimizedScript("case1.sh", "case1", null, "shell/_01/case1/cases",
            "/workspace/CTP", EnvScriptFactory.TESTCASE_MOUNT, null, null, false, "req_x", true);
        check(script.contains("WRITABLE_DIR=\"$TESTCASE_ROOT\""), "the overlay covers the whole testcase tree");
        check(script.contains("lowerdir=\"$WRITABLE_DIR\""), "with the shared tree as its lower layer");
        check(script.contains("mount --bind \"$TEST_RUNTIME_DIR/merged\" \"$WRITABLE_DIR\""), "mounted over the tree itself");
        check(script.contains("CHOWN_AFTER_CLEANUP=1"), "the workspace is chowned after cleanup");
        check(script.contains("find /workspace -path /workspace/testcases -prune"), "without entering the testcase mount");
        int chownAll = script.indexOf("chown -R \"$HOST_UID:$HOST_GID\" /workspace");
        check(chownAll < 0 || script.lastIndexOf("CHOWN_AFTER_CLEANUP\" != \"1\"", chownAll) > 0,
            "the whole-workspace chown is guarded off");
        check(script.contains("export TESTCASE_DIR=\"$TESTCASE_ROOT/shell/_01/case1/cases\""), "the case directory is where it was");
        check(script.contains("sh case1.sh"), "and the case is run as before");
        check(shSyntaxOk(script), "the script is valid shell");
    }

    static void scriptForPerRequestCheckoutIsUnchanged() {
        String before = EnvScriptFactory.createDockerOptimizedScript("case1.sh", "case1", null, "shell/_01/case1/cases",
            "/workspace/CTP", EnvScriptFactory.TESTCASE_MOUNT, null, null, false, "req_x");
        String same = EnvScriptFactory.createDockerOptimizedScript("case1.sh", "case1", null, "shell/_01/case1/cases",
            "/workspace/CTP", EnvScriptFactory.TESTCASE_MOUNT, null, null, false, "req_x", false);
        check(before.equals(same), "the old signature is the per-request script");
        check(before.contains("WRITABLE_DIR=\"$TESTCASE_DIR\""), "a per-request checkout overlays the case directory only");
        check(before.contains("CHOWN_AFTER_CLEANUP=0"), "and keeps the whole-workspace chown");
        check(shSyntaxOk(before), "the script is valid shell");
        String custom = EnvScriptFactory.createDockerOptimizedScript("custom_script_test", "custom_script_test", null, "",
            "/workspace/CTP", EnvScriptFactory.TESTCASE_MOUNT, "echo hi", null, true, "req_x", true);
        check(custom.contains("WRITABLE_DIR=\"$TESTCASE_DIR\""), "a custom-only run has no testcase tree to overlay");
    }

    static void volumes(Path root) throws Exception {
        Path repo = Files.createDirectories(root.resolve("vol/repo"));
        List<String> rw = new ArrayList<>();
        EnvScriptFactory.addTestcaseVolumes(rw, repo);
        check(rw.contains(repo + ":/workspace/testcases:rw"), "a per-request checkout is mounted read-write");
        List<String> ro = new ArrayList<>();
        EnvScriptFactory.addTestcaseVolumes(ro, repo, true);
        check(ro.contains(repo + ":/workspace/testcases:ro"), "a shared checkout is mounted read-only");
    }

    private static boolean shSyntaxOk(String script) {
        try {
            Path f = Files.createTempFile("script", ".sh");
            try {
                Files.write(f, script.getBytes(StandardCharsets.UTF_8));
                Process p = new ProcessBuilder("bash", "-n", f.toString()).redirectErrorStream(true).start();
                String out = read(p.getInputStream());
                int rc = p.waitFor();
                if (rc != 0) {
                    System.out.println(out);
                }
                return rc == 0;
            } finally {
                Files.deleteIfExists(f);
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static String git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().put("GIT_AUTHOR_NAME", "t");
        pb.environment().put("GIT_AUTHOR_EMAIL", "t@example.com");
        pb.environment().put("GIT_COMMITTER_NAME", "t");
        pb.environment().put("GIT_COMMITTER_EMAIL", "t@example.com");
        Process p = pb.start();
        String out = read(p.getInputStream()).trim();
        if (p.waitFor() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + out);
        }
        return out;
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError("FAILED: " + what);
        }
        System.out.println("  ok: " + what);
    }
}
