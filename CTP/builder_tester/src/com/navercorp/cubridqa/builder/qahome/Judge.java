package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONObject;

import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * What one result of a case means and what the runner does next (docs/QAHOME_REGRESSION.md, section 4).
 * Pure: the same case state and journal entry always give the same decision, so a restarted runner that
 * replays its ledger reaches the state it had.
 *
 * <p>The tester reports facts; only here are they judged. Pass or fail is CTP's rule on the text
 * (ResultText). A system fault never becomes a failure: the case runs again, and after too many faults
 * it is "not tested" (section 5), never NOK. Only a case that had failed on a healthy tester before is then
 * recorded from that run. And a slow disk excuses one timeout of a case, not the second.
 */
public final class Judge {
    /** The repository directory CTP puts in front of every case_file. */
    public static final String CASE_FILE_PREFIX = "cubrid-testcases-private-ex/";
    /** How the reason of a decision about a failed case that did not get all its runs alone starts. */
    static final String NOT_RUN_ALONE = "not run alone: ";

    /** Where a case is in the run. */
    public enum Phase { SUITE, ALONE, DONE, NOT_TESTED }

    public enum Action {
        /** The case's final row (shell_items); the case is done. */
        RECORD,
        /** A failed run that is not the case's last: its row goes to shell_retry_log, the case runs again, alone. */
        FAILED_RUN,
        /** A system fault: the result says nothing; the case is submitted again in the same phase. */
        AGAIN,
        /** Faults again and again: no row; named in shell_main.comment and the report. */
        NOT_TESTED,
        /** The entry is for a case that is already done (a duplicate after a restart): nothing to do. */
        IGNORE
    }

    /** The settings of section 4. */
    public static final class Rules {
        /** System faults of one case before it is "not tested" (infra_max_tries). */
        public final int infraMaxTries;
        /** How often a failed case runs again, alone, until it passes (testcase_retry_num, as in CTP); 0 in a re-run. */
        public final int repeats;
        /** Whether a timeout in the suite runs once more alone. CTP never repeats one (D8, alone_timeouts). */
        public final boolean aloneTimeouts;
        /** Whether a slow disk excuses only the first timeout of a case: one that really hangs would cost an hour at every try. */
        final boolean secondTimeoutFinal;

        public Rules(int infraMaxTries, int repeats, boolean aloneTimeouts) {
            this(infraMaxTries, repeats, aloneTimeouts, true);
        }

        private Rules(int infraMaxTries, int repeats, boolean aloneTimeouts, boolean secondTimeoutFinal) {
            this.infraMaxTries = Math.max(1, infraMaxTries);
            this.repeats = Math.max(0, repeats);
            this.aloneTimeouts = aloneTimeouts;
            this.secondTimeoutFinal = secondTimeoutFinal;
        }

        /** The first result of a case counts, whatever it is. */
        public static Rules once(int infraMaxTries) {
            return new Rules(infraMaxTries, 0, false);
        }

        /** What the plan of a run keeps: which rows a run has must not change with the settings between two starts. */
        public JSONObject toJson() {
            return new JSONObject().put("repeats", repeats).put("aloneTimeouts", aloneTimeouts).put("secondTimeoutFinal", secondTimeoutFinal);
        }
    }

    /** A case of the run as far as the judge is concerned. Changed only by {@link #apply}. */
    public static final class CaseState {
        public final String test;
        Phase phase = Phase.SUITE;
        int faults;
        /** Requests that ended done, without a result of the case (not placed, or refused by a tester). */
        int unplaced;
        /** Requests that ended without a result of the case, for whatever reason. */
        int inVain;
        final Set<String> faultNodes = new LinkedHashSet<>();
        /** Those of them where it met one fault, and that was the disk's: with a quick disk they can take the case again. */
        final Set<String> diskNodes = new LinkedHashSet<>();
        String lastFault;
        /** Runs that reached the time limit, and nothing but the case or the disk was the reason. */
        int timeouts;
        /** Failed runs of the case that went to shell_retry_log: the retry_count of its next run. */
        int failedRuns;
        /** Where the ledger has the last of them; -1: there is none. */
        long lastFailureAt = -1;
        /** How long that one took, and on which tester it was. */
        long lastFailureMs;
        String lastFailureNode = "";
        /** Its last run passed. */
        boolean passed;

        public CaseState(String test) {
            this.test = test;
        }

        public Phase phase() { return phase; }
        public int faults() { return faults; }
        public String lastFault() { return lastFault; }
        public long lastFailureAt() { return lastFailureAt; }
        /** It failed first, and passed when it ran alone. */
        public boolean passedAlone() { return passed && failedRuns > 0; }
        public boolean open() { return phase == Phase.SUITE || phase == Phase.ALONE; }
    }

