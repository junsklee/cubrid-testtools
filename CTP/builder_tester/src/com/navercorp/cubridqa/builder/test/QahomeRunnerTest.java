package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.BuilderClient;
import com.navercorp.cubridqa.builder.qahome.QahomeRunner;
import com.navercorp.cubridqa.builder.qahome.RunnerConfig;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The runner (QahomeRunner) against a fake Builder over HTTP and QAHome's tables in memory: the table of
 * section 4 end to end, a crash before every ledger event and a restart, the alone budget, testers that
 * only fault, no usable tester, a case the Builder never places, answers that get lost, requests that fail at
 * once, a Builder that is away or hangs, crashes in the report, a failed import and earlier runs' requests.
 */
public class QahomeRunnerTest {
    private static int checks;
    private static final String BUILD = "11.5.0.3390-d0cfb4d";
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final String PREFIX = "cubrid-testcases-private-ex/";
    private static final List<String> CASES = Arrays.asList("pass", "flaky", "fail", "core", "fault1", "slow");
    static File root;
    static final String CTP_COMMIT = "c7bc7bc7bc7bc7bc7bc7bc7bc7bc7bc7bc7bc7bc";

    public static void main(String[] args) throws Exception {
        root = scratch("qahome_runner_test");
        try {
            normal();
            times();
            repeats();
            besideTheSuite();
            besideAndKilled();
            longOnesEarly();
            longOnesEarlyAndKilled();
            images();
            nothingChecked();
            crashes();
            budget();
            onlyFaults();
            noTester();
            slowDisks();
            slowTimeouts();
            neverPlaced();
            lostAnswers();
            requestsFail();
            nothingRuns();
            aloneFails();
            builderAway();
            stuckRequest();
            crashReport();
            importFails();
            earlierRuns();
        } finally {
            SafeIo.deleteDirectory(root);
        }
        System.out.println("QahomeRunnerTest: " + checks + " checks passed");
    }

    /** In memory where there is a place: every event of a ledger is a synced write, and on a busy disk some take seconds. */
    static File scratch(String name) throws IOException {
        File memory = new File("/dev/shm");
        return Files.createTempDirectory((memory.canWrite() ? memory : new File(System.getProperty("java.io.tmpdir"))).toPath(), name).toFile();
    }

    static String path(String name) {
        return "shell/_t/" + name + "/cases/" + name + ".sh";
    }

    static String name(String path) {
        return path.replaceAll(".*/cases/(.*)\\.sh", "$1");
    }

    // ------------------------------------------------------------------ the fake Builder

    static final class FakeBuilder {
        final HttpServer server;
        final String url;
        final List<String> plan = new ArrayList<>(CASES);
        volatile String testers = "ok";      // ok | error
        /** What the n-th look at the testers (from 1) says about the disk of each; null: nothing. */
        volatile java.util.function.IntFunction<JSONObject[]> disks;
        /** What the last look said. */
        private volatile JSONObject[] said;
        /** A Builder from before quickDiskFirst. */
        volatile boolean older;
        final AtomicInteger looks = new AtomicInteger();
        volatile boolean onlyFaults;
        /** The second tester was started later and pulled a newer test image. */
        volatile boolean newerImage;
        final AtomicInteger faultsGiven = new AtomicInteger();
        /** The next n requests are taken, but their answer gets lost. */
        final AtomicInteger loseAnswers = new AtomicInteger();
        /** The next n requests are refused (HTTP 400); end at once with an error; hang without a result. */
        final AtomicInteger refuse = new AtomicInteger();
        final AtomicInteger failSuite = new AtomicInteger();
        final AtomicInteger failAlone = new AtomicInteger();
        final AtomicInteger hang = new AtomicInteger();
        /** The next n requests get no answer, and the Builder does not have them. */
        final AtomicInteger drop = new AtomicInteger();
        /** After this many more results the request at work ends "interrupted", as when the Builder restarts; 0: never. */
        final AtomicInteger interruptAfter = new AtomicInteger();
        /** A request with a case that is never placed ends "error" with the Builder's words, not "done". */
        volatile boolean unplacedIsError;
        /** Called when a request was accepted. */
        volatile Runnable onAccept;
        /** Instead of a page of results, oddPages times (0: always); null: the page. */
        volatile String resultsBody;
        final AtomicInteger oddPages = new AtomicInteger();
        /** /queue/remove gives no answer. */
        volatile boolean removeAway;
        /** This tester does not answer: a request that names it is refused. */
        volatile String deadTester;
        volatile boolean away;
        /** Nothing gets an answer. */
        volatile boolean down;
        /** What becomes of each entry of a journal, or null. */
        volatile java.util.function.UnaryOperator<JSONObject> entries;
        final AtomicInteger calls = new AtomicInteger();
        final Map<String, String> keys = new ConcurrentHashMap<>();
        final List<JSONObject> bodies = Collections.synchronizedList(new ArrayList<>());
        final Set<String> neverPlaced = ConcurrentHashMap.newKeySet();
        final Set<String> faultedOnce = ConcurrentHashMap.newKeySet();
        final List<String> faultedAt = Collections.synchronizedList(new ArrayList<>());
        final Map<String, Req> requests = new ConcurrentHashMap<>();
        final List<String> removed = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger ids = new AtomicInteger();
        final AtomicInteger executions = new AtomicInteger();
        volatile long caseMs = 2;
        /** A case "killer..." takes this long and ends in a system fault, every time. */
        volatile long killerMs = 2;
        /** A case that runs alone takes so much longer. */
        volatile long aloneMs;
        /** An alone request goes on until it is cancelled. */
        volatile boolean aloneHangs;
        /** Every tester of a request runs one of its cases at a time, and /results says how many wait and what each tester has. */
        volatile boolean tells;
        /** With it: the last case of the suite's first request ends when this says so. */
        volatile java.util.function.BooleanSupplier lastEnds = () -> true;
        /** With it: the last case of every request of the suite takes so much longer. */
        volatile long lastMs;
        /** With it: the requests that came while a case of the suite's first request had no result, with their phase and testers. */
        final Map<String, String> early = Collections.synchronizedMap(new java.util.LinkedHashMap<>());
        /** Cases that began beside another one on their tester although one of the two ran alone; not those of cancelled requests. */
        final List<String> notAlone = Collections.synchronizedList(new ArrayList<>());
        /** With it: the cases of the requests to run alone that came while the suite still had cases for every tester, with their tester. */
        final List<String> whileSuiteWaits = Collections.synchronizedList(new ArrayList<>());
        /** The runner has aloneEarlyMs. */
        volatile boolean mayBeEarly;
        /** How long a case says it took, in ms, instead of 1000. */
        final Map<String, Long> elapse = new ConcurrentHashMap<>();
        private final Map<String, List<Req>> onTester = new HashMap<>();
        /** The Builder has one queue for its testers, and so many of them answer. */
        volatile boolean oneQueue;
        volatile int there = 2;
        /** With tells: what a request of the suite says about a tester that spoils cases, by request id and tester. */
        volatile java.util.function.BiFunction<String, String, String> spoils = (id, tester) -> null;
        /** With tells: the requests of the suite that came while another one of it had cases for every tester, with cases and testers. */
        final Map<String, String> suiteBeside = Collections.synchronizedMap(new java.util.LinkedHashMap<>());
        /** With tells: the most requests to run alone at a time while the suite had cases for every tester. */
        final AtomicInteger mostAlone = new AtomicInteger();
        /** The most requests of the suite at a time. */
        final AtomicInteger mostSuite = new AtomicInteger();
        /** The answer for a HEAD of the package, and a refusal of the plan (HTTP 400), or null. */
        volatile int packageCode = 200;
        /** The answers one after the other, instead of packageCode; null: that. */
        volatile java.util.function.IntSupplier packageCodes;
        /** The testers hide core files. */
        volatile boolean coresHidden;
        /** What comes back of a log capture, instead of a sound one. */
        volatile String captureTgz;
        volatile String planRefused;
        final List<JSONObject> planBodies = Collections.synchronizedList(new ArrayList<>());

        final class Req {
            final String id;
            final List<String> tests;
            final boolean alone;
            /** The request's testers. */
            final List<String> nodes = new ArrayList<>();
            /**
             * This one runs everything: the first, or with quickDiskFirst the first one whose disk was quick at the last look. When the
             * Builder tells, all of them do.
             */
            final String node;
            final List<JSONObject> journal = new ArrayList<>();
            volatile String state = "running";
            volatile boolean cancel;
            String fails;
            boolean hangs;
            boolean capture;
            /** It runs alone, but came while the suite was under way, and the runner may do that: a few cases of the suite run beside it. */
            boolean early;
            private volatile boolean interrupted;
            private volatile boolean left;
            private int begun;
            private int sent;
            private final Map<String, Integer> running = new java.util.TreeMap<>();

            Req(String id, List<String> tests, boolean alone, JSONArray testers, boolean quickDiskFirst) {
                this.id = id;
                this.tests = tests;
                this.alone = alone;
                for (int i = 0; i < testers.length(); i++) nodes.add(testers.getString(i));
                this.node = runsOn(testers, quickDiskFirst);
            }

            /** Cases without a result. */
            synchronized int open() {
                int on = 0;
                for (int n : running.values()) on += n;
                return tests.size() - sent + on;
            }

            synchronized boolean waits() {
                return "running".equals(state) && !cancel && sent < tests.size();
            }

            /** The next case for a tester, or null. */
            private synchronized String next(String tester) {
                while (begun < tests.size()) {
                    String t = tests.get(begun++);
                    if (neverPlaced.contains(name(t))) {
                        left |= unplacedIsError;
                        continue;
                    }
                    sent++;
                    running.merge(tester, 1, Integer::sum);
                    return t;
                }
                return null;
            }

            private void begins(String t, String tester) {
                synchronized (onTester) {
                    List<Req> there = onTester.computeIfAbsent(tester, k -> new ArrayList<>());
                    for (Req o : there) if ((o.alone && !o.early || alone && !early || o.alone && alone) && !o.cancel && !cancel) notAlone.add(name(t) + " of " + id + " beside " + o.id + " on " + tester);
                    there.add(this);
                }
            }

            private void ends(String tester) {
                synchronized (onTester) {
                    onTester.get(tester).remove(this);
                }
            }

            void work() {
                try {
                    while ((hangs || alone && aloneHangs) && !cancel) Thread.sleep(5);
                    List<Thread> others = new ArrayList<>();
                    for (String tester : tells ? nodes : new ArrayList<String>()) {
                        if (tester.equals(node)) continue;
                        Thread t = new Thread(() -> work(tester), "fake-" + id + "-" + tester);
                        t.setDaemon(true);
                        t.start();
                        others.add(t);
                    }
                    work(node);
                    for (Thread t : others) t.join();
                } catch (InterruptedException ignore) {
                    // ends
                }
                synchronized (this) {
                    state = cancel ? "cancelled" : interrupted ? "interrupted" : fails != null || left ? "error" : "done";
                    journal.add(new JSONObject().put("end", state).put("message", fails != null ? fails
                        : left ? "Not run: no tester could take this test for 10 minutes" : ""));
                    notifyAll();
                }
            }

