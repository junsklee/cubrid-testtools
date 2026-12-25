package com.navercorp.cubridqa.builder.regression;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.ToIntFunction;
import java.util.logging.Logger;

/**
 * A regression request this Builder runs: its journal, how many of its cases a tester may take now,
 * and when its runner last asked for results. It knows nothing of verdicts, only whether a tester
 * did its job.
 */
public final class RegressionRequest {
    private static final Logger LOG = Logger.getLogger(RegressionRequest.class.getName());

    /** Set in a tester's answer when its host was not healthy; without an answer there is no object at all. */
    public static final String FAULT = "fault";
    /** A tester that failed this often in a row gets no case for a while: it would swallow the suite. */
    static final int FAULTS_TO_REST = 3;
    /** After its rest it gets so many at a time until one of them has a result. */
    static final int CASES_TO_TRY = 3;
    /**
     * A tester spoils cases when so many times as many fail there as on the others, and chance does that this rarely (it is asked at
     * every failure); with so many cases of the others to compare it with, and so many failures.
     */
    static final double SPOILS_TIMES = 4, SPOILS_CHANCE = 1e-7;
    static final int SPOILS_COMPARED = 30, SPOILS_FAILED = 8;
    /** How long a result waits for a journal that cannot be written (disk full). */
    private static final long JOURNAL_PATIENCE_MS = TimeUnit.MINUTES.toMillis(10);

    private static final class Node {
        int faultsCounted;
        int faultsInRow;
        long restsUntil;
        int results;
        int faults;
        /** Cases that went there and of which the tester has not said that they are over. */
        int running;
        /** Results that are no fault, and those of them that are no pass. */
        int verdicts;
        int failed;
        /** Clearly more cases fail there than on the others, and the numbers: it rests, and then it gets a few to try. */
        String spoils;
        /** Cases in a row that passed since that rest. */
        int passed;
    }

    public final String id;
    public final RegressionOptions options;
    private final ResultJournal journal;
    private final long restMs;
    private final Map<String, Node> nodes = new HashMap<>();
    /** Cases that no tester has got yet; -1: they are not known yet. */
    private int waiting = -1;
    private long refusableMs, lastSent;
    private volatile long lastAsked;
    private volatile boolean running;
    // set once: how a request that is being taken down will end, and why
    private volatile String[] stopping;

    /** @param restMs how long a tester rests after {@link #FAULTS_TO_REST} system faults in a row */
    public RegressionRequest(String id, RegressionOptions options, ResultJournal journal, long restMs, long now) {
        this.id = id;
        this.options = options;
        this.journal = journal;
        this.restMs = restMs;
        this.lastAsked = now;
    }

    public ResultJournal journal() {
        return journal;
    }

    // ------------------------------------------------------------------ scheduling

    /**
     * Whether node may take one more case, with {@code held} of this request there now. A tester
     * that rests gets nothing; after its rest it gets a few cases to prove itself.
     */
    public synchronized boolean admits(String node, int held, long now) {
        if (options.maxPerTester > 0 && held >= options.maxPerTester) {
            return false;
        }
        Node n = nodes.get(node);
        return n == null || n.faultsInRow < FAULTS_TO_REST && n.spoils == null || (now >= n.restsUntil && held < CASES_TO_TRY);
    }

    /** Whether node gets no case now however few it has. */
    public synchronized boolean rests(String node, long now) {
        return !admits(node, 0, now);
    }

    /**
     * Whether node gets no case now, for one with a quicker disk takes tests and does not rest: its next free place is for the case.
     * So it is for cases that run alone, and where the request asks for it. While there is none, a slow disk is better than none.
     * How many tests the quicker one has must not matter: the testers are looked at one after the other, and a test can end in between.
     *
     * @param slowDisk {@link com.navercorp.cubridqa.builder.scheduler.NodeSnapshot#getSlowDisk}
     */
    public boolean leftToQuicker(String node, Collection<String> nodes, ToIntFunction<String> slowDisk, long now) {
        if (!options.alone() && !options.quickDiskFirst) return false;
        int own = slowDisk.applyAsInt(node);
        return own > 0 && nodes.stream().anyMatch(n -> slowDisk.applyAsInt(n) < own && admits(n, 0, now));
    }

