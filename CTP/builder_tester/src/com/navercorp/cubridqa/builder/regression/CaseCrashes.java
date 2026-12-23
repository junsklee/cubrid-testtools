package com.navercorp.cubridqa.builder.regression;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * The crashes of one case's container (docs/QAHOME_REGRESSION.md, section 8): the files its crash checks need
 * ({@link #install}), the answers to what they ask ({@link #poll}), and what became of the archives. A case can
 * crash more than once: CTP checks before every deletedb, and once more after the case.
 */
public final class CaseCrashes {
    /** A resource of this package; it runs CTP's crash functions. */
    static final String SCRIPT = "crash_check.sh";
    private static final int MAX_TEXT = 4 * 1024 * 1024;

    private static final class Crash {
        String file;
        CrashStore.Claim claim;
        JSONObject outcome;
    }

    private final CrashStore store;
    private final String run;
    private final int maxFull;
    private final String test;
    private final Path out;
    private final Logger log;
    private final List<Crash> crashes = new ArrayList<>();

    /** @param out the container's /workspace/regression, on the host */
    public CaseCrashes(CrashStore store, String run, int maxFull, String test, Path out, Logger log) {
        this.store = store;
        this.run = run;
        this.maxFull = maxFull;
        this.test = test;
        this.out = out;
        this.log = log;
    }

    /**
     * Puts the crash check beside the case's other files, and sends every call of CTP's crash functions in the
     * case to it.
     *
     * @param initPath      shell/init_path of the case's own copy of CTP
     * @param out           the container's {@code outInside}, on the host
     * @param outInside     RegressionScript.OUT
     * @param home          the home of the account QAHome logs in to: {@code ~} in CTP's text
     * @param coreExcludes  the text of CTP_CORE_EXCLUDE_FILE; empty: none
     */
    public static void install(Path initPath, Path out, String outInside, String sshHost, int sshPort, String sshUser,
                               String home, String coreExcludes) throws IOException {
        if (!home.matches("/[^\\s'\"\\\\$`]+")) {
            throw new IOException("not a usable home directory: " + home);
        }
        Files.createDirectories(out.resolve(CrashStore.DIR_NAME));
        try (InputStream in = CaseCrashes.class.getResourceAsStream(SCRIPT)) {
            if (in == null) {
                throw new IOException(SCRIPT + " is missing from this tester's classes");
            }
            Files.copy(in, out.resolve(SCRIPT), StandardCopyOption.REPLACE_EXISTING);
        }
        StringBuilder env = new StringBuilder();
        for (String[] v : new String[][] {{"HOME", home}, {"USER", sshUser}, {"TEST_SSH_HOST", sshHost},
                {"TEST_SSH_PORT", String.valueOf(sshPort)}, {"TEST_SSH_USER", sshUser}}) {
            env.append("export ").append(v[0]).append('=').append(RegressionScript.quote(v[1])).append('\n');
        }
        Files.write(out.resolve("crash.env"), env.toString().getBytes(StandardCharsets.UTF_8));
        Files.deleteIfExists(out.resolve("core_excludes"));
        if (coreExcludes != null && !coreExcludes.isEmpty()) {
            Files.write(out.resolve("core_excludes"), coreExcludes.getBytes(StandardCharsets.UTF_8));
        }
        Path utils = initPath.resolve("shell_utils.sh");
        Files.copy(utils, out.resolve("shell_utils.sh"), StandardCopyOption.REPLACE_EXISTING);
        String call = "bash " + outInside + "/" + SCRIPT;
        Files.write(utils, ("\n# Added by builder-tester: a crash found inside a case is archived on the tester's host, as one found after it\n"
            + "function do_check_more_errors {\n"
            + "    SKIP_CHECK_FATAL_ERROR=\"$SKIP_CHECK_FATAL_ERROR\" " + call + " do_check_more_errors \"$@\"\n"
            + "}\n"
            + "function do_save_snapshot_by_type {\n"
            + "    " + call + " do_save_snapshot_by_type \"$@\"\n"
            + "}\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
    }

    /** Answers new questions and takes finished archives over. Returns whether there was a new question. */
    public boolean poll() {
        boolean asked = false;
        while (true) {
            Crash c = new Crash();
            c.file = "crash." + (crashes.size() + 1);
            String ask = read(c.file + ".ask");
            if (ask == null) {
                break;
            }
            String[] w = ask.trim().split("\\s+");
            long needKb = 0;
            try {
                needKb = Long.parseLong(w[w.length - 1]);
            } catch (NumberFormatException e) {
                // the size is only for the disk's sake
            }
            c.claim = store.ask(run, maxFull, w[0], needKb, read(c.file + ".result"), out, test);
            try {
                Path tmp = out.resolve(c.file + ".answer.tmp");
                Files.write(tmp, store.answer(c.claim).getBytes(StandardCharsets.UTF_8));
                Files.move(tmp, out.resolve(c.file + ".answer"), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // the script waits a few minutes, then keeps the stacks under CTP's name
                log.warning("Crash of " + test + ": the answer could not be written: " + e);
            }
            crashes.add(c);
            asked = true;
        }
        for (Crash c : crashes) {
            if (c.outcome == null && Files.exists(out.resolve(c.file + ".archived"))) {
                finish(c);
            }
        }
        return asked;
    }

    /** Whether an archive is being written. */
    public boolean busy() {
        for (Crash c : crashes) {
            if (c.outcome == null) return true;
        }
        return false;
    }

    public boolean any() {
        return !crashes.isEmpty();
    }

    /** The container is gone: whatever is not archived by now will not be. */
    public void close() {
        poll();
        for (Crash c : crashes) {
            if (c.outcome == null) finish(c);
        }
    }

    private void finish(Crash c) {
        String how = read(c.file + ".archived");
        c.outcome = store.finish(c.claim, out.resolve(CrashStore.DIR_NAME), how == null || how.startsWith("full"));
        log.info("Crash of " + test + ": " + c.outcome);
    }

    /** What became of each crash, in their order (CrashStore.finish); null without one. */
    public JSONArray toJson() {
        if (crashes.isEmpty()) return null;
        JSONArray all = new JSONArray();
        for (Crash c : crashes) all.put(c.outcome == null ? new JSONObject().put("archive", c.claim.name).put("kept", "none") : c.outcome);
        return all;
    }

    /** The result text with the links of repeats opening the first archive of their SUMMARY. */
    public String relink(String result) {
        String s = result;
        for (Crash c : crashes) {
            if (c.outcome != null) s = CrashStore.relink(s, c.claim.name, c.outcome);
        }
        return s;
    }

    private String read(String name) {
        try {
            Path p = out.resolve(name);
            if (!Files.isRegularFile(p)) return null;
            byte[] b = Files.readAllBytes(p);
            return new String(b, 0, Math.min(b.length, MAX_TEXT), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