            private void work(String node) {
                try {
                    for (String t; !cancel && fails == null && !interrupted && (t = next(node)) != null; ) {
                        begins(t, node);
                        try {
                            Thread.sleep((name(t).startsWith("killer") ? killerMs : caseMs) + (alone ? aloneMs : 0));
                            boolean last = tells && !alone && t.equals(tests.get(tests.size() - 1));
                            if (last) Thread.sleep(lastMs);
                            while (last && "req_1".equals(id) && !cancel && !lastEnds.getAsBoolean()) Thread.sleep(2);
                        } finally {
                            ends(node);
                        }
                        if (cancel) break;
                        executions.incrementAndGet();
                        JSONObject e = new JSONObject().put("test", t).put("node", node).put("at", System.currentTimeMillis())
                            .put("result", result(name(t), alone, node.replaceAll(":.*", "")));
                        if (!"".equals(e.getJSONObject("result").getJSONObject("regression").optString("fault"))) faultedAt.add(name(t) + "@" + node);
                        if (capture) {
                            e.getJSONObject("result").getJSONObject("regression").put("capture", new JSONObject().put("tgz",
                                captureTgz != null ? captureTgz : java.util.Base64.getEncoder().encodeToString(("tgz of " + name(t)).getBytes(StandardCharsets.UTF_8))));
                        }
                        synchronized (this) {
                            journal.add(entries == null ? e : entries.apply(e));
                            running.merge(node, -1, Integer::sum);
                            notifyAll();
                        }
                        if (interruptAfter.get() > 0 && interruptAfter.decrementAndGet() == 0) {
                            interrupted = true;
                            break;
                        }
                    }
                } catch (InterruptedException ignore) {
                    // ends
                }
            }

            synchronized JSONObject page(int after, long waitMs) throws InterruptedException {
                long until = System.currentTimeMillis() + waitMs;
                while (journal.size() <= after && "running".equals(state) && System.currentTimeMillis() < until) {
                    wait(Math.max(1, until - System.currentTimeMillis()));
                }
                JSONArray e = new JSONArray();
                for (int i = after; i < journal.size(); i++) e.put(journal.get(i));
                JSONObject page = new JSONObject().put("taskId", id).put("state", state).put("message", "")
                    .put("entries", e).put("next", journal.size()).put("more", false);
                if (tells && "running".equals(state)) {
                    JSONArray testers = new JSONArray();
                    for (String n : nodes) {
                        testers.put(new JSONObject().put("node", n).put("running", running.getOrDefault(n, 0)).putOpt("spoils", alone ? null : spoils.apply(id, n)));
                    }
                    page.put("waiting", tests.size() - sent).put("testers", testers);
                }
                return page;
            }
        }

        private String runsOn(JSONArray testers, boolean quickDiskFirst) {
            for (int i = 0; said != null && quickDiskFirst && i < testers.length(); i++) {
                JSONObject disk = said[testers.getString(i).equals("10.0.0.1:8090") ? 0 : 1];
                if (!disk.optBoolean("slowForAlone", disk.getBoolean("slow"))) return testers.getString(i);
            }
            return testers.getString(0);
        }

        private final Map<String, Integer> aloneRuns = new java.util.concurrent.ConcurrentHashMap<>();

        JSONObject result(String n, boolean alone, String host) {
            JSONObject seen = new JSONObject().put("caseRan", true).put("console", "console of " + n).put("timedOut", false)
                .put("image", "cubrid-test:d0cfb4d_store_release_" + (newerImage && host.equals("10.0.0.2") ? "e10b234d3efd" : "de3c567712fd"))
                .put("elapseMs", 1000).put("fault", "").put("health", new JSONObject().put("diskFreeMinMb", 5000).put("diskSyncMaxMs", 30))
                .put("address", new JSONObject().put("host", host).put("port", 22).put("user", "qa"));
            if (n.startsWith("killer")) {
                return new JSONObject().put("status", "error").put("message", "the tester went away while the case ran")
                    .put("regression", new JSONObject().put("caseRan", false).put("fault", "the container ended while the case ran"));
            }
            if (onlyFaults || n.matches("fault(1|_\\d+)") && faultedOnce.add(n)) {
                return new JSONObject().put("status", "execution_error").put("regression", new JSONObject().put("caseRan", false)
                    .put("fault", "free disk space fell to " + (9 + faultsGiven.incrementAndGet()) + " MB").put("address", seen.getJSONObject("address"))
                    .put("crashes", crash("AUTO_f_20261223_120000", "full", "Core dumped in on_a_full_disk")));
            }
            String r = n + "-1 : OK\n";
            switch (n.replaceAll("_\\d+$", "")) {   // flaky_01, flaky_02, ...
                case "flaky": r = alone ? r : n + "-1 : NOK\n"; break;
                case "fail": r = n + "-1 : NOK\n"; break;
                case "stubborn": r = alone && aloneRuns.merge(n, 1, Integer::sum) >= 2 ? r : n + "-1 : NOK\n"; break;   // passes in its third run
                case "core":
                    r = n + "-1 : OK\n : NOK found core file on host 10.0.0.1(AUTO_x.tar.gz)\n";
                    seen.put("crashes", crash("AUTO_x_20261223_120000", "full", "Core dumped in qexec_execute at query_executor.c:1"));
                    break;
                case "core2":
                    r = n + "-1 : OK\n : NOK found core file on host 10.0.0.1(AUTO_y.tar.gz)\n";
                    seen.put("crashes", crash("AUTO_y_20261223_120500", "none", "Core dumped in qexec_execute at query_executor.c:1"));
                    break;
                case "slow":
                    if (!alone) {
                        seen.put("timedOut", true);
                        r = "";
                    }
                    break;
                case "nocheck": r = "14:23:34----/home/shell/nocheck/cases--- time=20\n"; break;
                case "late": r = alone ? "14:23:34----/home/shell/late/cases--- time=20\n" : n + "-1 : NOK\n"; break;
                default: break;
            }
            if (elapse.containsKey(n)) seen.put("elapseMs", elapse.get(n));
            return new JSONObject().put("status", "x").put("passWithoutOk", r.contains("--- time=") ? true : null).put("regression", seen.put("result", r));
        }

        static JSONArray crash(String archive, String kept, String key) {
            return new JSONArray().put(new JSONObject().put("archive", archive).put("kept", kept).put("reason", "none".equals(kept) ? "tar failed" : "")
                .put("keys", new JSONArray().put(key)));
        }

        FakeBuilder() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            url = "http://127.0.0.1:" + server.getAddress().getPort();
            on("/shell-plan", ex -> {
                JSONObject b = new JSONObject(body(ex));
                planBodies.add(b);
                if (planRefused != null) {
                    send(ex, 400, new JSONObject().put("status", "error").put("message", planRefused));
                    return;
                }
                JSONArray run = new JSONArray();
                for (String n : plan) run.put(path(n));
                send(ex, 200, new JSONObject().put("tcCommit", b.getString("tcCommit")).put("ctpCommit", CTP_COMMIT).put("run", run)
                    .put("skippedByMacro", new JSONArray().put(path("m1"))).put("skippedByList", new JSONArray().put(path("l1"))));
            });
            on("/testers", ex -> {
                JSONObject[] disk = disks == null ? null : disks.apply(looks.incrementAndGet());
                said = disk;
                JSONObject both = new JSONObject();
                for (int i = 0; i < there; i++) {
                    JSONObject h = "ok".equals(testers) && !("10.0.0." + (i + 1) + ":8090").equals(deadTester)
                        ? new JSONObject().put("status", "healthy").put("concurrency", new JSONObject().put("max", 2)).put("regression", new JSONObject().put("cores", new JSONObject().put("ok", !coresHidden).put("problem", coresHidden ? "kernel.core_pattern" : ""))
                            .put("diskOk", disk == null || disk[i].getBoolean("ok")).put("disk", disk == null ? null : disk[i]))
                        : new JSONObject().put("error", "java.net.ConnectException");
                    both.put("10.0.0." + (i + 1) + ":8090", h);
                }
                send(ex, 200, new JSONObject().put("testers", both).put("quickDiskFirst", older ? null : true).put("oneQueue", oneQueue ? true : null));
            });
            on("/build", ex -> {
                JSONObject b = new JSONObject(body(ex));
                bodies.add(b);
                if (drop.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    ex.close();
                    return;
                }
                JSONObject o = b.getJSONObject("regression");
                String key = o.getString("run") + "~" + o.getString("key");
                // a request that it has is not looked at again, whatever has become of its testers
                if (!keys.containsKey(key) && (deadTester != null && b.getJSONArray("workerIps").toString().contains(deadTester)
                        || refuse.getAndUpdate(n -> Math.max(0, n - 1)) > 0)) {
                    send(ex, 400, new JSONObject().put("status", "error").put("message", "tester not reachable"));
                    return;
                }
                String id;
                synchronized (keys) {
                    id = keys.get(key);
                    if (id == null) {
                        List<String> tests = new ArrayList<>();
                        for (int i = 0; i < b.getJSONArray("tests").length(); i++) tests.add(b.getJSONArray("tests").getString(i));
                        id = "req_" + ids.incrementAndGet();
                        Req r = new Req(id, tests, o.optInt("maxPerTester", 0) == 1, b.getJSONArray("workerIps"), o.optBoolean("quickDiskFirst"));
                        for (Req other : requests.values()) {
                            if (!r.alone || other.alone || !"running".equals(other.state)) continue;
                            r.early = mayBeEarly;
                            if (!tells || !other.waits()) continue;
                            for (String t : tests) whileSuiteWaits.add(name(t) + "@" + String.join(",", r.nodes));
                            for (Req two : requests.values()) if (two.alone && two != r && "running".equals(two.state) && (there < 8 || !Collections.disjoint(two.nodes, r.nodes))) notAlone.add(id + " came while " + two.id + " ran, and the suite waited");
                        }
                        for (Req other : requests.values()) {
                            if (tells && !r.alone && !other.alone && other.waits()) suiteBeside.put(id, tests.stream().map(QahomeRunnerTest::name)
                                .collect(java.util.stream.Collectors.joining(",")) + "@" + String.join(",", r.nodes));
                        }
                        if (!r.alone) {
                            mostSuite.accumulateAndGet(1 + (int) requests.values().stream().filter(q -> !q.alone && "running".equals(q.state)).count(), Math::max);
                        }
                        if (r.alone && tells && requests.values().stream().anyMatch(q -> !q.alone && q.waits())) {
                            mostAlone.accumulateAndGet(1 + (int) requests.values().stream().filter(q -> q.alone && "running".equals(q.state)).count(), Math::max);
                        }
                        for (Req other : requests.values()) {
                            if ("req_1".equals(other.id) && "running".equals(other.state) && other.open() > 0) {
                                early.put(id, (r.alone ? "ALONE " : "SUITE ") + String.join(",", r.nodes));
                            }
                        }
                        if ((r.alone ? failAlone : failSuite).getAndUpdate(n -> Math.max(0, n - 1)) > 0) r.fails = "package download failed: HTTP 503";
                        r.hangs = hang.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
                        r.capture = o.has("capture");
                        keys.put(key, id);
                        requests.put(id, r);
                        Thread t = new Thread(r::work, "fake-" + id);
                        t.setDaemon(true);
                        t.start();
                    }
                }
                if (onAccept != null) onAccept.run();
                if (loseAnswers.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    ex.close();
                    return;
                }
                send(ex, 200, new JSONObject().put("status", "accepted").put("taskId", id));
            });
            on("/results", ex -> {
                calls.incrementAndGet();
                if (away) {
                    ex.close();
                    return;
                }
                String odd = resultsBody;
                if (odd != null) {
                    if (oddPages.decrementAndGet() == 0) resultsBody = null;
                    send(ex, 200, odd);
                    return;
                }
                Map<String, String> q = new HashMap<>();
                for (String kv : ex.getRequestURI().getRawQuery().split("&")) q.put(kv.split("=")[0], kv.split("=", 2)[1]);
                Req r = requests.get(q.get("taskId"));
                if (r == null) {
                    send(ex, 200, new JSONObject().put("taskId", q.get("taskId")).put("state", "not_found").put("entries", new JSONArray())
                        .put("next", Integer.parseInt(q.get("after"))).put("more", false));
                    return;
                }
                try {
                    send(ex, 200, r.page(Integer.parseInt(q.get("after")), Long.parseLong(q.get("waitMs"))));
                } catch (InterruptedException e) {
                    send(ex, 500, new JSONObject().put("status", "error"));
                }
            });
            on("/queue/remove", ex -> {
                JSONObject what = new JSONObject(body(ex));
                if (removeAway) {
                    ex.close();
                    return;
                }
                String id = what.has("key") ? keys.get(what.getString("run") + "~" + what.getString("key")) : what.getString("taskId");
                Req r = id == null ? null : requests.get(id);
                if (id != null) removed.add(id);
                boolean going = r != null && "running".equals(r.state);
                if (r != null) r.cancel = true;
                send(ex, going ? 200 : 404, new JSONObject().put("status", going ? "cancel_requested" : "not_found"));
            });
            on("/pkg/", ex -> {
                ex.sendResponseHeaders(packageCodes == null ? packageCode : packageCodes.getAsInt(), -1);
                ex.close();
            });
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-builder");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        private void on(String path, com.sun.net.httpserver.HttpHandler answer) {
            server.createContext(path, ex -> {
                if (down) ex.close();
                else answer.handle(ex);
            });
        }

