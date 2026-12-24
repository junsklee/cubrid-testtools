package com.navercorp.cubridqa.builder.regression;

import com.navercorp.cubridqa.builder.concurrency.RepoLocks;
import com.navercorp.cubridqa.builder.git.GitCredentials;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * The shell cases a regression run has at one testcase commit, chosen as CTP's Dispatch chooses
 * them, but read from git: no checkout, so the plan is that commit's whatever the tree holds.
 */
public final class ShellPlan {
    /** Path of the repository in CTP's case names, which exclusion lists may contain. */
    private static final String REPO = "cubrid-testcases-private-ex/";
    // Paths and scripts are bytes; Latin-1 keeps every one of them
    private static final Charset BYTES = StandardCharsets.ISO_8859_1;
    /** Git's words for a remote that answers and has no such commit (protocol 2, protocol 0, a remote without the object). */
    private static final Pattern NO_SUCH_COMMIT = Pattern.compile("not our ref|unadvertised object|couldn't find remote ref");
    /** For one git command. GitCredentials ends a stalled fetch after 5 minutes. */
    private static final int GIT_MINUTES = 10;

    /** Something that is needed cannot be had now, but later perhaps: the Builder answers HTTP 503. */
    public static final class Unavailable extends IOException {
        public Unavailable(String message) {
            super(message);
        }
    }

    public final List<String> run = new ArrayList<>();
    public final List<String> skippedByMacro = new ArrayList<>();
    public final List<String> skippedByList = new ArrayList<>();

    private ShellPlan() {
    }

    /**
     * @param root        the directory whose cases are planned ("shell")
     * @param macro       testcase_exclude_by_macro; empty: none
     * @param excludeFile testcase_exclude_from_file, relative to the repository; empty: none
     * @param extra       more entries, as lines of that file
     * @param files       files written over the commit's (a fix that is tried)
     */
    public static ShellPlan of(File repo, String commit, String root, String macro, String excludeFile,
                               Collection<String> extra, CaseFiles files) throws IOException, InterruptedException {
        if (!commit.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("Not a full commit hash: " + commit);
        }
        ShellPlan plan = new ShellPlan();
        Set<String> links = new HashSet<>();
        Set<String> there = new HashSet<>();
        for (String entry : git(repo, 0, "ls-tree", "-r", "-z", commit, "--", root + "/").split("\0")) {
            // <mode> <type> <hash>\t<path>; "find -type f" finds no symbolic links (120000)
            int tab = entry.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String path = entry.substring(tab + 1);
            if (entry.startsWith("120000")) {
                links.add(path);
            } else if (entry.startsWith("100")) {
                if (files.asMap().containsKey(path)) {
                    there.add(path);
                }
                if (isCase(path)) {
                    plan.run.add(path);
                }
            }
        }
        plan.with(files, repo, commit, root, links, there);
        if (plan.run.isEmpty()) {
            throw new IllegalArgumentException("No shell case under " + root + "/ at " + commit);
        }
        if (macro != null && !macro.trim().isEmpty()) {
            plan.skipByMacro(git(repo, 1, "grep", "-a", "-z", "-e", macro.trim(), commit, "--", root + "/"), commit, macro.trim(), files);
        }
        List<String> entries = new ArrayList<>();
        if (excludeFile != null && !excludeFile.trim().isEmpty()) {
            if (git(repo, 0, "ls-tree", commit, "--", excludeFile.trim()).isEmpty()) {
                throw new IllegalArgumentException("No exclusion list " + excludeFile.trim() + " at " + commit);
            }
            entries.addAll(Arrays.asList(git(repo, 0, "show", commit + ":" + excludeFile.trim()).split("\n")));
        }
        entries.addAll(extra);
        plan.skipByList(entries);
        return plan;
    }

    /** The commit's own cases. */
    public static ShellPlan of(File repo, String commit, String root, String macro, String excludeFile,
                               Collection<String> extra) throws IOException, InterruptedException {
        return of(repo, commit, root, macro, excludeFile, extra, CaseFiles.NONE);
    }

    /** CTP's checks of a fix (rerun_common.sh: rerun_tc_fix_script), and the cases it adds. */
    private void with(CaseFiles files, File repo, String commit, String root, Set<String> links, Set<String> there)
            throws IOException, InterruptedException {
        boolean changes = files.isEmpty();
        for (Map.Entry<String, byte[]> f : files.asMap().entrySet()) {
            String path = f.getKey();
            if (!path.startsWith(root + "/")) {
                throw new IllegalArgumentException("the fix file " + path + " is not under " + root + "/");
            }
            for (int end = path.indexOf('/'); end > 0; end = end == path.length() ? -1 : (path + "/").indexOf('/', end + 1)) {
                if (links.contains(path.substring(0, end))) {
                    throw new IllegalArgumentException("the fix file " + path + " goes through the symlink " + path.substring(0, end));
                }
            }
            changes |= !there.contains(path)
                || !git(repo, 0, "cat-file", "blob", commit + ":" + path).equals(new String(f.getValue(), BYTES));
            if (isCase(path) && !run.contains(path)) {
                run.add(path);
            }
        }
        if (!changes) {
            throw new IllegalArgumentException("the fix changes nothing on " + commit);
        }
    }

