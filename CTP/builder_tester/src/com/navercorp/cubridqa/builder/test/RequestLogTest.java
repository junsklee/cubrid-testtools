package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.logging.LogConfig;
import com.navercorp.cubridqa.builder.logging.RequestLogManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Logger;

/** A request's log on a disk that hangs: nobody who logs waits for it, and whoever closes the log finds all of it there. */
public class RequestLogTest {
    private static final int THREADS = 4;
    private static final int LINES = 2_000;

    public static void main(String[] args) throws Exception {
        System.setProperty("builder_tester.console_level", "OFF");
        System.setProperty("java.util.logging.SimpleFormatter.format", "%5$s%n");
        if (args.length > 0) {
            RequestLogManager.initialize(new LogConfig(5, 5, args[0], true));
            Logger log = RequestLogManager.getInstance().getRequestLogger("req_exit", "tester");
            for (int i = 0; i < 20_000; i++) log.info("t0 " + i);
            System.exit(7);
        }
        Path dir = Files.createTempDirectory("request-log");
        int rc = 1;
        try {
            RequestLogManager.initialize(new LogConfig(5, 5, dir.toString(), true));
            RequestLogManager logs = RequestLogManager.getInstance();
            allLinesAreThere(logs, dir);
            theDiskHangs(logs, dir);
            theProcessEnds(dir);
            System.out.println("RequestLogTest passed");
            rc = 0;
        } catch (Throwable t) {
            t.printStackTrace();
        }
        new ProcessBuilder("rm", "-rf", dir.toString()).start().waitFor();
        Runtime.getRuntime().halt(rc);  // an exit closes the logs, and java.util.logging's own waits for one that hangs
    }

    private static void allLinesAreThere(RequestLogManager logs, Path dir) throws Exception {
        File file = dir.resolve("requests/req_1/builder.log").toFile();
        Logger log = logs.getRequestLogger("req_1", "builder");
        check(logs.getRequestLogger("req_1", "builder").getHandlers().length == 2, "a second call attaches nothing more");
        for (Thread t : talk(log)) t.join();
        logs.closeRequestLoggers("req_1");
        List<String> lines = Files.readAllLines(file.toPath());
        check(complete(lines, "req_1"), "closed: every line is in the file, each thread's in its order: " + lines.size());
        log.info("to nobody");
        logs.getRequestLogger("req_1", "builder").info("once more");
        logs.closeRequestLoggers("req_1");
        lines = Files.readAllLines(file.toPath());
        check(lines.size() == THREADS * LINES + 1 && lines.get(THREADS * LINES).equals("[req_1] once more"), "opened again: it goes on behind them");
        check(Arrays.equals(file.getParentFile().list(), new String[] {"builder.log"}), "there is no other file");
        for (int i = 0; writers() > 1 && i < 1000; i++) Thread.sleep(10);
        check(writers() <= 1, "a closed log has no thread any more");
    }

    /** The log is a pipe: it takes 64 KB, and then nothing until somebody reads. */
    private static void theDiskHangs(RequestLogManager logs, Path dir) throws Exception {
        Path pipe = Files.createDirectories(dir.resolve("requests/req_2")).resolve("tester.log");
        check(new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor() == 0, null);
        CountDownLatch goesOn = new CountDownLatch(1);
        List<String> lines = new ArrayList<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(pipe.toFile())))) {
                goesOn.await();
                for (String l; (l = in.readLine()) != null; ) lines.add(l);
            } catch (IOException | InterruptedException e) {
                e.printStackTrace();
            }
        });
        reader.setDaemon(true);
        reader.start();
        Logger log = logs.getRequestLogger("req_2", "tester");
        List<Thread> talking = talk(log);
        long until = System.currentTimeMillis() + 20_000;
        for (Thread t : talking) t.join(Math.max(1, until - System.currentTimeMillis()));
        check(talking.stream().noneMatch(Thread::isAlive), THREADS + " threads have logged all they have to say");

        Thread closing = new Thread(() -> logs.closeRequestLoggers("req_2"));
        closing.setDaemon(true);
        closing.start();
        while (closing.getState() != Thread.State.TIMED_WAITING && closing.isAlive()) Thread.sleep(1);
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(new long[] {closing.getId()}, true, false)[0];
        check(info != null && info.getThreadState() == Thread.State.TIMED_WAITING, "who closes the log waits for its last lines");
        check(Arrays.stream(info.getLockedMonitors()).noneMatch(m -> m.getClassName().equals(RequestLogManager.class.getName())),
            "and holds up no other request's test meanwhile");
        closing.join(20_000);
        check(!closing.isAlive(), "but not for ever");
        goesOn.countDown();
        reader.join(20_000);
        check(!reader.isAlive() && complete(lines, "req_2"), "when the disk is back all of them are written, and the file is closed: " + lines.size());
    }

    private static void theProcessEnds(Path dir) throws Exception {
        int rc = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"),
            RequestLogTest.class.getName(), dir.toString()).inheritIO().start().waitFor();
        List<String> lines = Files.readAllLines(dir.resolve("requests/req_exit/tester.log"));
        check(rc == 7 && lines.size() == 20_000 && lines.get(19_999).equals("[req_exit] t0 19999"), "the last lines of a process that exits: " + lines.size());
    }

    private static List<Thread> talk(Logger log) {
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            String me = "t" + t + " ";
            Thread thread = new Thread(() -> {
                for (int i = 0; i < LINES; i++) log.info(me + i);
            });
            thread.setDaemon(true);
            threads.add(thread);
            thread.start();
        }
        return threads;
    }

    private static boolean complete(List<String> lines, String requestId) {
        int[] next = new int[THREADS];
        for (String l : lines) {
            String[] w = l.split(" ");
            if (w.length != 3 || !w[0].equals("[" + requestId + "]") || Integer.parseInt(w[2]) != next[w[1].charAt(1) - '0']++) {
                System.out.println("not expected: " + l);
                return false;
            }
        }
        return Arrays.stream(next).allMatch(n -> n == LINES);
    }

    private static long writers() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("background-log")).count();
    }

    private static void check(boolean ok, String what) {
        if (what != null) System.out.println((ok ? "ok     " : "WRONG  ") + what);
        if (!ok) throw new AssertionError(what);
    }
}
