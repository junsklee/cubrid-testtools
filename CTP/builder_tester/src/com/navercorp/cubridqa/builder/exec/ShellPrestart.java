package com.navercorp.cubridqa.builder.exec;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Two tester switches for Docker shell runs, both off by default. Neither reuses a container:
 * every run still gets its own container, started from the image, and the container is removed
 * after the run.
 *
 * <p>{@code shell_container_prestart}: when a run starts, one more container with the same
 * {@code docker run} arguments is started in the background and waits, in a plain (non-login)
 * shell, for a go file in its still empty work directory. The next run of the same request
 * with the same arguments takes it: its staged files are moved into that work directory, its
 * limits are set with {@code docker update}, the output is attached, and the go file starts
 * the same {@code bash -lc /workspace/run_test.sh} a plain run starts. A run whose arguments
 * differ (image, mounts, storage choice) starts its own container as before. Waiting
 * containers carry the request label, give up by themselves after
 * {@link #MAX_WAIT_SECONDS}, and are removed when the request ends.
 *
 * <p>{@code shell_release_slot_at_script_end}: the container's command prints an end marker
 * with the script's exit code after {@code run_test.sh} has returned (its cleanup included).
 * The run is reported then; container exit, removal, and the removal of the scratch and work
 * directories follow in the background, in that order. With this switch the script has one
 * more ancestor process (the login shell that prints the marker).
 */
public final class ShellPrestart {
    private ShellPrestart() {}

    public static final String RUN_SCRIPT = "/workspace/run_test.sh";
    /** Files the tester creates in the waiting container's work directory; removed before the run. */
    public static final String HELLO_FILE = ".bt_prestart_hello";
    public static final String GO_FILE = ".bt_prestart_go";
    /** Printed by the waiting shell once the hello file is there: proves the output is attached. */
    public static final String WAITING_MARK = "__BT_PRESTART_WAITING_5d1c__";
    public static final String GO_OUT_MARK = "__BT_PRESTART_GO_OUT_5d1c__";
    public static final String GO_ERR_MARK = "__BT_PRESTART_GO_ERR_5d1c__";
    /** Printed after the script, one per output stream; the first is followed by the exit code. */
    public static final String END_OUT_MARK = "__BT_SCRIPT_END_OUT_5d1c__";
    public static final String END_ERR_MARK = "__BT_SCRIPT_END_ERR_5d1c__";
    /** A waiting container that was never told to go exits with this code and is removed. */
    public static final int GAVE_UP_EXIT_CODE = 97;
    public static final int MAX_WAIT_SECONDS = 900;
    /** The tester does not hand out a container that has waited longer than this. */
    public static final long MAX_IDLE_MS = 600_000L;
    /**
     * The waiting script reaches the container in this variable and is unset before the run, so
     * the container's command line stays short: cases search the process list for words
     * (sleep, cub, their own names) and the script's text must not be in it.
     */
    public static final String SCRIPT_ENV = "BT_PRESTART_SCRIPT";
    public static final String WAIT_COMMAND = "eval \"$" + SCRIPT_ENV + "\"";

    /**
     * What the login shell runs. Without the end marker it is the script alone, as before; with
     * it, the script, then the two markers, then the script's exit code.
     */
    public static String loginCommand(boolean endMarker) {
        if (!endMarker) return RUN_SCRIPT;
        return RUN_SCRIPT + "; rc=$?; echo \"" + END_OUT_MARK + " $rc\"; echo \"" + END_ERR_MARK + "\" >&2; exit $rc";
    }

    /**
     * The script of a waiting container ({@code bash -c}, not a login shell, so the profile is
     * read once, by the login shell it becomes when told to go). It polls for the go file
     * without starting processes, answers the hello file with the waiting mark, gives up after
     * {@code maxWaitSeconds}, and leaves nothing behind: its files, its descriptor and its
     * variables are gone before {@code exec bash -lc}. It never changes directory (that would
     * leave {@code OLDPWD} in the run's environment); the container starts in /workspace.
     */
    public static String waitScript(boolean endMarker, int maxWaitSeconds) {
        int limit = Math.max(1, maxWaitSeconds) * 100;
        return "p=/tmp/.bt_prestart.$$; mkfifo \"$p\" 2>/dev/null && exec 9<>\"$p\"; rm -f \"$p\"; n=0; "
            + "until [ -e /workspace/" + GO_FILE + " ]; do "
            + "[ -e /workspace/" + HELLO_FILE + " ] && echo " + WAITING_MARK + "; "
            + "read -t 0.01 -u 9 r 2>/dev/null; [ $? -gt 128 ] || sleep 0.01; "
            + "n=$((n+1)); [ \"$n\" -ge " + limit + " ] && exit " + GAVE_UP_EXIT_CODE + "; "
            + "done; "
            + "{ exec 9>&-; } 2>/dev/null; rm -f /workspace/" + GO_FILE + " /workspace/" + HELLO_FILE + "; "
            + "echo " + GO_OUT_MARK + "; echo " + GO_ERR_MARK + " >&2; "
            + "unset p n r SHLVL " + SCRIPT_ENV + "; "
            + "exec bash -lc '" + loginCommand(endMarker) + "'";
    }

    /** The arguments after the image of a run that starts at once. */
    public static List<String> startNowArgs(boolean endMarker) {
        List<String> args = new ArrayList<>();
        args.add("-lc");
        args.add(loginCommand(endMarker));
        return args;
    }

    /**
     * A run's {@code docker run} arguments with what differs from run to run taken out: the
     * container name, the work and scratch directories, and the CPU and memory limits (set on a
     * waiting container with {@code docker update}). Two runs can use the same waiting container
     * only when their signatures are equal.
     */
    public static final class Template {
        private static final String NAME = "{NAME}";
        private static final String WORK = "{WORK}";
        private static final String SCRATCH = "{SCRATCH}";
        private final List<String> args;
        private final List<String> limitArgs;
        private final boolean scratch;
        private final boolean endMarker;
        private final String signature;

        private Template(List<String> args, List<String> limitArgs, boolean scratch, boolean endMarker) {
            this.args = Collections.unmodifiableList(args);
            this.limitArgs = Collections.unmodifiableList(limitArgs);
            this.scratch = scratch;
            this.endMarker = endMarker;
            this.signature = String.join("\u0001", args) + "\u0001end=" + endMarker;
        }

        /**
         * @param runCommand {@code docker run ... IMAGE}, without the arguments after the image
         * @return null when the command cannot be made into a template (not a plain
         *         {@code docker run --rm}, or a directory or name that is part of another argument)
         */
        public static Template of(List<String> runCommand, String containerName, Path workDir, Path scratchDir,
                                  boolean endMarker) {
            if (runCommand == null || runCommand.size() < 4 || containerName == null || containerName.isEmpty() || workDir == null
                    || !"docker".equals(runCommand.get(0)) || !"run".equals(runCommand.get(1))
                    || !runCommand.contains("--rm") || runCommand.contains("-d")) {
                return null;
            }
            String work = workDir.toString();
            String scratchPath = scratchDir != null ? scratchDir.toString() : null;
            List<String> args = new ArrayList<>();
            List<String> limits = new ArrayList<>();
            boolean nameSeen = false, workSeen = false, scratchSeen = false;
            for (String a : runCommand) {
                if (a.startsWith("--memory=") || a.startsWith("--memory-swap=") || a.startsWith("--cpus=")) {
                    limits.add(a);
                    continue;
                }
                if (a.contains(NAME) || a.contains(WORK) || a.contains(SCRATCH)) return null;
                if (a.equals(containerName)) {
                    a = NAME;
                    nameSeen = true;
                } else {
                    if (scratchPath != null && a.contains(scratchPath)) {
                        a = a.replace(scratchPath, SCRATCH);
                        scratchSeen = true;
                    }
                    if (a.contains(work)) {
                        a = a.replace(work, WORK);
                        workSeen = true;
                    }
                    if (a.contains(containerName)) return null;
                }
                args.add(a);
            }
            if (!nameSeen || !workSeen || (scratchPath != null && !scratchSeen)) return null;
            return new Template(args, limits, scratchPath != null, endMarker);
        }

        public String signature() { return signature; }
        /** True when the run's scratch layer is on shell_scratch_dir. */
        public boolean usesScratch() { return scratch; }
        public boolean endMarker() { return endMarker; }
        /** {@code --memory=}, {@code --memory-swap=} and {@code --cpus=} of the run this was made from. */
        public List<String> limitArgs() { return limitArgs; }

        /** The command that starts a waiting container for this template: detached, no limits. */
        public List<String> waitingCommand(String containerName, Path workDir, Path scratchDir, int maxWaitSeconds) {
            if (scratch != (scratchDir != null)) {
                throw new IllegalArgumentException("scratch directory " + (scratch ? "needed" : "not expected"));
            }
            List<String> cmd = new ArrayList<>();
            for (String a : args) {
                if (a.equals(NAME)) {
                    a = containerName;
                } else {
                    if (scratchDir != null) a = a.replace(SCRATCH, scratchDir.toString());
                    a = a.replace(WORK, workDir.toString());
                }
                cmd.add(a);
                if (cmd.size() == 2) cmd.add("-d");
            }
            String image = cmd.remove(cmd.size() - 1);
            cmd.add("-e");
            cmd.add(SCRIPT_ENV + "=" + waitScript(endMarker, maxWaitSeconds));
            cmd.add(image);
            cmd.add("-c");
            cmd.add(WAIT_COMMAND);
            return cmd;
        }

        /** {@code docker update} for a waiting container taken by a run with these limits; null when there are none. */
        public static List<String> updateCommand(List<String> limitArgs, String container) {
            if (limitArgs == null || limitArgs.isEmpty()) return null;
            List<String> cmd = new ArrayList<>();
            cmd.add("docker");
            cmd.add("update");
            cmd.addAll(limitArgs);
            cmd.add(container);
            return cmd;
        }
    }

    /**
     * Takes the markers out of a container's output, line by line, and records what they say.
     * A marker is always at the end of a line; text before it on the same line (output that did
     * not end with a newline) is kept as a line, as the plain reader keeps it.
     */
    public static final class OutputFilter {
        private boolean waitingSeen, goSeen, endOutSeen, endErrSeen;
        private Integer scriptExitCode;

        /** @return the line to keep, or null when the line was only a marker */
        public String accept(String line) {
            if (line == null) return null;
            int i;
            if (line.equals(WAITING_MARK)) {
                waitingSeen = true;
                return null;
            }
            if ((i = line.indexOf(GO_OUT_MARK)) >= 0 && line.length() == i + GO_OUT_MARK.length()) {
                goSeen = true;
                return i == 0 ? null : line.substring(0, i);
            }
            if ((i = line.indexOf(GO_ERR_MARK)) >= 0 && line.length() == i + GO_ERR_MARK.length()) {
                return i == 0 ? null : line.substring(0, i);
            }
            if ((i = line.indexOf(END_ERR_MARK)) >= 0 && line.length() == i + END_ERR_MARK.length()) {
                endErrSeen = true;
                return i == 0 ? null : line.substring(0, i);
            }
            if ((i = line.indexOf(END_OUT_MARK + " ")) >= 0) {
                String code = line.substring(i + END_OUT_MARK.length() + 1).trim();
                try {
                    int rc = Integer.parseInt(code);
                    if (rc >= 0 && rc <= 255) {
                        scriptExitCode = rc;
                        endOutSeen = true;
                        return i == 0 ? null : line.substring(0, i);
                    }
                } catch (NumberFormatException notOurs) {
                    // not the marker line: keep it
                }
            }
            return line;
        }

        public boolean waitingSeen() { return waitingSeen; }
        public boolean goSeen() { return goSeen; }
        /** True when both end markers were read: everything the script printed has arrived. */
        public boolean scriptEnded() { return endOutSeen && endErrSeen; }
        /** The script's exit code from the end marker; null before it. */
        public Integer scriptExitCode() { return scriptExitCode; }
    }

    /** Reads a container's output through an {@link OutputFilter}; callers can wait on what it has seen. */
    public static final class Reader extends Thread {
        private static final Logger logger = Logger.getLogger(Reader.class.getName());
        private final InputStream in;
        private final OutputFilter filter = new OutputFilter();
        private final StringBuilder output = new StringBuilder();
        private boolean closed;

        public Reader(InputStream in) {
            super("shell-output");
            this.in = in;
            setDaemon(true);
        }

        @Override
        public void run() {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (this) {
                        String kept = filter.accept(line);
                        if (kept != null) output.append(kept).append("\n");
                        notifyAll();
                    }
                    logger.fine("DOCKER: " + line);
                }
            } catch (IOException e) {
                logger.warning("Error reading DOCKER stream: " + e.getMessage());
            } finally {
                synchronized (this) {
                    closed = true;
                    notifyAll();
                }
            }
        }

        public synchronized String getOutput() { return output.toString(); }
        public synchronized boolean scriptEnded() { return filter.scriptEnded(); }
        public synchronized Integer scriptExitCode() { return filter.scriptExitCode(); }
        public synchronized boolean isClosed() { return closed; }

        /** Waits until the waiting mark was read. False when the stream closed or the time ran out first. */
        public synchronized boolean awaitWaiting(long timeoutMs) throws InterruptedException {
            long end = System.nanoTime() + timeoutMs * 1_000_000L;
            while (!filter.waitingSeen() && !closed) {
                long leftMs = (end - System.nanoTime()) / 1_000_000L;
                if (leftMs <= 0) break;
                wait(leftMs);
            }
            return filter.waitingSeen();
        }

        /** Waits until both end markers were read or the stream closed. False when the time ran out first. */
        public synchronized boolean awaitScriptEndOrClose(long timeoutMs) throws InterruptedException {
            long end = System.nanoTime() + timeoutMs * 1_000_000L;
            while (!filter.scriptEnded() && !closed) {
                long leftMs = (end - System.nanoTime()) / 1_000_000L;
                if (leftMs <= 0) return false;
                wait(leftMs);
            }
            return true;
        }
    }

    /** A started container waiting for its go file. */
    public static final class Spare {
        public final String signature;
        public final String requestId;
        public final String name;
        public final String id;
        public final Path workDir;
        public final Path scratchDir;
        public final String image;
        public final long startedMs;

        public Spare(String signature, String requestId, String name, String id, Path workDir, Path scratchDir,
                     String image, long startedMs) {
            this.signature = signature;
            this.requestId = requestId;
            this.name = name;
            this.id = id;
            this.workDir = workDir;
            this.scratchDir = scratchDir;
            this.image = image;
            this.startedMs = startedMs;
        }
    }

    /**
     * The waiting containers of this tester. Bookkeeping only: starting and removing containers
     * is the caller's work, so the rules can be tested without Docker. At most {@code maxSpares}
     * containers wait or are being started at one time, over all requests.
     */
    public static final class Pool {
        private static final int ENDED_REMEMBERED = 256;
        private final int maxSpares;
        private final long maxIdleMs;
        private final Map<String, Deque<Spare>> bySignature = new HashMap<>();
        private final Set<String> ended = new LinkedHashSet<>();
        private int waiting;
        private int starting;

        public Pool(int maxSpares, long maxIdleMs) {
            this.maxSpares = Math.max(1, maxSpares);
            this.maxIdleMs = maxIdleMs;
        }

        /**
         * The longest-waiting usable container for this signature, or null. Containers of the
         * signature that have waited too long are taken out and added to {@code expired} for the
         * caller to remove.
         */
        public synchronized Spare take(String signature, long nowMs, List<Spare> expired) {
            Deque<Spare> q = bySignature.get(signature);
            while (q != null && !q.isEmpty()) {
                Spare s = q.pollFirst();
                waiting--;
                if (q.isEmpty()) bySignature.remove(signature);
                if (nowMs - s.startedMs > maxIdleMs) {
                    if (expired != null) expired.add(s);
                    continue;
                }
                return s;
            }
            return null;
        }

        /** Every waiting container that has waited too long, taken out for the caller to remove. */
        public synchronized List<Spare> takeExpired(long nowMs) {
            List<Spare> out = new ArrayList<>();
            for (Iterator<Deque<Spare>> it = bySignature.values().iterator(); it.hasNext();) {
                Deque<Spare> q = it.next();
                for (Iterator<Spare> si = q.iterator(); si.hasNext();) {
                    Spare s = si.next();
                    if (nowMs - s.startedMs > maxIdleMs) {
                        si.remove();
                        waiting--;
                        out.add(s);
                    }
                }
                if (q.isEmpty()) it.remove();
            }
            return out;
        }

        /**
         * Asks for room to start one more waiting container for the request. False when the
         * request has ended or the tester already has {@code maxSpares} waiting or starting.
         * After true the caller must call {@link #started} or {@link #startFailed}.
         */
        public synchronized boolean reserve(String requestId) {
            if (requestId == null || ended.contains(requestId) || waiting + starting >= maxSpares) return false;
            starting++;
            return true;
        }

        /**
         * Hands in a container started after {@link #reserve}. False when its request ended in
         * the meantime: the caller removes the container.
         */
        public synchronized boolean started(Spare spare) {
            starting = Math.max(0, starting - 1);
            if (spare == null || ended.contains(spare.requestId)) return false;
            bySignature.computeIfAbsent(spare.signature, k -> new ArrayDeque<>()).addLast(spare);
            waiting++;
            return true;
        }

        public synchronized void startFailed() {
            starting = Math.max(0, starting - 1);
        }

        /** The request's waiting containers, taken out for the caller to remove; later starts for it are refused. */
        public synchronized List<Spare> requestEnded(String requestId) {
            List<Spare> out = new ArrayList<>();
            if (requestId == null) return out;
            ended.add(requestId);
            if (ended.size() > ENDED_REMEMBERED) {
                Iterator<String> it = ended.iterator();
                it.next();
                it.remove();
            }
            for (Iterator<Deque<Spare>> it = bySignature.values().iterator(); it.hasNext();) {
                Deque<Spare> q = it.next();
                for (Iterator<Spare> si = q.iterator(); si.hasNext();) {
                    Spare s = si.next();
                    if (requestId.equals(s.requestId)) {
                        si.remove();
                        waiting--;
                        out.add(s);
                    }
                }
                if (q.isEmpty()) it.remove();
            }
            return out;
        }

        public synchronized boolean hasEnded(String requestId) { return requestId != null && ended.contains(requestId); }
        public synchronized int waiting() { return waiting; }
        public synchronized int starting() { return starting; }
    }
}