        void stop() {
            for (Req r : requests.values()) r.cancel = true;
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ set-up

    static final class Run {
        final FakeBuilder builder;
        final FakeQahomeDb db;
        final RunnerConfig cfg;
        final AtomicInteger imports = new AtomicInteger();
        volatile boolean importWorks = true;
        /** What QAHome does instead of a sound import, or null. */
        volatile QahomeRunner.Importer import_;
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        final QahomeRunner.Timing timing = new QahomeRunner.Timing();

        Run(String msg, Properties extra) throws IOException {
            builder = new FakeBuilder();
            db = new FakeQahomeDb();
            db.insert("cubrid_build", "build_id", BUILD, "build_type", "general", "version_id", "11.5.0", "build_wid", "0011.0005.0000.3390");
            Properties p = new Properties();
            p.setProperty("builder_url", builder.url);
            p.setProperty("testers", "10.0.0.1:8090,10.0.0.2:8090");
            // a directory per message: the fake Builders' request ids repeat, real ones do not
            p.setProperty("state_dir", new File(root, "state-" + msg).getPath());
            p.setProperty("feedback_db_host", "db");
            p.setProperty("feedback_db_port", "1");
            p.setProperty("feedback_db_name", "qaresu");
            p.setProperty("feedback_db_user", "dba");
            p.setProperty("feedback_notice_qahome_url", "http://qahome/shellImportAction.nhn?main_id=<MAINID>");
            p.putAll(extra);
            Map<String, String> env = new HashMap<>();
            env.put("BUILD_ID", BUILD);
            env.put("BUILD_SCENARIOS", "shell");
            env.put("url", builder.url + "/pkg/CUBRID-" + BUILD + "-Linux.x86_64.tar.gz");
            env.put("MSG_ID", msg);
            env.put("TC_PIN_BRANCH", "develop");
            env.put(RunnerConfig.TC_PIN_VAR, COMMIT);
            cfg = RunnerConfig.of(p, env);
            timing.pollWaitMs = 200;
            timing.pauseMs = 20;
            timing.maxPauseMs = 100;
            timing.testerCheckMs = 60_000;
            timing.infraWaitMs = 60_000;   // a test that is about its end sets less; the others must pass on a busy machine too
            timing.aloneBudgetMs = cfg.aloneBudgetMinutes == 0 ? 0 : 60_000;
            timing.progressMs = 60_000;
            timing.writePauseMs = 5;
            timing.importPauseMs = 50;
            timing.importMs = 600;
            timing.importUnknownMs = 60_000;
        }

        /** QAHome's import: its row of verify_main first, num_new_fail there when it is through. */
        void imported(int mainId, Integer numNewFail) {
            db.insert("verify_main", "id", 900 + mainId, "src_id", mainId, "src_tb", "shell_main", "num_new_fail", numNewFail);
        }

        /** One start of the runner, a process of its own: when it ends or dies, so do its connections. */
        QahomeRunner.Outcome go() throws Exception {
            FakeQahomeDb.Client own = db.new Client();
            QahomeRunner r = new QahomeRunner(cfg, new BuilderClient(cfg.builderUrl, 2_000, 10_000), own, own, url -> {
                imports.incrementAndGet();
                if (!importWorks) throw new ConnectException("Connection refused");
                if (import_ != null) return import_.get(url);
                int id = Integer.parseInt(url.replaceAll(".*main_id=", ""));
                imported(id, 1);
                return "HTTP 200 [Success] Data Import Complete! srcId=" + id;
            }, timing, new PrintStream(log, true, "UTF-8"));
            try {
                return r.run();
            } finally {
                own.end();
            }
        }

        String log() {
            return new String(log.toByteArray(), StandardCharsets.UTF_8);
        }

        String report() throws IOException {
            return new String(Files.readAllBytes(new File(cfg.runDir(), "report.txt").toPath()), StandardCharsets.UTF_8);
        }

        /** name -> test_result/retry_count/is_timeout/has_core of shell_items (skipped rows: SKIP<n>). */
        Map<String, String> items() {
            Map<String, String> out = new TreeMap<>();
            for (Map<String, Object> r : db.table("shell_items")) {
                String n = name(String.valueOf(r.get("case_file")));
                String v = String.valueOf(r.get("test_result")).isEmpty()
                    ? "SKIP" + r.get("is_skipped")
                    : r.get("test_result") + "/" + r.get("retry_count") + "/" + r.get("is_timeout") + "/" + r.get("has_core");
                if (out.containsKey(n)) v = "DUPLICATE " + out.get(n) + " " + v;
                out.put(n, v);
            }
            return out;
        }

        List<String> retryLog() {
            List<String> out = new ArrayList<>();
            for (Map<String, Object> r : db.table("shell_retry_log")) out.add(name(String.valueOf(r.get("case_file"))));
            Collections.sort(out);
            return out;
        }

        /** The retry_count of every row of shell_retry_log, by case and in order. */
        Map<String, List<Integer>> failedRuns() {
            Map<String, List<Integer>> out = new TreeMap<>();
            for (Map<String, Object> r : db.table("shell_retry_log")) {
                out.computeIfAbsent(name(String.valueOf(r.get("case_file"))), k -> new ArrayList<>()).add(Integer.parseInt(String.valueOf(r.get("retry_count"))));
            }
            out.values().forEach(Collections::sort);
            return out;
        }

        Map<String, Object> main() {
            List<Map<String, Object>> m = db.table("shell_main");
            return m.isEmpty() ? null : m.get(0);
        }

        void stop() {
            builder.stop();
        }
    }

    static final Map<String, String> EXPECTED = new TreeMap<>();
    static {
        EXPECTED.put("pass", "OK/0/N/N");
        EXPECTED.put("flaky", "OK/1/N/N");
        EXPECTED.put("fail", "NOK/2/N/N");
        EXPECTED.put("core", "NOK/0/N/Y");
        EXPECTED.put("fault1", "OK/0/N/N");
        EXPECTED.put("slow", "NOK/0/Y/N");
    }

    static Map<String, String> withSkipped(Map<String, String> m) {
        Map<String, String> out = new TreeMap<>(m);
        out.putAll(skippedRows);
        return out;
    }

    static Map<String, String> skippedRows = new TreeMap<>();

    // ------------------------------------------------------------------ scenarios

    static void normal() throws Exception {
        Run r = new Run("msg-normal", new Properties());
        try {
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "normal: imported: " + o + "\n" + r.log());
            Map<String, String> items = r.items();
            // the skipped rows' form is whatever the writer gives them: take it from this run, check their number
            for (Map.Entry<String, String> e : items.entrySet()) if (e.getKey().equals("m1") || e.getKey().equals("l1")) skippedRows.put(e.getKey(), e.getValue());
            check(skippedRows.size() == 2, "normal: the two skipped cases have rows: " + items);
            check(items.equals(withSkipped(EXPECTED)), "normal: the rows of section 4's table: " + items);
            check(r.retryLog().equals(Arrays.asList("fail", "fail", "flaky")), "normal: every failed run but the last in shell_retry_log: " + r.retryLog());
            check(r.imports.get() == 1 && r.db.table("verify_main").size() == 1, "normal: one import");
            Map<String, Object> m = r.main();
            check(m.get("comment") == null || String.valueOf(m.get("comment")).isEmpty(), "normal: no comment: " + m.get("comment"));
            check(String.valueOf(m.get("executed_scenario")).equals("6") && String.valueOf(m.get("total_scenario")).equals("8"),
                "normal: totals in shell_main: " + m);
            check(r.log().contains("system fault, again"), "normal: the fault was run again");
            check(r.builder.faultedAt.equals(Arrays.asList("fault1@10.0.0.1:8090")), "normal: the fault was on the first tester: " + r.builder.faultedAt);
            for (JSONObject b : r.builder.bodies) {
                check(CTP_COMMIT.equals(b.getJSONObject("regression").optString("ctpCommit")), "normal: every request names the CTP commit of the plan: " + b);
                check(!b.getJSONObject("regression").has("caseMs"), "normal: QAHome has no earlier run, so no times: " + b);
            }
            check(r.report().contains("\nCTP: " + CTP_COMMIT + "\n"), "normal: so does the report");
            JSONObject again1 = r.builder.bodies.get(1);
            check(r.builder.bodies.get(0).getJSONArray("workerIps").length() == 2 && again1.getJSONArray("tests").toString().contains("fault1")
                && again1.getJSONArray("tests").length() == 1 && again1.getJSONArray("workerIps").toString().equals("[\"10.0.0.2:8090\"]"),
                "normal: its next run is on the other tester only: " + again1.getJSONArray("tests") + " " + again1.getJSONArray("workerIps"));
            String report = new String(Files.readAllBytes(new File(r.cfg.runDir(), "report.txt").toPath()), StandardCharsets.UTF_8);
            check(report.contains("Outcome: IMPORTED") && report.contains("Not tested: 0") && !report.contains("without any check"), "normal: the report");
            check(report.contains("\nSuite: 7 results in ") && report.contains("\nAlone: 3 results in ")
                && report.contains("\nOn 10.0.0.1:8090: 9 results, 1 system faults; least free disk 5000 MB; longest wait for the disk 30 ms\n")
                && report.contains("\nOn 10.0.0.2:8090: 1 results, 0 system faults; ")
                && report.contains("\nSystem fault, 1x: free disk space fell to 10 MB\n"), "normal: the numbers: " + report);
            check(!report.contains("Configuration: "), "normal: one test image, no word about it");
            // the same message again: nothing more is written, no second import
            int rows = r.db.table("shell_items").size();
            QahomeRunner.Outcome again = r.go();
            check(again == QahomeRunner.Outcome.IMPORTED && r.imports.get() == 1 && r.db.table("shell_items").size() == rows,
                "normal: run again after the end: no new rows, no second import: " + again + " imports " + r.imports.get());
        } finally {
            r.stop();
        }
    }

    /** A run in QAHome before this one: its cases and their times in ms. */
    private static void earlier(FakeQahomeDb db, int mainId, String build, String category, int planned, int results, Object... casesAndMs) {
        db.insert("shell_main", "main_id", mainId, "test_build", build, "category", category, "executed_scenario", planned,
            "success_num", results - 1, "fail_num", 1);
        for (int i = 0; i < casesAndMs.length; i += 2) {
            db.insert("shell_items", "main_id", mainId, "case_file", PREFIX + path((String) casesAndMs[i]), "elapse_time", casesAndMs[i + 1]);
        }
    }

