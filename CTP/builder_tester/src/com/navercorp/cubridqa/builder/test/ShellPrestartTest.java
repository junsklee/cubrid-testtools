package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.exec.ShellPrestart;
import com.navercorp.cubridqa.builder.exec.SlotRelease;

import java.io.File;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * shell_container_prestart and shell_release_slot_at_script_end: the container command, the
 * docker run template, the output markers, the bookkeeping of waiting containers and the
 * background teardown. No Docker is used; the waiting script runs under the host's bash.
 */
public class ShellPrestartTest {
    public static void main(String[] args) throws Exception {
        System.out.println("=== ShellPrestartTest Suite ===");
        configDefaults();
        commands();
        template();
        outputFilter();
        reader();
        pool();
        slotRelease();
        waitScriptUnderBash();
        System.out.println("All ShellPrestartTest checks passed");
    }

    private static void configDefaults() throws Exception {
        File dir = Files.createTempDirectory("shell_prestart_conf").toFile();
        File conf = new File(dir, "tester.conf");
        File src = new File(dir, "cubrid_src");
        File tc = new File(dir, "shell_tc");
        src.mkdirs();
        tc.mkdirs();
        String base = "listen_port=18090\ncubrid_src_dir=" + src.getAbsolutePath() + "\nshell_tc_dir=" + tc.getAbsolutePath() + "\n";
        try {
            Files.write(conf.toPath(), base.getBytes(StandardCharsets.UTF_8));
            BuilderConfig off = new BuilderConfig(conf.getAbsolutePath());
            check(!off.isShellContainerPrestart() && !off.isShellReleaseSlotAtScriptEnd(), "both switches are off by default");
            Files.write(conf.toPath(), (base + "shell_container_prestart=true\nshell_release_slot_at_script_end=true\n")
                .getBytes(StandardCharsets.UTF_8));
            BuilderConfig on = new BuilderConfig(conf.getAbsolutePath());
            check(on.isShellContainerPrestart() && on.isShellReleaseSlotAtScriptEnd(), "each switch is read from the configuration");
        } finally {
            conf.delete();
            src.delete();
            tc.delete();
            dir.delete();
        }
    }

    private static void commands() {
        check(ShellPrestart.loginCommand(false).equals("/workspace/run_test.sh"), "without the end marker the container runs the script alone");
        check(ShellPrestart.startNowArgs(false).equals(Arrays.asList("-lc", "/workspace/run_test.sh")),
            "with both switches off the arguments after the image are what they were");
        String marked = ShellPrestart.loginCommand(true);
        check(marked.startsWith("/workspace/run_test.sh; rc=$?;") && marked.endsWith("exit $rc")
            && marked.contains(ShellPrestart.END_OUT_MARK + " $rc") && marked.contains(ShellPrestart.END_ERR_MARK + "\" >&2")
            && !marked.contains("'"),
            "with the end marker: the script, a marker on each stream, then the script's exit code");
        String wait = ShellPrestart.waitScript(false, 900);
        check(!wait.contains("cd ") && wait.contains("unset p n r SHLVL BT_PRESTART_SCRIPT;"),
            "the waiting script does not change directory (no OLDPWD in the run's environment) and unsets the variable it came in");
        check(wait.endsWith("exec bash -lc '/workspace/run_test.sh'") && wait.contains("unset p n r SHLVL")
            && wait.contains("-ge 90000 ] && exit " + ShellPrestart.GAVE_UP_EXIT_CODE),
            "a waiting container ends in the same login-shell command as a plain run, and gives up after its limit");
        for (String word : new String[] {"cub", "csql", "java", "broker", "mysql"}) {
            check(!wait.contains(word) && !marked.contains(word), "the waiting script does not contain '" + word + "' (cases grep the process list)");
        }
    }

    private static List<String> runCommand(String name, String work, String scratch, String image, String... limits) {
        List<String> cmd = new ArrayList<>(Arrays.asList("docker", "run"));
        cmd.addAll(Arrays.asList(limits));
        cmd.addAll(Arrays.asList("--log-driver", "json-file", "--rm", "--name", name, "--label", "builder_tester.request=req_1",
            "--init", "--tmpfs", "/tmp:exec,size=2G"));
        if (scratch != null) cmd.addAll(Arrays.asList("-v", scratch + ":/workspace/runtime"));
        cmd.addAll(Arrays.asList("-v", work + ":/workspace", "-v", "/tc/repo:/workspace/testcases:ro", "-e", "CTP_HOME=/workspace/CTP",
            "-w", "/workspace", "--entrypoint", "bash", image));
        return cmd;
    }

