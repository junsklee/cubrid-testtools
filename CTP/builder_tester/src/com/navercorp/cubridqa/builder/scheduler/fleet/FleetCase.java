package com.navercorp.cubridqa.builder.scheduler.fleet;

/** What the profile says of one case on one kind of tester ({@link CaseTimes}), in seconds and MB. */
public final class FleetCase {
    /** How long it takes there. */
    public final double seconds;
    /** CPU seconds in it. */
    public final double cpuSeconds;
    /** Memory: the average while it runs, and the most. */
    public final double meanMb, peakMb;
    /** How much longer it takes when the storage is one step slower: the part of its time that waits for the storage. */
    public final double storageSeconds;
    /** Whether these are figures of this case. Without them it counts as a long one: it has to start early to be no surprise at the end. */
    public final boolean known;

    public FleetCase(double seconds, double cpuSeconds, double meanMb, double peakMb, double storageSeconds, boolean known) {
        this.seconds = Math.max(0.1, seconds);
        this.cpuSeconds = Math.max(0, cpuSeconds);
        this.meanMb = Math.max(0, meanMb);
        this.peakMb = Math.max(this.meanMb, peakMb);
        this.storageSeconds = Math.max(0, storageSeconds);
        this.known = known;
    }

    /** The part of its time in which it computes; the rest does not get longer on a slower CPU. */
    double computing() {
        return Math.min(1, cpuSeconds / seconds);
    }
}
