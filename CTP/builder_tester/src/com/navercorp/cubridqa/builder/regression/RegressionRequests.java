package com.navercorp.cubridqa.builder.regression;

import com.navercorp.cubridqa.builder.logging.RequestIds;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The regression requests this Builder holds, and the answers of GET /results, also for requests of
 * an earlier Builder process.
 *
 * <p>The journals have a directory of their own and not the request's log directory: a tester on
 * this host shares that one and deletes it when the request is cancelled.
 */
public final class RegressionRequests {
    private static final Logger LOG = Logger.getLogger(RegressionRequests.class.getName());
    private static final long LEASE_CHECK_MS = 5_000L;
    private static final long TIDY_MS = TimeUnit.HOURS.toMillis(1);
    static final long MAX_WAIT_MS = 30_000L;
    static final long PAGE_BYTES = 8L << 20;
    // A suite's journal is some hundred MB
    private static final long PLAIN_MS = TimeUnit.DAYS.toMillis(3);
    private static final long KEEP_MS = TimeUnit.DAYS.toMillis(14);
    private static final String PLAIN = ".jsonl";
    private static final String PACKED = ".jsonl.gz";
    private static final String KEYS = "keys";

    /** What the Builder does for its regression requests. */
    public interface Host {
        /** Stops a request, waiting or running, and keeps its logs. */
        void cancel(String requestId, String why);

        /** The Builder's record of a request that ended without results, or null. */
        JSONObject endedRequest(String requestId);
    }

    private final Path dir;
    private final long restMs;
    private final Host host;
    private final Map<String, RegressionRequest> held = new ConcurrentHashMap<>();
    /** Held while a journal is packed or unpacked, and while one is read that no request here holds. */
    private final Object packing = new Object();

    /**
     * @param dir    where the journals are; created when the first request comes
     * @param restMs how long a tester that fails again and again gets no case (RegressionRequest)
     */
    public RegressionRequests(File dir, long restMs, Host host) {
        this.dir = dir.toPath();
        this.restMs = restMs;
        this.host = host;
        Thread leases = new Thread(this::watchLeases, "regression-leases");
        leases.setDaemon(true);
        leases.start();
    }

    /** The request this Builder took under the same run and key before, or null. */
    public String known(RegressionOptions options) throws IOException {
        return options == null || options.key.isEmpty() ? null : taskOf(keyFile(options.run, options.key));
    }

    /** The same by the names alone; null too when they are none. */
    public String known(String run, String key) throws IOException {
        return RegressionOptions.isId(run) && RegressionOptions.isId(key) ? taskOf(keyFile(run, key)) : null;
    }

    /**
     * Takes a new request, and notes that id is the request of its run and key, on disk, so it holds over a
     * restart too. Returns null, or the id of the request that was taken under them before: a runner whose
     * answer got lost sends its request again, and that must not run the cases twice.
     */
    public synchronized String take(String id, JSONObject request) throws IOException {
        RegressionOptions options = RegressionOptions.of(request);
        String before = known(options);
        if (before != null) {
            return before;
        }
        accept(id, request);
        if (options.key.isEmpty()) {
            return null;
        }
        // The key comes last: whoever finds it asks for the results of its request
        Path file = keyFile(options.run, options.key);
        Path part = file.resolveSibling(file.getFileName() + ".part");
        try {
            Files.createDirectories(file.getParent());
            Files.write(part, id.getBytes(StandardCharsets.UTF_8));
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            ended(id, "error", "The request's key could not be written: " + e);
            throw e;
        }
        return null;
    }

    /** run and key hold no '~'. */
    private Path keyFile(String run, String key) {
        return dir.resolve(KEYS).resolve(run + "~" + key);
    }

    private static String taskOf(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        String id = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
        return id.isEmpty() ? null : id;     // empty: the host stopped while it was written
    }

    /** Takes a request that was accepted (again); null when it is not a regression request. */
    public RegressionRequest accept(String id, JSONObject request) throws IOException {
        RegressionOptions options = RegressionOptions.of(request);
        if (options == null) {
            return null;
        }
        Files.createDirectories(dir);
        RegressionRequest r = new RegressionRequest(id, options, ResultJournal.open(journalFile(id)), restMs, System.currentTimeMillis());
        held.put(id, r);
        return r;
    }

    /** The regression request with this id, if this Builder holds it. */
    public RegressionRequest get(String id) {
        return held.get(id);
    }

    /** The Builder is done with the request; its journal stays readable. */
    public void ended(String id, String state, String message) {
        RegressionRequest r = held.get(id);
        if (r == null) {
            return;
        }
        r.ended(state, message);
        held.remove(id);
        try {
            r.journal().close();
        } catch (IOException e) {
            LOG.fine("[" + id + "] Closing the journal: " + e.getMessage());
        }
    }