    private static void template() {
        Path w1 = Paths.get("/work/test_1/docker_1"), w2 = Paths.get("/work/test_2/docker_2");
        Path s1 = Paths.get("/mnt/scratch/docker_1"), s2 = Paths.get("/mnt/scratch/docker_2");
        ShellPrestart.Template a = ShellPrestart.Template.of(
            runCommand("tester_a", w1.toString(), s1.toString(), "img:1", "--memory=1000", "--memory-swap=1000"), "tester_a", w1, s1, false);
        ShellPrestart.Template b = ShellPrestart.Template.of(
            runCommand("tester_b", w2.toString(), s2.toString(), "img:1", "--cpus=2.000"), "tester_b", w2, s2, false);
        check(a != null && b != null && a.signature().equals(b.signature()),
            "two runs that differ only in name, directories and limits have the same signature");
        check(a.limitArgs().equals(Arrays.asList("--memory=1000", "--memory-swap=1000")) && b.limitArgs().equals(Arrays.asList("--cpus=2.000")),
            "each run's limits are kept apart from the signature");
        check(a.usesScratch() && !a.endMarker(), "the template knows the run's storage choice");
        ShellPrestart.Template otherImage = ShellPrestart.Template.of(runCommand("tester_a", w1.toString(), s1.toString(), "img:2"), "tester_a", w1, s1, false);
        ShellPrestart.Template onDisk = ShellPrestart.Template.of(runCommand("tester_a", w1.toString(), null, "img:1"), "tester_a", w1, null, false);
        ShellPrestart.Template marked = ShellPrestart.Template.of(runCommand("tester_a", w1.toString(), s1.toString(), "img:1"), "tester_a", w1, s1, true);
        check(!a.signature().equals(otherImage.signature()), "another image is another signature");
        check(!a.signature().equals(onDisk.signature()) && !onDisk.usesScratch(), "a run kept on the work directory does not share with a run on the scratch directory");
        check(!a.signature().equals(marked.signature()), "the end marker is part of the signature");

        Path w3 = Paths.get("/work/prestart_9"), s3 = Paths.get("/mnt/scratch/prestart_9");
        List<String> cmd = a.waitingCommand("tester_prestart_9", w3, s3, 900);
        check(cmd.subList(0, 3).equals(Arrays.asList("docker", "run", "-d")) && cmd.contains("--rm"), "a waiting container is started detached and removes itself");
        check(cmd.contains("tester_prestart_9") && cmd.contains(s3 + ":/workspace/runtime") && cmd.contains(w3 + ":/workspace")
            && cmd.contains("builder_tester.request=req_1") && cmd.contains("/tc/repo:/workspace/testcases:ro"),
            "it gets its own name and directories and the request's label and mounts");
        check(!String.join(" ", cmd).contains("--memory") && !String.join(" ", cmd).contains("docker_1") && !cmd.contains("tester_a"),
            "it has no limits and nothing of the run the template came from");
        check(cmd.get(cmd.size() - 3).equals("img:1") && cmd.get(cmd.size() - 2).equals("-c")
            && cmd.get(cmd.size() - 1).equals("eval \"$BT_PRESTART_SCRIPT\""), "after the image: a short command that runs the waiting script, not a login shell");
        check(cmd.get(cmd.size() - 5).equals("-e")
            && cmd.get(cmd.size() - 4).equals("BT_PRESTART_SCRIPT=" + ShellPrestart.waitScript(false, 900)),
            "the waiting script is passed in a variable, so it is not in the container's process list");
        boolean refused = false;
        try {
            a.waitingCommand("x", w3, null, 900);
        } catch (IllegalArgumentException e) {
            refused = true;
        }
        check(refused, "a template with a scratch directory cannot start a waiting container without one");
        check(ShellPrestart.Template.updateCommand(a.limitArgs(), "abc123").equals(
            Arrays.asList("docker", "update", "--memory=1000", "--memory-swap=1000", "abc123")), "limits go on a waiting container with docker update");
        check(ShellPrestart.Template.updateCommand(onDisk.limitArgs(), "abc123") == null, "no limits: no docker update");

        List<String> keepAlive = runCommand("tester_a", w1.toString(), null, "img:1");
        keepAlive.set(keepAlive.indexOf("--rm"), "-d");
        check(ShellPrestart.Template.of(keepAlive, "tester_a", w1, null, false) == null, "a keep-alive command is not made into a template");
        check(ShellPrestart.Template.of(runCommand("tester_a", w1.toString(), null, "img:1"), "tester_zz", w1, null, false) == null
            && ShellPrestart.Template.of(runCommand("tester_a", w1.toString(), null, "img:1"), "tester_a", w2, null, false) == null
            && ShellPrestart.Template.of(runCommand("tester_a", w1.toString(), null, "img:1"), "tester_a", w1, s1, false) == null,
            "a command without the given name, work directory or scratch directory is not made into a template");
    }

