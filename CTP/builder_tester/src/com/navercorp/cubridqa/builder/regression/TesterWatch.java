package com.navercorp.cubridqa.builder.regression;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/**
 * Finds testers that vanish without a word. When a tester's process dies, its connections close and the
 * Builder knows at once. When its host loses power, is reset or freezes, or the network breaks, nothing
 * comes: the Builder would wait for the case's answer until the read timeout, which is hours, and the runner
 * would give the case up before that.
 *
 * <p>So while a case is at a tester, the tester's /health is asked. The case is lost when no answer came for
 * lostAfterMs, or when another process answers than the one that took the case. Its connection is then
 * closed, and it is a system fault like any other.
 */
public final class TesterWatch implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(TesterWatch.class.getName());
    private static final long LOOK_MS = TimeUnit.SECONDS.toMillis(15);

    /** A tester's /health. */
    public interface Health {
        /** When its process started, in its own words; null when it does not answer. */
        String startedAt(String node);
    }

    /** A case that waits for a tester's answer. */
    public final class Sent implements AutoCloseable {
        private final String node;
        private final long since;
        private final Runnable disconnect;
        private String process;
        private String lost;

        private Sent(String node, String process, long since, Runnable disconnect) {
            this.node = node;
            this.process = process;
            this.since = since;
            this.disconnect = disconnect;
        }

        /** Why its connection was closed; null when it was not. */
        public String lost() {
            synchronized (TesterWatch.this) {
                return lost;
            }
        }

        /** The answer came, or the connection broke by itself. */
        @Override
        public void close() {
            synchronized (TesterWatch.this) {
                sent.remove(this);
            }
        }
    }

    private final Health health;
    private final long lostAfterMs;
    private final LongSupplier clock;
    private final List<Sent> sent = new ArrayList<>();
    private final Map<String, Long> answered = new HashMap<>();
    private final Map<String, String> processes = new HashMap<>();
    private Thread thread;

    public TesterWatch(Health health, long lostAfterMs) {
        this(health, lostAfterMs, () -> System.nanoTime() / 1_000_000L);
    }

    /** @param clock milliseconds that only go forward */
    public TesterWatch(Health health, long lostAfterMs, LongSupplier clock) {
        this.health = health;
        this.lostAfterMs = lostAfterMs;
        this.clock = clock;
    }

    /**
     * Call when the connection for a case is open, before the case goes out. disconnect closes that connection,
     * from another thread. The tester is asked each time: it may have been restarted since the last look.
     */
    public Sent sent(String node, Runnable disconnect) {
        String process = health.startedAt(node);
        synchronized (this) {
            if (process != null) {
                processes.put(node, process);
            }
            Sent s = new Sent(node, processes.get(node), clock.getAsLong(), disconnect);
            sent.add(s);
            return s;
        }
    }

    /** Asks every tester that has a case, and closes the connections of the lost ones. {@link #start} does it all the time. */
    public void look() {
        Set<String> nodes = new LinkedHashSet<>();
        synchronized (this) {
            for (Sent s : sent) {
                nodes.add(s.node);
            }
        }
        for (String node : nodes) {
            String process = health.startedAt(node);
            List<Sent> lost = new ArrayList<>();
            synchronized (this) {
                long now = clock.getAsLong();
                if (process != null) {
                    answered.put(node, now);
                    processes.put(node, process);
                }
                for (Sent s : sent) {
                    if (!s.node.equals(node) || s.lost != null) {
                        continue;
                    }
                    if (process != null) {
                        if (s.process == null) {
                            s.process = process;
                        } else if (!s.process.equals(process)) {
                            s.lost = "tester " + node + " is another process than the one that took the case (started " + process + ")";
                        }
                    } else if (now - Math.max(s.since, answered.getOrDefault(node, s.since)) >= lostAfterMs) {
                        s.lost = "tester " + node + " has not answered for " + lostAfterMs / 1000 + " s";
                    }
                    if (s.lost != null) {
                        lost.add(s);
                    }
                }
            }
            if (!lost.isEmpty()) {
                LOG.warning(lost.get(0).lost + "; " + lost.size() + " case(s) there are lost");
            }
            for (Sent s : lost) {
                disconnect(node, s.disconnect);
            }
        }
    }

    /**
     * Closes a connection to a tester in a thread of its own. Java's disconnect() waits for the thread that reads
     * an answer; when the tester stopped in the middle of it, that one waits until the read timeout, which is hours.
     */
    public static void disconnect(String node, Runnable disconnect) {
        Thread t = new Thread(() -> {
            try {
                disconnect.run();
            } catch (RuntimeException e) {
                LOG.warning("Cannot close the connection to " + node + ": " + e);
            }
        }, "tester-disconnect-" + node);
        t.setDaemon(true);
        t.start();
    }

    public synchronized TesterWatch start(String name) {
        thread = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(Math.min(LOOK_MS, Math.max(100, lostAfterMs / 4)));
                    try {
                        look();
                    } catch (RuntimeException e) {
                        LOG.warning("Looking after the testers failed: " + e);
                    }
                }
            } catch (InterruptedException end) {
                // close()
            }
        }, "tester-watch-" + name);
        thread.setDaemon(true);
        thread.start();
        return this;
    }

    @Override
    public synchronized void close() {
        if (thread != null) {
            thread.interrupt();
        }
    }
}
