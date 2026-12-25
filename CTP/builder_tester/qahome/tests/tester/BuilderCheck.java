import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The Builder side of a regression run over HTTP (check_builder.sh): a real Builder process against
 * fake testers and a fake package store. Checks /shell-plan, /testers, /results and the journal,
 * maxPerTester, the rest of a faulty tester, a cancel while a tester stops in the middle of an answer, the lease,
 * and a Builder restart during a request.
 *
 * <p>args: startScript builderPort tcCommit workDirectory
 */
public class BuilderCheck {
    private static int failures;
    private static String startScript;
    private static int port;
    private static String tcCommit;
    /** Has the remotes tc.git and ctp.git; the heads of both are tcCommit. */
    private static java.nio.file.Path work;
    /** HTTP code of the last answer. */
    private static volatile int code;
    private static Process builder;
    /** The testers part of the last /results answer that had one (only while the Builder holds the request). */
    private static JSONArray testersSeen;

    /** A tester that answers like a regression tester: pass, fault or slow, as told. */
    static final class FakeTester {
        final HttpServer server;
        final String node;
        volatile String mode = "ok";        // ok | fault | hangup | stall
        volatile long caseMs = 300;
        volatile String ctp;                // the commit of CTP that the last test came with
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger maxRunning = new AtomicInteger();
        final AtomicInteger tests = new AtomicInteger();
        final AtomicInteger stalled = new AtomicInteger();
        final Set<String> cancelled = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final Map<String, Integer> perRequest = new ConcurrentHashMap<>();
        /** How many tests ran when one of the request started, itself included, at most. */
        final Map<String, Integer> busiest = new ConcurrentHashMap<>();