    private static void outputFilter() {
        ShellPrestart.OutputFilter f = new ShellPrestart.OutputFilter();
        check(f.accept(ShellPrestart.WAITING_MARK) == null && f.waitingSeen() && !f.goSeen(), "the waiting mark is taken out and recorded");
        check(f.accept(ShellPrestart.GO_ERR_MARK) == null && f.accept(ShellPrestart.GO_OUT_MARK) == null && f.goSeen(), "so are the go marks");
        check("+ set -x".equals(f.accept("+ set -x")) && "".equals(f.accept("")) && !f.scriptEnded(), "the script's lines pass unchanged, empty ones too");
        check(("x " + ShellPrestart.END_OUT_MARK + " abc").equals(f.accept("x " + ShellPrestart.END_OUT_MARK + " abc")) && f.scriptExitCode() == null,
            "a line that only looks like the end marker is kept");
        check("last words".equals(f.accept("last words" + ShellPrestart.END_OUT_MARK + " 3")) && f.scriptExitCode() == 3 && !f.scriptEnded(),
            "output without a final newline before the marker is kept as a line; the exit code is read");
        check(f.accept(ShellPrestart.END_ERR_MARK) == null && f.scriptEnded(), "the script has ended when both streams' markers were read");
        ShellPrestart.OutputFilter plain = new ShellPrestart.OutputFilter();
        check("a".equals(plain.accept("a")) && !plain.scriptEnded() && plain.scriptExitCode() == null && plain.accept(null) == null,
            "output without markers: nothing ended, nothing removed");
        ShellPrestart.OutputFilter zero = new ShellPrestart.OutputFilter();
        check(zero.accept(ShellPrestart.END_OUT_MARK + " 0") == null && zero.scriptExitCode() == 0 && !zero.scriptEnded(),
            "exit code 0 is read; one marker alone does not end the run");
    }

