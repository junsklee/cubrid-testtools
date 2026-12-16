package com.navercorp.cubridqa.builder.exec;

import com.navercorp.cubridqa.builder.BuilderConfig;

/**
 * Per-case shell timeout (GHA safety item 4, switch shell_case_timeout_factor, off by default).
 *
 * <p>Today every shell run may take test_read_timeout_minutes (90 on func45), while the longest
 * case of the 14 December production suite took 1,497 s; a hung case holds its slot, memory and
 * scratch space for the full 90 minutes. With the switch on, a run's wall clock is
 * factor x the longest duration the tester has observed for the case (its statistics window),
 * rounded up to whole minutes and kept within [min, max]; never above test_read_timeout_minutes,
 * so the switch can only shorten a timeout. A case without statistics keeps the configured one.
 */
public final class CaseTimeout {
    private CaseTimeout() {}

    /**
     * Timeout in minutes, or -1 when the configured timeout applies (switch off, no statistics).
     *
     * @param maxObservedMs   longest observed duration of the case (ms); 0 or less = none
     * @param factor          multiplier; 0 or less = off
     * @param minMinutes      lower bound
     * @param maxMinutes      upper bound
     * @param defaultMinutes  test_read_timeout_minutes: the result never exceeds it
     */
    public static int minutes(long maxObservedMs, int factor, int minMinutes, int maxMinutes, int defaultMinutes) {
        if (factor <= 0 || maxObservedMs <= 0) return -1;
        int ceiling = Math.max(1, Math.min(maxMinutes, defaultMinutes));
        int floor = Math.max(1, Math.min(minMinutes, ceiling));
        long scaledMs = maxObservedMs * (long) factor;
        long m = (scaledMs + 59_999L) / 60_000L;
        return (int) Math.max(floor, Math.min(ceiling, m));
    }

    /** {@link #minutes} with the tester's configuration. */
    public static int minutes(long maxObservedMs, BuilderConfig config) {
        return minutes(maxObservedMs, config.getShellCaseTimeoutFactor(), config.getShellCaseTimeoutMinMinutes(),
            config.getShellCaseTimeoutMaxMinutes(), config.getTestReadTimeoutMinutes());
    }

    /** The wall clock for a shell run: the request's per-case timeout when set, else the configured one. */
    public static int effectiveMinutes(int requestCaseTimeoutMinutes, int configuredMinutes) {
        int configured = Math.max(1, configuredMinutes);
        return requestCaseTimeoutMinutes > 0 ? Math.min(requestCaseTimeoutMinutes, configured) : configured;
    }
}
