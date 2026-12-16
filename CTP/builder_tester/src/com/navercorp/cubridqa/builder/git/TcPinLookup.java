package com.navercorp.cubridqa.builder.git;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * What the dashboard shows before a request is sent (GET /tc-pins): the testcase branch head and
 * each listed engine commit's TC pin row, so a user sees which testcase commit each build would get
 * under head and under pin. Reads only; the request resolves everything again when it starts.
 */
public final class TcPinLookup {
    private static final long TABLE_MAX_AGE_MS = 60_000L;
    private static final long HEAD_MAX_AGE_MS = 30_000L;
    private static final int MAX_COMMITS = 200;

    private static final Map<String, Object[]> HEADS = new ConcurrentHashMap<>(); // key -> {sha, readAtMs}

    private TcPinLookup() {}

    /**
     * @param repoDir the Builder's clone of the testcase repository
     * @param repo its GitHub name (the table's column)
     * @param remotes the remotes to read the branch head from, in order
     */
    public static JSONObject lookup(File cacheRepo, String tableUrl, File repoDir, String repo, List<String> remotes,
                                    String branch, List<String> commits, Logger log) {
        JSONObject out = new JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("pinsApply", TcPinTable.pinsApplyTo(branch));
        try {
            out.put("head", head(repoDir, remotes, branch));
        } catch (Exception e) {
            out.put("headError", e.getMessage());
        }
        TcPinTable table;
        try {
            table = TcPinTable.load(cacheRepo, tableUrl, TABLE_MAX_AGE_MS, log);
        } catch (Exception e) {
            out.put("tableError", e.getMessage());
            return out;
        }
        JSONArray branches = new JSONArray();
        for (String b : table.branches()) {
            TcPinTable.Row oldest = table.oldest(b);
            TcPinTable.Row newest = table.newest(b);
            branches.put(new JSONObject()
                .put("branch", b)
                .put("oldestBuild", oldest.build()).put("oldestMerged", oldest.merged())
                .put("newestBuild", newest.build()).put("newestMerged", newest.merged()));
        }
        out.put("table", new JSONObject().put("commit", table.tableCommit()).put("branches", branches));

        JSONObject rows = new JSONObject();
        int n = 0;
        for (String c : commits) {
            if (++n > MAX_COMMITS) {
                break;
            }
            String key = c.trim().toLowerCase();
            if (!key.matches("[0-9a-f]{7,40}")) {
                continue;
            }
            try {
                TcPinTable.Row row = table.find(key);
                if (row == null) {
                    rows.put(key, JSONObject.NULL);
                } else {
                    rows.put(key, new JSONObject()
                        .put("engine", row.engine())
                        .put("build", row.build())
                        .put("merged", row.merged())
                        .put("state", row.state())
                        .put("pr", row.pr())
                        .put("branch", row.branch())
                        .put("tc", row.testcaseCommit(repo) == null ? JSONObject.NULL : row.testcaseCommit(repo)));
                }
            } catch (IllegalArgumentException ambiguous) {
                rows.put(key, new JSONObject().put("error", ambiguous.getMessage()));
            }
        }
        out.put("rows", rows);
        return out;
    }

    /** A testcase clone's repository name on GitHub (the table's column), from a remote's URL; fallback when unknown. */
    public static String repoName(File repoDir, List<String> remotes, String fallback) {
        for (String remote : remotes) {
            try {
                String[] out = new String[1];
                if (run(repoDir, out, "git", "remote", "get-url", remote) != 0) {
                    continue;
                }
                String name = out[0].trim().replaceAll("/+$", "").replaceAll("\\.git$", "");
                name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf(':')) + 1);
                if (name.startsWith("cubrid-testcases")) {
                    return name;
                }
            } catch (Exception ignore) {
            }
        }
        return fallback;
    }

    /** The branch head on the first remote that has the branch (git ls-remote; nothing fetched). */
    static String head(File repoDir, List<String> remotes, String branch) throws Exception {
        String key = repoDir.getAbsolutePath() + "\n" + branch;
        Object[] cachedHead = HEADS.get(key);
        if (cachedHead != null && System.currentTimeMillis() - (Long) cachedHead[1] <= HEAD_MAX_AGE_MS) {
            return (String) cachedHead[0];
        }
        String failure = "no remote";
        for (String remote : remotes) {
            String[] out = new String[1];
            int rc = run(repoDir, out, "git", "ls-remote", "--heads", remote, "refs/heads/" + branch);
            if (rc != 0) {
                failure = out[0].trim();
                continue;
            }
            for (String line : out[0].split("\n")) {
                String[] cells = line.trim().split("\\s+");
                if (cells.length == 2 && cells[1].equals("refs/heads/" + branch) && cells[0].matches("[0-9a-f]{40}")) {
                    HEADS.put(key, new Object[]{cells[0], System.currentTimeMillis()});
                    return cells[0];
                }
            }
            failure = "no branch " + branch + " on " + remote;
        }
        throw new IllegalStateException("Cannot read the head of " + branch + ": " + failure);
    }

    private static int run(File dir, String[] out, String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(new ArrayList<>(Arrays.asList(command))).directory(dir).redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        StringBuilder text = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    synchronized (text) {
                        text.append(line).append('\n');
                    }
                }
            } catch (Exception ignore) {
            }
        });
        reader.setDaemon(true);
        reader.start();
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            out[0] = command[1] + " took longer than 30s";
            return -1;
        }
        reader.join(2000);
        synchronized (text) {
            out[0] = text.toString();
        }
        return p.exitValue();
    }
}
