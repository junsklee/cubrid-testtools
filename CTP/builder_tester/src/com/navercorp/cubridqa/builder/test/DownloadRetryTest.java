package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import java.util.zip.GZIPOutputStream;

/**
 * F182: a build store serving many testers at once ended one transfer after 7 MB of 362. The
 * tester must try again (cut transfers, 5xx), and must not repeat a 4xx or try more often than set.
 */
public class DownloadRetryTest {

    static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== DownloadRetryTest Suite ===\n");
        System.setProperty("builder.download_retry_pause_ms", "10");
        byte[] pkg = gzip(400000);
        Logger log = Logger.getLogger("DownloadRetryTest");

        // 1: the first two transfers are cut short, the third is whole -> success with 3 requests
        Server s = new Server(pkg, 2, 0, 0);
        Path work = Files.createTempDirectory("qdr-dlretry");
        try {
            Path p = new BuildCache(work).downloadIfNeeded(s.url("cut/pkg1.tar.gz"), null, null, log);
            check(Arrays.equals(Files.readAllBytes(p), pkg), "cut twice, third whole: the package is complete");
            check(s.requests.get() == 3, "cut twice: 3 requests, got " + s.requests.get());
            check(!Files.exists(p.resolveSibling(p.getFileName() + ".tmp")), "no temporary file left");
        } finally { s.stop(); }

        // 2: always cut -> gives up after 3 attempts with the old message, nothing left on disk
        s = new Server(pkg, 99, 0, 0);
        try {
            String m = fail(work, s.url("cut/pkg2.tar.gz"), log);
            check(m != null && m.contains("Failed to download build package"), "always cut: fails: " + m);
            check(s.requests.get() == 3, "always cut: 3 requests, got " + s.requests.get());
            check(!Files.exists(work.resolve("pkg2.tar.gz")) && !Files.exists(work.resolve("pkg2.tar.gz.tmp")), "always cut: nothing left");
        } finally { s.stop(); }

        // 3: 404 -> no second request
        s = new Server(pkg, 0, 1, 404);
        try {
            String m = fail(work, s.url("x/pkg3.tar.gz"), log);
            check(m != null && m.contains("HTTP response: 404"), "404 fails at once: " + m);
            check(s.requests.get() == 1, "404: 1 request, got " + s.requests.get());
        } finally { s.stop(); }

        // 4: one 503, then whole -> success
        s = new Server(pkg, 0, 1, 503);
        try {
            Path p = new BuildCache(work).downloadIfNeeded(s.url("x/pkg4.tar.gz"), null, null, log);
            check(Arrays.equals(Files.readAllBytes(p), pkg), "503 then whole: complete");
            check(s.requests.get() == 2, "503: 2 requests, got " + s.requests.get());
        } finally { s.stop(); }

        // 5: whole bytes but not gzip (a broken store page) -> retried, gives up after the set number
        System.setProperty("builder.download_attempts", "2");
        s = new Server("not a gzip file".getBytes("UTF-8"), 0, 0, 0);
        try {
            String m = fail(work, s.url("x/pkg5.tar.gz"), log);
            check(m != null && m.contains("integrity"), "bad gzip fails: " + m);
            check(s.requests.get() == 2, "download_attempts=2: 2 requests, got " + s.requests.get());
        } finally { s.stop(); System.clearProperty("builder.download_attempts"); }

        // 6: download_attempts=1 is the old behaviour
        System.setProperty("builder.download_attempts", "1");
        s = new Server(pkg, 1, 0, 0);
        try {
            fail(work, s.url("cut/pkg6.tar.gz"), log);
            check(s.requests.get() == 1, "download_attempts=1: 1 request, got " + s.requests.get());
        } finally { s.stop(); System.clearProperty("builder.download_attempts"); }

        check(BuildCache.retryable(new IOException("x")), "plain IO error is retryable");
        check(!BuildCache.retryable(new BuildCache.HttpStatusException(403)), "403 is not");
        check(BuildCache.retryable(new BuildCache.HttpStatusException(502)), "502 is");

        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    static String fail(Path work, String url, Logger log) {
        try {
            new BuildCache(work).downloadIfNeeded(url, null, null, log);
            return null;
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    static byte[] gzip(int n) throws IOException {
        byte[] raw = new byte[n];
        new java.util.Random(7).nextBytes(raw);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(b)) { g.write(raw); }
        return b.toByteArray();
    }

    /** Serves body; the first `cuts` answers stop after a tenth, the first `errors` answers are `status`. */
    static class Server {
        final HttpServer http;
        final AtomicInteger requests = new AtomicInteger();

        Server(byte[] body, int cuts, int errors, int status) throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/", ex -> {
                int n = requests.incrementAndGet();
                if (ex.getRequestURI().getPath().endsWith(".meta.json")) { requests.decrementAndGet(); ex.sendResponseHeaders(404, -1); ex.close(); return; }
                if (n <= errors) { ex.sendResponseHeaders(status, -1); ex.close(); return; }
                ex.sendResponseHeaders(200, body.length);
                OutputStream o = ex.getResponseBody();
                if (n <= errors + cuts) { o.write(body, 0, body.length / 10); o.flush(); ex.getHttpContext(); ex.close(); return; }
                o.write(body); o.close();
            });
            http.start();
        }

        String url(String path) { return "http://127.0.0.1:" + http.getAddress().getPort() + "/" + path; }

        void stop() { http.stop(0); }
    }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failed++;
    }
}