        FakeTester() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            node = "127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/health", ex -> send(ex, 200, new JSONObject()
                .put("nodeId", node).put("ts", java.time.Instant.now().toString()).put("status", "healthy")
                .put("executionMode", "docker")
                .put("concurrency", new JSONObject().put("max", 8).put("maxWhileHeavy", 8).put("maxAfterHeavy", 8)
                    .put("activeLimit", 8).put("running", running.get()).put("queued", 0))
                .put("capacity", new JSONObject().put("cpu_millicores", 16_000L).put("mem_bytes", 32L << 30)
                    .put("io_read_bytes_per_sec", 500L << 20).put("io_write_bytes_per_sec", 500L << 20)
                    .put("iops", 20_000L).put("net_bytes_per_sec", 125L << 20))
                .put("utilization_reserved", new JSONObject().put("cpu_millicores", 0L).put("mem_bytes", 0L)
                    .put("io_read_bytes_per_sec", 0L).put("io_write_bytes_per_sec", 0L).put("iops", 0L).put("net_bytes_per_sec", 0L))
                .put("regression", new JSONObject().put("tester", node).put("cores", new JSONObject().put("ok", true)))));
            server.createContext("/test", ex -> {
                JSONObject req = new JSONObject(body(ex));
                String id = req.optString("requestId");
                String test = req.optString("testName", req.optString("testKey"));
                tests.incrementAndGet();
                ctp = req.optString("ctpSqlBaseSha", "none");
                perRequest.merge(id, 1, Integer::sum);
                int now = running.incrementAndGet();
                maxRunning.accumulateAndGet(now, Math::max);
                busiest.merge(id, now, Math::max);
                try {
                    long until = System.currentTimeMillis() + caseMs;
                    while (System.currentTimeMillis() < until && !cancelled.contains(id)) {
                        Thread.sleep(20);
                    }
                    if ("hangup".equals(mode)) {
                        ex.close();
                        return;
                    }
                    if ("stall".equals(mode)) {
                        ex.sendResponseHeaders(200, 3_000_000);
                        ex.getResponseBody().write(new byte[100_000]);
                        ex.getResponseBody().flush();
                        stalled.incrementAndGet();
                        while ("stall".equals(mode)) Thread.sleep(50);
                        ex.close();
                        return;
                    }
                    JSONObject reply;
                    if (cancelled.contains(id)) {
                        reply = new JSONObject().put("status", "cancelled").put("test", test);
                    } else if ("fault".equals(mode)) {
                        reply = new JSONObject().put("status", "execution_error").put("test", test).put("message", "System fault: disk full")
                            .put("regression", new JSONObject().put("caseRan", false).put("fault", "free disk space fell to 10 MB"));
                    } else {
                        reply = new JSONObject().put("status", "pass").put("test", test)
                            .put("regression", new JSONObject().put("caseRan", true).put("result", test + " : OK\n")
                                .put("console", "console of " + test).put("fault", "").put("tester", node));
                    }
                    if (!req.has("regression")) {
                        reply.put("note", "no regression object in the request");
                    } else {
                        reply.put("sentOptions", req.getJSONObject("regression"));
                    }
                    send(ex, 200, reply);
                } catch (InterruptedException e) {
                    send(ex, 500, new JSONObject().put("status", "error"));
                } finally {
                    running.decrementAndGet();
                }
            });
            server.createContext("/cancel-request", ex -> {
                cancelled.add(new JSONObject(body(ex)).optString("requestId"));
                send(ex, 200, new JSONObject().put("status", "ok"));
            });
            server.createContext("/finalize-request", ex -> {
                body(ex);
                send(ex, 200, new JSONObject().put("status", "ok"));
            });
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-tester");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable t) {
            t.printStackTrace();
            failures++;
        }
        System.out.println(failures == 0 ? "BUILDER CHECK PASSED" : "BUILDER CHECK FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    static void run(String[] args) throws Exception {
        startScript = args[0];
        port = Integer.parseInt(args[1]);
        tcCommit = args[2];
        work = java.nio.file.Paths.get(args[3]);
        HttpServer store = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        store.createContext("/", ex -> {
            byte[] b = new byte[]{31};
            ex.sendResponseHeaders(200, "HEAD".equals(ex.getRequestMethod()) ? -1 : b.length);
            if (!"HEAD".equals(ex.getRequestMethod())) ex.getResponseBody().write(b);
            ex.close();
        });
        store.start();
        String pkg = "http://127.0.0.1:" + store.getAddress().getPort() + "/CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64.tar.gz";
        FakeTester a = new FakeTester();
        FakeTester b = new FakeTester();
        startBuilder();
        try {
            plan();
            testers(a, b);
            normalRun(a, b, pkg);
            ctpCommit(a, pkg);
            sentTwice(a, b, pkg);
            quiet(a, pkg);
            quietBeside(a, b, pkg);
            quarantine(a, b, pkg);
            hangup(a, b, pkg);
            stall(a, pkg);
            lease(a, b, pkg);
            restart(a, b, pkg);
        } finally {
            stopBuilder();
        }
    }

    // ------------------------------------------------------------------ scenarios

    static void plan() throws Exception {
        JSONObject p = call("POST", "/shell-plan", new JSONObject().put("tcCommit", tcCommit).put("excludeMacro", "LINUX_NOT_SUPPORTED")
            .put("excludeFile", "shell/config/daily_regression_test_excluded_list_linux.conf")
            .put("extraExcludes", new JSONArray().put("shell/_25_unstable")));
        check(p.getJSONArray("run").length() == 12 && p.getJSONArray("skippedByMacro").length() == 1
            && p.getJSONArray("skippedByList").length() == 2, "/shell-plan: 12 to run, 1 by macro, 2 by the list: " + p);
        check(tcCommit.equals(p.optString("ctpCommit")), "/shell-plan names the commit of CTP: " + p.optString("ctpCommit"));
        call("POST", "/shell-plan", new JSONObject().put("tcCommit", "not-a-commit"));
        check(code == 400, "/shell-plan refuses a bad commit: " + code);
        String none = "0123456789012345678901234567890123456789";
        JSONObject no = call("POST", "/shell-plan", new JSONObject().put("tcCommit", none));
        check(code == 400, "and one that the remote does not have: " + code + " " + no.optString("message"));
        // away for a while: whoever asks shall ask again
        move("tc.git", "tc.away");
        no = call("POST", "/shell-plan", new JSONObject().put("tcCommit", none));
        check(code == 503, "/shell-plan while the testcases' remote is away: " + code + " " + no.optString("message"));
        move("tc.away", "tc.git");
        move("ctp.git", "ctp.away");
        no = call("POST", "/shell-plan", new JSONObject().put("tcCommit", tcCommit));
        check(code == 503 && no.optString("message").contains("CTP commit"), "while CTP's is away: " + code + " " + no.optString("message"));
        move("ctp.away", "ctp.git");
        call("POST", "/shell-plan", new JSONObject().put("tcCommit", tcCommit));
        check(code == 200, "and after it: " + code);
    }

    static void move(String from, String to) throws IOException {
        java.nio.file.Files.move(work.resolve(from), work.resolve(to));
    }

    /** The cases run with the CTP commit the request names, else with the head; without either not at all. */
    static void ctpCommit(FakeTester a, String pkg) throws Exception {
        List<FakeTester> on = Collections.singletonList(a);
        follow(call("POST", "/build", request(pkg, cases(1), on, 1, 30)).getString("taskId"), 60_000);
        check(tcCommit.equals(a.ctp), "a request without a CTP commit takes the head: " + a.ctp);
        move("ctp.git", "ctp.away");
        String named = "fedcba9876543210fedcba9876543210fedcba98";
        JSONObject req = request(pkg, cases(1), on, 1, 30);
        req.getJSONObject("regression").put("ctpCommit", named);
        Object[] r = follow(call("POST", "/build", req).getString("taskId"), 60_000);
        check(((JSONArray) r[0]).length() == 1 && named.equals(a.ctp), "the one it names goes to the tester, though CTP's remote is away: " + a.ctp);
        int before = a.tests.get();
        r = follow(call("POST", "/build", request(pkg, cases(1), on, 1, 30)).getString("taskId"), 60_000);
        JSONObject last = (JSONObject) r[1];
        check("error".equals(last.getString("state")) && last.optString("message").contains("CTP commit") && a.tests.get() == before,
            "no commit and no head: no case runs: " + last.optString("state") + " " + last.optString("message"));
        move("ctp.away", "ctp.git");
        call("POST", "/build", req.put("regression", req.getJSONObject("regression").put("ctpCommit", "develop")));
        check(code == 400, "a CTP commit is 40 hex digits: " + code);
    }

    static void testers(FakeTester a, FakeTester b) throws Exception {
        JSONObject said = call("GET", "/testers?ips=" + a.node + "," + b.node + ",127.0.0.1:1", null);
        JSONObject t = said.getJSONObject("testers");
        check(said.getBoolean("quickDiskFirst"), "/testers: requests may ask for quick disks first");
        check(t.getJSONObject(a.node).has("regression") && t.getJSONObject(b.node).has("regression"), "/testers: each tester's health");
        check(t.getJSONObject("127.0.0.1:1").has("error"), "/testers: a tester that does not answer is named");
    }

    static JSONObject request(String pkg, List<String> tests, List<FakeTester> on, int maxPerTester, double leaseMinutes) {
        JSONArray ips = new JSONArray();
        for (FakeTester t : on) ips.put(t.node);
        return new JSONObject()
            .put("officialBuilds", new JSONArray().put("11.5.0.3390-d0cfb4d")).put("buildType", "release").put("testType", "shell")
            .put("tcSource", "commit").put("tcCommit", tcCommit).put("shellTcBranch", "develop")
            .put("tests", new JSONArray(tests)).put("workerIps", ips)
            .put("regression", new JSONObject().put("run", "check-run-1").put("packageUrl", pkg).put("maxPerTester", maxPerTester)
                .put("caseTimeoutMinutes", 5).put("scratch", "disk").put("leaseMinutes", leaseMinutes)
                .put("caseEnv", new JSONObject().put("TEST_BIG_SPACE", "/tmp/big")));
    }

    static List<String> cases(int n) {
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= n; i++) all.add("shell/_qdr/c" + i + "/cases/c" + i + ".sh");
        return all;
    }

    /** Reads the journal to its end the way the runner does; returns {entries, last answer}. */
    static Object[] follow(String taskId, long maxMs) throws Exception {
        JSONArray all = new JSONArray();
        int after = 0;
        long giveUp = System.currentTimeMillis() + maxMs;
        JSONObject last = null;
        while (System.currentTimeMillis() < giveUp) {
            last = call("GET", "/results?taskId=" + taskId + "&after=" + after + "&waitMs=2000", null);
            JSONArray e = last.getJSONArray("entries");
            for (int i = 0; i < e.length(); i++) {
                // the journal's last entry says how the request ended; it is no result
                if (!e.getJSONObject(i).has("end")) all.put(e.get(i));
            }
            after = last.getInt("next");
            if (last.has("testers")) testersSeen = last.getJSONArray("testers");
            String state = last.getString("state");
            if (!state.equals("running") && !state.equals("queued") && !last.optBoolean("more")) break;
        }
        return new Object[]{all, last};
    }

    static void normalRun(FakeTester a, FakeTester b, String pkg) throws Exception {
        a.mode = "ok"; b.mode = "ok"; a.caseMs = 400; b.caseMs = 400;
        a.maxRunning.set(0); b.maxRunning.set(0);
        JSONObject accepted = call("POST", "/build", request(pkg, cases(10), java.util.Arrays.asList(a, b), 2, 30));
        String id = accepted.optString("taskId");
        check(!id.isEmpty(), "/build accepts a regression request without a callback: " + accepted);
        Object[] r = follow(id, 120_000);
        JSONArray entries = (JSONArray) r[0];
        JSONObject last = (JSONObject) r[1];
        check("done".equals(last.getString("state")), "the request ends done: " + last.optString("state") + " " + last.optString("message"));
        Set<String> seen = new HashSet<>();
        boolean allAnswers = true;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.getJSONObject(i);
            seen.add(e.getString("test"));
            JSONObject res = e.getJSONObject("result");
            allAnswers &= res.has("regression") && res.getJSONObject("regression").optString("result").endsWith(" : OK\n")
                && res.getJSONObject("regression").optString("console").startsWith("console of ");
        }
        check(entries.length() == 10 && seen.size() == 10, "every case once in the journal: " + entries.length() + " entries, " + seen.size() + " cases");
        check(allAnswers, "each entry holds the tester's whole answer");
        check(a.maxRunning.get() <= 2 && b.maxRunning.get() <= 2, "maxPerTester 2: at most " + a.maxRunning.get() + " and " + b.maxRunning.get());
        check(a.perRequest.getOrDefault(id, 0) > 0 && b.perRequest.getOrDefault(id, 0) > 0, "both testers got cases");
        JSONObject again = call("GET", "/results?taskId=" + id + "&after=0&waitMs=0", null);
        check(again.getJSONArray("entries").length() == 11, "the journal can be read again from the start, with its end");
        JSONArray ends = call("GET", "/results?taskId=" + id + "&after=10&waitMs=0", null).getJSONArray("entries");
        check(ends.length() == 1 && "done".equals(ends.getJSONObject(0).optString("end")), "the last entry is the end: " + ends);
        JSONObject later = call("GET", "/results?taskId=" + id + "&after=11&waitMs=0", null);
        check(later.getJSONArray("entries").length() == 0 && "done".equals(later.getString("state")), "nothing after the end");
        check("not_found".equals(call("GET", "/results?taskId=nope-1&after=0&waitMs=0", null).optString("state")), "an unknown request");
    }

    /** A runner whose answer got lost sends its request again, also several at the same moment. */
    static void sentTwice(FakeTester a, FakeTester b, String pkg) throws Exception {
        a.caseMs = 200; b.caseMs = 200;
        int before = a.tests.get() + b.tests.get();
        JSONObject req = request(pkg, cases(6), java.util.Arrays.asList(a, b), 2, 30);
        req.getJSONObject("regression").put("key", "s1");
        Set<String> ids = Collections.newSetFromMap(new ConcurrentHashMap<>());
        List<Thread> all = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> {
                try {
                    ids.add(call("POST", "/build", req).optString("taskId"));
                } catch (IOException e) {
                    ids.add(e.toString());
                }
            });
            all.add(t);
            t.start();
        }
        for (Thread t : all) t.join();
        check(ids.size() == 1, "a request sent four times under its key is one request: " + ids);
        String id = ids.iterator().next();
        check(((JSONArray) follow(id, 60_000)[0]).length() == 6 && a.tests.get() + b.tests.get() - before == 6, "its cases ran once");
        check(id.equals(call("POST", "/build", req).optString("taskId")), "after its end too: its runner reads the journal it missed");
        // a refusal must not hide a request that was taken: the known key is looked up before anything is checked
        req.put("workerIps", new JSONArray().put("127.0.0.1:1"));
        check(id.equals(call("POST", "/build", req).optString("taskId")), "even when its testers are away now");
        req.getJSONObject("regression").put("key", "s2");
        check("error".equals(call("POST", "/build", req).optString("status")), "a new key with a tester that is away is refused");
    }

    /** While failed cases run alone, their tester runs few tests of anybody. */
    static void quiet(FakeTester a, String pkg) throws Exception {
        a.caseMs = 1_500;
        JSONObject busy = request(pkg, cases(12), Collections.singletonList(a), 0, 30);
        busy.getJSONObject("regression").put("run", "another-run");
        String other = call("POST", "/build", busy).getString("taskId");
        long t0 = System.currentTimeMillis();
        while (a.running.get() < 8 && System.currentTimeMillis() - t0 < 30_000) Thread.sleep(50);
        check(a.running.get() == 8, "another request fills the tester: " + a.running.get());
        JSONObject alone = request(pkg, cases(3), Collections.singletonList(a), 1, 30);
        alone.getJSONObject("regression").put("testerMaxTests", 2);
        String id = call("POST", "/build", alone).getString("taskId");
        Object[] r = follow(id, 60_000);
        check(((JSONArray) r[0]).length() == 3, "the cases that run alone have their results");
        check(a.busiest.getOrDefault(id, 99) <= 2, "testerMaxTests 2: at most " + a.busiest.get(id) + " tests ran when one of them started");
        check(((JSONArray) follow(other, 60_000)[0]).length() == 12, "the other request goes on to its end");
        a.caseMs = 300;
    }

    /** The runner sends a long failed case early: the suite's request goes on, and the one tester that is to be quiet drains. */
    static void quietBeside(FakeTester a, FakeTester b, String pkg) throws Exception {
        a.mode = "ok"; b.mode = "ok"; a.caseMs = 1_200; b.caseMs = 1_200;
        int maxB = b.maxRunning.getAndSet(0);
        String suite = call("POST", "/build", request(pkg, cases(12), java.util.Arrays.asList(a, b), 3, 30)).getString("taskId");
        long t0 = System.currentTimeMillis();
        while (a.running.get() + b.running.get() < 6 && System.currentTimeMillis() - t0 < 30_000) Thread.sleep(20);
        check(a.running.get() == 3 && b.running.get() == 3, "the suite fills both testers: " + a.running.get() + ", " + b.running.get());
        JSONObject early = request(pkg, cases(1), Collections.singletonList(a), 1, 30);
        early.getJSONObject("regression").put("testerMaxTests", 2).put("key", "early");
        String id = call("POST", "/build", early).getString("taskId");
        JSONArray result = (JSONArray) follow(id, 60_000)[0];
        int onA = a.perRequest.get(suite);
        int onB = b.perRequest.get(suite);
        boolean suiteRan = "running".equals(call("GET", "/results?taskId=" + suite + "&after=0&waitMs=0", null).optString("state"));
        check(result.length() == 1 && result.getJSONObject(0).getString("node").equals(a.node), "the failed case ran on its tester: " + result);
        check(suiteRan, "and before the suite was through");
        check(a.busiest.getOrDefault(id, 99) <= 2, "beside at most one other test: " + a.busiest.get(id));
        check(((JSONArray) follow(suite, 60_000)[0]).length() == 12, "the suite has all its results");
        check(b.maxRunning.get() == 3 && onB >= 6 && onA <= onB, "the other tester went on with as many as before: " + b.maxRunning.get()
            + " at once; until the failed case was through " + onB + " cases, the quiet one " + onA);
        b.maxRunning.accumulateAndGet(maxB, Math::max);
        a.caseMs = 300; b.caseMs = 300;
    }

    static void quarantine(FakeTester a, FakeTester b, String pkg) throws Exception {
        a.mode = "ok"; b.mode = "fault"; a.caseMs = 300; b.caseMs = 100;
        JSONObject accepted = call("POST", "/build", request(pkg, cases(12), java.util.Arrays.asList(a, b), 1, 30));
        String id = accepted.getString("taskId");
        testersSeen = null;
        Object[] r = follow(id, 180_000);
        JSONArray entries = (JSONArray) r[0];
        int faults = 0;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.getJSONObject(i);
            if (e.getString("node").equals(b.node)) faults++;
        }
        int toB = b.perRequest.getOrDefault(id, 0);
        check(entries.length() == 12, "every case has an entry, faults too: " + entries.length());
        check(toB == 3 && faults == 3, "a tester with 3 faults in a row gets no more cases: " + toB + " sent, " + faults + " faults");
        JSONArray testers = testersSeen;
        boolean resting = false;
        for (int i = 0; i < testers.length(); i++) {
            JSONObject t = testers.getJSONObject(i);
            if (t.getString("node").equals(b.node)) resting = t.getInt("restingSeconds") > 0 && t.getInt("faults") == 3;
        }
        check(resting, "/results says the faulty tester rests: " + testers);
        b.mode = "ok";
    }

    /** The connection breaks before the answer. Java would send the case to the tester a second time by itself. */
    static void hangup(FakeTester a, FakeTester b, String pkg) throws Exception {
        a.mode = "ok"; b.mode = "hangup"; a.caseMs = 300; b.caseMs = 100;
        String id = call("POST", "/build", request(pkg, cases(8), java.util.Arrays.asList(a, b), 1, 30)).getString("taskId");
        JSONArray entries = (JSONArray) follow(id, 60_000)[0];
        int faults = 0;
        String why = "";
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.getJSONObject(i);
            if (e.getString("node").equals(b.node)) {
                faults++;
                why = e.getJSONObject("result").optString("message");
            }
        }
        int toB = b.perRequest.getOrDefault(id, 0);
        check(entries.length() == 8 && faults > 0 && toB == faults, "a broken connection: each case went there once: " + faults
            + " faults, " + toB + " sent (" + why + ")");
        b.mode = "ok";
    }

    /** The tester stops in the middle of its answer. Java's disconnect() then waits for the thread that reads it: a cancel must not. */
    static void stall(FakeTester a, String pkg) throws Exception {
        a.mode = "stall"; a.caseMs = 100;
        String id = call("POST", "/build", request(pkg, cases(1), Collections.singletonList(a), 1, 30)).getString("taskId");
        long t0 = System.currentTimeMillis();
        while (a.stalled.get() == 0 && System.currentTimeMillis() - t0 < 30_000) Thread.sleep(50);
        Thread.sleep(500);
        t0 = System.currentTimeMillis();
        String status = call("POST", "/queue/remove", new JSONObject().put("taskId", id)).optString("status");
        long took = System.currentTimeMillis() - t0;
        check(a.stalled.get() == 1 && "cancel_requested".equals(status) && took < 10_000,
            "a tester stopped in the middle of its answer: the request can be cancelled (" + status + " after " + took + " ms)");
        JSONObject last = (JSONObject) follow(id, 30_000)[1];
        check("cancelled".equals(last.optString("state")), "and ends: " + last.optString("state"));
        a.mode = "ok";
    }

    static void lease(FakeTester a, FakeTester b, String pkg) throws Exception {
        a.mode = "ok"; b.mode = "ok"; a.caseMs = 60_000; b.caseMs = 60_000;
        JSONObject accepted = call("POST", "/build", request(pkg, cases(4), java.util.Arrays.asList(a, b), 1, 0.1));
        String id = accepted.getString("taskId");
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < 40_000 && !(a.cancelled.contains(id) && b.cancelled.contains(id))) {
            Thread.sleep(200);
        }
        long took = System.currentTimeMillis() - t0;
        check(a.cancelled.contains(id) && b.cancelled.contains(id), "nobody asked for 6 s: the testers are told to stop (" + took + " ms)");
        Object[] r = follow(id, 60_000);
        check("cancelled".equals(((JSONObject) r[1]).getString("state")), "the request ends cancelled: " + ((JSONObject) r[1]).optString("state")
            + " " + ((JSONObject) r[1]).optString("message"));
        a.caseMs = 300; b.caseMs = 300;
    }

    static void restart(FakeTester a, FakeTester b, String pkg) throws Exception {
        a.mode = "ok"; b.mode = "ok"; a.caseMs = 1_500; b.caseMs = 20_000;
        JSONObject req = request(pkg, cases(6), java.util.Arrays.asList(a, b), 1, 30);
        req.getJSONObject("regression").put("key", "s9");
        String id = call("POST", "/build", req).getString("taskId");
        // until a few results are in
        int have = 0;
        long t0 = System.currentTimeMillis();
        while (have < 2 && System.currentTimeMillis() - t0 < 60_000) {
            have = call("GET", "/results?taskId=" + id + "&after=0&waitMs=1000", null).getInt("next");
        }
        check(have >= 2, "results before the restart: " + have);
        killBuilder();
        startBuilder();
        check(id.equals(call("POST", "/build", req).optString("taskId")), "sent again after the restart: still the first request");
        Object[] r = follow(id, 60_000);
        JSONObject last = (JSONObject) r[1];
        JSONArray entries = (JSONArray) r[0];
        check("interrupted".equals(last.getString("state")), "after a Builder restart the request is interrupted: " + last.getString("state"));
        check(entries.length() >= have, "the results from before the restart are kept: " + entries.length() + " of at least " + have);
        long t1 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t1 < 20_000 && !b.cancelled.contains(id)) Thread.sleep(200);
        check(b.cancelled.contains(id), "the restarted Builder stops the request's cases at its testers");
        a.caseMs = 300; b.caseMs = 300;
    }

    // ------------------------------------------------------------------ plumbing

    static void startBuilder() throws Exception {
        builder = new ProcessBuilder("bash", startScript).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < 60_000) {
            try {
                call("GET", "/health", null);
                return;
            } catch (IOException e) {
                Thread.sleep(300);
            }
        }
        throw new IllegalStateException("the Builder did not start");
    }

    static void killBuilder() throws Exception {
        // SIGKILL, as a crash: the script runs java with exec
        new ProcessBuilder("kill", "-9", String.valueOf(pid(builder))).start().waitFor();
        builder.waitFor();
    }

    static void stopBuilder() throws Exception {
        if (builder != null && builder.isAlive()) {
            new ProcessBuilder("kill", String.valueOf(pid(builder))).start().waitFor();
            builder.waitFor();
        }
    }

    static long pid(Process p) throws Exception {
        java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
        f.setAccessible(true);
        return f.getLong(p);
    }

    static JSONObject call(String method, String path, JSONObject body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5_000);
        c.setReadTimeout(60_000);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        String text = in == null ? "" : read(in);
        try {
            return new JSONObject(text);
        } catch (RuntimeException e) {
            return new JSONObject().put("status", "error").put("code", code).put("text", text);
        }
    }

    static String body(HttpExchange ex) throws IOException {
        return read(ex.getRequestBody());
    }

    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void send(HttpExchange ex, int code, JSONObject o) throws IOException {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  ok    " : "  WRONG ") + what);
        if (!ok) failures++;
    }
}
