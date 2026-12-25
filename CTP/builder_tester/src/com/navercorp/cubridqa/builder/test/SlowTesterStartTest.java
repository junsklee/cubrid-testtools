package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuilderTask;
import com.navercorp.cubridqa.builder.config.Config;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/** What a request asks a tester once, at its start, and keeps for hours: a tester that is slow just then is asked again. */
public class SlowTesterStartTest {
    /** So many questions get no answer. */
    private static final AtomicInteger silent = new AtomicInteger();
    private static final AtomicInteger asked = new AtomicInteger();
    private static final CountDownLatch over = new CountDownLatch(1);

    public static void main(String[] args) throws Exception {
        HttpServer tester = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String health = new JSONObject().put("concurrency", new JSONObject().put("max", 24).put("maxWhileHeavy", 24).put("maxAfterHeavy", 28)).toString();
        page(tester, "/health", health);
        page(tester, "/score", new JSONObject().put("predictions", new JSONObject().put("shell/a.sh", new JSONObject().put("tpred_ms", 14250).put("mem_mb", 2048)
            .put("confidence", 0.9))).toString());
        tester.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "tester");
            t.setDaemon(true);
            return t;
        }));
        tester.start();
        String node = "127.0.0.1:" + tester.getAddress().getPort();
        Path tmp = Files.createTempDirectory("slow_tester_start");
        Path conf = tmp.resolve("builder.conf");
        Files.write(conf, ("cubrid_src_dir=" + tmp + "\nshell_tc_dir=" + tmp + "\nwork_dir=" + tmp + "\n").getBytes(StandardCharsets.UTF_8));
        BuilderTask task = new BuilderTask("t", new JSONObject(), new Config(conf.toString()), null);
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        Field taskLogger = BuilderTask.class.getDeclaredField("taskLogger");
        taskLogger.setAccessible(true);
        taskLogger.set(task, log);
        try {
            predictions(task, node);
            limits(task, node);
        } finally {
            over.countDown();
            tester.stop(0);
            Files.delete(conf);
            Files.delete(tmp);
        }
        System.out.println("SlowTesterStartTest passed");
        System.exit(0);
    }

    private static void predictions(BuilderTask task, String node) throws Exception {
        silent.set(2);
        Map<?, ?> found = predictions(task, node, 1_000, 60_000);
        check(found.size() == 1 && asked.get() >= 3, "two questions without an answer, then its predictions: " + asked.get() + " questions");
        asked.set(0);
        silent.set(Integer.MAX_VALUE);
        found = predictions(task, node, 100, 2_000);
        check(found.isEmpty() && asked.get() > 1, "it never answers: none after the time for it: " + asked.get() + " questions");
        asked.set(0);
        found = predictions(task, node, 100, 0);
        check(found.isEmpty() && asked.get() == 1, "that time is the whole request's: for its next commit one question");
        silent.set(0);
        found = predictions(task, "127.0.0.1:1", 500, 60_000);
        check(found.isEmpty(), "nobody takes the connection: none, at once");
    }

    private static Map<?, ?> predictions(BuilderTask task, String node, int answerMs, long patienceMs) throws Exception {
        Method fetch = BuilderTask.class.getDeclaredMethod("fetchScorePredictions", String.class, String.class, String.class, List.class, int.class, long.class);
        fetch.setAccessible(true);
        return (Map<?, ?>) fetch.invoke(task, node, "c", "b", Collections.singletonList("shell/a.sh"), answerMs, System.nanoTime() + patienceMs * 1_000_000);
    }

    private static void limits(BuilderTask task, String node) throws Exception {
        Method fetch = BuilderTask.class.getDeclaredMethod("fetchTesterCaps", String.class, int.class, long.class);
        fetch.setAccessible(true);
        asked.set(0);
        silent.set(2);
        Object caps = fetch.invoke(task, node, 1_000, in(60_000));
        check(caps != null && number(caps, "heavyCap") == 24 && number(caps, "peakCap") == 28 && asked.get() >= 3,
            "two questions without an answer, then its limits: " + asked.get() + " questions");
        asked.set(0);
        silent.set(Integer.MAX_VALUE);
        caps = fetch.invoke(task, node, 200, in(2_000));
        check(caps == null && asked.get() > 1, "it never answers: no limits after the time for it: " + asked.get() + " questions");
        asked.set(0);
        caps = fetch.invoke(task, node, 200, in(0));
        check(caps == null && asked.get() == 1, "that time is for all testers of the request: the next one gets one question");
        silent.set(0);
        caps = fetch.invoke(task, "127.0.0.1:1", 500, in(60_000));
        check(caps == null, "nobody takes the connection: no limits, at once");
        asked.set(0);
        silent.set(Integer.MAX_VALUE);
        task.requestCancel(false);
        caps = fetch.invoke(task, node, 200, in(60_000));
        check(caps == null && asked.get() == 1, "nor does a cancelled request go on asking: " + asked.get() + " question");
    }

    private static long in(long ms) {
        return System.nanoTime() + ms * 1_000_000;
    }

    private static int number(Object o, String field) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return f.getInt(o);
    }

    private static void page(HttpServer server, String path, String text) {
        server.createContext(path, ex -> {
            asked.incrementAndGet();
            if (silent.getAndDecrement() > 0) {
                try {
                    over.await();
                } catch (InterruptedException e) {
                    return;
                }
            }
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok     " : "WRONG  ") + what);
        if (!ok) throw new AssertionError(what);
    }
}
