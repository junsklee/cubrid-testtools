package com.navercorp.cubridqa.builder.regression;

import org.json.JSONObject;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/**
 * How fast the disk under the cases answers (docs/QAHOME_REGRESSION.md, section 6). Every few seconds a thread writes
 * 4 KB to a file in the tester's work directory and waits until the disk has it. The times are used in four ways:
 *
 * <ul>
 * <li>{@link #problem}: a write that fails, or waits for {@code stallMs} or longer. The tester is not usable then.
 * <li>{@link #holds}: the median of the last {@link #KEPT} times is {@code slowMs} or more. The tester then starts no
 *     new regression case while {@code floor} tests run: fewer cases at once each get more of a slow disk. For a failed
 *     case that runs once more, alone, {@code aloneSlowMs} is too slow already, for its next failure is recorded: it
 *     waits until the disk is fast again, but not longer than {@code aloneWaitMs} after it turned slow.
 * <li>{@link #maxMsSince}: the longest wait while a case ran. A failure during a stall says nothing about the product.
 * <li>{@link #slowTotalMs}: for how long the disk was too slow for a run alone, which may be why a case took too long.
 * </ul>
 */
public final class DiskProbe {
    static final int KEPT = 12;
    private static final int BLOCK = 4096;
    private static final int BLOCKS = 16;
    private static final Logger LOG = Logger.getLogger(DiskProbe.class.getName());

    /** One synced write; the tests give their own. */
    public interface Write {
        void run(int n) throws IOException;
    }

    private final Write write;
    private final String where;
    private final long intervalMs;
    private final long slowMs;
    private final long stallMs;
    private final int floor;
    private final long aloneSlowMs;
    private final long aloneWaitMs;
    private final LongSupplier nanos;

    /** {end, ms} of the last writes, oldest first. */
    private final Deque<long[]> times = new ArrayDeque<>();
    private boolean writing;
    private long writingSince;
    /** The end of the last write, and how long the disk had been too slow for a run alone by then. */
    private long lastEnd;
    private long slowNanos;
    private String failure;
    private int count;
    /** A period in which cases had to wait: from the first that did until the disk is fast again. */
    private boolean paused;
    private long pausedSince;
    /** The limit of the case that had to wait first. */
    private long pauseLimitMs;
    /** Too slow for a run alone, and since when. */
    private boolean wasSlow;
    private long slowSince;
    private long pauses;
    private long pausedMs;

    public DiskProbe(Path file, long intervalMs, long slowMs, long stallMs, int floor, long aloneSlowMs, long aloneWaitMs) {
        this(n -> writeSynced(file, n), String.valueOf(file.getParent()), intervalMs, slowMs, stallMs, floor, aloneSlowMs, aloneWaitMs, System::nanoTime);
    }

    public DiskProbe(Write write, String where, long intervalMs, long slowMs, long stallMs, int floor, long aloneSlowMs, long aloneWaitMs,
                     LongSupplier nanos) {
        this.write = write;
        this.where = where;
        this.intervalMs = intervalMs;
        this.slowMs = slowMs;
        this.stallMs = stallMs;
        this.floor = Math.max(1, floor);
        this.aloneSlowMs = Math.min(slowMs, aloneSlowMs);   // what is too slow for a suite is too slow for a run alone
        this.aloneWaitMs = aloneWaitMs;
        this.nanos = nanos;
    }

