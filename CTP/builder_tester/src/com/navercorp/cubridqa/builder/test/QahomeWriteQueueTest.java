package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.WriteQueue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Writing to QAHome while its database is away or refuses something (WriteQueue). */
public class QahomeWriteQueueTest {

    private static final long WAIT = 2L;
    private static int passed;

    public static void main(String[] args) throws Exception {
        System.out.println("=== QahomeWriteQueueTest ===\n");
        writesInOrder();
        outageOnlyDelays();
        outageIsNotTheWrites();
        refusedWriteIsSetAside();
        setAsideGetsOneMoreChance();
        failureCountReachesTheWrite();
        drainGivesUpInTime();
        unexpectedErrorIsAFailureToo();
        System.out.println("\n=== QahomeWriteQueueTest: " + passed + " checks passed ===");
    }

    private static void writesInOrder() throws Exception {
        List<Integer> done = Collections.synchronizedList(new ArrayList<Integer>());
        try (WriteQueue q = new WriteQueue(() -> { }, WAIT)) {
            for (int i = 0; i < 50; i++) {
                int n = i;
                q.add("write " + i, (failures, last) -> done.add(n));
            }
            check(q.drain(5_000), "the queue empties");
            check(done.size() == 50 && done.get(0) == 0 && done.get(49) == 49, "in the order of adding");
            check(q.pending() == 0 && q.trouble() == null && q.failed().isEmpty(), "nothing waits, no trouble");
        }
    }

    /** The probe fails as well: the database is away, and no write is to blame for it. */
    private static void outageOnlyDelays() throws Exception {
        AtomicBoolean away = new AtomicBoolean(true);
        AtomicInteger tries = new AtomicInteger();
        CountDownLatch manyTries = new CountDownLatch(8);
        List<String> done = Collections.synchronizedList(new ArrayList<String>());
        try (WriteQueue q = new WriteQueue(() -> refuseIf(away.get()), 1L)) {
            q.add("a", (failures, last) -> {
                tries.incrementAndGet();
                manyTries.countDown();
                refuseIf(away.get());
                done.add("a");
            });
            q.add("b", (failures, last) -> done.add("b"));
            check(manyTries.await(20, TimeUnit.SECONDS), "a write is tried again and again during an outage");
            check(done.isEmpty() && q.pending() == 2, "nothing overtakes it");
            check(q.trouble() != null && q.trouble().contains("away"), "the trouble is named: " + q.trouble());
            away.set(false);
            check(q.drain(20_000), "when the database is back the queue empties");
            check(done.equals(Arrays.asList("a", "b")) && q.failed().isEmpty() && q.trouble() == null,
                    "in order, nothing lost, trouble over");
        }
    }

    /** Failures during an outage are not the write's: after it, the write has all its tries. */
    private static void outageIsNotTheWrites() throws Exception {
        AtomicBoolean away = new AtomicBoolean(true);
        AtomicInteger outage = new AtomicInteger();
        List<Integer> own = Collections.synchronizedList(new ArrayList<Integer>());
        CountDownLatch manyTries = new CountDownLatch(7);
        try (WriteQueue q = new WriteQueue(() -> refuseIf(away.get()), 1L)) {
            q.add("row", (failures, last) -> {
                if (away.get()) {
                    outage.incrementAndGet();
                    manyTries.countDown();
                    check(failures == 0, "a failure while the database is away is not counted: " + failures);
                    refuseIf(true);
                }
                own.add(failures);
                refuseIf(own.size() < 5);
            });
            check(manyTries.await(20, TimeUnit.SECONDS), "tried " + outage.get() + " times during the outage");
            away.set(false);
            check(q.drain(20_000) && q.failed().isEmpty() && own.size() == 5 && own.get(4) == 4, "then it is written at its own fifth try: " + own);
        }
    }

    private static void refusedWriteIsSetAside() throws Exception {
        List<String> done = Collections.synchronizedList(new ArrayList<String>());
        try (WriteQueue q = new WriteQueue(() -> { }, WAIT)) {
            q.add("bad row", (failures, last) -> refuseIf(true));
            q.add("good row", (failures, last) -> done.add("good"));
            check(q.drain(10_000), "a refused write does not hold up the queue");
            check(done.size() == 1, "the next one is written");
            check(q.failed().size() == 1 && q.failed().get(0).startsWith("bad row: "), "the refused one is reported");
            check(q.pending() == 1 && q.trouble() == null, "it still counts as waiting, but the database is fine");
        }
    }

    private static void setAsideGetsOneMoreChance() throws Exception {
        AtomicBoolean refuse = new AtomicBoolean(true);
        AtomicInteger written = new AtomicInteger();
        CountDownLatch other = new CountDownLatch(1);
        try (WriteQueue q = new WriteQueue(() -> { }, WAIT)) {
            q.add("row", (failures, last) -> {
                refuseIf(refuse.get());
                written.incrementAndGet();
            });
            q.add("other", (failures, last) -> other.countDown());
            check(other.await(10, TimeUnit.SECONDS), "the row was set aside");
            refuse.set(false);
            check(q.drain(5_000) && written.get() == 1 && q.failed().isEmpty(), "drain writes it when it works by then");
        }
    }

    private static void failureCountReachesTheWrite() throws Exception {
        List<Integer> seen = Collections.synchronizedList(new ArrayList<Integer>());
        AtomicBoolean lastWasThere = new AtomicBoolean();
        try (WriteQueue q = new WriteQueue(() -> { }, WAIT)) {
            q.add("row", (failures, last) -> {
                seen.add(failures);
                lastWasThere.set(last != null);
                refuseIf(failures < 3);
            });
            check(q.drain(5_000) && seen.equals(Arrays.asList(0, 1, 2, 3)), "a write knows how often it failed: " + seen);
            check(lastWasThere.get(), "and with what");
        }
    }

    private static void drainGivesUpInTime() throws Exception {
        try (WriteQueue q = new WriteQueue(() -> refuseIf(true), WAIT)) {
            q.add("row", (failures, last) -> refuseIf(true));
            long start = System.currentTimeMillis();
            check(!q.drain(300), "drain says when something still waits");
            check(System.currentTimeMillis() - start < 3_000, "and does not wait longer than told");
            check(q.pending() == 1, "the write is still there");
        }
    }

    private static void unexpectedErrorIsAFailureToo() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (WriteQueue q = new WriteQueue(() -> { }, WAIT)) {
            q.add("row", (failures, last) -> {
                if (calls.incrementAndGet() == 1) {
                    throw new IllegalStateException("bug");
                }
            });
            check(q.drain(5_000) && calls.get() == 2, "a RuntimeException neither ends the thread nor loses the write");
        }
    }

    private static void refuseIf(boolean refuse) throws SQLException {
        if (refuse) {
            throw new SQLException("away or refused");
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAIL: " + what);
        }
        passed++;
        System.out.println("  ok: " + what);
    }
}
