package com.navercorp.cubridqa.builder.scheduler.fleet;

/** Where a queue gets its cases' figures from. */
public interface CaseTimes {
    /** The figures of a case on testers of this kind; never null. */
    FleetCase on(String kind, String test);

    /** Whether there are figures from this kind of tester, so that its speed is known. */
    boolean knows(String kind);
}
