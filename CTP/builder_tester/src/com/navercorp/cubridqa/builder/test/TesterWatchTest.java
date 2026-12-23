package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.TesterWatch;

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
        }, 60_000, () -> now);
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

        // its thread
        now = 0;
        health.clear();
        TesterWatch t = new TesterWatch(health::get, 400).start("test");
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
