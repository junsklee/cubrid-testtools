package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.logging.BackgroundLog;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/** The log of the Builder and the tester goes on when its file does not: nobody who logs waits, and nothing is lost by it. */
public class BackgroundLogTest {
    private static final Logger LOG = Logger.getLogger("background-log-test");
    private static int checks;

    /** A file that hangs until it is released, and can be full. */
    private static final class Disk extends OutputStream {
        final ByteArrayOutputStream file = new ByteArrayOutputStream();
        volatile CountDownLatch hangs = new CountDownLatch(0);
        final java.util.concurrent.Semaphore writes = new java.util.concurrent.Semaphore(0);
        volatile boolean full;
        volatile boolean noMemory;

        @Override
        public void write(int b) {
            throw new IllegalStateException("no single bytes");
        }

        @Override
        public void write(byte[] b, int from, int n) throws IOException {
            writes.release();
            try {
                hangs.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            if (full) throw new IOException("No space left on device");
            if (noMemory) throw new OutOfMemoryError("for the test");
            synchronized (file) {
                file.write(b, from, n);
            }
        }

        List<String> lines() {
            synchronized (file) {
                return file.size() == 0 ? new ArrayList<>() : Arrays.asList(file.toString().split("\n"));
            }
        }
    }

    private static final Formatter PLAIN = new Formatter() {
        @Override
        public String format(LogRecord r) {
            return r.getMessage() + "\n";
        }
    };

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            BackgroundLog.install();
            for (int i = 1; i <= 20_000; i++) LOG.info("line " + i);
            System.exit(7);
        }
        LOG.setUseParentHandlers(false);

        // as the console was: the same text, the caller's name in it
        Disk disk = new Disk();
        BackgroundLog log = new BackgroundLog(disk, new SimpleFormatter(), Level.INFO);
        LOG.addHandler(log);
        LOG.setLevel(Level.ALL);
        LOG.info("a word");
        LOG.fine("not at this level");
        log.flush();
        check(disk.lines().size() == 2 && disk.lines().get(0).contains("BackgroundLogTest main") && disk.lines().get(1).endsWith("a word"), "its text: " + disk.lines());
        LOG.removeHandler(log);

        // the disk hangs
        disk = new Disk();
        disk.hangs = new CountDownLatch(1);
        BackgroundLog slow = new BackgroundLog(disk, PLAIN, Level.INFO);
        LOG.addHandler(slow);
        List<Thread> threads = new ArrayList<>();
        long start = System.nanoTime();
        for (int t = 0; t < 8; t++) {
            String name = "t" + t;
            Thread thread = new Thread(() -> {
                for (int i = 0; i < 5000; i++) LOG.info(name + " " + i);
            });
            threads.add(thread);
            thread.start();
        }
        for (Thread t : threads) t.join(20_000);
        long ms = (System.nanoTime() - start) / 1_000_000;
        check(ms < 10_000 && disk.lines().isEmpty(), "40,000 lines of 8 threads while nothing can be written: " + ms + " ms");
        disk.hangs.countDown();
        slow.close();
        List<String> lines = disk.lines();
        int[] next = new int[8];
        for (String l : lines) {
            int t = l.charAt(1) - '0';
            if (!l.equals("t" + t + " " + next[t]++)) check(false, "out of order: " + l);
        }
        check(lines.size() == 40_000, "then all of them are written, each thread's in their order: " + lines.size());

        // for too long
        BackgroundLog.Writer writer = new BackgroundLog.Writer(disk, 1000);
        writer.start();
        LOG.removeHandler(slow);
        BackgroundLog small = new BackgroundLog(writer, PLAIN, Level.INFO);
        LOG.addHandler(small);
        disk.file.reset();
        disk.hangs = new CountDownLatch(1);
        disk.writes.drainPermits();
        LOG.info("line 100!");   // 10 bytes each
        disk.writes.acquire();
        for (int i = 101; i < 600; i++) LOG.info("line " + i + "!");
        check(!writer.await(50), "it hangs");
        disk.hangs.countDown();
        check(writer.await(5_000), "it does not any more");
        LOG.info("after it");
        small.flush();
        lines = disk.lines();
        check(lines.size() == 102 && lines.get(99).equals("line 199!") && lines.get(101).equals("after it"), "what there is room for: " + lines.size());
        check(lines.get(100).equals("WARNING: 400 lines are missing here, the disk was too slow for them"), "and a word about the rest: " + lines.get(100));

        // a full disk
        disk.full = true;
        LOG.info("lost");
        small.flush();
        disk.full = false;
        LOG.info("room again");
        small.flush();
        check(disk.lines().get(102).equals("room again"), "it goes on when there is room again: " + disk.lines().get(102));
        disk.noMemory = true;
        LOG.info("lost, too");
        small.flush();
        disk.noMemory = false;
        LOG.info("memory again");
        small.flush();
        check(disk.lines().size() == 104 && disk.lines().get(103).equals("memory again"), "and after an error of the JVM: " + disk.lines().size());
        LOG.removeHandler(small);

        // the end of a process
        Process p = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-Djava.util.logging.SimpleFormatter.format=%5$s%n",
            "-cp", System.getProperty("java.class.path"), BackgroundLogTest.class.getName(), "child").redirectErrorStream(true).start();
        int n = 0;
        String last = "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            for (String l; (l = r.readLine()) != null; last = l) n++;
        }
        check(p.waitFor() == 7 && n == 20_000 && last.equals("line 20000"), "the last lines of a process that exits: " + n + ", " + last);
        System.out.println("BackgroundLogTest: " + checks + " checks passed");
        System.exit(0);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
        System.out.println("  ok  " + what);
    }
}
