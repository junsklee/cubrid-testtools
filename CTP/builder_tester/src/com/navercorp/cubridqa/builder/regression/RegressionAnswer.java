package com.navercorp.cubridqa.builder.regression;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a tester answers for a regression case, in the "regression" field of its result: facts, not
 * judgements (docs/QAHOME_REGRESSION.md, section 4). The one judgement is {@code fault}: the tester
 * could not run the case properly, so the result says nothing about the product and the runner
 * runs it again. A case that ran and failed is no fault.
 */
public final class RegressionAnswer {
    /** What CTP's crash functions write into a result, and crash_check.sh while they are not done. */
    private static final Pattern CRASH = Pattern.compile(": NOK found (core file|fatal error|[A-Z-]+ error) ");
    /** A case that timed out while the disk was slow in this much of the time may have been held up by it. */
    private static final int SLOW_PERCENT = 50;
    /** The most of a .result an answer carries. */
    private static final int MAX_RESULT = 4 * 1024 * 1024;
    /** What in a .result decides about the case (ResultText). */
    private static final String[] NOK = {"NOK found core file", "NOK found fatal error", "NOK"};

    /** Set by the executor when something of its own failed (image, checkout, docker run, a hang). */
    public String fault;
    /** The container's output, read by RegressionConsole; null when no container ran. */
    public RegressionConsole console;
    /** The case's .result after CTP's after-case check, or as far as that came; null when the script wrote none. */
    public String result;
    /** Output of the after-case check and its exit code; 0 when it came to its end. */
    public String finalCheck;
    public Integer finalCheckExit;
    public volatile boolean timedOut;
    public long elapseMs;
    /** When docker run was started, and when the container was gone (System.nanoTime), 0 before; only for the tester's log. */
    public long launchedNanos;
    public long goneNanos;
    public long diskFreeMinMb = -1;
    public String diskFreeMinPath;
    public long floorMb;
    /** The longest wait for a small synced write while the case ran, and from when on such a wait is a stall (0: never). */
    public long diskSyncMaxMs;
    public long diskStallMs;
    /** The case ran alone: a wait this long excuses its failure already, which would be recorded. Else 0. */
    public long diskAloneStallMs;
    /** In how much of the time the disk was too slow for a run alone. */
    public int diskSlowPercent;
    /** The case had its files on the tester's shell_scratch_dir, and how many writes the RAM device under it refused meanwhile. */
    public boolean scratch;
    public long refusedWrites;
    /** The RAM device under the case's files was there when it started and gone (or made anew) when it ended. */
    public boolean scratchLost;
    /** The case passed. */
    public boolean passed;
    public long oomKills;
    public long pidsLimitHits;
    public String sshHost;
    public int sshPort;
    public String sshUser;
    public String tester;
    public String container;
    /** The image of the build; its name ends with the first digits of the id of the test image it was made from. */
    public String image;
    /** Core files the case left; -1 when the after-case check did not start. */
    public int coresFound = -1;
    /** What became of each crash CTP's check found in the case or after it (CaseCrashes.toJson), or null. */
    public JSONArray crashes;
    /** The files of the case a re-run keeps (RerunCase.captured), or null. */
    public JSONObject capture;