    /** GET /results?taskId=&after=&waitMs= */
    public JSONObject results(Map<String, String> params) throws IOException, InterruptedException {
        String id = RequestIds.require(params.getOrDefault("taskId", ""));
        int after = (int) number(params, "after", 0, Integer.MAX_VALUE);
        long waitMs = number(params, "waitMs", 0, MAX_WAIT_MS);
        RegressionRequest r = held.get(id);
        if (r != null) {
            return r.results(after, waitMs, PAGE_BYTES);
        }
        File file = journalFile(id);
        synchronized (packing) {
            unpack(file);
            if (file.isFile()) {
                try (ResultJournal journal = ResultJournal.open(file)) {
                    String end = journal.endState();
                    ResultJournal.Page page = journal.read(after, PAGE_BYTES);
                    return new JSONObject().put("taskId", id)
                        .put("state", end != null ? end : "interrupted").put("message", journal.endMessage())
                        .put("entries", page.entries).put("next", page.next).put("more", page.more);
                }
            }
        }
        JSONObject record = host.endedRequest(id);
        return new JSONObject().put("taskId", id)
            .put("state", record != null ? record.optString("status", "cancelled") : "not_found")
            .put("message", record != null ? record.optString("message") : "This Builder does not know the request")
            .put("entries", new JSONArray()).put("next", after).put("more", false);
    }

    private static long number(Map<String, String> params, String name, long byDefault, long max) {
        String raw = params.get(name);
        if (raw == null || raw.isEmpty()) {
            return byDefault;
        }
        if (!raw.matches("\\d{1,18}")) {
            throw new IllegalArgumentException(name + " must be a number");
        }
        return Math.min(max, Long.parseLong(raw));
    }

    private File journalFile(String id) {
        return RequestIds.resolveUnder(dir, id + PLAIN).toFile();
    }

    /** Compresses the journals of requests that ended days ago and deletes the old ones, and old keys. */
    public void tidy(long now) {
        File[] keys = dir.resolve(KEYS).toFile().listFiles();
        for (File key : keys == null ? new File[0] : keys) {
            if (now - key.lastModified() > KEEP_MS && !key.delete()) {
                LOG.warning("Cannot delete " + key);
            }
        }
        File[] files = dir.toFile().listFiles();
        for (File file : files == null ? new File[0] : files) {
            String name = file.getName();
            long age = now - file.lastModified();
            try {
                if (name.endsWith(PACKED) && age > KEEP_MS) {
                    Files.delete(file.toPath());
                } else if (name.endsWith(PLAIN) && age > PLAIN_MS
                        && !held.containsKey(name.substring(0, name.length() - PLAIN.length()))) {
                    synchronized (packing) {
                        pack(file);
                    }
                }
            } catch (IOException e) {
                LOG.warning("Tidying up " + file + ": " + e);
            }
        }
    }

    private void pack(File file) throws IOException {
        Path part = dir.resolve(file.getName() + ".part");
        try {
            try (InputStream in = Files.newInputStream(file.toPath());
                 OutputStream out = new GZIPOutputStream(Files.newOutputStream(part))) {
                byte[] buffer = new byte[1 << 16];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                }
            }
            Files.setLastModifiedTime(part, Files.getLastModifiedTime(file.toPath()));
            Files.move(part, dir.resolve(file.getName() + ".gz"), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);     // the disk is full
        }
        Files.delete(file.toPath());
    }

    /** A packed journal that is asked for again; it is packed again days after that. */
    private void unpack(File file) throws IOException {
        Path packed = dir.resolve(file.getName() + ".gz");
        if (file.isFile() || !Files.isRegularFile(packed)) {
            return;
        }
        Path part = dir.resolve(file.getName() + ".part");
        try (InputStream in = new GZIPInputStream(Files.newInputStream(packed))) {
            Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
            Files.move(part, file.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
        Files.delete(packed);
    }

    /**
     * A runner that died, or that QAHome's cancel killed, asks no more: its request must not run for hours. Every
     * hour this thread also tidies up.
     */
    private void watchLeases() {
        long tidied = System.nanoTime();
        while (true) {
            try {
                Thread.sleep(LEASE_CHECK_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (System.nanoTime() - tidied > TimeUnit.MILLISECONDS.toNanos(TIDY_MS)) {
                try {
                    tidy(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    LOG.warning("Tidying up " + dir + ": " + e);
                }
                tidied = System.nanoTime();
            }
            for (RegressionRequest r : held.values()) {
                if (r.leaseOver(System.currentTimeMillis())) {
                    String why = "Nobody asked for the results for " + r.options.leaseMs / 1000 + " s";
                    LOG.warning("[" + r.id + "] " + why + "; the request is cancelled");
                    try {
                        host.cancel(r.id, why);
                    } catch (RuntimeException e) {
                        LOG.warning("[" + r.id + "] Cancelling failed: " + e);
                    }
                }
            }
        }
    }
}
