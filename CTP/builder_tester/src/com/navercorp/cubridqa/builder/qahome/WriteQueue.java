package com.navercorp.cubridqa.builder.qahome;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.logging.Logger;

/**
 * Writes to QAHome's database one after the other in a thread of its own, and repeats what fails, so a
 * database that is away for a while neither stops the run nor loses a row.
 *
 * <p>A write that keeps failing while the database answers other statements (a value the table does not
 * take) is set aside, so it does not hold up the rest. It is tried again when the queue is empty and
 * stays in {@link #failed} if that does not help.
 */
public final class WriteQueue implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(WriteQueue.class.getName());
    /** Tries of one write before it counts as its own problem and not the database's. */
    private static final int TRIES = 5;
    private static final long MAX_WAIT_MS = 60_000L;

    /** One write. Must be repeatable. */
    public interface Write {
        /** @param failures how often this write has failed while the database answered otherwise, and last with what */
        void run(int failures, SQLException last) throws SQLException;
    }

    /** Whether the database answers. */
    public interface Probe {
        void check() throws SQLException;
    }

    private static final class Item {
        final String what;
        final Write write;
        /** Failures while the database answered other statements: this write's own. */
        int failures;
        /** All failures, those while the database was away too. */
        int tries;
        SQLException last;

        Item(String what, Write write) {
            this.what = what;
            this.write = write;
        }
    }

    private final Probe probe;
    private final long firstWaitMs;
    private final Deque<Item> queue = new ArrayDeque<>();
    private final List<Item> aside = new ArrayList<>();
    private final Thread thread;
    private boolean closed;
    private boolean busy;
    private long troubleSince;
    private String trouble;

    public WriteQueue(Probe probe) {
        this(probe, 2_000L);
    }

    /** @param firstWaitMs wait after a first failure; it doubles up to a minute */
    public WriteQueue(Probe probe, long firstWaitMs) {
        this.probe = probe;
        this.firstWaitMs = firstWaitMs;
        this.thread = new Thread(this::work, "qahome-writer");
        thread.setDaemon(true);
        thread.start();
    }

    /** @param what the write in words, for the log and the report */
    public synchronized void add(String what, Write write) {
        queue.add(new Item(what, write));
        notifyAll();
    }

    /** Writes that wait, including the one at work and those set aside. */
    public synchronized int pending() {
        return queue.size() + aside.size() + (busy ? 1 : 0);
    }

    /** Null when writing works, else since when and why it does not. */
    public synchronized String trouble() {
        return trouble == null ? null
                : "for " + (System.currentTimeMillis() - troubleSince) / 1000 + " s: " + trouble;
    }

    /** Writes given up on, in words. Only complete after {@link #drain}. */
    public synchronized List<String> failed() {
        List<String> out = new ArrayList<>();
        for (Item item : aside) {
            out.add(item.what + ": " + item.last.getMessage());
        }
        return out;
    }

    /**
     * Waits until everything is written, then gives the writes set aside one more chance.
     *
     * @return whether nothing waits any more, apart from {@link #failed}
     */
    public boolean drain(long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        if (!awaitEmpty(end)) {
            return false;
        }
        synchronized (this) {
            for (Item item : aside) {
                item.failures = TRIES - 1;
                queue.add(item);
            }
            aside.clear();
            notifyAll();
        }
        return awaitEmpty(end);
    }

    private synchronized boolean awaitEmpty(long end) throws InterruptedException {
        while (!queue.isEmpty() || busy) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) {
                return false;
            }
            wait(Math.min(left, 1_000L));
        }
        return true;
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        thread.interrupt();
    }

    private void work() {
        while (true) {
            Item item;
            synchronized (this) {
                while (queue.isEmpty() && !closed) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        // closed is looked at next
                    }
                }
                if (closed) {
                    return;
                }
                item = queue.poll();
                busy = true;
            }
            boolean keep = !attempt(item);
            synchronized (this) {
                if (keep) {
                    queue.addFirst(item);
                }
                busy = false;
                notifyAll();
            }
            if (keep) {
                pause(item.tries);
            }
        }
    }

    /** @return whether the item is dealt with: written, or set aside */
    private boolean attempt(Item item) {
        try {
            item.write.run(item.failures, item.last);
            if (item.tries > 0) {
                LOG.info("written after " + item.tries + " failures: " + item.what);
            }
            noTrouble();
            return true;
        } catch (SQLException e) {
            failed(item, e);
        } catch (RuntimeException e) {
            failed(item, new SQLException(e.toString(), e));
        }
        try {
            probe.check();
        } catch (SQLException e) {
            return false;       // the database is away: this write is not to blame
        }
        if (++item.failures < TRIES) {
            return false;
        }
        LOG.severe("set aside, the database refuses it: " + item.what + ": " + item.last.getMessage());
        synchronized (this) {
            aside.add(item);
        }
        noTrouble();
        return true;
    }

    private synchronized void failed(Item item, SQLException e) {
        item.tries++;
        item.last = e;
        if (trouble == null) {
            troubleSince = System.currentTimeMillis();
        }
        trouble = e.getMessage();
        LOG.warning("write failed (" + item.tries + "): " + item.what + ": " + e.getMessage());
    }

    private synchronized void noTrouble() {
        trouble = null;
    }

    private void pause(int failures) {
        long ms = Math.min(MAX_WAIT_MS, firstWaitMs << Math.min(failures - 1, 10));
        synchronized (this) {
            long end = System.currentTimeMillis() + ms;
            while (!closed && System.currentTimeMillis() < end) {
                try {
                    wait(Math.max(1, end - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    // closed is looked at next
                }
            }
        }
    }
}
