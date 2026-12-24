package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.concurrency.RepoLocks;
import com.navercorp.cubridqa.builder.regression.CaseFiles;
import com.navercorp.cubridqa.builder.regression.ShellPlan;
import org.json.JSONArray;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The cases of a testcase commit as CTP's Dispatch selects them (ShellPlan). With a clone of
 * cubrid-testcases-private-ex as argument, also its HEAD against find and grep, which CTP uses.
 */
public class ShellPlanTest {

    private static int passed;

    public static void main(String[] args) throws Exception {
        System.out.println("=== ShellPlanTest ===\n");
        Path repo = Files.createTempDirectory("shell-plan");
        try {
            selection(repo);
        } finally {
            new ProcessBuilder("rm", "-rf", repo.toString()).start().waitFor();
        }
        if (args.length > 0) {
            likeFindAndGrep(new File(args[0]));
        }
        System.out.println("\n=== ShellPlanTest: " + passed + " checks passed ===");
    }

    private static void selection(Path repo) throws Exception {
        run(repo, "git", "init", "-q", ".");
        run(repo, "git", "config", "user.email", "test@localhost");
        run(repo, "git", "config", "user.name", "test");
        write(repo, "shell/_01/a/cases/a.sh", "#!/bin/bash\necho ok\n");
        write(repo, "shell/_01/a/cases/helper.sh", "echo no case\n");
        write(repo, "shell/_01/b/other/b.sh", "#!/bin/bash\n# CTP does not ask for 'cases'\n");
        write(repo, "shell/_01/c/c.sh", "not two levels down\n");
        write(repo, "shell/_01/macro/cases/macro.sh", "#!/bin/bash\n \tLINUX_NOT_SUPPORTED\necho\n");
        write(repo, "shell/_01/crlf/cases/crlf.sh", "#!/bin/bash\r\nLINUX_NOT_SUPPORTED\r\n");
        write(repo, "shell/_01/colon/cases/colon.sh", "#!/bin/bash\nLINUX_NOT_SUPPORTED: see CBRD-1\n");
        write(repo, "shell/_01/comment/cases/comment.sh", "#!/bin/bash\n# LINUX_NOT_SUPPORTED\n");
        write(repo, "shell/_01/return/cases/return.sh", "#!/bin/bash\necho\rLINUX_NOT_SUPPORTED\n");
        write(repo, "shell/_01/listed/cases/listed.sh", "#!/bin/bash\n");
        write(repo, "shell/_01/listed2/cases/listed2.sh", "#!/bin/bash\n");
        write(repo, "shell/_25_unstable/u/cases/u.sh", "#!/bin/bash\n");
        write(repo, "shell_ext/x/cases/x.sh", "#!/bin/bash\n");
        write(repo, "shell/config/list.conf", "# comment\n-- shell/_01/a\n\n  shell/_01/listed \r\n");
        Files.createDirectories(repo.resolve("shell/_01/link/cases"));
        Files.createSymbolicLink(repo.resolve("shell/_01/link/cases/link.sh"), repo.resolve("shell/_01/a/cases/a.sh"));
        run(repo, "git", "add", "-A");
        run(repo, "git", "commit", "-q", "-m", "first");
        String first = run(repo, "git", "rev-parse", "HEAD").trim();
        run(repo, "git", "rm", "-q", "-r", "shell/_01/a");
        run(repo, "git", "commit", "-q", "-m", "second");

        ShellPlan plan = ShellPlan.of(repo.toFile(), first, "shell", "LINUX_NOT_SUPPORTED", "shell/config/list.conf",
            Collections.singletonList("shell/_25_unstable/"));
        check(plan.run.equals(Arrays.asList("shell/_01/a/cases/a.sh", "shell/_01/b/other/b.sh",
            "shell/_01/colon/cases/colon.sh", "shell/_01/comment/cases/comment.sh", "shell/_01/listed2/cases/listed2.sh", "shell/_01/return/cases/return.sh")),
            "cases to run, at the commit asked for: " + plan.run);
        check(sorted(plan.skippedByMacro).equals(Arrays.asList("shell/_01/crlf/cases/crlf.sh", "shell/_01/macro/cases/macro.sh")),
            "skipped by macro: " + plan.skippedByMacro);
        check(plan.skippedByList.equals(Arrays.asList("shell/_01/listed/cases/listed.sh", "shell/_25_unstable/u/cases/u.sh")),
            "skipped by list: " + plan.skippedByList);
        ShellPlan all = ShellPlan.of(repo.toFile(), first, "shell", "", "", Collections.<String>emptyList());
        check(all.run.size() == 10 && all.skippedByMacro.isEmpty() && all.skippedByList.isEmpty(), "without rules every case");
        ShellPlan none = ShellPlan.of(repo.toFile(), first, "shell", "NO_SUCH_KEY", "", Collections.<String>emptyList());
        check(none.run.size() == 10, "a key no case has is no error");

        check(refused(() -> ShellPlan.of(repo.toFile(), first, "shell", "", "shell/config/missing.conf", Collections.<String>emptyList())),
            "a missing exclusion list stops the run");
        check(refused(() -> ShellPlan.of(repo.toFile(), first, "nothing", "", "", Collections.<String>emptyList())),
            "so does a directory without cases");
        withFix(repo, first);
        fetched(repo, first);
    }