    /**
     * Fetches commit into repo when it is not there yet, from the first of the remotes that has it.
     *
     * @param waitMs how long to wait for another fetch in repo. The runner asks again when it got no answer in time;
     *               without a limit its calls would line up, and requests that need repo behind them
     * @throws IllegalArgumentException when the remotes say that they do not have it
     * @throws Unavailable              when one of them could not be asked, or the other fetch goes on
     */
    public static void ensureCommit(File repo, Collection<String> remotes, String commit, long waitMs) throws Exception {
        if (has(repo, commit)) {
            return;
        }
        ReentrantLock lock = RepoLocks.of(repo);
        if (!lock.tryLock(waitMs, TimeUnit.MILLISECONDS)) {
            throw new Unavailable("Testcase commit " + commit + " is not in " + repo.getName() + " yet, and another fetch there goes on");
        }
        try {
            if (has(repo, commit)) {
                return;
            }
            String no = null;
            String failed = null;
            List<String> known = Arrays.asList(git(repo, 0, "remote").split("\n"));
            for (String remote : remotes) {
                if (!known.contains(remote)) {
                    continue;
                }
                try {
                    git(repo, 0, "fetch", "--quiet", remote, commit);
                    if (has(repo, commit)) {
                        return;
                    }
                    no = "it is no commit";
                } catch (IOException e) {
                    if (NO_SUCH_COMMIT.matcher(e.getMessage()).find()) {
                        no = e.getMessage();
                    } else {
                        failed = e.getMessage();
                    }
                }
            }
            String what = "Testcase commit " + commit + " is not in " + repo.getName();
            if (no != null && failed == null) {
                throw new IllegalArgumentException(what + " and cannot be fetched: " + no);
            }
            throw new Unavailable(what + " and cannot be fetched now: " + (failed != null ? failed : "none of the remotes " + remotes + " is set up"));
        } finally {
            lock.unlock();
        }
    }

    private static boolean has(File repo, String commit) throws InterruptedException {
        try {
            git(repo, 0, "cat-file", "-e", commit + "^{commit}");
            return true;
        } catch (IOException missing) {
            return false;
        }
    }

    /** CTP: find "*.sh", then <name>/<anything>/<name>.sh. */
    static boolean isCase(String path) {
        String[] parts = path.split("/");
        int n = parts.length;
        return n >= 3 && path.endsWith(".sh") && parts[n - 1].equals(parts[n - 3] + ".sh");
    }

    /**
     * CTP greps the key and splits "file:line" at every colon: with exactly two parts, a line that
     * starts with the key (blanks do not count) skips the case. A line with a colon does not. A carriage
     * return ends a line too, and what follows it in the file's line has no file name in front.
     */
    private void skipByMacro(String found, String commit, String macro, CaseFiles files) {
        Set<String> skip = new LinkedHashSet<>();
        for (String line : found.split("\n")) {
            int nul = line.indexOf('\0');
            if (nul < 0 || !line.startsWith(commit + ":")) {
                continue;
            }
            String path = line.substring(commit.length() + 1, nul);
            if (!files.asMap().containsKey(path) && skips(path, line.substring(nul + 1), macro)) {
                skip.add(path);
            }
        }
        for (Map.Entry<String, byte[]> f : files.asMap().entrySet()) {
            for (String line : new String(f.getValue(), BYTES).split("\n")) {
                if (line.contains(macro) && skips(f.getKey(), line, macro)) {
                    skip.add(f.getKey());
                }
            }
        }
        for (String path : skip) {
            if (run.remove(path)) {
                skippedByMacro.add(path);
            }
        }
    }

    private static boolean skips(String path, String line, String macro) {
        int end = line.indexOf('\r');
        String[] items = (path + ":" + (end < 0 ? line : line.substring(0, end))).split(":");
        return items.length == 2 && items[1].replaceAll("[ \t]", "").startsWith(macro);
    }

    /** CTP looks for each entry, with a '/' at its end, anywhere in the case's path. */
    private void skipByList(List<String> entries) {
        for (String line : entries) {
            String entry = line.trim();
            if (entry.isEmpty() || entry.startsWith("#") || entry.startsWith("--")) {
                continue;
            }
            if (!entry.endsWith("/")) {
                entry += "/";
            }
            for (Iterator<String> it = run.iterator(); it.hasNext(); ) {
                String path = it.next();
                if ((REPO + path + "/").contains(entry)) {
                    skippedByList.add(path);
                    it.remove();
                }
            }
        }
    }

    public JSONObject toJSON() {
        return new JSONObject().put("run", new JSONArray(run))
            .put("skippedByMacro", new JSONArray(skippedByMacro)).put("skippedByList", new JSONArray(skippedByList));
    }

    /** Runs git in repo and returns what it prints; an exit code above maxExit is an error. */
    static String git(File repo, int maxExit, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(Arrays.asList("git", "-C", repo.getPath()));
        cmd.addAll(Arrays.asList(args));
        // Files, not pipes: reading a pipe to its end would wait for a git that hangs, without a limit
        File out = File.createTempFile("shell-plan", ".out");
        File errors = File.createTempFile("shell-plan", ".err");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectOutput(out).redirectError(errors);
            GitCredentials.apply(pb);
            pb.environment().put("LC_ALL", "C");
            Process p = pb.start();
            p.getOutputStream().close();
            if (!p.waitFor(GIT_MINUTES, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new IOException("git " + args[0] + " does not end");
            }
            if (p.exitValue() > maxExit) {
                throw new IOException("git " + String.join(" ", args) + " ended with " + p.exitValue() + ": "
                    + new String(Files.readAllBytes(errors.toPath()), StandardCharsets.UTF_8).trim());
            }
            return new String(Files.readAllBytes(out.toPath()), BYTES);
        } finally {
            out.delete();
            errors.delete();
        }
    }
}
