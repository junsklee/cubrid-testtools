package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.TesterWatch;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Testers that vanish without closing their connections (regression.TesterWatch). */
public class TesterWatchTest {
    private static int failures;
    private static long now;
    private static final Map<String, String> health = new HashMap<>();
    private static final List<String> asked = new ArrayList<>();
    private static final List<String> closed = Collections.synchronizedList(new ArrayList<>());
    private static final String STUCK = "s:1";

    public static void main(String[] args) throws Exception {
        TesterWatch w = new TesterWatch(node -> {
            asked.add(node);
            return health.get(node);
        }, 60_000, 600_000, () -> now);
        w.look();
        check(asked.isEmpty(), "no case out, nobody is asked");

        health.put("a:1", "09:00");
        health.put("b:1", "09:01");
        TesterWatch.Sent a1 = w.sent("a:1", () -> closed.add("a1"));
        TesterWatch.Sent a2 = w.sent("a:1", () -> closed.add("a2"));
        TesterWatch.Sent b1 = w.sent("b:1", () -> closed.add("b1"));
        check(asked.toString().equals("[a:1, a:1, b:1]"), "a tester is asked before each case: " + asked);
        asked.clear();
        later(w, 15, 15, 15);
        check(asked.toString().equals("[a:1, b:1, a:1, b:1, a:1, b:1]") && closed().equals("[]"), "both answer: nothing is lost, each asked once a look");

        // the host of a is gone: its cases are lost after a minute, those of b are not
        health.remove("a:1");
        later(w, 15, 15, 15);
        check(closed().equals("[]") && a1.lost() == null, "45 s without an answer: a busy tester may do that");
        TesterWatch.Sent a3 = w.sent("a:1", () -> closed.add("a3"));
        later(w, 15);
        check(closed().equals("[a1, a2]") && a1.lost().equals("tester a:1 has not answered for 60 s"), "60 s: its cases are lost: " + a1.lost());
        check(a3.lost() == null && b1.lost() == null, "not the one sent 15 s ago, not the other tester's");
        a1.close();
        a2.close();
        later(w, 15, 15, 15);
        check(closed().equals("[a1, a2, a3]"), "that one a minute after it was sent, and none twice: " + closed());
        a3.close();

        // b was away for a moment
        health.remove("b:1");
        later(w, 50);
        health.put("b:1", "09:01");
        later(w, 15);
        health.remove("b:1");
        later(w, 50);
        check(b1.lost() == null, "an answer in between starts the minute again");

        // b's host was reset: the tester is up again, the case's connection hangs
        health.put("b:1", "10:30");
        TesterWatch.Sent b2;
        later(w, 5);
        check(b1.lost() != null && b1.lost().contains("another process than the one that took the case (started 10:30)") && closed().contains("b1"), "a restarted tester does not have the case: " + b1.lost());
        b1.close();
        b2 = w.sent("b:1", () -> closed.add("b2"));
        later(w, 15, 15);
        check(b2.lost() == null, "a case for the new process stays");

        // b is restarted, and the next case goes out before anybody looked
        health.put("b:1", "10:40");
        TesterWatch.Sent b3 = w.sent("b:1", () -> closed.add("b3"));
        later(w, 15, 15);
        check(b2.lost() != null && b3.lost() == null && !closed().contains("b3"), "the case from before is lost, the new one stays: " + b3.lost());
        b2.close();

        // b's host is reset while a case goes out, so nobody answers: the process known before had it
        health.remove("b:1");
        TesterWatch.Sent b4 = w.sent("b:1", () -> closed.add("b4"));
        health.put("b:1", "10:50");
        later(w, 15);
        check(b4.lost() != null && closed().contains("b4"), "a case sent while the tester gave no answer belongs to the process known last: " + b4.lost());
        b3.close();
        b4.close();

        // stands still in the middle of an answer: Java's disconnect() waits for the thread that reads it
        TesterWatch.Sent stuck = w.sent(STUCK, () -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                // the test is over
            }
        });

        // a tester that gives no answer before its first case: the first process that answers is taken for its own
        TesterWatch.Sent c1 = w.sent("c:1", () -> {
            throw new IllegalStateException("cannot close");
        });
        health.put("c:1", "11:00");
        later(w, 15, 15);
        check(c1.lost() == null, "unknown at first: no loss when it answers");
        health.remove("c:1");
        TesterWatch.Sent c2 = w.sent("c:1", () -> closed.add("c2"));
        long before = System.nanoTime();
        later(w, 60);
        check(System.nanoTime() - before < 10_000_000_000L && stuck.lost() != null, "a connection that does not close does not stop the look");
        check(c1.lost() != null && closed().endsWith(" c2]"), "nor does one that cannot be closed keep the others: " + closed());
        stuck.close();
        c1.close();
        c2.close();
        asked.clear();
        later(w, 15);
        check(asked.isEmpty(), "all cases are back: nobody is asked");

        // e takes connections and gives no answer: it stands still, as while its disk does, and goes on with its cases
        health.put("e:1", "12:00");
        TesterWatch.Sent e1 = w.sent("e:1", () -> closed.add("e1"));
        health.put("e:1", TesterWatch.SILENT);
        later(w, 60, 60, 60, 60, 60);
        health.put("e:1", "12:00");
        later(w, 15);
        check(e1.lost() == null, "five minutes of silence, then the same process: its case is still there: " + e1.lost());
        health.put("e:1", TesterWatch.SILENT);
        later(w, 300);
        TesterWatch.Sent e2 = w.sent("e:1", () -> closed.add("e2"));
        health.remove("e:1");   // the system's queue of connections for the process is full
        later(w, 285);
        check(e1.lost() == null, "that it takes no more connections after a time of silence does not make it a host that is gone: " + e1.lost());
        later(w, 15);
        check(e1.lost() != null && e1.lost().equals("tester e:1 takes connections, but has not answered for 600 s") && e2.lost() == null && closed().contains("e1"),
            "ten minutes of silence: its case is lost, not the one sent five minutes ago: " + e1.lost());
        health.put("e:1", "12:30");
        later(w, 15);
        check(e2.lost() != null && e2.lost().contains("another process"), "started again: the other one is lost at once: " + e2.lost());
        e1.close();
        e2.close();
        // it answers, but its disk hangs: its cases stand still, whatever the process says
        TesterWatch.Sent e4 = w.sent("e:1", () -> closed.add("e4"));
        health.put("e:1", TesterWatch.DISK_HANGS);
        later(w, 300, 285);
        health.put("e:1", "12:30");
        later(w, 15);
        health.put("e:1", TesterWatch.DISK_HANGS);
        later(w, 300, 285);
        check(e4.lost() == null, "nearly ten minutes twice, and the disk went on in between: its case is still there: " + e4.lost());
        later(w, 15);
        check(e4.lost() != null && e4.lost().equals("tester e:1's disk has taken no write for 600 s"), "ten minutes: its case is lost: " + e4.lost());
        e4.close();
        health.put("e:1", "12:30");
        TesterWatch.Sent e3 = w.sent("e:1", () -> closed.add("e3"));
        health.remove("e:1");
        later(w, 60);
        check(e3.lost() != null && e3.lost().equals("tester e:1 has not answered for 60 s"), "no connection right after an answer: gone, after the short time: " + e3.lost());
        e3.close();
        // f answers all the time, but the connection of its case dies: a router on the way forgot it
        health.put("f:1", "13:00");
        TesterWatch.Sent f0 = w.sent("f:1", () -> closed.add("f0"));   // an older tester, which sends no signs of life
        TesterWatch.Sent f1 = w.sent("f:1", () -> closed.add("f1"));
        TesterWatch.Sent f2 = w.sent("f:1", () -> closed.add("f2"));
        later(w, 15);
        f1.beats(60_000);
        f2.beats(60_000);
        for (int i = 0; i < 9; i++) {
            later(w, 30, 30);
            f2.heard();
        }
        check(f1.lost() == null, "nine minutes without a sign of life: not yet: " + f1.lost());
        later(w, 60);
        check(f1.lost() == null, "ten: once more, for the Builder may have stood still itself: " + f1.lost());
        later(w, 15);
        check(f1.lost() != null && f1.lost().equals("tester f:1 answers, but the connection of the case is dead: no sign of life on it for 615 s") && closed().contains("f1"),
            "still none: the case is lost: " + f1.lost());
        check(f2.lost() == null && f0.lost() == null, "not the one whose signs come, nor the one that never had any: " + f2.lost() + ", " + f0.lost());
        // the Builder stood still for an hour; what came meanwhile is read right after the first look
        now += 3_600_000;
        w.look();
        f2.heard();
        later(w, 15, 15);
        check(f2.lost() == null, "the Builder stood still, not the connection: " + f2.lost());
        // the tester stands still for nine minutes and more: its signs of life do, too, and it has ten minutes from its first answer on
        health.put("f:1", TesterWatch.SILENT);
        later(w, 300, 285);
        health.put("f:1", "13:00");
        later(w, 15, 15, 300);
        check(f2.lost() == null, "it stood still, and answers again: its cases have time to say so: " + f2.lost());
        later(w, 285, 15);
        check(f2.lost() != null, "but not for ever: " + f2.lost());
        f0.close();
        f1.close();
        f2.close();
        question();

        // its thread
        now = 0;
        health.clear();
        TesterWatch t = new TesterWatch(health::get, 400, 60_000).start("test");
        TesterWatch.Sent d = t.sent("d:1", () -> closed.add("d"));
        for (int i = 0; i < 200 && !closed().contains("d"); i++) {
            Thread.sleep(50);
        }
        check(d.lost() != null && closed().contains("d"), "the thread looks by itself: " + d.lost());
        t.close();
        Thread.sleep(300);
        boolean alive = false;
        for (Thread x : Thread.getAllStackTraces().keySet()) {
            alive |= x.getName().equals("tester-watch-test");
        }
        check(!alive, "and ends with the request");
        System.out.println(failures == 0 ? "PASSED" : "FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    /** What a tester that answers, an older one, one that stands still and one that is not there say. */
    private static void question() throws Exception {
        InetAddress local = InetAddress.getLoopbackAddress();
        String[] pages = new String[2];
        HttpServer server = HttpServer.create(new InetSocketAddress(local, 0), 0);
        for (String path : new String[] {"/alive", "/health"}) {
            server.createContext(path, ex -> {
                String page = pages[path.equals("/alive") ? 0 : 1];
                byte[] b = page == null ? new byte[0] : page.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(page == null ? 404 : page.isEmpty() ? 500 : 200, b.length == 0 ? -1 : b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
        }
        server.start();
        String node = "127.0.0.1:" + server.getAddress().getPort();
        pages[0] = new JSONObject().put("startedAt", "10:00").toString();
        pages[1] = new JSONObject().put("code", new JSONObject().put("startedAt", "from /health")).toString();
        check("10:00".equals(ask(node)), "/alive says since when the process runs: " + ask(node));
        pages[0] = new JSONObject().put("startedAt", "10:00").put("diskHangs", true).toString();
        check(TesterWatch.DISK_HANGS.equals(ask(node)), "and whether its disk hangs: " + ask(node));
        pages[0] = null;
        check("from /health".equals(ask(node)), "an older tester has it in /health: " + ask(node));
        pages[1] = "{}";
        check("unknown".equals(ask(node)), "and a still older one not at all: " + ask(node));
        pages[0] = "";
        check(TesterWatch.SILENT.equals(ask(node)), "an answer nobody can use is as good as none, but the tester is there");
        server.stop(0);
        check(ask(node) == null, "refused: no connection");
        // The system takes the connections of a process that does not
        try (ServerSocket still = new ServerSocket(0, 50, local)) {
            long before = System.nanoTime();
            check(TesterWatch.SILENT.equals(ask("127.0.0.1:" + still.getLocalPort())) && System.nanoTime() - before < 30_000_000_000L,
                "connected, but no answer: silent");
        }
    }

    private static String ask(String node) {
        return TesterWatch.startedAt(node, 2_000, 500);
    }

    /** The connections that were closed, once the threads that close them are through. */
    private static String closed() throws InterruptedException {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().startsWith("tester-disconnect-") && !t.getName().endsWith(STUCK)) {
                t.join(10_000);
            }
        }
        List<String> all = new ArrayList<>(closed);
        Collections.sort(all);
        return all.toString();
    }

    private static void later(TesterWatch w, int... seconds) {
        for (int s : seconds) {
            now += s * 1000L;
            w.look();
        }
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok     " : "WRONG  ") + what);
        if (!ok) {
            failures++;
        }
    }
}