    /** The times of QAHome's last two complete runs go to the Builder with each request; a run that cannot read them does without. */
    static void times() throws Exception {
        String older = "11.5.0.3380-aaaaaaa";
        for (boolean readable : new boolean[] {true, false}) {
            Run r = new Run("msg-times-" + readable, new Properties());
            try {
                earlier(r.db, 9, older, "shell", 6, 6, "slow", 9_000_000);
                earlier(r.db, 50, older, "shell", 6, 6, "pass", 900_000, "flaky", 10_000, "fail", 40_000);
                earlier(r.db, 60, older, "shell", 6, 6, "pass", 2_000, "flaky", 30_000, "core", -1);
                earlier(r.db, 70, older, "shell", 60, 6, "pass", 5_000_000);
                earlier(r.db, 80, older, "shell_debug", 6, 6, "pass", 6_000_000);
                earlier(r.db, 90, "11.4.2.1900-bbbbbbb", "shell", 6, 6, "pass", 7_000_000);
                earlier(r.db, 95, older, "shell", 2, 2, "pass", 8_000_000);
                if (!readable) r.db.unreadable = "elapse_time";
                QahomeRunner.Outcome o = r.go();
                check(o == QahomeRunner.Outcome.IMPORTED, "times: imported: " + o + "\n" + r.log());
                JSONObject ms = r.builder.bodies.get(0).getJSONObject("regression").optJSONObject("caseMs");
                if (readable) {
                    check(ms != null && ms.length() == 3 && ms.getLong(path("pass")) == 900_000 && ms.getLong(path("flaky")) == 30_000
                        && ms.getLong(path("fail")) == 40_000, "times: the longer one of the last two complete runs of the version and the category: " + ms);
                    for (JSONObject b : r.builder.bodies) {
                        JSONObject some = b.getJSONObject("regression").optJSONObject("caseMs");
                        if (some == null) continue;
                        for (String test : some.keySet()) check(b.getJSONArray("tests").toList().contains(test), "times: only the request's own cases: " + b);
                    }
                } else {
                    check(ms == null && r.log().contains("QAHome does not say how long the cases take (the query took too long)"),
                        "times: a run without them: " + ms + "\n" + r.log());
                }
            } finally {
                r.stop();
            }
        }
    }

    /** A run whose suite has one long case, the last, while the other tester has nothing to do. */
    private static Run oneLongCase(String msg, String testers, String... cases) throws Exception {
        Properties p = new Properties();
        if (testers != null) p.setProperty("testers", testers);
        Run r = new Run(msg, p);
        r.builder.tells = true;
        r.builder.plan.clear();
        r.builder.plan.addAll(Arrays.asList(cases));
        r.builder.plan.add("long");
        return r;
    }

    private static final String WHOLE = "{fail=NOK/2/N/N, flaky_01=OK/1/N/N, flaky_02=OK/1/N/N, l1=SKIP2, long=OK/0/N/N, m1=SKIP1, pass=OK/0/N/N}";

    /** All failed cases whose repeats came before the suite's end, each alone on the tester without a case of the suite. */
    private static void early(Run r, int requests, String what) {
        check(r.builder.notAlone.isEmpty(), what + ": nothing runs beside a case that runs alone: " + r.builder.notAlone);
        check(requests < 0 ? r.builder.early.size() > 0 : r.builder.early.size() == requests, what + ": requests beside the suite: " + r.builder.early + "\n" + r.log());
        for (String on : r.builder.early.values()) check(!on.contains(","), what + ": on the tester without a case only: " + r.builder.early);
    }