    /**
     * The text of a .result, or null when there is none. One too long for an answer keeps its first and its last part, and
     * between them a line with what the rest has of {@link #NOK}: as in CTP, all of the file counts.
     */
    public static String readResult(Path file) throws IOException {
        if (Files.notExists(file)) {
            return null;
        }
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            long size = in.length();
            if (size <= MAX_RESULT) {
                return read(in, 0, (int) size, StandardCharsets.UTF_8);
            }
            int part = MAX_RESULT / 2;
            Set<String> found = new LinkedHashSet<>();
            // The pieces overlap by more than the longest of the words
            for (long at = part - 40; at < size - part; at += MAX_RESULT - 40) {
                String piece = read(in, at, (int) Math.min(MAX_RESULT, size - part + 40 - at), StandardCharsets.ISO_8859_1);
                for (String word : NOK) {
                    if (piece.contains(word)) found.add(word);
                }
            }
            return read(in, 0, part, StandardCharsets.UTF_8) + "\n... " + (size - MAX_RESULT) + " bytes left out"
                + (found.isEmpty() ? "" : " : " + String.join(" : ", found)) + " ...\n" + read(in, size - part, part, StandardCharsets.UTF_8);
        }
    }

    private static String read(RandomAccessFile in, long at, int bytes, Charset charset) throws IOException {
        byte[] b = new byte[bytes];
        in.seek(at);
        in.readFully(b);
        return new String(b, charset);
    }

    /** Why the case says nothing about the product, or null. */
    public String fault() {
        if (fault != null) {
            return fault;
        }
        if (console == null) {
            return "no container ran";
        }
        if (!console.started()) {
            return "the case did not start: " + tail(console.setupTail());
        }
        // A crash in the result counts, whatever became of its archive, of the check and of the container after it
        if (!console.done() && !crashInResult()) {
            if (!console.ended()) {
                return timedOut ? "the case could not be ended after its timeout" : "the container ended while the case ran";
            }
            return "CTP's after-case check did not finish"
                + (coresFound > 0 ? "; the case had left " + coresFound + " core file(s)" : "");
        }
        if ((finalCheckExit == null || finalCheckExit != 0) && !crashInResult()) {
            return "CTP's after-case check ended with " + (finalCheckExit == null ? "no exit code" : "exit code " + finalCheckExit)
                + ": " + tail(finalCheck);
        }
        String unhealthy = RegressionHealth.fault(diskFreeMinMb, floorMb, oomKills, pidsLimitHits);
        if (unhealthy == null && refusedWrites > 0) {
            // A crash too: a database that lost pages may well die. Nothing after it runs there (ShellScratch.fitsRegression)
            unhealthy = "the RAM device under the case's files refused " + refusedWrites + " write(s) while it ran";
        }
        if (unhealthy == null && scratchLost) {
            unhealthy = "the RAM device under the case's files was gone or made anew when it ended";
        }
        if (unhealthy == null) {
            // Full between two samples: a pass counts no more than a failure, for its NOK may not have been written.
            // After a crash the check writes an archive, and what that meets is not the case's trouble
            unhealthy = RegressionHealth.diskFullFault(diskFreeMinMb, console.diskFullLine(), RegressionHealth.diskFullLine(result),
                crashInResult() ? null : RegressionHealth.diskFullLine(finalCheck));
        }
        return unhealthy != null ? unhealthy : diskFault();
    }

    /** Why a failure or a timeout may come from the disk, or null. A pass is a pass on a slow disk too, and a crash is a crash. */
    private String diskFault() {
        if (passed || crashes != null || coresFound > 0 || crashInResult()) {
            return null;
        }
        boolean alone = !timedOut && diskAloneStallMs > 0 && diskAloneStallMs < diskStallMs;
        long stallMs = alone ? diskAloneStallMs : diskStallMs;
        if (stallMs > 0 && diskSyncMaxMs >= stallMs) {
            return "the disk hung while the case ran" + (alone ? " alone" : "") + " (a synced 4 KB write took "
                + diskSyncMaxMs / 1000 + " s)" + (timedOut ? ", and it timed out" : ", and it failed");
        }
        // Many waits of some seconds can take the hour as well as one long one
        return timedOut && diskSlowPercent >= SLOW_PERCENT ? "the disk was slow in " + diskSlowPercent
            + "% of the time (a synced 4 KB write took up to " + diskSyncMaxMs / 1000 + " s), and the case timed out" : null;
    }

    private static String tail(String output) {
        String s = output == null ? "" : output.trim();
        return s.isEmpty() ? "no output" : s.length() > 1500 ? "..." + s.substring(s.length() - 1500) : s;
    }

    /** Whether the case and the after-case check ran to their end, or as far as a crash. */
    public boolean caseRan() {
        return console != null && (console.done() || crashInResult());
    }

    private boolean crashInResult() {
        return result != null && CRASH.matcher(result).find();
    }

    public JSONObject toJson() {
        String why = fault();
        String disk = diskFault();
        JSONObject o = new JSONObject()
            .put("caseRan", caseRan())
            .put("result", result == null ? "" : result)
            .put("console", console == null ? "" : console.console())
            .put("consoleBytes", console == null ? 0 : console.consoleBytes())
            .put("consoleBytesLeftOut", console == null ? 0 : console.consoleBytesLeftOut())
            .put("consoleCharsLeftOut", console == null ? 0 : console.consoleCharsLeftOut())
            .put("timedOut", timedOut)
            .put("elapseMs", elapseMs)
            .put("health", new JSONObject()
                .put("diskFreeMinMb", diskFreeMinMb)
                .put("diskFreeMinPath", diskFreeMinPath == null ? "" : diskFreeMinPath)
                .put("diskSyncMaxMs", diskSyncMaxMs)
                .put("diskStallMs", diskStallMs)
                .put("diskSlowPercent", diskSlowPercent)
                .put("scratch", scratch)
                .put("refusedWrites", refusedWrites)
                .put("scratchLost", scratchLost)
                .put("oomKills", oomKills)
                .put("pidsLimitHits", pidsLimitHits))
            .put("address", new JSONObject()
                .put("host", sshHost == null ? "" : sshHost)
                .put("port", sshPort)
                .put("user", sshUser == null ? "" : sshUser))
            .put("tester", tester == null ? "" : tester)
            .put(RegressionRequest.FAULT, why == null ? "" : why)
            .put("diskFault", why != null && why.equals(disk));
        if (console != null && console.exitCode() != null) {
            o.put("exitCode", console.exitCode());
        }
        if (finalCheck != null && !finalCheck.trim().isEmpty()) {
            o.put("finalCheck", finalCheck.length() > 20_000 ? finalCheck.substring(0, 20_000) + "..." : finalCheck);
        }
        if (console != null && !console.afterText().trim().isEmpty()) {
            o.put("afterText", console.afterText());
        }
        if (container != null) {
            o.put("container", container);
        }
        if (image != null) {
            o.put("image", image);
        }
        if (coresFound >= 0) {
            o.put("coresFound", coresFound);
        }
        if (crashes != null) {
            o.put("crashes", crashes);
        }
        if (capture != null) {
            o.put("capture", capture);
        }
        return o;
    }
}
