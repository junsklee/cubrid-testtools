package com.navercorp.cubridqa.builder.regression;

import com.navercorp.cubridqa.builder.BuildStamp;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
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
 * <p>So while a case is at a tester, the tester is asked since when it runs. The case is lost when another process
 * answers than the one that took it, or when the tester takes no connection for lostAfterMs. A tester that takes the
 * connection and gives no answer, or says that its disk hangs, is there, but stands still: later it goes on with its
 * cases, and their results are good. They are lost only after silentAfterMs. The connection of a lost case is closed,
 * and it is a system fault like any other.
 *
 * <p>A connection can die alone: a router on the way forgets it, and the tester's answer goes nowhere. A tester that sends signs
 * of life on it ({@link Sent#beats}) tells: when none has come for {@value #DEAD_BEATS} times their interval, although the tester
 * answers all that time, the case is lost too.
 */
public final class TesterWatch implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(TesterWatch.class.getName());
    private static final long LOOK_MS = TimeUnit.SECONDS.toMillis(15);
    private static final int DEAD_BEATS = 10;

    /** What {@link Health} says of a tester that takes the connection and gives no answer. */
    public static final String SILENT = "";
    /** What it says of one that answers, but whose disk hangs: its cases stand still. */
    public static final String DISK_HANGS = "the disk hangs";

    /** Asks a tester for a sign of life. */
    public interface Health {
        /** When its process started, in its own words; {@link #SILENT}; {@link #DISK_HANGS}; null when it takes no connection. */
        String startedAt(String node);
    }

    /** A case that waits for a tester's answer. */
    public final class Sent implements AutoCloseable {
        private final String node;
        private final long since;
        private final Runnable disconnect;
        private String process;
        private String lost;
        private long beatMs;
        private long heard;
        private long doubted = -1;

        private Sent(String node, String process, long since, Runnable disconnect) {
            this.node = node;
            this.process = process;
            this.since = since;
            this.disconnect = disconnect;
        }

        /** The tester has said that a sign of life comes this often until the answer. */
        public void beats(long everyMs) {
            synchronized (TesterWatch.this) {
                beatMs = everyMs;
                heard = clock.getAsLong();
            }
        }

        /** Something came on the connection. */
        public void heard() {
            synchronized (TesterWatch.this) {
                heard = clock.getAsLong();
            }
        }

        /** Whether the connection is dead, at a look at which the tester answered. True at the second look only: when the Builder itself stood still, what came meanwhile is read first. */
        private boolean dead(long now, long answersSince) {
            if (beatMs <= 0 || now - Math.max(heard, answersSince) < DEAD_BEATS * beatMs) return false;
            boolean again = doubted == heard;
            doubted = heard;
            return again;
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
    private final long silentAfterMs;
    private final LongSupplier clock;
    private final List<Sent> sent = new ArrayList<>();
    private final Map<String, Long> answered = new HashMap<>();
    private final Map<String, Long> answersSince = new HashMap<>();   // without a look in between at which it did not
    private final Map<String, String> processes = new HashMap<>();
    // Testers that stand still, and how that shows. They stay here until they answer: a process that stands still does not
    // empty its queue of connections, and once that is full it looks like a host that is gone
    private final Map<String, String> silent = new HashMap<>();
    private Thread thread;

    public TesterWatch(Health health, long lostAfterMs, long silentAfterMs) {
        this(health, lostAfterMs, silentAfterMs, () -> System.nanoTime() / 1_000_000L);
    }

    /** @param clock milliseconds that only go forward */
    public TesterWatch(Health health, long lostAfterMs, long silentAfterMs, LongSupplier clock) {
        this.health = health;
        this.lostAfterMs = lostAfterMs;
        this.silentAfterMs = silentAfterMs;
        this.clock = clock;
    }

    /**
     * Call when the connection for a case is open, before the case goes out. disconnect closes that connection,
     * from another thread. The tester is asked each time: it may have been restarted since the last look.
     */
    public Sent sent(String node, Runnable disconnect) {
        String said = health.startedAt(node);
        synchronized (this) {
            process(node, said);
            Sent s = new Sent(node, processes.get(node), clock.getAsLong(), disconnect);
            sent.add(s);
            return s;
        }
    }

    /** The answer of the tester at node ("host:port"), for {@link Health}. */
    public static String startedAt(String node, int connectMs, int answerMs) {
        try (Socket s = new Socket()) {
            // apart from the question: Java may ask on a connection from earlier, and a host that is gone leaves those open
            URL url = new URL("http://" + node);
            s.connect(new InetSocketAddress(url.getHost(), url.getPort()), connectMs);
        } catch (IOException | RuntimeException noConnection) {
            return null;
        }
        try {
            JSONObject said = get("http://" + node + "/alive", connectMs, answerMs);
            if (said == null) {   // an older tester
                JSONObject health = get("http://" + node + "/health", connectMs, answerMs);
                said = health == null ? null : health.optJSONObject("code");
            }
            if (said == null) return BuildStamp.UNKNOWN;
            return said.optBoolean("diskHangs") ? DISK_HANGS : said.optString("startedAt", BuildStamp.UNKNOWN);
        } catch (IOException | RuntimeException noAnswer) {
            return SILENT;
        }
    }

    /** null: there is no such page. */
    private static JSONObject get(String url, int connectMs, int answerMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(answerMs);
            int code = conn.getResponseCode();
            if (code == 404) return null;
            if (code != 200) throw new IOException("HTTP " + code);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    body.write(buffer, 0, n);
                }
            }
            return new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            conn.disconnect();
        }
    }

    /** Keeps what a tester said; the process that answered, or null. */
    private String process(String node, String said) {
        if (SILENT.equals(said) || DISK_HANGS.equals(said)) {
            silent.put(node, SILENT.equals(said) ? " takes connections, but has not answered" : "'s disk has taken no write");
            return null;
        }
        if (said != null) {
            silent.remove(node);
            processes.put(node, said);
        }
        return said;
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
            String said = health.startedAt(node);
            List<Sent> lost = new ArrayList<>();
            synchronized (this) {
                long now = clock.getAsLong();
                String process = process(node, said);
                if (process != null) {
                    answered.put(node, now);
                    answersSince.putIfAbsent(node, now);
                } else {
                    answersSince.remove(node);
                }
                String still = silent.get(node);
                long limit = still == null ? lostAfterMs : silentAfterMs;
                for (Sent s : sent) {
                    if (!s.node.equals(node) || s.lost != null) {
                        continue;
                    }
                    if (process != null) {
                        if (s.process == null) {
                            s.process = process;
                        } else if (!s.process.equals(process)) {
                            s.lost = "tester " + node + " is another process than the one that took the case (started " + process + ")";
                        } else if (s.dead(now, answersSince.get(node))) {
                            s.lost = "tester " + node + " answers, but the connection of the case is dead: no sign of life on it for " + (now - s.heard) / 1000 + " s";
                        }
                    } else if (now - Math.max(s.since, answered.getOrDefault(node, s.since)) >= limit) {
                        s.lost = "tester " + node + (still == null ? " has not answered" : still) + " for " + limit / 1000 + " s";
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
     * Closes a connection, also while another thread reads an answer from it. Java's disconnect() waits for that thread, and
     * when the tester stopped in the middle of the answer, that one waits until the read timeout, which is hours. So its socket
     * goes first, which Java 8 gives only this way; where there is no such way, disconnect() has to do.
     */
    public static void close(HttpURLConnection conn) {
        try {
            Field field = Class.forName("sun.net.www.protocol.http.HttpURLConnection").getDeclaredField("http");
            field.setAccessible(true);
            Object client = field.get(conn);
            if (client != null) {
                client.getClass().getMethod("setDoNotRetry", boolean.class).invoke(client, true);   // or it sends the case again
                client.getClass().getMethod("closeServer").invoke(client);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.warning("Cannot close the socket of " + conn.getURL() + ": " + e);
        }
        conn.disconnect();
    }

    /** Closes a connection to a tester in a thread of its own: it may have to wait for another thread, see {@link #close}. */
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
                    Thread.sleep(Math.min(LOOK_MS, Math.max(100, Math.min(lostAfterMs, silentAfterMs) / 4)));
                    try {
                        look();
                    } catch (Throwable e) {   // an Error too, as "unable to create new native thread": the next look comes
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