    /** Failed cases run again while the last case of the suite is still going, on testers that have no other case of the run. */
    static void besideTheSuite() throws Exception {
        long limit = System.currentTimeMillis() + 60_000;
        Run r = oneLongCase("msg-beside", null, "flaky_01", "flaky_02", "fail", "pass");
        try {
            // every repeat ends before the suite does: two flaky ones, and one that fails three times
            r.builder.lastEnds = () -> r.builder.executions.get() >= 4 + 4 || System.currentTimeMillis() > limit;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().toString().equals(WHOLE), "beside: " + o + " " + r.items() + "\n" + r.log());
            check(r.retryLog().equals(Arrays.asList("fail", "fail", "flaky_01", "flaky_02")), "beside: the failed runs: " + r.retryLog());
            early(r, 4, "beside");
            check(r.builder.requests.size() == 5 && r.builder.executions.get() == 9, "beside: nothing is left when the suite ends: "
                + r.builder.requests.keySet() + ", " + r.builder.executions + " runs");
        } finally {
            r.stop();
        }
        // The Builder never got the first request with a failed case: sent again, it goes to a free tester only
        Run lost = oneLongCase("msg-beside-lost", null, "flaky_01", "flaky_02", "fail", "pass");
        try {
            lost.builder.onAccept = () -> {
                if (lost.builder.bodies.size() == 1) lost.builder.drop.set(2);
                if (lost.builder.bodies.size() == 4) lost.builder.loseAnswers.set(1);
            };
            lost.builder.lastEnds = () -> lost.builder.executions.get() >= 4 + 4 || System.currentTimeMillis() > limit;
            QahomeRunner.Outcome o = lost.go();
            check(o == QahomeRunner.Outcome.IMPORTED && lost.items().toString().equals(WHOLE), "beside, lost: " + o + " " + lost.items() + "\n" + lost.log());
            early(lost, 4, "beside, lost");
            check(lost.builder.bodies.size() == 8 && lost.builder.executions.get() == 9, "beside, lost: sent again under the same key: " + lost.builder.bodies.size());
        } finally {
            lost.stop();
        }
        // Many cases of the suite met one: a free tester gets as many as it takes at once, so the others are soon free again
        int most = 0;
        for (int i = 0; i < 3; i++) {
            Run many = oneLongCase("msg-beside-many" + i, null, "flaky", "fault_01", "fault_02", "fault_03", "fault_04", "fault_05", "fault_06", "fault_07",
                "fault_08", "fault_09", "fault_10");
            try {
                many.builder.lastEnds = () -> many.builder.early.toString().contains("ALONE") && many.builder.requests.values().stream()
                    .allMatch(q -> q.id.equals("req_1") || !"running".equals(q.state)) || System.currentTimeMillis() > limit;
                QahomeRunner.Outcome o = many.go();
                Map<String, String> rows = new TreeMap<>(many.items());
                check(o == QahomeRunner.Outcome.IMPORTED && rows.remove("flaky").equals("OK/1/N/N") && rows.keySet().stream().filter(c -> c.startsWith("fault"))
                    .allMatch(c -> rows.get(c).equals("OK/0/N/N")), "beside, many faults: " + o + " " + rows);
                early(many, -1, "beside, many faults");
                int suite = 0;
                for (String id : many.builder.early.keySet()) {
                    FakeBuilder.Req q = many.builder.requests.get(id);
                    if (!q.alone) suite++;
                    check(q.tests.size() <= (q.alone ? 1 : 2), "beside, many faults: no more than start at once: " + id + " " + q.tests);
                }
                most = Math.max(most, suite);
            } finally {
                many.stop();
            }
        }
        check(most > 1, "beside, many faults: the free tester gets them one request after the other: " + most);
        // A case of the suite met a system fault
        for (int i = 0; i < 6; i++) {
            Run fault = oneLongCase("msg-beside-fault" + i, null, i % 2 == 0 ? new String[] {"flaky", "fault1"} : new String[] {"fault1", "flaky"});
            try {
                fault.builder.lastEnds = () -> fault.builder.early.toString().contains("ALONE") && fault.builder.requests.values().stream()
                    .allMatch(q -> q.id.equals("req_1") || !"running".equals(q.state)) || System.currentTimeMillis() > limit;
                QahomeRunner.Outcome o = fault.go();
                check(o == QahomeRunner.Outcome.IMPORTED && fault.items().get("fault1").equals("OK/0/N/N") && fault.items().get("flaky").equals("OK/1/N/N"),
                    "beside, fault: " + o + " " + fault.items());
                String faulted = fault.builder.faultedAt.get(0).replaceAll(".*@", "");
                String free = fault.builder.early.values().iterator().next().replaceAll(".* ", "");
                // it goes first where it has met no fault, and else it does not keep the failed one from its run
                early(fault, faulted.equals(free) ? 1 : 2, "beside, fault");
                check(fault.builder.early.values().iterator().next().startsWith(faulted.equals(free) ? "ALONE" : "SUITE"), "beside, fault: "
                    + faulted + " had it, " + fault.builder.early);
            } finally {
                fault.stop();
            }
        }
        // One tester: the failed cases wait for the suite's last one, and all go in one request, as ever
        Run one = oneLongCase("msg-beside-one", "10.0.0.1:8090", "flaky_01", "flaky_02", "pass");
        try {
            long until = System.currentTimeMillis() + 1_000;
            one.builder.lastEnds = () -> System.currentTimeMillis() > until;
            check(one.go() == QahomeRunner.Outcome.IMPORTED, "beside, one tester: " + one.log());
            early(one, 0, "beside, one tester");
            check(one.builder.requests.size() == 2, "beside, one tester: one request for the suite, one for the failed cases: " + one.builder.requests.keySet());
        } finally {
            one.stop();
        }
        // The free tester's disk is too slow for a run alone
        Run slow = oneLongCase("msg-beside-slow", null, "flaky_01", "flaky_02", "pass");
        try {
            slow.builder.disks = n -> new JSONObject[] {slowForAlone(840), slowForAlone(840)};
            slow.timing.slowDiskWaitMs = 100;
            long until = System.currentTimeMillis() + 1_000;
            slow.builder.lastEnds = () -> System.currentTimeMillis() > until;
            check(slow.go() == QahomeRunner.Outcome.IMPORTED, "beside, slow: " + slow.log());
            early(slow, 0, "beside, slow disks");
        } finally {
            slow.stop();
        }
    }

    /** Killed before any event of such a run and started again: the same rows, each once, and never a case beside one that runs alone. */
    static void besideAndKilled() throws Exception {
        int events = Files.readAllLines(new File(root, "state-msg-beside/msg-beside/run.jsonl").toPath()).size();
        for (int n = 1; n <= events + 1; n++) {
            Run r = oneLongCase("msg-beside-" + n, null, "flaky_01", "flaky_02", "fail", "pass");
            try {
                long limit = System.currentTimeMillis() + 30_000;
                r.builder.lastEnds = () -> r.builder.executions.get() >= 4 + 4 || System.currentTimeMillis() > limit;
                r.timing.crashBeforeEvent = n;
                try {
                    r.go();
                } catch (QahomeRunner.Crash c) {
                    // the next start goes on
                }
                r.timing.crashBeforeEvent = 0;
                QahomeRunner.Outcome o = r.go();
                String what = "beside, killed before event " + n;
                check(o == QahomeRunner.Outcome.IMPORTED && r.items().toString().equals(WHOLE), what + ": " + o + " " + r.items() + "\n" + r.log());
                check(r.retryLog().equals(Arrays.asList("fail", "fail", "flaky_01", "flaky_02")), what + ": the failed runs: " + r.retryLog());
                early(r, -1, what);
                check(r.builder.executions.get() == 9, what + ": no case runs again because of it: " + r.builder.executions);
            } finally {
                r.stop();
            }
        }
    }

    /** Two testers with a suite that keeps both busy for a second; two failed cases of it take minutes, one a second. */
    private static Run longOnes(String msg, Properties p) throws Exception {
        Run r = new Run(msg, p);
        r.builder.tells = true;
        r.builder.caseMs = 20;
        r.builder.plan.clear();
        r.builder.plan.addAll(Arrays.asList("flaky_01", "fail", "flaky_02", "slow"));
        for (int i = 10; i < 80; i++) r.builder.plan.add("pass_" + i);
        r.builder.elapse.put("flaky_01", 200_000L);
        r.builder.elapse.put("fail", 900_000L);
        r.builder.elapse.put("slow", 3_600_000L);
        r.timing.aloneEarlyMs = r.cfg.aloneEarlyMinutes * 60_000L;
        r.builder.mayBeEarly = true;
        return r;
    }

    private static void longOnesDone(Run r, QahomeRunner.Outcome o, String what) throws Exception {
        Map<String, String> rows = new TreeMap<>(r.items());
        check(o == QahomeRunner.Outcome.IMPORTED && "NOK/2/N/N".equals(rows.remove("fail")) && "OK/1/N/N".equals(rows.remove("flaky_01"))
            && "OK/1/N/N".equals(rows.remove("flaky_02")) && "NOK/0/Y/N".equals(rows.remove("slow")) && rows.size() == 72
            && rows.entrySet().stream().allMatch(e -> !e.getKey().startsWith("pass") || e.getValue().equals("OK/0/N/N")), what + ": " + o + " " + rows + "\n" + r.log());
        check(r.retryLog().equals(Arrays.asList("fail", "fail", "flaky_01", "flaky_02")), what + ": the failed runs: " + r.retryLog());
        check(r.builder.notAlone.isEmpty(), what + ": two that run alone are never on one tester: " + r.builder.notAlone);
    }

    /** The long failed cases begin again while the suite has cases for every tester: one at a time, on one tester that takes few tests, and never for the last time. */
    static void longOnesEarly() throws Exception {
        Run r = longOnes("msg-early", new Properties());
        r.builder.caseMs = 40;
        r.builder.aloneMs = 300;   // longer than the runner waits for its result: it would have the time for a second one
        try {
            longOnesDone(r, r.go(), "early");
            List<String> on = r.builder.whileSuiteWaits;
            check(on.size() == 2 && on.toString().contains("fail@10.0.0.") && on.toString().contains("flaky_01@10.0.0.") && !on.toString().contains(","  + "10."),
                "early: each long one once, on one tester: " + on + "\n" + r.log());
            int runs = 0;
            for (JSONObject b : r.builder.bodies) {
                JSONObject g = b.getJSONObject("regression");
                if (b.getJSONArray("tests").length() > 4) {
                    check(!g.has("testerMaxTests"), "early: the suite's request keeps nobody else away: " + g);
                } else {
                    check(g.optInt("testerMaxTests") == 4 && g.optInt("maxPerTester") == 1, "early: a run alone as ever: " + g);
                    runs += b.getJSONArray("tests").length();
                }
            }
            check(runs == 4 && r.builder.executions.get() == 74 + 4, "early: four runs alone: " + runs + ", " + r.builder.executions);
        } finally {
            r.stop();
        }
        // it failed on this tester, so the other one gets it
        Set<String> first = new java.util.HashSet<>();
        for (int i = 0; i < 12 && first.size() < 2; i++) {
            Run other = longOnes("msg-early-other" + i, new Properties());
            Collections.swap(other.builder.plan, 0, i % 2);
            try {
                List<String> failedOn = Collections.synchronizedList(new ArrayList<>());
                other.builder.entries = e -> {
                    if (e.getString("test").equals(path("fail"))) failedOn.add(e.getString("node"));
                    return e;
                };
                longOnesDone(other, other.go(), "early, other tester");
                check(failedOn.size() == 3 && other.builder.whileSuiteWaits.contains("fail@" + failedOn.get(1)) && !failedOn.get(0).equals(failedOn.get(1)),
                    "early, other tester: " + failedOn + " " + other.builder.whileSuiteWaits);
                first.add(failedOn.get(0));
            } finally {
                other.stop();
            }
        }
        check(first.size() == 2, "early, other tester: it failed on each once: " + first);
        // the Builder's answers get lost, or the request itself: sent again under its key while the testers are as busy as before
        for (boolean dropped : new boolean[] {true, false}) {
            Run lost = longOnes("msg-early-lost-" + dropped, new Properties());
            try {
                lost.builder.onAccept = () -> {
                    if (lost.builder.bodies.size() == 1) (dropped ? lost.builder.drop : lost.builder.loseAnswers).set(dropped ? 2 : 0);
                    if (!dropped && lost.builder.bodies.size() == 2) lost.builder.loseAnswers.set(1);
                };
                longOnesDone(lost, lost.go(), "early, lost");
                check(lost.builder.whileSuiteWaits.size() == 2 && lost.builder.executions.get() == 74 + 4, "early, lost: " + lost.builder.whileSuiteWaits
                    + " " + lost.builder.executions + "\n" + lost.log());
                check(lost.builder.bodies.size() > lost.builder.requests.size(), "early, lost: one was sent again: " + lost.builder.bodies.size());
            } finally {
                lost.stop();
            }
        }
        // none: the setting says so; there is one tester; the disks are too slow for a run alone; a failure is repeated once only
        for (String why : new String[] {"off", "one", "slow", "once", "never"}) {
            Properties p = new Properties();
            if (why.equals("off")) p.setProperty("alone_early_minutes", "0");
            if (why.equals("one")) p.setProperty("testers", "10.0.0.1:8090");
            if (why.equals("once")) p.setProperty("testcase_retry_num", "1");
            if (why.equals("never")) p.setProperty("alone_budget_minutes", "0");
            Run none = longOnes("msg-early-none-" + why, p);
            try {
                if (why.equals("slow")) {
                    none.builder.disks = n -> new JSONObject[] {slowForAlone(840), slowForAlone(840)};
                    none.timing.slowDiskWaitMs = 100;
                }
                QahomeRunner.Outcome o = none.go();
                if (why.equals("once") || why.equals("never")) check(o == QahomeRunner.Outcome.IMPORTED && none.items().get("fail").startsWith("NOK/"), "early, none: " + none.items());
                else longOnesDone(none, o, "early, " + why);
                check(none.builder.whileSuiteWaits.isEmpty(), "early, " + why + ": all wait for the suite's end: " + none.builder.whileSuiteWaits);
            } finally {
                none.stop();
            }
        }
    }

    /** Killed before any event around the early runs and started again: the same rows, and no case runs once more because of it. */
    static void longOnesEarlyAndKilled() throws Exception {
        List<String> events = Files.readAllLines(new File(root, "state-msg-early/msg-early/run.jsonl").toPath());
        int some = 0;
        for (int n = 1; n <= events.size() + 1; n++) {
            // each event but the results of the cases that pass, and some of those
            if (n <= events.size() && events.get(n - 1).contains("/pass_") && events.get(n - 1).contains("\"entry\"") && some++ % 9 != 0) continue;
            Run r = longOnes("msg-early-" + n, new Properties());
            try {
                r.timing.crashBeforeEvent = n;
                try {
                    r.go();
                } catch (QahomeRunner.Crash c) {
                    // the next start goes on
                }
                r.timing.crashBeforeEvent = 0;
                String what = "early, killed before event " + n;
                longOnesDone(r, r.go(), what);
                check(r.builder.executions.get() == 74 + 4, what + ": no case runs again because of it: " + r.builder.executions);
            } finally {
                r.stop();
            }
        }
    }

    /** A runner that dies before each of its ledger events in turn, then a new runner for the same message. */
    static void crashes() throws Exception {
        int events = Files.readAllLines(new File(root, "state-msg-normal/msg-normal/run.jsonl").toPath()).size();
        check(events > 10, "crashes: the normal run had " + events + " ledger events");
        int executionsMax = 0;
        for (int n = 1; n <= events + 1; n++) {
            Run r = new Run("msg-crash-" + n, new Properties());
            try {
                r.timing.crashBeforeEvent = n;
                boolean died = false;
                try {
                    r.go();
                } catch (QahomeRunner.Crash c) {
                    died = true;
                }
                r.timing.crashBeforeEvent = 0;
                QahomeRunner.Outcome o = r.go();
                String what = "crash before event " + n + (died ? "" : " (ran through)");
                check(o == QahomeRunner.Outcome.IMPORTED, what + ": imported after the restart: " + o + "\n" + r.log());
                check(r.items().equals(withSkipped(EXPECTED)), what + ": the same rows, none twice: " + r.items());
                check(r.retryLog().equals(Arrays.asList("fail", "fail", "flaky")), what + ": the same failed runs: " + r.retryLog());
                check(r.imports.get() == 1 && r.db.table("verify_main").size() == 1, what + ": one import");
                check(r.db.table("shell_main").size() == 1, what + ": one shell_main");
                executionsMax = Math.max(executionsMax, r.builder.executions.get());
            } finally {
                r.stop();
            }
        }
        check(executionsMax == 10, "crashes: no case runs again because of a restart, wherever the runner died: max "
            + executionsMax + " executions");
    }

    /** The Builder takes a request and its answer gets lost, twice in a row and again for the alone runs. */
    static void lostAnswers() throws Exception {
        Run r = new Run("msg-lost", new Properties());
        try {
            r.builder.loseAnswers.set(2);
            r.builder.refuse.set(2);
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "lost answers: the same rows: " + o + " " + r.items());
            check(r.builder.executions.get() == 10, "lost answers: every case ran as often as without: " + r.builder.executions.get());
            check(r.builder.requests.size() == 4, "lost answers: four requests: " + r.builder.requests.keySet());
            List<String> keys = new ArrayList<>();
            for (JSONObject b : r.builder.bodies) keys.add(b.getJSONObject("regression").getString("key"));
            check(keys.equals(Arrays.asList("s1", "s2", "s3", "s3", "s3", "s4", "s5", "s6")), "lost answers: a refused key is spent, a lost one is sent again: " + keys);
        } finally {
            r.stop();
        }
    }

    /** 15 requests in a row fail at once (a package store that is away for a while): no case is given up for them. */
    static void requestsFail() throws Exception {
        Run r = new Run("msg-fails", new Properties());
        try {
            r.builder.failSuite.set(15);
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "requests fail: then every case has its row: " + o + " " + r.items());
            check(r.main().get("comment") == null || String.valueOf(r.main().get("comment")).isEmpty(), "requests fail: nothing to say in the end: "
                + r.main().get("comment"));
            check(r.log().contains("ended error: package download failed"), "requests fail: the log has the Builder's reason");
        } finally {
            r.stop();
        }
    }

    static void nothingRuns() throws Exception {
        Run r = new Run("msg-nothing", new Properties());
        try {
            r.builder.failSuite.set(Integer.MAX_VALUE);
            r.timing.infraWaitMs = 2_500;
            long start = System.currentTimeMillis();
            QahomeRunner.Outcome o = r.go();
            long took = System.currentTimeMillis() - start;
            check(o == QahomeRunner.Outcome.NOTHING_TESTED && took >= 2_400 && took < 30_000, "nothing runs: given up after infra_wait_minutes: " + o + " " + took);
            int sent = r.builder.requests.size();
            check(sent >= 5 && sent <= 40, "nothing runs: the requests come with pauses: " + sent);
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.startsWith("Not imported by the runner: no case could be tested\n6 case(s) could not be tested") && comment.contains("package download failed: HTTP 503"),
                "nothing runs: the comment has the reason: " + comment);
        } finally {
            r.stop();
        }
    }

    /** The suite runs, then no request for the failed cases does: they are recorded from the suite, not dropped. */
    static void aloneFails() throws Exception {
        Run r = new Run("msg-alone", new Properties());
        try {
            r.builder.failAlone.set(Integer.MAX_VALUE);
            r.timing.infraWaitMs = 4_000;
            QahomeRunner.Outcome o = r.go();
            Map<String, String> expected = new TreeMap<>(EXPECTED);
            expected.put("flaky", "NOK/0/N/N");
            expected.put("fail", "NOK/0/N/N");
            expected.put("slow", "NOK/0/Y/N");
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(expected)), "alone runs fail: recorded from the suite: " + r.items());
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.startsWith("2 failed case(s) were not run alone: no result for"), "alone runs fail: the comment says so: " + comment);
        } finally {
            r.stop();
        }
        // one case of the suite is left that nobody can run: the failed cases do not wait for it
        r = new Run("msg-leftover", new Properties());
        r.timing.infraWaitMs = 8_000;
        try {
            r.builder.plan.add("lost");
            r.builder.neverPlaced.add("lost");
            QahomeRunner.Outcome o = r.go();
            List<String> alone = new ArrayList<>();
            int n = 0;
            int first = 0;
            for (JSONObject b : r.builder.bodies) {
                n++;
                if (b.getJSONObject("regression").has("maxPerTester")) {
                    first = first == 0 ? n : first;
                    alone.add(b.getJSONObject("regression").optInt("testerMaxTests") + "/" + b.getJSONArray("tests").length());
                }
            }
            check(o == QahomeRunner.Outcome.IMPORTED && alone.equals(Arrays.asList("4/2", "4/1")) && first > 4 && first < n - 3,
                "a leftover of the suite: the failed cases run meanwhile, at low load: " + alone + " request " + first + " of " + n);
        } finally {
            r.stop();
        }
    }

    static void builderAway() throws Exception {
        Run r = new Run("msg-away", new Properties());
        try {
            r.builder.caseMs = 60;
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(250);
                    r.builder.calls.set(0);
                    r.builder.away = true;
                    Thread.sleep(600);
                    r.builder.away = false;
                } catch (InterruptedException ignore) {
                    // ends
                }
            });
            t.start();
            QahomeRunner.Outcome o = r.go();
            t.join();
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "Builder away: the same rows: " + o + " " + r.items());
            check(r.builder.calls.get() < 80, "Builder away: asked with pauses: " + r.builder.calls.get());
            check(r.builder.executions.get() == 10, "Builder away: nothing ran twice: " + r.builder.executions.get());
        } finally {
            r.stop();
        }
    }

    static void stuckRequest() throws Exception {
        Run r = new Run("msg-stuck", new Properties());
        try {
            r.builder.hang.set(1);
            r.timing.stuckMs = 400;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)) && r.builder.removed.size() == 1,
                "a request that hangs: cancelled, its cases sent again: " + o + " " + r.builder.removed);
        } finally {
            r.stop();
        }
    }

    static void crashReport() throws Exception {
        Run r = new Run("msg-cores", new Properties());
        try {
            r.builder.plan.add("core2");
            r.builder.entries = e -> {
                String n = name(e.getString("test"));
                if (n.startsWith("core")) {
                    e.getJSONObject("result").getJSONObject("regression").getJSONObject("health").put("diskStallMs", 60_000).put("diskSyncMaxMs", n.equals("core2") ? 95_400 : 59_999);
                }
                return e;
            };
            check(r.go() == QahomeRunner.Outcome.IMPORTED && "NOK/0/N/Y".equals(r.items().get("core2")), "crash report: imported, a crash is final whatever the disk did: " + r.items());
            // a restart reads the crashes from its ledger
            for (int i = 0; i < 2; i++) {
                String report = new String(Files.readAllBytes(new File(r.cfg.runDir(), "report.txt").toPath()), StandardCharsets.UTF_8);
                check(report.contains("Crashes found: 3, 2 different\n"), "crash report: how many: " + report);
                check(report.contains("  2x Core dumped in qexec_execute at query_executor.c:1\n     full: qa@10.0.0.1:22 ~/ERROR_BACKUP/AUTO_x_20261223_120000.tar.gz\n     case: "
                    + path("core") + "\n     case: " + path("core2") + " (the disk stood still for 95 s while it ran)\n"),
                    "crash report: by SUMMARY, with the full archive, and a disk that stood still: " + report);
                check(report.contains("\nCrash without an archive: " + path("core2") + ": Core dumped in qexec_execute at query_executor.c:1 (tar failed)\n"),
                    "crash report: a crash whose archive failed: " + report);
                check(report.contains("\nCrash on a tester that was not healthy, not in QAHome: " + path("fault1") + ": Core dumped in on_a_full_disk, qa@10.0.0.1:22 ~/ERROR_BACKUP/AUTO_f_20261223_120000.tar.gz\n"),
                    "crash report: a crash during a system fault: " + report);
                check(r.go() == QahomeRunner.Outcome.IMPORTED, "crash report: the message again");
            }
        } finally {
            r.stop();
        }
    }

    static void budget() throws Exception {
        Properties p = new Properties();
        p.setProperty("alone_budget_minutes", "0");
        budget(new Run("msg-budget", p), false);
        // the time runs out while the alone request is going: it is cancelled, its cases recorded from their first run
        Run r = new Run("msg-budget-out", new Properties());
        r.timing.aloneBudgetMs = 1;
        r.builder.aloneHangs = true;
        budget(r, true);
        heldBack("msg-budget-held", 60_000, 5_000, "OK/1/N/N", false);
        heldBack("msg-budget-slow", 300, 5_000, "NOK/0/N/N", false);   // the testers hold no case back for longer than that
        heldBack("msg-budget-waves", 1_500, 1_000, "NOK/0/N/N", false);   // nor again and again
        heldBack("msg-budget-other", 60_000, 5_000, "OK/1/N/N", true);
        heldBack("msg-budget-gone", 60_000, 5_000, "NOK/0/N/N", true);   // the slow one goes, and the other is quick: that is no wait for a disk
        heldBackOneOfTwo();
    }

    /**
     * The disks turn slow when the failed case is at the testers: they hold it back for five seconds, longer than the time for
     * alone runs. slowMs: they are fast for a fifth of a second after so long a time. other: the second tester, away until the case
     * was sent, is back and quick; it is of no use for this request.
     */
    private static void heldBack(String msg, long waitMs, long slowMs, String flaky, boolean other) throws Exception {
        Run r = new Run(msg, new Properties());
        try {
            r.builder.plan.clear();
            r.builder.plan.addAll(Arrays.asList("pass", "flaky"));
            r.timing.testerCheckMs = 100;
            r.timing.aloneBudgetMs = 2_000;
            r.timing.slowDiskWaitMs = waitMs;
            r.builder.aloneHangs = true;
            java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();
            if (other) r.builder.deadTester = "10.0.0.2:8090";
            r.builder.onAccept = () -> {
                if (r.builder.bodies.size() < 2) return;
                sent.compareAndSet(0, System.nanoTime());
                r.builder.deadTester = null;
            };
            r.builder.disks = n -> {
                long ms = sent.get() == 0 ? 0 : (System.nanoTime() - sent.get()) / 1_000_000;
                boolean slow = sent.get() != 0 && ms < 5_000 && ms % (slowMs + 200) < slowMs;
                if (ms >= 5_000) r.builder.aloneHangs = false;
                if (ms >= 400 && msg.endsWith("gone")) r.builder.deadTester = "10.0.0.1:8090";
                return new JSONObject[] {slowForAlone(840).put("slowForAlone", slow), slowForAlone(700).put("slowForAlone", slow && !other)};
            };
            check(r.go() == QahomeRunner.Outcome.IMPORTED && flaky.equals(r.items().get("flaky")), "held back for a slow disk, at most " + waitMs + " ms: "
                + r.items() + "\n" + r.log());
        } finally {
            r.stop();
        }
    }

    /** Two failed cases at once, each at its tester: the disk of the last one's is slow, and the time of the other one counts. */
    private static void heldBackOneOfTwo() throws Exception {
        Run r = oneLongCase("msg-budget-two", null, "flaky_01", "flaky_02");
        try {
            r.timing.testerCheckMs = 100;
            r.timing.aloneBudgetMs = 1_000;
            r.timing.slowDiskWaitMs = 60_000;
            r.builder.aloneHangs = true;
            r.builder.lastEnds = () -> r.builder.early.size() == 1;
            java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();
            r.builder.disks = n -> {
                FakeBuilder.Req second = r.builder.requests.get("req_3");
                if (second != null) sent.compareAndSet(0, System.nanoTime());
                boolean slow = sent.get() != 0 && System.nanoTime() - sent.get() < 8_000_000_000L;
                if (sent.get() != 0 && !slow) r.builder.aloneHangs = false;
                return new JSONObject[] {slowForAlone(840).put("slowForAlone", slow && second.node.startsWith("10.0.0.1:")),
                    slowForAlone(700).put("slowForAlone", slow && second.node.startsWith("10.0.0.2:"))};
            };
            QahomeRunner.Outcome o = r.go();
            check(r.builder.requests.size() == 3 && !r.builder.requests.get("req_2").node.equals(r.builder.requests.get("req_3").node),
                "one of two held back: one failed case at each tester: " + r.log());
            check(o == QahomeRunner.Outcome.IMPORTED && r.items().get("flaky_01").equals("NOK/0/N/N") && r.items().get("flaky_02").equals("NOK/0/N/N"),
                "one of two held back: the other one's time counts: " + r.items() + "\n" + r.log());
        } finally {
            r.stop();
        }
    }

    static void budget(Run r, boolean cancelled) throws Exception {
        try {
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "budget 0: imported: " + o);
            Map<String, String> expected = new TreeMap<>(EXPECTED);
            expected.put("flaky", "NOK/0/N/N");
            expected.put("fail", "NOK/0/N/N");
            expected.put("slow", "NOK/0/Y/N");
            check(r.items().equals(withSkipped(expected)), "budget 0: failures recorded from their first run: " + r.items());
            check(r.retryLog().equals(Arrays.asList("fail", "flaky")), "budget 0: the first runs stay in shell_retry_log (D16)");
            check(String.valueOf(r.main().get("comment")).contains("2 failed case(s) were not run alone"), "budget 0: the comment says so: "
                + r.main().get("comment"));
            check(!cancelled || r.builder.removed.size() == 1, "budget out: the alone request is cancelled: " + r.builder.removed);
        } finally {
            r.stop();
        }
    }

    /** A failed case runs again up to testcase_retry_num times, as with CTP; a timeout only with alone_timeouts=yes, and once. */
    static void repeats() throws Exception {
        String[][] all = {
            {"2", "no", "OK/2/N/N", "NOK/2/N/N", "NOK/0/Y/N", "{fail=[0, 1], stubborn=[0, 1]}"},
            {"1", "yes", "NOK/1/N/N", "NOK/1/N/N", "OK/1/N/N", "{fail=[0], slow=[0], stubborn=[0]}"},
            {"0", "no", "NOK/0/N/N", "NOK/0/N/N", "NOK/0/Y/N", "{}"}};
        for (String[] a : all) {
            String what = "testcase_retry_num=" + a[0] + ", alone_timeouts=" + a[1] + ": ";
            Properties p = new Properties();
            p.setProperty("testcase_retry_num", a[0]);
            p.setProperty("alone_timeouts", a[1]);
            Run r = new Run("msg-repeats-" + a[0], p);
            try {
                r.builder.plan.clear();
                r.builder.plan.addAll(Arrays.asList("pass", "stubborn", "fail", "slow"));
                QahomeRunner.Outcome o = r.go();
                Map<String, String> expected = new TreeMap<>();
                expected.put("pass", "OK/0/N/N");
                expected.put("stubborn", a[2]);
                expected.put("fail", a[3]);
                expected.put("slow", a[4]);
                check(o == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(expected)), what + r.items());
                check(r.failedRuns().toString().equals(a[5]), what + "shell_retry_log: " + r.failedRuns());
            } finally {
                r.stop();
            }
        }
    }

    /** docker_test_image is a tag that moves: a tester that started later may run its cases in another system. */
    static void images() throws Exception {
        Run r = new Run("msg-images", new Properties());
        try {
            r.builder.newerImage = true;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.report().contains("\nConfiguration: the cases ran in different test images "
                + "(docker_test_image of the testers): 10.0.0.1:8090 de3c567712fd, 10.0.0.2:8090 e10b234d3efd\n"), "images: the report names them: " + r.report());
        } finally {
            r.stop();
        }
    }

    /** A case that reports neither OK nor NOK has passed, as in CTP, and QAHome shows an ordinary OK: only the report names it. */
    static void nothingChecked() throws Exception {
        Run r = new Run("msg-nocheck", new Properties());
        try {
            r.builder.plan.clear();
            r.builder.plan.addAll(Arrays.asList("pass", "nocheck", "late", "fail"));
            QahomeRunner.Outcome o = r.go();
            Map<String, String> items = r.items();
            check(o == QahomeRunner.Outcome.IMPORTED && "OK/0/N/N".equals(items.get("nocheck")) && "OK/1/N/N".equals(items.get("late")),
                "nothing checked: passed, as in CTP: " + o + " " + items);
            check(r.report().contains("\nPassed without any check: 2\n  " + path("late") + "\n  " + path("nocheck") + "\nSuite: "),
                "nothing checked: the report names the two, also the one that passed in its second run: " + r.report());
            check(new File(r.cfg.runDir(), "report.txt").delete() && r.go() == QahomeRunner.Outcome.IMPORTED
                && r.report().contains("\nPassed without any check: 2\n"), "nothing checked: so does a restarted runner, from its ledger: " + r.report());
        } finally {
            r.stop();
        }
    }

    static void onlyFaults() throws Exception {
        Run r = new Run("msg-faults", new Properties());
        try {
            r.builder.onlyFaults = true;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.NOTHING_TESTED, "only faults: nothing tested, no import: " + o);
            check(r.imports.get() == 0, "only faults: no import call");
            Map<String, String> items = r.items();
            check(items.equals(skippedRows), "only faults: no row of a case that ran: " + items);
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.startsWith("Not imported by the runner: no case could be tested\n6 case(s) could not be tested") && comment.contains("4 system fault(s) on 2 tester(s), last: free disk space"),
                "only faults: the comment names the cases and why: " + comment);
            check(r.builder.executions.get() == 6 * 4, "only faults: each case 4 times (infra_max_tries): " + r.builder.executions.get());
            check(r.report().contains("\nSystem fault, 24x, the first: free disk space fell to "), "only faults: reasons that differ in a number count as one: " + r.report());
        } finally {
            r.stop();
        }
    }

    static void noTester() throws Exception {
        Run r = new Run("msg-notester", new Properties());
        try {
            r.builder.testers = "error";
            r.timing.infraWaitMs = 300;
            QahomeRunner.Outcome o = r.go();
            r.timing.infraWaitMs = 60_000;
            check(o == QahomeRunner.Outcome.STOPPED, "no tester: stopped, so that the script starts it again: " + o);
            check(r.main() == null && r.db.table("shell_items").isEmpty(), "no tester: nothing in QAHome");
            check(r.log().contains("no usable tester") && r.report().contains("\nWhy: no usable tester for "), "no tester: log and report say why: " + r.report());
            r.builder.testers = "ok";
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "no tester: the next start does the whole run: " + r.items());
        } finally {
            r.stop();
        }
    }

    static JSONObject disk(boolean slow, long ms, String problem) {
        return new JSONObject().put("ok", problem.isEmpty()).put("problem", problem).put("slow", slow).put("syncMs", ms).put("pausedMs", slow ? 60_000 : 0);
    }

    /** Too slow for a run alone, but not for a suite. */
    static JSONObject slowForAlone(long ms) {
        return disk(false, ms, "").put("slowForAlone", true);
    }

    /** A case that has three system faults, each a quarter of the patience, and passes then. The disks turn slow after so many requests. */
    private static void fourTries(String msg, int slowAfter, boolean waits) throws Exception {
        Run r = new Run(msg, new Properties());
        try {
            FakeBuilder b = r.builder;
            b.plan.clear();
            b.plan.add("pass");
            b.caseMs = 1_050;
            b.entries = e -> {
                if (b.bodies.size() < 4) e.getJSONObject("result").getJSONObject("regression").put("fault", "free disk space fell to 3 MB");
                return e;
            };
            r.timing.infraWaitMs = 4_000;
            r.timing.slowDiskWaitMs = 2_000;
            r.timing.testerCheckMs = 50;
            b.disks = n -> new JSONObject[] {disk(b.bodies.size() >= slowAfter, 900, ""), disk(b.bodies.size() >= slowAfter, 700, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && "OK/0/N/N".equals(r.items().get("pass")) && b.bodies.size() == 4
                && r.log().contains("too slow for a run alone") && r.log().contains("the disk of every tester is slow") == waits, msg + ": " + r.items() + "\n" + r.log());
        } finally {
            r.stop();
        }
    }

    /** A slow disk is a warning, and failed cases run alone elsewhere, or later; a disk that hangs leaves the tester out. */
    static void slowDisks() throws Exception {
        Run r = new Run("msg-slowdisk-older", new Properties());
        try {
            r.builder.older = true;
            r.builder.disks = n -> new JSONObject[] {disk(true, 900, ""), disk(false, 9, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "an older Builder: the same rows: " + r.items());
            aloneOn(r, "10.0.0.2:8090", "an older Builder");
        } finally {
            r.stop();
        }

        r = new Run("msg-slowdisk-one", new Properties());
        try {
            r.builder.disks = n -> new JSONObject[] {disk(true, 900, ""), disk(false, 9, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "one slow disk: the same rows: " + r.items());
            check(r.builder.bodies.get(0).getJSONArray("workerIps").length() == 2, "one slow disk: the suite uses both testers");
            aloneOn(r, "10.0.0.2:8090", "one slow disk");
            check(r.report().contains("Disk of 10.0.0.1:8090: slow at 1 of 1 looks; a synced 4 KB write took at most 900 ms")
                && r.report().contains("Disk of 10.0.0.2:8090: slow at 0 of 1 looks; a synced 4 KB write took at most 9 ms (median of 2 min)\n")
                && !r.report().contains("the disk stood still"),   // the answers of an older tester say nothing of that
                "one slow disk: the report: " + r.report());
        } finally {
            r.stop();
        }

        r = new Run("msg-slowdisk-alone", new Properties());
        try {
            r.builder.plan.remove("fault1");
            Map<String, String> expected = new TreeMap<>(EXPECTED);
            expected.remove("fault1");
            r.builder.disks = n -> new JSONObject[] {disk(false, 9, "").put("slowForAlone", false), slowForAlone(840)};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(expected)), "too slow for a run alone: the same rows: " + r.items());
            aloneOn(r, "10.0.0.1:8090", "too slow for a run alone");
            check(r.log().contains("tester 10.0.0.2:8090: its disk is too slow for a run alone (a synced 4 KB write takes 840 ms)")
                && r.report().contains("Disk of 10.0.0.2:8090: slow at 0 of 1 looks"), "too slow for a run alone: the log says so, the suite was not held: " + r.report());
        } finally {
            r.stop();
        }

        r = new Run("msg-slowdisk-old", new Properties());
        try {
            r.builder.disks = n -> new JSONObject[] {slowForAlone(n == 1 ? 840 : 9).put("slowForAlone", n == 1), slowForAlone(n == 1 ? 700 : 9).put("slowForAlone", n == 1)};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "an old look: the same rows: " + r.items());
            check(r.builder.looks.get() == 2 && !r.log().contains("the disk of every tester is slow") && !r.report().contains("ran again waited"),
                "an old look: the disks are looked at again before anybody waits for them: " + r.builder.looks.get() + " looks\n" + r.log());
        } finally {
            r.stop();
        }

        r = new Run("msg-slowdisk-both", new Properties());
        try {
            r.builder.plan.remove("fault1");
            Map<String, String> expected = new TreeMap<>(EXPECTED);
            expected.remove("fault1");
            r.timing.testerCheckMs = 100;
            r.builder.disks = n -> new JSONObject[] {disk(true, 900, ""), disk(n < 20, n < 20 ? 700 : 12, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(expected)), "both slow: the same rows: " + r.items());
            check(r.builder.looks.get() >= 20 && r.log().contains("the disk of every tester is slow: the cases that run again wait, at most 30 min")
                && r.log().contains("fast enough again: [10.0.0.2:8090]"), "both slow: the alone runs waited for one: " + r.log());
            check(r.report().contains("Cases that ran again waited "), "both slow: the report: " + r.report());
        } finally {
            r.stop();
        }

        // all that is left of the suite met a system fault: on the same bad disk it would meet the next one
        r = new Run("msg-slowdisk-faults", new Properties());
        try {
            List<String> sent = Collections.synchronizedList(new ArrayList<>());
            FakeBuilder b = r.builder;
            b.onAccept = () -> sent.add((b.looks.get() < 20 ? "slow " : "fast ") + b.bodies.get(sent.size()).getJSONArray("workerIps"));
            r.timing.testerCheckMs = 100;
            b.disks = n -> new JSONObject[] {disk(true, 900, ""), disk(n < 20, n < 20 ? 700 : 12, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "slow, a system fault: the same rows: " + r.items());
            check(sent.equals(Arrays.asList("slow [\"10.0.0.1:8090\",\"10.0.0.2:8090\"]", "fast [\"10.0.0.2:8090\"]",
                "fast [\"10.0.0.1:8090\",\"10.0.0.2:8090\"]", "fast [\"10.0.0.1:8090\",\"10.0.0.2:8090\"]")),
                "slow, a system fault: the case waits, and goes where it met none: " + sent + "\n" + r.log());
            aloneOn(r, "10.0.0.2:8090", "slow, a system fault");
        } finally {
            r.stop();
        }

        faultThere("msg-slowdisk-other", false);
        faultThere("msg-slowdisk-back", true);

        r = new Run("msg-slowdisk-rest", new Properties());
        try {
            r.builder.plan.clear();
            r.builder.plan.addAll(Arrays.asList("fault1", "pass_1", "pass_2"));
            r.builder.deadTester = "10.0.0.2:8090";
            r.builder.interruptAfter.set(2);
            r.builder.disks = n -> new JSONObject[] {disk(true, 900, ""), disk(true, 700, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.builder.bodies.size() == 2 && r.builder.bodies.get(1).getJSONArray("tests").length() == 2
                && !r.log().contains("the disk of every tester is slow"), "slow, cases that have not run yet: the suite goes on: " + r.log());
        } finally {
            r.stop();
        }

        fourTries("msg-slowdisk-last", 3, false);   // the last try does not wait until the case is given up
        fourTries("msg-slowdisk-held", 0, true);   // the wait costs no try: with it only two would fit into the patience

        r = new Run("msg-slowdisk-stays", new Properties());
        try {
            r.timing.testerCheckMs = 100;
            r.timing.slowDiskWaitMs = 300;
            r.builder.disks = n -> new JSONObject[] {disk(true, 900, ""), disk(true, 700, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED && r.items().equals(withSkipped(EXPECTED)), "slow all night: the same rows: " + r.items());
            check(r.log().contains("the disks are slow still: the cases run all the same") && r.log().split("the disk of every tester is slow", -1).length == 2,
                "slow all night: they run in the end, and wait once in all: " + r.log());
        } finally {
            r.stop();
        }

        r = new Run("msg-disk-hangs", new Properties());
        try {
            r.builder.disks = n -> new JSONObject[] {disk(true, 20_000, "a synced 4 KB write to /work has been waiting for 20 s"), disk(false, 9, "")};
            check(r.go() == QahomeRunner.Outcome.IMPORTED, "a disk hangs: imported");
            for (JSONObject b : r.builder.bodies) {
                check("[\"10.0.0.2:8090\"]".equals(b.getJSONArray("workerIps").toString()), "a disk hangs: that tester gets nothing: " + b.getJSONArray("workerIps"));
            }
            check(r.report().contains("Left out 10.0.0.1:8090: its disk hangs: a synced 4 KB write to /work has been waiting for 20 s"),
                "a disk hangs: the report: " + r.report());
        } finally {
            r.stop();
        }
    }

    /**
     * The failed cases ran on this tester, but both were named: the Builder goes by the disks as they are when a case is due.
     * An older one does not, and knows only this tester.
     */
    private static void aloneOn(Run r, String node, String what) {
        for (JSONObject b : r.builder.bodies) {
            JSONObject o = b.getJSONObject("regression");
            boolean alone = o.has("maxPerTester");
            int named = b.getJSONArray("workerIps").length();
            check(o.has("quickDiskFirst") == (alone && !r.builder.older) && (!alone || named == (r.builder.older ? 1 : 2)), what + ": both testers for the runs alone, by their disks: " + b);
        }
        for (FakeBuilder.Req q : r.builder.requests.values()) check(!q.alone || q.node.equals(node), what + ": alone runs on the other tester: " + q.node);
    }

    /**
     * A case has a system fault on the first tester, whose disk is quick, and that of the second one is slow at first. The case
     * waits for it; but when the fault was the disk's, which is over, the first one can have it again.
     */
    private static void faultThere(String msg, boolean disk) throws Exception {
        Run r = new Run(msg, new Properties());
        try {
            FakeBuilder b = r.builder;
            b.plan.clear();
            b.plan.addAll(Arrays.asList("pass", "fault1"));
            b.entries = e -> {
                JSONObject seen = e.getJSONObject("result").getJSONObject("regression");
                if (!seen.getString("fault").isEmpty()) seen.put("diskFault", disk);
                return e;
            };
            r.timing.testerCheckMs = 100;
            b.disks = n -> new JSONObject[] {disk(false, 9, ""), disk(n < 20, n < 20 ? 700 : 12, "")};
            int[] looks = new int[1];
            b.onAccept = () -> looks[0] = b.looks.get();
            check(r.go() == QahomeRunner.Outcome.IMPORTED && "OK/0/N/N".equals(r.items().get("fault1")) && b.bodies.size() == 2, msg + ": " + r.items() + "\n" + r.log());
            JSONObject second = b.bodies.get(1);
            check(second.getJSONArray("workerIps").toString().equals(disk ? "[\"10.0.0.1:8090\",\"10.0.0.2:8090\"]" : "[\"10.0.0.2:8090\"]")
                && second.getJSONObject("regression").has("quickDiskFirst") == disk && b.requests.get("req_2").node.equals(disk ? "10.0.0.1:8090" : "10.0.0.2:8090"),
                msg + ": where it runs again: " + second);
            check((looks[0] >= 20) != disk && r.log().contains("the disk of every tester that can take them is slow: the cases that run again wait, at most 30 min") != disk
                && r.log().contains("fast enough again: [10.0.0.2:8090]") != disk, msg + ": it waits for that disk, or not: " + looks[0] + " looks\n" + r.log());
        } finally {
            r.stop();
        }
    }

    /** The answer of a tester for a case that reached its time limit while the disk was slow. */
    static JSONObject slowTimeout(JSONObject entry) {
        entry.getJSONObject("result").getJSONObject("regression").put("timedOut", true).put("result", "").put("diskFault", true)
            .put("fault", "the disk was slow in 83% of the time (a synced 4 KB write took up to 42 s), and the case timed out");
        return entry;
    }

    /** A disk that is slow for an hour excuses one timeout of a case, not two: the second is its result, and no system fault. */
    static void slowTimeouts() throws Exception {
        Run r = new Run("msg-slowtimeouts", new Properties());
        try {
            r.builder.plan.clear();
            r.builder.plan.addAll(Arrays.asList("pass", "once", "hangs"));
            Set<String> seen = ConcurrentHashMap.newKeySet();
            r.builder.entries = e -> {
                String n = name(e.getString("test"));
                return n.equals("hangs") || n.equals("once") && seen.add(n) ? slowTimeout(e) : e;
            };
            check(r.go() == QahomeRunner.Outcome.IMPORTED, "timeouts on a slow disk: imported");
            Map<String, String> expected = new TreeMap<>();
            expected.put("pass", "OK/0/N/N");
            expected.put("once", "OK/0/N/N");
            expected.put("hangs", "NOK/0/Y/N");
            check(r.items().equals(withSkipped(expected)) && r.builder.executions.get() == 5, "timeouts on a slow disk: " + r.items() + " after " + r.builder.executions.get());
            check(r.report().contains("\nSystem fault, 2x: the disk was slow in 83% of the time"), "timeouts on a slow disk: the report: " + r.report());
        } finally {
            r.stop();
        }
    }

    static void neverPlaced() throws Exception {
        Run r = new Run("msg-unplaced", new Properties());
        r.timing.infraWaitMs = 8_000;
        try {
            r.builder.plan.add("lost");
            r.builder.neverPlaced.add("lost");
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "never placed: the others are imported: " + o);
            check(r.items().equals(withSkipped(EXPECTED)), "never placed: no row for it: " + r.items());
            String comment = String.valueOf(r.main().get("comment"));
            check(comment.contains("_t/lost/cases/lost.sh: no result in 12 requests"), "never placed: not tested after 12 requests: " + comment);
            String report = new String(Files.readAllBytes(new File(r.cfg.runDir(), "report.txt").toPath()), StandardCharsets.UTF_8);
            check(report.contains("Not tested: 1"), "never placed: the report");
        } finally {
            r.stop();
        }
    }

    static void importFails() throws Exception {
        Run r = new Run("msg-import", new Properties());
        try {
            r.importWorks = false;
            r.timing.infraWaitMs = 5_000;
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORT_FAILED && r.imports.get() > 3, "import fails: tried again and again, then said so: " + o + " " + r.imports.get());
            check(r.report().contains("\nWhy: the import did not go through for ") && r.report().contains("(no answer: Connection refused); call it by hand once: http://qahome/"),
                "import fails: the report says how to go on: " + r.report());
            r.importWorks = true;
            r.imports.set(1);
            long t = System.currentTimeMillis();
            o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.imports.get() == 2 && r.db.table("verify_main").size() == 1,
                "import fails: the next start imports once: " + o + " " + r.imports.get());
            check(System.currentTimeMillis() - t < 30_000, "import fails: the refused calls are over, the next start calls at once");
            // imported, but the runner died before it wrote so: verify_main says it, no second call
            File ledger = new File(r.cfg.runDir(), "run.jsonl");
            List<String> lines = new ArrayList<>(Files.readAllLines(ledger.toPath()));
            check(lines.get(lines.size() - 1).contains("\"imported\""), "import: the ledger ends with imported");
            lines.remove(lines.size() - 1);
            Files.write(ledger.toPath(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
            o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED && r.imports.get() == 2, "import: verify_main is asked before a call: " + r.imports.get());
        } finally {
            r.stop();
        }
    }

    static void earlierRuns() throws Exception {
        File state = new File(root, "state-early");
        File old = new File(state, "msg-old");
        old.mkdirs();
        Files.write(new File(old, "run.jsonl").toPath(), ("{\"e\":\"request\",\"taskId\":\"req_a\",\"phase\":\"SUITE\",\"cases\":[]}\n"
            + "{\"e\":\"request\",\"taskId\":\"req_b\",\"phase\":\"SUITE\",\"cases\":[]}\n{\"e\":\"ended\",\"taskId\":\"req_a\"}\n")
            .getBytes(StandardCharsets.UTF_8));
        Properties shared = new Properties();
        shared.setProperty("state_dir", state.getPath());
        Run r = new Run("msg-new", shared);
        try {
            QahomeRunner.Outcome o = r.go();
            check(o == QahomeRunner.Outcome.IMPORTED, "earlier runs: this run is imported");
            check(r.builder.removed.contains("req_b") && !r.builder.removed.contains("req_a"), "earlier runs: their open request is cancelled: "
                + r.builder.removed);
            check(new File(old, "no_open_requests").isFile() && new File(state, "msg-new/no_open_requests").isFile(),
                "earlier runs: marked, not asked again, as is a run that ended");
            int before = r.builder.removed.size();
            Run r2 = new Run("msg-new2", shared);
            try {
                r2.go();
                check(!r2.builder.removed.contains("req_b"), "earlier runs: a marked run is not asked again");
            } finally {
                r2.stop();
            }
            check(before >= 1, "earlier runs: removed " + before);
            // its runner was killed, and the script that started it waits before it does so again
            File pause = new File(state, "msg-pause");
            pause.mkdirs();
            Files.write(new File(pause, "run.jsonl").toPath(), "{\"e\":\"request\",\"taskId\":\"req_c\",\"phase\":\"SUITE\",\"cases\":[]}\n".getBytes(StandardCharsets.UTF_8));
            String stat = new String(Files.readAllBytes(new File("/proc/self/stat").toPath()), StandardCharsets.UTF_8);
            String me = stat.substring(0, stat.indexOf(' ')), since = stat.substring(stat.lastIndexOf(')') + 2).split(" ")[19];
            for (String starter : new String[] {me + " " + since, me + " 1", ""}) {
                Files.write(new File(pause, "starter").toPath(), (starter + "\n").getBytes(StandardCharsets.UTF_8));
                Run p = new Run("msg-pause-" + starter.length(), shared);
                try {
                    p.go();
                    boolean lives = starter.endsWith(" " + since);
                    check(p.builder.removed.contains("req_c") != lives && new File(pause, "no_open_requests").exists() != lives,
                        "earlier runs: one that is started again soon keeps its requests, one without its starter does not: '" + starter + "', " + p.builder.removed);
                } finally {
                    p.stop();
                }
                new File(pause, "no_open_requests").delete();
            }
            check(old.isDirectory(), "earlier runs: a young one stays");
            File journal = new File(old, "run.jsonl");
            File mine = new File(state, "not-a-run");
            mine.mkdirs();
            File refused = new File(state, "msg-refused");
            refused.mkdirs();
            boolean aged = true;
            File settings = new File(state, "msg-settings");   // what a version without this file in its list left of a run
            settings.mkdirs();
            for (String f : new String[] {"msg-refused/message.env", "msg-refused/report.txt", "msg-refused/runner.log", "msg-refused/shell_docker.conf",
                    "msg-old/shell_docker.conf", "msg-old/message.env.tmp", "msg-settings/shell_docker.conf"}) {
                Files.write(new File(state, f).toPath(), new byte[] {'x'});
                aged &= new File(state, f).setLastModified(System.currentTimeMillis() - 15 * 86_400_000L);
            }
            File kept = new File(state, "msg-kept");   // a file that is not a run's
            kept.mkdirs();
            for (String f : new String[] {"run.jsonl", "no_open_requests", "notes"}) {
                Files.write(new File(kept, f).toPath(), new byte[0]);
                aged &= new File(kept, f).setLastModified(System.currentTimeMillis() - 15 * 86_400_000L);
            }
            check(aged && journal.setLastModified(System.currentTimeMillis() - 15 * 86_400_000L) && mine.setLastModified(1_000_000_000_000L), "earlier runs: made old");
            Run r3 = new Run("msg-new3", shared);
            try {
                r3.go();
                check(!old.exists() && new File(state, "msg-new2").isDirectory() && mine.isDirectory(), "earlier runs: deleted after state_keep_days, only runs");
                check(!refused.exists(), "earlier runs: one that never started, too");
                check(!settings.exists(), "earlier runs: and what is left of one, the copy of the settings with the database's password");
                check(new File(kept, "notes").isFile(), "earlier runs: a file that is not a run's stays, with its directory");
            } finally {
                r3.stop();
            }
        } finally {
            r.stop();
        }
    }

    // ------------------------------------------------------------------ plumbing

    static String body(HttpExchange ex) throws IOException {
        InputStream in = ex.getRequestBody();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void send(HttpExchange ex, int code, Object o) throws IOException {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
    }
}