    /**
     * The request's cases are ready to go to these testers. A case goes to a tester once: when none waits any more, a tester
     * without one gets none from this request, and its runner may use it for something else. With regression_scheduling=fleet a tester
     * can refuse a case, and then it does go to another: so one that went out less than refusableMs ago counts as waiting.
     */
    public synchronized void offered(int cases, Collection<String> testers, long refusableMs) {
        waiting = cases;
        this.refusableMs = refusableMs;
        for (String node : testers) nodes.computeIfAbsent(node, k -> new Node());
    }

    /** A case goes to node now. {@link #finished} wants the number back: how many faults of the tester had counted by then. */
    public synchronized int sent(String node) {
        Node n = nodes.computeIfAbsent(node, k -> new Node());
        n.running++;
        if (waiting > 0) waiting--;
        lastSent = System.currentTimeMillis();
        return n.faultsCounted;
    }

    /** node did not start the case that went there: it waits again. */
    public synchronized void refused(String node) {
        Node n = nodes.get(node);
        n.running = Math.max(0, n.running - 1);
        if (waiting >= 0) waiting++;
    }

    /** Whether result comes from a tester that did its job, whatever the case's verdict. */
    public static boolean isFault(JSONObject result) {
        JSONObject seen = result.optJSONObject(RegressionOptions.FIELD);
        return seen == null || !seen.optString(FAULT, "").isEmpty();
    }

    /**
     * Keeps a result: in the journal first, then for the tester's record. Returns the result
     * without the case's texts, which can be megabytes and are needed nowhere else in the Builder.
     *
     * <p>What hits a tester hits all its cases at the same time, and says no more about it than one fault: a fault counts
     * only when its case was sent after the last one that counted.
     *
     * @param sent what {@link #sent} said when the case went to node
     */
    public JSONObject finished(String node, String test, int sent, JSONObject result, long now) {
        boolean fault = isFault(result);
        synchronized (this) {
            Node n = nodes.computeIfAbsent(node, k -> new Node());
            n.results++;
            if (fault) {
                n.faults++;
                if (sent == n.faultsCounted) {
                    n.faultsCounted++;
                    n.faultsInRow++;
                    if (n.faultsInRow >= FAULTS_TO_REST) {
                        n.restsUntil = now + restMs;
                        LOG.warning("[" + id + "] " + n.faultsInRow + " system faults in a row on " + node
                            + "; no new case there for " + restMs / 1000 + " s");
                    }
                }
            } else {
                n.faultsInRow = 0;
                judge(node, n, "pass".equals(result.optString("status")), now);
            }
        }
        keep(new JSONObject().put("test", test).put("node", node).put("at", now).put("result", result));
        // Not before the journal has it: who sees the tester without a case has seen its results. And a tester that gave no
        // answer may have the case still
        if (result.optJSONObject(RegressionOptions.FIELD) != null) {
            synchronized (this) {
                Node n = nodes.get(node);
                n.running = Math.max(0, n.running - 1);
            }
        }
        JSONObject small = new JSONObject(result, JSONObject.getNames(result));
        small.remove(RegressionOptions.FIELD);
        return small;
    }

    /**
     * A tester can be ill without a system fault: its cases run, and fail. The other testers' cases say how many failures are usual.
     * When chance cannot explain the difference any more, the tester rests like one with system faults, and is back when the first
     * cases after that pass. It is no more than a rest, for the build may be the reason: when it breaks what all the long cases
     * use, and one tester gets most of these, this tester is as good as the others.
     */
    private void judge(String node, Node n, boolean passed, long now) {
        if (n.spoils != null) {
            if (now < n.restsUntil) return;   // it was there before the rest
            n.passed = passed ? n.passed + 1 : 0;
            if (!passed) {
                n.restsUntil = now + restMs;
            } else if (n.passed >= CASES_TO_TRY) {
                n.spoils = null;
                n.verdicts = n.failed = n.passed = 0;
                LOG.info("[" + id + "] " + node + " is back: its last " + CASES_TO_TRY + " cases passed");
            }
            return;
        }
        n.verdicts++;
        if (passed || options.alone()) return;
        n.failed++;
        int verdicts = 0, failed = 0;
        for (Node other : nodes.values()) {
            if (other == n || other.spoils != null) continue;
            verdicts += other.verdicts;
            failed += other.failed;
        }
        if (verdicts < SPOILS_COMPARED || n.failed < SPOILS_FAILED) return;
        double usual = (failed + 1.0) / (verdicts + 2.0);
        if (n.failed < SPOILS_TIMES * usual * n.verdicts || atLeast(n.failed, n.verdicts, usual) > SPOILS_CHANCE) return;
        n.spoils = n.failed + " of " + n.verdicts + " cases failed there, " + failed + " of " + verdicts + " on the others";
        n.restsUntil = now + restMs;
        LOG.warning("[" + id + "] " + node + " spoils cases: " + n.spoils + "; no new case there for " + restMs / 1000 + " s");
    }