    private static void reader() throws Exception {
        PipedOutputStream out = new PipedOutputStream();
        ShellPrestart.Reader r = new ShellPrestart.Reader(new PipedInputStream(out, 65536));
        r.start();
        check(!r.awaitWaiting(50), "nothing printed yet: not waiting");
        out.write((ShellPrestart.WAITING_MARK + "\n" + ShellPrestart.WAITING_MARK + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        check(r.awaitWaiting(5000), "the waiting mark is noticed while the stream is open");
        out.write((ShellPrestart.GO_OUT_MARK + "\nline 1\n" + ShellPrestart.GO_ERR_MARK + "\nline 2\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        check(!r.awaitScriptEndOrClose(100) && !r.scriptEnded(), "the script is running: no end yet");
        out.write((ShellPrestart.END_ERR_MARK + "\n" + ShellPrestart.END_OUT_MARK + " 7\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        check(r.awaitScriptEndOrClose(5000) && r.scriptEnded() && r.scriptExitCode() == 7 && !r.isClosed(),
            "the end is noticed while the container's stream is still open");
        check(r.getOutput().equals("line 1\nline 2\n"), "the kept output is the script's lines only");
        out.close();
        r.join(5000);
        check(r.isClosed(), "the stream's end is recorded");

        PipedOutputStream out2 = new PipedOutputStream();
        ShellPrestart.Reader r2 = new ShellPrestart.Reader(new PipedInputStream(out2, 65536));
        r2.start();
        out2.write("only this\n".getBytes(StandardCharsets.UTF_8));
        out2.close();
        check(r2.awaitScriptEndOrClose(5000) && !r2.scriptEnded() && r2.scriptExitCode() == null && r2.getOutput().equals("only this\n"),
            "a stream that closes without markers ends the wait; the caller uses the container's exit code");
        check(!r2.awaitWaiting(50), "a closed stream never becomes waiting");
    }

    private static ShellPrestart.Spare spare(String signature, String request, String name, long startedMs) {
        return new ShellPrestart.Spare(signature, request, name, "id_" + name, Paths.get("/work/" + name), null, "img:1", startedMs);
    }

    private static void pool() {
        ShellPrestart.Pool pool = new ShellPrestart.Pool(2, 1000);
        List<ShellPrestart.Spare> expired = new ArrayList<>();
        check(pool.take("A", 0, expired) == null, "an empty pool gives nothing");
        check(pool.reserve("req_1") && pool.reserve("req_1") && !pool.reserve("req_1") && pool.starting() == 2,
            "no more containers are started than the limit, counting those still starting");
        check(pool.started(spare("A", "req_1", "s1", 100)) && pool.started(spare("A", "req_1", "s2", 200)) && pool.waiting() == 2 && pool.starting() == 0,
            "started containers wait");
        check(!pool.reserve("req_1"), "at the limit nothing more is started");
        check(pool.take("B", 300, expired) == null && pool.waiting() == 2, "a run with another signature does not get them");
        check(pool.take("A", 300, expired).name.equals("s1") && pool.waiting() == 1, "the longest-waiting container is taken first");
        check(pool.reserve("req_1"), "a taken container makes room for a new one");
        pool.startFailed();
        check(pool.starting() == 0, "a failed start gives its room back");
        check(pool.take("A", 1300, expired) == null && expired.size() == 1 && expired.get(0).name.equals("s2") && pool.waiting() == 0,
            "a container that has waited too long is not handed out; the caller gets it to remove");

        check(pool.reserve("req_1") && pool.started(spare("A", "req_1", "s3", 2000)) && pool.reserve("req_2")
            && pool.started(spare("A", "req_2", "t1", 2000)), "two requests can have waiting containers");
        List<ShellPrestart.Spare> gone = pool.requestEnded("req_1");
        check(gone.size() == 1 && gone.get(0).name.equals("s3") && pool.waiting() == 1 && pool.hasEnded("req_1") && !pool.hasEnded("req_2"),
            "a request's end takes out its containers only");
        check(!pool.reserve("req_1"), "nothing is started for a request that has ended");
        check(pool.reserve("req_2"), "another request still gets one");
        check(!pool.started(spare("A", "req_1", "late", 2100)) && pool.waiting() == 1,
            "a container that finished starting after its request ended is refused (the caller removes it)");
        check(pool.takeExpired(2500).isEmpty() && pool.takeExpired(3500).size() == 1 && pool.waiting() == 0, "old containers can be swept without a run asking");
        check(pool.requestEnded(null).isEmpty() && !pool.reserve(null), "no request id: nothing");
    }

    private static void slotRelease() throws Exception {
        Path dir = Paths.get("/work/test_77");
        check(!SlotRelease.takesOver(dir) && !SlotRelease.takesOver(null), "a directory nobody handed over is the orchestrator's to remove");
        CountDownLatch hold = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(2);
        Runnable teardown = () -> {
            try {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ran.countDown();
        };
        check(SlotRelease.inBackground(2, dir, teardown) && SlotRelease.inBackground(2, null, teardown), "teardowns run in the background up to the limit");
        check(!SlotRelease.inBackground(2, Paths.get("/work/test_78"), teardown) && !SlotRelease.takesOver(Paths.get("/work/test_78")),
            "over the limit nothing is started and the directory stays the orchestrator's");
        check(SlotRelease.takesOver(dir) && !SlotRelease.takesOver(dir), "a handed-over directory is reported once");
        hold.countDown();
        check(ran.await(10, TimeUnit.SECONDS), "both teardowns ran");
        for (int i = 0; i < 100 && SlotRelease.inFlight() > 0; i++) Thread.sleep(20);
        check(SlotRelease.inFlight() == 0, "finished teardowns free their places");
        CountDownLatch after = new CountDownLatch(1);
        check(SlotRelease.inBackground(1, null, () -> { after.countDown(); throw new IllegalStateException("teardown failure"); })
            && after.await(10, TimeUnit.SECONDS), "a new teardown is accepted again");
        for (int i = 0; i < 100 && SlotRelease.inFlight() > 0; i++) Thread.sleep(20);
        check(SlotRelease.inFlight() == 0, "a teardown that throws still frees its place");
    }

    /** Runs the waiting script under the host's bash, with /workspace mapped to a temporary directory. */
    private static void waitScriptUnderBash() throws Exception {
        if (!new File("/bin/bash").canExecute() && !new File("/usr/bin/bash").canExecute()) {
            System.out.println("  skipped: no bash on this host");
            return;
        }
        Path ws = Files.createTempDirectory("shell_prestart_ws");
        Path home = Files.createTempDirectory("shell_prestart_home");
        try {
            Path script = ws.resolve("run_test.sh");
            Files.write(script, ("#!/bin/bash\necho \"hello from the case SHLVL=$SHLVL\"\necho \"env: ${BT_PRESTART_SCRIPT:+script}${OLDPWD:+oldpwd}.\"\necho \"left: $(ls -A " + ws + " | tr '\\n' ' ')\"\n"
                + "echo trace >&2\nprintf 'no newline'\nexit 5\n").getBytes(StandardCharsets.UTF_8));
            script.toFile().setExecutable(true);

            Process p = bash(ws, home, "-c", ShellPrestart.WAIT_COMMAND, ShellPrestart.waitScript(true, 60));
            ShellPrestart.Reader r = new ShellPrestart.Reader(p.getInputStream());
            r.start();
            check(!r.awaitWaiting(300), "the waiting script prints nothing before it is asked");
            Files.createFile(ws.resolve(ShellPrestart.HELLO_FILE));
            check(r.awaitWaiting(5000), "asked through the hello file, it answers with the waiting mark");
            Files.createFile(ws.resolve(ShellPrestart.GO_FILE));
            check(r.awaitScriptEndOrClose(20000) && r.scriptEnded() && r.scriptExitCode() == 5, "after the go file the script runs and its exit code arrives in the end marker");
            check(p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 5, "the container command exits with the script's code");
            r.join(5000);
            String out = r.getOutput();
            check(out.contains("hello from the case SHLVL=2\n") && out.contains("trace\n") && out.contains("no newline\n"),
                "the script's output is kept, and it runs one shell level under the login shell as in a plain run");
            check(out.contains("left: run_test.sh \n"), "the hello and go files are gone before the script starts");
            check(out.contains("env: .\n"), "the script's variable and OLDPWD are not in the case's environment");
            check(!out.contains("__BT_"), "no marker is left in the output");

            Process direct = bash(ws, home, "-lc", ShellPrestart.loginCommand(false));
            ShellPrestart.Reader dr = new ShellPrestart.Reader(direct.getInputStream());
            dr.start();
            check(direct.waitFor(20, TimeUnit.SECONDS) && direct.exitValue() == 5, "the plain command gives the same exit code");
            dr.join(5000);
            check(dr.getOutput().contains("hello from the case SHLVL=2\n"), "and the same shell level");

            Process quit = bash(ws, home, "-c", ShellPrestart.WAIT_COMMAND, ShellPrestart.waitScript(false, 1));
            ShellPrestart.Reader qr = new ShellPrestart.Reader(quit.getInputStream());
            qr.start();
            check(quit.waitFor(20, TimeUnit.SECONDS) && quit.exitValue() == ShellPrestart.GAVE_UP_EXIT_CODE,
                "a waiting script that is never told to go gives up with its own exit code");
            qr.join(5000);
            check(qr.getOutput().isEmpty(), "and has printed nothing");
        } finally {
            for (Path d : new Path[] {ws, home}) {
                File[] files = d.toFile().listFiles();
                if (files != null) for (File f : files) f.delete();
                d.toFile().delete();
            }
        }
    }

    private static Process bash(Path ws, Path home, String option, String script) throws Exception {
        return bash(ws, home, option, script, null);
    }

    /** With {@code waitScript}: as a waiting container gets it, in the variable the command evaluates. */
    private static Process bash(Path ws, Path home, String option, String script, String waitScript) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", option, script.replace("/workspace", ws.toString()));
        pb.redirectErrorStream(true);
        pb.environment().remove("OLDPWD");
        if (waitScript != null) pb.environment().put(ShellPrestart.SCRIPT_ENV, waitScript.replace("/workspace", ws.toString()));
        pb.environment().put("HOME", home.toString());
        pb.environment().remove("BASH_ENV");
        pb.environment().remove("SHLVL");
        pb.directory(ws.toFile());
        return pb.start();
    }

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }
}
