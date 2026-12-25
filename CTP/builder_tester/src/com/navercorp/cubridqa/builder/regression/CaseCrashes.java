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
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;

/**
 * The crashes of one case's container (docs/QAHOME_REGRESSION.md, section 8): the files its crash checks need
 * ({@link #install}), the answers to what they ask ({@link #poll}), and what became of the archives. A case can
 * crash more than once: CTP checks before every deletedb, and once more after the case.
 */
public final class CaseCrashes {
    /** A resource of this package; it runs CTP's crash functions. */
    static final String SCRIPT = "crash_check.sh";
    /** CTP's shell library. */
    public static final String UTILS = "shell_utils.sh";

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
    /** By their number. */
    private final Map<Integer, Crash> crashes = new TreeMap<>();

    /** @param out the container's /workspace/regression, on the host */
    public CaseCrashes(CrashStore store, String run, int maxFull, String test, Path out, Logger log) {
        this.store = store;
        this.run = run;
        this.maxFull = maxFull;
        this.test = test;
        this.out = out;
        this.log = log;
    }

    /** {@link #redirect} and {@link #install(Path, String, int, String, String, String)} for a CTP that is the case's own. */
    public static void install(Path initPath, Path out, String outInside, String sshHost, int sshPort, String sshUser,
                               String home, String coreExcludes) throws IOException {
        install(out, sshHost, sshPort, sshUser, home, coreExcludes);
        redirect(initPath, out.resolve(UTILS), outInside);
    }

    /**
     * Sends every call of CTP's crash functions in a case to the crash check.
     *
     * @param initPath      shell/init_path of a copy of CTP
     * @param original      where its own shell_utils.sh goes; the crash check needs that in {@code out}
     * @param outInside     RegressionScript.OUT
     */
    public static void redirect(Path initPath, Path original, String outInside) throws IOException {
        Path utils = initPath.resolve(UTILS);
        String call = "bash " + outInside + "/" + SCRIPT;
        byte[] added = ("\n# Added by builder-tester: a crash found inside a case is archived on the tester's host, as one found after it\n"
            + "function do_check_more_errors {\n"
            + "    SKIP_CHECK_FATAL_ERROR=\"$SKIP_CHECK_FATAL_ERROR\" " + call + " do_check_more_errors \"$@\"\n"
            + "}\n"
            + "function do_save_snapshot_by_type {\n"
            + "    " + call + " do_save_snapshot_by_type \"$@\"\n"
            + "}\n").getBytes(StandardCharsets.UTF_8);
        Files.copy(utils, original, StandardCopyOption.REPLACE_EXISTING);
        Files.write(utils, added, StandardOpenOption.APPEND);
    }

    /**
     * Puts the crash check beside the case's other files.
     *
     * @param out           the container's RegressionScript.OUT, on the host
     * @param home          the home of the account QAHome logs in to: {@code ~} in CTP's text
     * @param coreExcludes  the text of CTP_CORE_EXCLUDE_FILE; empty: none
     */
    public static void install(Path out, String sshHost, int sshPort, String sshUser, String home, String coreExcludes) throws IOException {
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
    }

    /** Answers new questions and takes finished archives over. Returns whether there was a new question. */
    public boolean poll() {
        boolean asked = false;
        for (int n = 1; Files.exists(out.resolve("crash." + n)); n++) {
            String ask = crashes.containsKey(n) ? null : read("crash." + n + ".ask");
            if (ask == null) {
                continue;   // answered, not asked yet, or never: its check was killed, or the disk was full
            }
            Crash c = new Crash();
            c.file = "crash." + n;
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
                // the script waits half an hour, then keeps the stacks under CTP's name
                log.warning("Crash of " + test + ": the answer could not be written: " + e);
            }
            crashes.put(n, c);
            asked = true;
        }
        for (Crash c : crashes.values()) {
            if (c.outcome == null && Files.exists(out.resolve(c.file + ".archived"))) {
                finish(c);
            }
        }
        return asked;
    }

    /** Whether CTP's check found a crash, in the case or after it. */
    public boolean any() {
        return !crashes.isEmpty();
    }

    /** The container is gone: whatever is not archived by now will not be. */
    public void close() {
        poll();
        for (Crash c : crashes.values()) {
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
        for (Crash c : crashes.values()) all.put(c.outcome == null ? new JSONObject().put("archive", c.claim.name).put("kept", "none") : c.outcome);
        return all;
    }

    /** The result text with the links of repeats opening the first archive of their SUMMARY. */
    public String relink(String result) {
        String s = result;
        for (Crash c : crashes.values()) {
            if (c.outcome != null) s = CrashStore.relink(s, c.claim.name, c.outcome);
        }
        return s;
    }

    private String read(String name) {
        try {
            return RegressionAnswer.readResult(out.resolve(name));
        } catch (IOException e) {
            return null;
        }
    }
}
