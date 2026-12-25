package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.ResultJournal;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** The journal on a disk that is slow and fails: one sync for all who wait, and readers who don't. */
public class ResultJournalTest {

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("result-journal");
        try {
            allWhoWaitAreWrittenTogether(dir);
            aFailureIsEverybodys(dir);
            aWriterThatBreaksOff(dir);
            nothingComesAfterTheEnd(dir);
            manyWritersOnABadDisk(dir);
        } finally {
            for (File f : dir.toFile().listFiles()) f.delete();
            Files.delete(dir);
        }
        System.out.println("ResultJournalTest passed");
    }

    /** A disk whose n-th write waits for held[n], and then does what how[n] says. */
    private static final class Disk {
        final CountDownLatch[] held;
        final String[] how;
        final CountDownLatch there = new CountDownLatch(1);
        final AtomicInteger writes = new AtomicInteger();

        Disk(int waits, String... how) {
            this.how = how;
            held = new CountDownLatch[waits];
            for (int i = 0; i < waits; i++) held[i] = new CountDownLatch(1);
        }

        void put(java.io.RandomAccessFile out, long at, byte[] lines) throws IOException {
            int n = writes.getAndIncrement();
            there.countDown();
            if (n < held.length) {
                try {
                    held[n].await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            out.seek(at);
            out.write(lines);
            String todo = n < how.length ? how[n] : "";
            if (todo.equals("fails")) throw new IOException("Input/output error");
            if (todo.equals("breaks off")) throw new IllegalStateException("not the disk's fault");
        }
    }

    /** An append in a thread of its own: its number, or what it threw. */
    private static final class Append extends Thread {
        final ResultJournal journal;
        final String name;
        volatile int number;
        volatile Throwable thrown;

        Append(ResultJournal journal, String name) {
            this.journal = journal;
            this.name = name;
            setDaemon(true);
            start();
        }

        @Override
        public void run() {
            try {
                if (name.startsWith("end")) journal.end(name, "");
                else number = journal.append(entry(name, 10));
            } catch (Throwable t) {
                thrown = t;
            }
        }

        /** Until it is in the queue. */
        Append waits() throws InterruptedException {
            for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20); System.nanoTime() < until; Thread.sleep(1)) {
                if (getState() == State.WAITING) return this;
            }
            throw new AssertionError(name + " is " + getState());
        }

        Append through() throws InterruptedException {
            join(20_000);
            if (isAlive()) throw new AssertionError(name + " hangs");
            return this;
        }
    }

    private static void allWhoWaitAreWrittenTogether(Path dir) throws Exception {
        File file = dir.resolve("a").toFile();
        Disk disk = new Disk(2);
        ResultJournal j = ResultJournal.open(file, disk::put);
        Append first = new Append(j, "first");
        disk.there.await();
        List<Append> others = new ArrayList<>();
        for (int i = 0; i < 23; i++) others.add(new Append(j, "other " + i).waits());
        AtomicReference<String> seen = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                j.await(0, 20);
                seen.set(j.size() + " " + j.endState() + " " + j.read(0, 1 << 20).entries.length());
            } catch (Exception e) {
                seen.set(e.toString());
            }
        });
        reader.setDaemon(true);
        reader.start();
        reader.join(20_000);
        check("0 null 0".equals(seen.get()), "a reader does not wait for the disk, and sees nothing that is not on it: " + seen.get());
        disk.held[0].countDown();
        check(first.through().number == 1, "the first is through when its own write is");
        j.await(0, 20_000);
        check(j.size() == 1 && others.stream().allMatch(Thread::isAlive), "readers see it, while the others' write goes on");
        disk.held[1].countDown();
        TreeMap<Integer, String> numbers = new TreeMap<>();
        numbers.put(1, "first");
        for (Append a : others) numbers.put(a.through().number, a.name);
        check(disk.writes.get() == 2, "24 results in " + disk.writes + " writes");
        check(numbers.size() == 24 && numbers.lastKey() == 24, "each has a number of its own");
        for (int i = 0; i < 23; i++) check(numbers.get(i + 2).equals("other " + i), null);
        j.close();
        check(names(file).equals(new ArrayList<>(numbers.values())), "and its place in the file, in the order they came");
    }

    private static void aFailureIsEverybodys(Path dir) throws Exception {
        File file = dir.resolve("b").toFile();
        Disk disk = new Disk(1, "", "fails");
        ResultJournal j = ResultJournal.open(file, disk::put);
        Append first = new Append(j, "first");
        disk.there.await();
        List<Append> others = new ArrayList<>();
        for (int i = 0; i < 5; i++) others.add(new Append(j, "other " + i).waits());
        disk.held[0].countDown();
        first.through();
        for (Append a : others) a.through();
        check(others.stream().allMatch(a -> a.thrown instanceof IOException && "Input/output error".equals(a.thrown.getMessage())),
            "a write that fails: everybody in it is told");
        check(j.size() == 1 && file.length() == line("first").length(), "and nothing of it stays in the file");
        check(j.append(entry("again", 10)) == 2, "the next one is written");
        j.close();
        check(names(file).equals(Arrays.asList("first", "again")), "and follows the last good one");
    }

    private static void aWriterThatBreaksOff(Path dir) throws Exception {
        File file = dir.resolve("c").toFile();
        Disk disk = new Disk(1, "", "breaks off");
        ResultJournal j = ResultJournal.open(file, disk::put);
        Append first = new Append(j, "first");
        disk.there.await();
        List<Append> others = new ArrayList<>();
        for (int i = 0; i < 3; i++) others.add(new Append(j, "other " + i).waits());
        disk.held[0].countDown();
        first.through();
        for (Append a : others) a.through();
        check(others.stream().allMatch(a -> a.thrown != null), "a writer that breaks off leaves nobody waiting");
        check(j.append(entry("x", 0)) == 2, "nor the journal without a writer");
        j.close();
        check(names(file).equals(Arrays.asList("first", "x")), "what it left in the file is gone");
    }

    private static void nothingComesAfterTheEnd(Path dir) throws Exception {
        File file = dir.resolve("d").toFile();
        Disk disk = new Disk(1, "", "fails");
        ResultJournal j = ResultJournal.open(file, disk::put);
        Append first = new Append(j, "first");
        disk.there.await();
        Append end = new Append(j, "end 1").waits();
        Append late = new Append(j, "late").waits();
        disk.held[0].countDown();
        first.through();
        check(end.through().thrown instanceof IOException && j.endState() == null, "an end that is not written is none");
        check(late.through().number == 2, "and what waited behind it is added");
        j.close();

        Disk good = new Disk(1);
        ResultJournal again = ResultJournal.open(file, good::put);
        Append third = new Append(again, "third");
        good.there.await();
        Append end2 = new Append(again, "end 2").waits();
        Append end3 = new Append(again, "end 3").waits();
        Append later = new Append(again, "later").waits();
        good.held[0].countDown();
        third.through();
        check(end2.through().thrown == null && end3.through().thrown == null && "end 2".equals(again.endState()), "the first end counts, a second one is no error");
        check(later.through().thrown instanceof IllegalStateException && again.size() == 4, "what waited behind an end is refused");
        again.close();
        check(names(file).equals(Arrays.asList("first", "late", "third", "end 2")), "nor is it in the file");
    }

    private static void manyWritersOnABadDisk(Path dir) throws Exception {
        final int writers = 32;
        final int results = 100;
        File file = dir.resolve("e").toFile();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger onDisk = new AtomicInteger();
        ResultJournal j = ResultJournal.open(file, (out, at, lines) -> {
            writes.incrementAndGet();
            ThreadLocalRandom random = ThreadLocalRandom.current();
            pause(random.nextInt(4));
            int luck = random.nextInt(12);
            if (luck == 0) throw new IOException("nothing written");
            out.seek(at);
            out.write(lines, 0, luck == 1 ? random.nextInt(lines.length) : lines.length);
            pause(random.nextInt(4));
            if (luck <= 2) throw new IOException("not all on the disk");
            int entries = 0;
            for (byte b : lines) if (b == '\n') entries++;
            onDisk.addAndGet(entries);
        });

        Map<Integer, String> added = new ConcurrentHashMap<>();
        Set<String> refused = ConcurrentHashMap.newKeySet();
        List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            String me = "w" + w;
            threads.add(new Thread(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                int last = 0;
                for (int i = 0, attempt = 0; i < results; attempt++) {
                    String name = me + " " + i + " " + attempt;
                    boolean interrupted = random.nextInt(6) == 0;
                    if (interrupted) Thread.currentThread().interrupt();
                    try {
                        int number = j.append(entry(name, random.nextInt(random.nextInt(20) == 0 ? 60_000 : 600)));
                        if (added.putIfAbsent(number, name) != null) wrong.add("two have the number " + number);
                        if (number <= last) wrong.add(name + " has " + number + " after " + last);
                        if (number > onDisk.get()) wrong.add(name + " is through before it is on the disk");
                        last = number;
                        i++;
                    } catch (IOException e) {
                        refused.add(name);
                    }
                    if (Thread.interrupted() != interrupted) wrong.add(name + ": interrupted or not has changed");
                }
            }));
        }
        List<List<String>> read = new ArrayList<>();
        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            List<String> mine = new ArrayList<>();
            read.add(mine);
            readers.add(new Thread(() -> {
                try {
                    boolean ended = false;
                    for (int after = 0; ; ) {
                        j.await(after, 50);
                        ended = j.endState() != null;
                        ResultJournal.Page page = j.read(after, 20_000);
                        if (page.next > onDisk.get()) wrong.add("a reader sees " + page.next + " with " + onDisk + " on the disk");
                        if (page.next - after != page.entries.length()) wrong.add("a page of " + page.entries.length() + " from " + after + " to " + page.next);
                        for (Object e : page.entries) mine.add(name((JSONObject) e));
                        after = page.next;
                        if (ended && !page.more) return;
                    }
                } catch (Exception e) {
                    wrong.add("a reader: " + e);
                }
            }));
        }
        for (Thread t : readers) t.setDaemon(true);   // or a check that fails would wait for them
        for (Thread t : readers) t.start();
        for (Thread t : threads) t.start();
        for (Thread t : threads) t.join();
        check(added.size() == writers * results, added.size() + " results added, " + refused.size() + " times refused, in " + writes + " writes");
        check(writes.get() * 2 < added.size(), "many with one write");
        // two ends and more results, all at once
        threads.clear();
        for (int w = 0; w < 8; w++) {
            String me = w < 2 ? "end " + w : "late " + w;
            threads.add(new Thread(() -> {
                while (true) {
                    try {
                        if (me.startsWith("end")) j.end(me, "");
                        else added.put(j.append(entry(me, 100)), me);
                        return;
                    } catch (IOException e) {
                        // once more
                    } catch (IllegalStateException e) {
                        refused.add(me);
                        return;
                    }
                }
            }));
        }
        for (Thread t : threads) t.start();
        for (Thread t : threads) t.join();
        for (Thread t : readers) t.join();
        j.close();
        check(wrong.isEmpty(), "numbers, readers and interrupts are right " + wrong.subList(0, Math.min(5, wrong.size())));
        List<String> all = names(file);
        String end = all.remove(all.size() - 1);
        check(end.startsWith("end ") && all.stream().noneMatch(n -> n.startsWith("end ")), "one end, and nothing after it: " + end);
        check(all.equals(new ArrayList<>(new TreeMap<>(added).values())), "the file has every result that was added, once and at its number");
        check(Collections.disjoint(all, refused), "and none that was refused");
        all.add(end);
        for (List<String> mine : read) check(mine.equals(all), "a reader has read the same");
    }

    // ------------------------------------------------------------------ tools

    private static JSONObject entry(String name, int size) {
        char[] text = new char[size];
        Arrays.fill(text, 'x');
        return new JSONObject().put("test", name).put("text", new String(text));
    }

    private static String line(String name) {
        return entry(name, 10) + "\n";
    }

    private static String name(JSONObject entry) {
        return entry.has("end") ? entry.getString("end") : entry.optString("test", String.valueOf(entry));
    }

    /** What a Builder that starts again finds in the file. */
    private static List<String> names(File file) throws IOException {
        List<String> names = new ArrayList<>();
        try (ResultJournal j = ResultJournal.open(file)) {
            JSONArray all = j.read(0, Long.MAX_VALUE).entries;
            for (int i = 0; i < all.length(); i++) names.add(name(all.getJSONObject(i)));
            if (names.size() != j.size()) throw new AssertionError(names.size() + " of " + j.size());
        }
        return names;
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void check(boolean ok, String what) {
        if (what != null) System.out.println((ok ? "ok     " : "WRONG  ") + what);
        if (!ok) throw new AssertionError(what);
    }
}