    /** The chance that at least k of n cases fail when each does with probability p. */
    static double atLeast(int k, int n, double p) {
        double log = 0;
        for (int i = 1; i <= k; i++) log += Math.log((n - k + i) / (double) i);
        double term = Math.exp(log + k * Math.log(p) + (n - k) * Math.log1p(-p)), sum = 0;
        for (int i = k; i <= n && term > 0; i++) {
            sum += term;
            term *= (n - i) / (i + 1.0) * p / (1 - p);
        }
        return sum;
    }

    /** A full disk may be cleaned up; until then the case's slot stays taken, so results do not pile up. */
    private void keep(JSONObject entry) {
        long giveUp = System.nanoTime() + JOURNAL_PATIENCE_MS * 1_000_000L;
        while (true) {
            try {
                journal.append(entry);
                return;
            } catch (IOException e) {
                LOG.severe("[" + id + "] Cannot write the result of " + entry.optString("test") + " to the journal: " + e.getMessage());
                if (System.nanoTime() > giveUp || stopping != null) {
                    return;
                }
                try {
                    Thread.sleep(5_000L);
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    return;
                }
            } catch (IllegalStateException ended) {
                return;
            }
        }
    }

    // ------------------------------------------------------------------ life

    public void started() {
        running = true;
    }

    /**
     * The request is being taken down and will end in this state. Until {@link #ended} its runner
     * sees it running, so it does not send the rest again while testers still work on it.
     */
    public synchronized void stopping(String state, String why) {
        if (stopping == null) {
            stopping = new String[] {state, why};
        }
    }

    public boolean isStopping() {
        return stopping != null;
    }

    /** Writes the end into the journal. */
    public void ended(String state, String message) {
        String[] as = stopping != null ? stopping : new String[] {state, message};
        try {
            journal.end(as[0], as[1]);
        } catch (IOException e) {
            LOG.severe("[" + id + "] Cannot write the request's end to the journal: " + e.getMessage());
        }
    }

    /** Whether nobody asked for the results for longer than the lease. */
    public boolean leaseOver(long now) {
        return stopping == null && journal.endState() == null && now - lastAsked > options.leaseMs;
    }

    /** The answer of GET /results: the entries after number {@code after}, waiting for one up to waitMs. */
    public JSONObject results(int after, long waitMs, long maxBytes) throws IOException, InterruptedException {
        lastAsked = System.currentTimeMillis();
        journal.await(after, waitMs);
        lastAsked = System.currentTimeMillis();
        // the state first: an entry written meanwhile is then only seen early, never missed
        String end = journal.endState();
        JSONObject answer = new JSONObject().put("taskId", id)
            .put("state", end != null ? end : running ? "running" : "queued");
        if (end != null) {
            answer.put("message", journal.endMessage());
        }
        // the same for the testers: one that has no case left has all its entries in the journal by now
        testers(answer);
        ResultJournal.Page page = journal.read(after, maxBytes);
        return answer.put("entries", page.entries).put("next", page.next).put("more", page.more);
    }

    private synchronized void testers(JSONObject answer) {
        JSONArray all = new JSONArray();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Node> e : nodes.entrySet()) {
            Node n = e.getValue();
            all.put(new JSONObject().put("node", e.getKey()).put("results", n.results).put("faults", n.faults).put("running", n.running)
                .put("restingSeconds", n.faultsInRow >= FAULTS_TO_REST || n.spoils != null ? Math.max(0, (n.restsUntil - now) / 1000) : 0).putOpt("spoils", n.spoils));
        }
        answer.put("testers", all);
        if (waiting >= 0) answer.put("waiting", waiting == 0 && now - lastSent < refusableMs ? 1 : waiting);
    }
}