    /** A commit that is not in the clone is fetched. "It is not there" is an answer of a remote, not a fetch that failed. */
    private static void fetched(Path repo, String first) throws Exception {
        String none = "0123456789012345678901234567890123456789";
        Path clone = repo.resolve("clone");
        run(repo, "git", "clone", "-q", "--depth", "1", "file://" + repo, clone.toString());
        for (String version : new String[] {"0", "2"}) {
            run(clone, "git", "config", "protocol.version", version);
            check(ensure(clone, none) instanceof IllegalArgumentException, "no remote has it, git protocol " + version + ": " + ensure(clone, none));
        }
        run(repo, "git", "config", "uploadpack.allowAnySHA1InWant", "true");
        run(clone, "git", "remote", "add", "upstream", "file://" + repo.resolve("away"));
        check(ensure(clone, none) instanceof ShellPlan.Unavailable, "one remote does not have it, the other cannot be asked: " + ensure(clone, none));
        check(ensure(clone, first) == null && ShellPlan.of(clone.toFile(), first, "shell", "", "", Collections.<String>emptyList()).run.size() == 10,
            "a commit the clone lacks is fetched, from the remote that has it");
        Exception[] busy = new Exception[2];
        Thread asks = new Thread(() -> {
            busy[0] = ensure(clone, first);
            busy[1] = ensure(clone, none);
        });
        RepoLocks.with(clone.toFile(), () -> {
            asks.start();
            asks.join(20_000);
            check(!asks.isAlive() && busy[0] == null && busy[1] instanceof ShellPlan.Unavailable, "while another fetch goes on: " + busy[1]);
            return null;
        });
        run(clone, "git", "remote", "remove", "origin");
        check(ensure(clone, none) instanceof ShellPlan.Unavailable && ensure(clone, first) == null, "no remote can be asked: " + ensure(clone, none));
        run(clone, "git", "remote", "remove", "upstream");
        check(ensure(clone, none) instanceof ShellPlan.Unavailable, "there is no remote: " + ensure(clone, none));
    }

    /** What ensureCommit throws, or null. */
    private static Exception ensure(Path clone, String commit) {
        try {
            ShellPlan.ensureCommit(clone.toFile(), Arrays.asList("upstream", "origin"), commit, 200);
            return null;
        } catch (Exception e) {
            return e;
        }
    }

    /** The files of a fix over the commit: they add cases and change what is skipped, and they must change something. */
    private static void withFix(Path repo, String first) throws Exception {
        String linux = "LINUX_NOT_SUPPORTED";
        ShellPlan p = fixed(repo, first, linux, "shell/_01/new/cases/new.sh", "echo new\n", "shell/_01/macro/cases/macro.sh", "#!/bin/bash\necho runs now\n",
            "shell/_01/b/other/b.sh", "#!/bin/bash\n " + linux + "\n");
        check(p.run.contains("shell/_01/new/cases/new.sh") && p.run.contains("shell/_01/macro/cases/macro.sh")
            && p.skippedByMacro.contains("shell/_01/b/other/b.sh") && p.skippedByMacro.contains("shell/_01/crlf/cases/crlf.sh")
            && !p.run.contains("shell/_01/b/other/b.sh"), "a fix's own lines decide for its files: " + p.toJSON());
        check(p.run.size() == 9 && p.skippedByMacro.size() == 2, "and nothing else changes: " + p.toJSON());
        String[][] bad = {
            {"other/x.sh", "x", "is not under shell/"},
            {"shell/_01/link/cases/link.sh", "x", "goes through the symlink shell/_01/link/cases/link.sh"},
            {"shell/_01/link/cases/link.sh/x", "x", "goes through the symlink shell/_01/link/cases/link.sh"},
            {"shell/_01/a/cases/a.sh", "#!/bin/bash\necho ok\n", "the fix changes nothing"}};
        for (String[] b : bad) {
            try {
                fixed(repo, first, linux, b[0], b[1]);
                check(false, "accepted " + b[0]);
            } catch (IllegalArgumentException e) {
                check(e.getMessage().contains(b[2]), b[0] + ": " + e.getMessage());
            }
        }
        check(fixed(repo, first, linux, "shell/_01/a/cases/a.sh", "#!/bin/bash\necho ok\n", "shell/_01/a/cases/helper.sh", "echo changed\n").run.size() == 8,
            "one changed file is enough");
    }