    /**
     * What to do with a case. A row can hold megabytes of text, so a decision says where the ledger has the
     * result it comes from ({@link #at}), and {@link #row} makes the row when it is written.
     */
    public static final class Decision {
        public final Action action;
        /** The case, or null for an entry of no case of the plan. */
        public final String test;
        /** RECORD and FAILED_RUN: the ledger position of the entry event with the result, and the row's retry_count. */
        public final long at;
        public final int retryCount;
        public final String reason;

        Decision(Action action, String test, String reason) {
            this(action, test, -1, 0, reason);
        }

        Decision(Action action, String test, long at, int retryCount, String reason) {
            this.action = action;
            this.test = test;
            this.at = at;
            this.retryCount = retryCount;
            this.reason = reason;
        }

        @Override
        public String toString() {
            return action + (reason == null ? "" : " (" + reason + ")");
        }
    }

    private final Rules rules;

    public Judge(Rules rules) {
        this.rules = rules;
    }

    /**
     * The judge of a run whose plan has these rules. Runs begun before a plan had any repeated a failure once at most, and
     * a timeout too: one that went to shell_retry_log then must not count as the last run now. A re-run repeats nothing.
     * Where the plan does not name the second timeout, the disk excused every one.
     */
    Judge forPlan(JSONObject kept) {
        return new Judge(kept == null ? new Rules(rules.infraMaxTries, Math.min(1, rules.repeats), rules.aloneTimeouts || rules.repeats > 0, false)
            : new Rules(rules.infraMaxTries, kept.getInt("repeats"), kept.getBoolean("aloneTimeouts"), kept.optBoolean("secondTimeoutFinal")));
    }

    /**
     * Judges a journal entry ({test, node, at, result}) of the case and moves its state on.
     *
     * @param testers how many testers the run may use now (a case is not given up while it failed on
     *                only one of two or more)
     * @param at      where the ledger has the entry
     */
    public Decision apply(CaseState s, JSONObject entry, int testers, long at) {
        if (!s.open()) {
            return new Decision(Action.IGNORE, s.test, "the case is " + s.phase);
        }
        JSONObject result = entry.optJSONObject("result");
        JSONObject seen = result == null ? null : result.optJSONObject("regression");
        String node = entry.optString("node", "");
        String fault = fault(result, seen);
        boolean secondTimeout = false;
        if (rules.secondTimeoutFinal && seen != null && timedOut(seen) && (fault == null || seen.optBoolean("diskFault"))) {
            secondTimeout = ++s.timeouts > 1;
            if (secondTimeout) fault = null;
        }
        if (fault != null) {
            s.faults++;
            if (s.faultNodes.add(node) && seen != null && seen.optBoolean("diskFault")) s.diskNodes.add(node);
            else s.diskNodes.remove(node);
            s.lastFault = fault + (node.isEmpty() ? "" : " on " + node);
            boolean enough = s.faults >= rules.infraMaxTries
                && (s.faultNodes.size() >= Math.min(2, Math.max(1, testers)) || s.faults >= 2 * rules.infraMaxTries);
            if (enough) {
                return givenUp(s, faults(s) + ", last: " + s.lastFault);
            }
            return new Decision(Action.AGAIN, s.test, s.lastFault);
        }
        boolean timedOut = timedOut(seen);
        ResultText text = text(s.test, entry, seen);
        int retry = s.failedRuns;
        boolean alone = retry > 0;
        if (text.passed()) {
            s.phase = Phase.DONE;
            s.passed = true;
            return new Decision(Action.RECORD, s.test, at, retry, alone ? "passed alone" : "passed");
        }
        if (text.hasCore()) {
            // A crash on a healthy tester is never run again (an unhealthy one was a fault above)
            s.phase = Phase.DONE;
            return new Decision(Action.RECORD, s.test, at, retry, "crash");
        }
        if (!(timedOut ? rules.aloneTimeouts && !alone && !secondTimeout : retry < rules.repeats)) {
            s.phase = Phase.DONE;
            return new Decision(Action.RECORD, s.test, at, retry, (timedOut ? "timed out" : "failed") + (alone ? " alone too" : "")
                + (secondTimeout ? ", the second time" : ""));
        }
        s.phase = Phase.ALONE;
        s.failedRuns++;
        s.lastFailureAt = at;
        s.lastFailureMs = seen.optLong("elapseMs");
        s.lastFailureNode = node;
        s.faults = 0;   // the next run gets the same number of tries
        s.faultNodes.clear();
        s.diskNodes.clear();
        s.unplaced = 0;
        s.inVain = 0;
        return new Decision(Action.FAILED_RUN, s.test, at, retry, (timedOut ? "timed out " : "failed ") + (alone ? "alone" : "in the suite"));
    }

