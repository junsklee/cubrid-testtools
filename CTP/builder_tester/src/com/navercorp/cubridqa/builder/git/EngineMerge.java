package com.navercorp.cubridqa.builder.git;

import java.io.*;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;

/** Resolve a first-parent TC branch snapshot at the engine's committer time, inclusive. */
public final class EngineMerge {
    public final String engine;
    public final long epoch;

    public EngineMerge(File source, String revision) throws IOException, InterruptedException {
        if (!revision.matches("[0-9a-fA-F]{7,40}")) {
            throw new IOException("Engine merge checkout needs an unambiguous engine commit");
        }
        String[] row = git(source, "show", "-s", "--format=%H %ct", revision + "^{commit}").split(" ");
        if (row.length != 2 || !row[0].matches("[0-9a-f]{40}") || !row[1].matches("[0-9]+")) {
            throw new IOException("Invalid engine commit metadata");
        }
        engine = row[0];
        epoch = Long.parseLong(row[1]);
    }

    public String at(File repo, String tip) throws IOException, InterruptedException {
        if (!tip.matches("[0-9a-f]{40}") || !"false".equals(git(repo, "rev-parse", "--is-shallow-repository"))) {
            throw new IOException("Engine merge checkout requires a full testcase history and a resolved branch");
        }
        String sha = git(repo, "rev-list", "--first-parent", "-1", "--before=@" + epoch, tip);
        if (!sha.matches("[0-9a-f]{40}")) {
            throw new IOException("No testcase revision at engine merge " + engine);
        }
        return sha;
    }

    private static String git(File repo, String... args) throws IOException, InterruptedException {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.addAll(Arrays.asList(args));
        Process p = new ProcessBuilder(command).directory(repo).redirectErrorStream(true).start();
        StringBuilder output = new StringBuilder();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) output.append(line).append('\n');
            if (p.waitFor() != 0) throw new IOException("Unable to resolve merge-time history in " + repo);
            return output.toString().trim();
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }
}