    private static void writeSynced(Path file, int n) throws IOException {
        byte[] block = new byte[BLOCK];
        Arrays.fill(block, (byte) n);
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
            f.seek((long) (n % BLOCKS) * BLOCK);
            f.write(block);
            f.getFD().sync();
        }
    }

    public void start() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    probe();
                } catch (Throwable e) {
                    // no memory for a moment: the next one comes
                }
                try {
                    Thread.sleep(intervalMs);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "disk-probe");
        t.setDaemon(true);
        t.start();
    }

    /** One write. It can take as long as the disk wants; the others see how long it has been waiting. */
    public void probe() {
        long began;
        int n;
        synchronized (this) {
            began = writingSince = nanos.getAsLong();
            writing = true;
            n = count++;
        }
        String wrong = null;
        try {
            write.run(n);
        } catch (Throwable e) {   // an Error too, or the disk would seem to hang for ever
            wrong = "a 4 KB write to " + where + " failed: " + e.getMessage();
        }
        synchronized (this) {
            long end = nanos.getAsLong();
            slowNanos += slowSinceLastEnd(end);
            lastEnd = end;
            writing = false;
            failure = wrong;
            if (wrong == null) {
                times.addLast(new long[] {end, (end - began) / 1_000_000L});
                while (times.size() > KEPT) times.removeFirst();
            }
            noteSlow();
            if (paused && medianMs() < pauseLimitMs) resume(end, "the disk is fast again");
        }
    }

    private void resume(long at, String what) {
        paused = false;
        pausedMs += (at - pausedSince) / 1_000_000L;
        LOG.warning("[DiskProbe] " + what + " after " + (at - pausedSince) / 1_000_000_000L + " s: a synced 4 KB write takes " + medianMs() + " ms");
    }

    private long waitingMs() {
        return writing ? (nanos.getAsLong() - writingSince) / 1_000_000L : 0;
    }

    /** The median of the last times in ms; -1 before the third. A write that waits longer than it counts as one of them. */
    public synchronized long medianMs() {
        long median = medianOfTimes();
        return median >= 0 && waitingMs() > stallMs ? Math.max(median, waitingMs()) : median;
    }

    private long medianOfTimes() {
        long[] ms = new long[times.size()];
        int i = 0;
        for (long[] t : times) ms[i++] = t[1];
        if (ms.length < 3) return -1;
        Arrays.sort(ms);
        return ms[ms.length / 2];
    }

    /**
     * For how many ms since the tester started the disk was too slow for a run alone: by the median, or because a write
     * had been waiting that long already.
     */
    public synchronized long slowTotalMs() {
        return (slowNanos + slowSinceLastEnd(nanos.getAsLong())) / 1_000_000L;
    }

    private long slowSinceLastEnd(long now) {
        if (medianOfTimes() >= aloneSlowMs) return now - lastEnd;
        return writing ? Math.max(0, now - writingSince - aloneSlowMs * 1_000_000L) : 0;
    }

    /** The longest write since then (System.nanoTime), one that waits now included; 0 when none ended or waits. */
    public synchronized long maxMsSince(long since) {
        long max = 0;
        for (long[] t : times) {
            if (t[0] - since > 0) max = Math.max(max, Math.min(t[1], (t[0] - since) / 1_000_000L));
        }
        if (writing) {
            long from = writingSince - since > 0 ? writingSince : since;
            max = Math.max(max, (nanos.getAsLong() - from) / 1_000_000L);
        }
        return max;
    }

    /** Whether a write has been waiting for so long that the disk counts as hanging. */
    public synchronized boolean hangs() {
        return waitingMs() >= stallMs;
    }

    /** Why the disk cannot be used now, or null. */
    public synchronized String problem() {
        return hangs() ? "a synced 4 KB write to " + where + " has been waiting for " + waitingMs() / 1000 + " s" : failure;
    }

    public synchronized boolean slow() {
        return medianMs() >= slowMs;
    }

    /** Whether a run alone waits, for its failure would be recorded. */
    public synchronized boolean slowForAlone() {
        return medianMs() >= aloneSlowMs;
    }

    /** Notes when the disk turned too slow for a run alone; for how many ms it has been, 0 when it is not. */
    private long noteSlow() {
        boolean slow = slowForAlone();
        if (slow && !wasSlow) slowSince = nanos.getAsLong();
        wasSlow = slow;
        return slow ? (nanos.getAsLong() - slowSince) / 1_000_000L : 0;
    }

    /**
     * Whether the tester waits with its next regression case, while this many tests run.
     *
     * @param alone a case that failed before and runs once more, alone
     */
    public synchronized boolean holds(int running, String testKey, boolean alone) {
        long slowFor = noteSlow();
        boolean quiet = alone && wasSlow && slowFor < aloneWaitMs;
        boolean hold = quiet || slow() && running >= floor;
        if (hold && !paused) {
            paused = true;
            pausedSince = nanos.getAsLong();
            pauseLimitMs = quiet ? aloneSlowMs : slowMs;
            pauses++;
            LOG.warning("[DiskProbe] the disk is slow: a synced 4 KB write to " + where + " takes " + medianMs() + " ms (limit " + pauseLimitMs + "). "
                + running + " tests run; " + testKey + (quiet ? ", which runs alone, waits until it is fast again, at most " + aloneWaitMs / 60_000L + " min"
                    : " and the regression cases after it wait until fewer than " + floor + " do"));
        } else if (paused && !hold && alone && !slow()) {
            resume(nanos.getAsLong(), testKey + ", which runs alone, starts all the same");   // the disk may stay like this for hours
        }
        return hold;
    }

    /** For /health. */
    public synchronized JSONObject health() {
        String p = problem();
        long max = 0;
        for (long[] t : times) max = Math.max(max, t[1]);
        return new JSONObject()
            .put("ok", p == null)
            .put("problem", p == null ? "" : p)
            .put("slow", slow())
            .put("slowForAlone", slowForAlone())
            .put("holdsAlone", slowForAlone() && (!wasSlow || nanos.getAsLong() - slowSince < aloneWaitMs * 1_000_000L))
            .put("syncMs", medianMs())
            .put("syncMaxMs", Math.max(max, waitingMs()))
            .put("slowMs", slowMs)
            .put("pauses", pauses)
            .put("pausedMs", pausedMs + (paused ? (nanos.getAsLong() - pausedSince) / 1_000_000L : 0));
    }
}