    /** Whether the next run of a failed case is its last, whatever comes of it; a timeout has one at most. */
    boolean lastRunNext(CaseState s) {
        return s.failedRuns >= rules.repeats || s.timeouts > 0;
    }

    /** "4 system faults on 2 testers": the same reason everywhere may well be the product (it takes all memory, say). */
    static String faults(CaseState s) {
        return s.faults + " system fault(s) on " + s.faultNodes.size() + " tester(s)";
    }

    /** The row of a journal entry that {@link #apply} did not take for a fault. */
    public static CaseRow row(JSONObject entry, int retryCount) {
        String test = entry.getString("test");
        JSONObject seen = entry.getJSONObject("result").getJSONObject("regression");
        return CaseRow.ran(CASE_FILE_PREFIX + test, envNode(seen), seen.optLong("elapseMs", 0), text(test, entry, seen),
            timedOut(seen), retryCount, entry.getLong("at"));
    }

    private static boolean timedOut(JSONObject seen) {
        return seen.optBoolean("timedOut", false);
    }

    static ResultText text(String test, JSONObject entry, JSONObject seen) {
        return new ResultText(CASE_FILE_PREFIX + test, seen.optString("result", ""), seen.optString("console", ""),
            seen.optLong("consoleCharsLeftOut"), timedOut(seen), new Date(entry.getLong("at")));
    }

    /**
     * The case waits to run alone and will not (the time for alone runs is up, or nothing can run any more): it is
     * recorded from its last run, as CTP records a case it does not retry. Null when it is not waiting for that.
     */
    public Decision notAlone(CaseState s, String why) {
        if (s.phase != Phase.ALONE || s.failedRuns == 0) {
            return null;
        }
        s.phase = Phase.DONE;
        return new Decision(Action.RECORD, s.test, s.lastFailureAt, s.failedRuns - 1, NOT_RUN_ALONE + why);
    }

    /** No more tries for the case: recorded from its last failed run when it has one, else "not tested". */
    private Decision givenUp(CaseState s, String why) {
        Decision failed = notAlone(s, why);
        if (failed != null) {
            return failed;
        }
        s.phase = Phase.NOT_TESTED;
        return new Decision(Action.NOT_TESTED, s.test, why);
    }

    /**
     * The Builder says it is done with a request and gave no result of the case. That is no fault of the case,
     * but a case the Builder never runs must end too: after {@code 3 * infra_max_tries} such requests it is
     * given up; null until then. (Requests that failed or were cut short do not count here: Patience.)
     */
    public Decision unplaced(CaseState s) {
        if (!s.open()) {
            return null;
        }
        s.unplaced++;
        if (s.unplaced < 3 * rules.infraMaxTries) {
            return null;
        }
        s.lastFault = "no result in " + s.unplaced + " requests" + (s.lastFault == null ? "" : "; before: " + s.lastFault);
        return givenUp(s, s.lastFault);
    }

    /** Why a result says nothing about the product, or null (RegressionRequest.isFault, kept apart for check_writer.sh). */
    static String fault(JSONObject result, JSONObject seen) {
        if (result == null) {
            return "no result";
        }
        if (seen == null) {
            String status = result.optString("status", "");
            String message = result.optString("message", "");
            return "no answer from the tester" + (status.isEmpty() ? "" : " (" + status + (message.isEmpty() ? "" : ": " + message) + ")");
        }
        String fault = seen.optString("fault", "");
        if (!fault.isEmpty()) {
            return fault;
        }
        if (!seen.optBoolean("caseRan", false)) {
            return "the case did not run to its end";
        }
        return null;
    }

    /** CTP's env_node: EnvId=<id>[user@host:port], here for the tester host's account. */
    static String envNode(JSONObject seen) {
        JSONObject a = seen.optJSONObject("address");
        if (a == null || a.optString("host", "").isEmpty()) {
            return "EnvId=" + seen.optString("tester", "docker");
        }
        String host = a.getString("host");
        String id = host.matches("[0-9.]+") ? host.substring(host.lastIndexOf('.') + 1) : host;
        return "EnvId=" + id + "[" + a.optString("user", "") + "@" + host + ":" + a.optInt("port", 22) + "]";
    }
}
