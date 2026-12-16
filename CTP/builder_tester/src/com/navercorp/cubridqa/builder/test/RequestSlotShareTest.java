package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.scheduler.RequestSlotShare;

import java.util.concurrent.Semaphore;

/**
 * request_slot_sharing=fair: which request leaves a freed tester slot to another one.
 */
public class RequestSlotShareTest {

    public static void main(String[] args) {
        System.out.println("=== RequestSlotShareTest Suite ===\n");
        aloneNeverYields();
        suiteYieldsToShortRequest();
        shareIsSlotsOverRequests();
        returnedTestWakesTheOthers();
        waitingBesideARunningRequestIsNotAStall();
        System.out.println("\n=== All RequestSlotShareTest tests passed! ===");
    }

    static void waitingBesideARunningRequestIsNotAStall() {
        RequestSlotShare s = new RequestSlotShare();
        s.join("suite", new Semaphore(0));
        s.join("short", new Semaphore(0));
        check(!s.othersRunning("short"), "nothing runs anywhere: the wait counts as a stall");
        s.dispatched("suite");
        check(s.othersRunning("short"), "the suite has a test running: the short request is waiting, not stalled");
        check(!s.othersRunning("suite"), "a request's own tests are not 'others'");
        s.returned("suite");
        check(!s.othersRunning("short"), "the suite's test returned");
        s.leave("suite");
        check(!s.othersRunning("short"), "the suite left");
    }

    static void aloneNeverYields() {
        RequestSlotShare s = new RequestSlotShare();
        s.join("suite", new Semaphore(0));
        s.dispatched("suite");
        s.dispatched("suite");
        check(!s.shouldYield("suite", 2), "a request alone takes every slot");
        check(!s.shouldYield("unknown", 2), "a request that never joined does not yield");
    }

    static void suiteYieldsToShortRequest() {
        RequestSlotShare s = new RequestSlotShare();
        s.join("suite", new Semaphore(0));
        s.dispatched("suite");
        s.dispatched("suite");
        s.join("short", new Semaphore(0));
        s.returned("suite");
        check(s.shouldYield("suite", 2), "2 slots: the suite holding 1 leaves the freed slot to a request holding none");
        check(!s.shouldYield("short", 2), "the request holding none does not yield");
        s.dispatched("short");
        s.setPending("short", false);
        check(!s.shouldYield("suite", 2), "the suite goes on once the short request has nothing waiting");
        s.returned("suite");
        check(!s.shouldYield("suite", 2), "a suite below its share does not yield");
        s.returned("short");
        s.leave("short");
        s.dispatched("suite");
        s.dispatched("suite");
        check(!s.shouldYield("suite", 2), "after the short request left the suite takes every slot again");
    }

    static void shareIsSlotsOverRequests() {
        RequestSlotShare s = new RequestSlotShare();
        s.join("suite", new Semaphore(0));
        s.join("short", new Semaphore(0));
        for (int i = 0; i < 7; i++) {
            s.dispatched("suite");
        }
        check(!s.shouldYield("suite", 16), "16 slots, 2 requests: holding 7 is below the share of 8");
        s.dispatched("suite");
        check(s.shouldYield("suite", 16), "holding 8 of 16 the suite yields to a request holding none");
        for (int i = 0; i < 8; i++) {
            s.dispatched("short");
        }
        check(!s.shouldYield("suite", 16), "nobody yields when both hold their share");
        check(!s.shouldYield("short", 16), "nobody yields when both hold their share (other side)");
        RequestSlotShare one = new RequestSlotShare();
        one.join("a", new Semaphore(0));
        one.join("b", new Semaphore(0));
        one.join("c", new Semaphore(0));
        one.dispatched("a");
        check(one.shouldYield("a", 2), "more requests than slots: the share is 1, not 0");
    }

    static void returnedTestWakesTheOthers() {
        RequestSlotShare s = new RequestSlotShare();
        Semaphore suite = new Semaphore(0);
        Semaphore shortOne = new Semaphore(0);
        s.join("suite", suite);
        s.join("short", shortOne);
        s.dispatched("suite");
        s.returned("suite");
        check(shortOne.availablePermits() == 1, "a returned test wakes the other request");
        check(suite.availablePermits() == 0, "and not its own request (the scheduler loop does that itself)");
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError("FAILED: " + what);
        }
        System.out.println("  ok: " + what);
    }
}