    private static ShellPlan fixed(Path repo, String commit, String macro, String... files) throws Exception {
        JSONArray list = new JSONArray();
        for (int i = 0; i < files.length; i += 2) list.put(RerunCaseTest.file(files[i], files[i + 1]));
        return ShellPlan.of(repo.toFile(), commit, "shell", macro, "", Collections.<String>emptyList(), CaseFiles.of(list));
    }

    /** The real repository: the same sets as CTP's own commands print in a checkout. */
    private static void likeFindAndGrep(File repo) throws Exception {
        Path checkout = Files.createTempDirectory("shell-plan-checkout");
        try {
            run(repo.toPath(), "bash", "-c", "set -o pipefail; git archive HEAD ':(glob)shell/**/*.sh' | tar -x -C " + checkout);
            likeFindAndGrep(repo, checkout);
        } finally {
            new ProcessBuilder("rm", "-rf", checkout.toString()).start().waitFor();
        }
    }

    private static void likeFindAndGrep(File repo, Path checkout) throws Exception {
        String head = run(repo.toPath(), "git", "rev-parse", "HEAD").trim();
        String list = "shell/config/daily_regression_test_excluded_list_linux.conf";
        ShellPlan plan = ShellPlan.of(repo, head, "shell", "LINUX_NOT_SUPPORTED", list, Collections.<String>emptyList());
        String find = "find shell -name \"*.sh\" -type f -print | xargs -i echo {} | awk -F \"/\" '{ if( $(NF-2)\".sh\"== $NF) print }'";
        List<String> cases = lines(run(checkout, "bash", "-c", find));
        List<String> all = new ArrayList<>(plan.run);
        all.addAll(plan.skippedByMacro);
        all.addAll(plan.skippedByList);
        check(sorted(all).equals(sorted(cases)), "the cases find lists: " + cases.size());
        List<String> macro = lines(run(checkout, "bash", "-c",
            "LC_ALL=C grep -a 'LINUX_NOT_SUPPORTED' $(" + find + ") | tr -d ' \\t\\r' | awk -F: 'NF==2 && $2 ~ /^LINUX_NOT_SUPPORTED/ {print $1}' | sort -u"));
        check(sorted(plan.skippedByMacro).equals(macro), "the cases grep finds: " + macro.size());
        System.out.println("  " + head.substring(0, 10) + ": run " + plan.run.size() + ", macro " + plan.skippedByMacro.size()
            + ", list " + plan.skippedByList.size());
    }

    private interface Body {
        void run() throws Exception;
    }

    /** The Builder answers HTTP 400: the runner does not ask again. */
    private static boolean refused(Body body) throws Exception {
        try {
            body.run();
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    private static List<String> sorted(List<String> l) {
        List<String> s = new ArrayList<>(l);
        Collections.sort(s);
        return s;
    }

    private static List<String> lines(String text) {
        return text.trim().isEmpty() ? new ArrayList<String>() : Arrays.asList(text.trim().split("\n"));
    }

    private static void write(Path repo, String path, String text) throws Exception {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String run(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = p.getInputStream().read(buffer)) > 0) {
            out.write(buffer, 0, n);
        }
        if (p.waitFor() != 0) {
            throw new IllegalStateException(String.join(" ", cmd) + ": " + out.toString("UTF-8"));
        }
        return out.toString("UTF-8");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        passed++;
        System.out.println("  ok: " + what);
    }
}
