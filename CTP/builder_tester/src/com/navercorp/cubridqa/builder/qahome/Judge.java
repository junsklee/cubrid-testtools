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
 * it is "not tested" (section 5), never NOK.
 */
public final class Judge {
    /** The repository directory CTP puts in front of every case_file. */
    public static final String CASE_FILE_PREFIX = "cubrid-testcases-private-ex/";

    /** Where a case is in the run. */
    public enum Phase { SUITE, ALONE, DONE, NOT_TESTED }

    public enum Action {
        /** The case's final row (shell_items); the case is done. */
        RECORD,
        /** A failed first run: its row goes to shell_retry_log, the case runs once more alone. */
        FIRST_FAILURE,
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
        /** Whether a timeout runs once more alone, like a failure (D8, alone_timeouts). */
        public final boolean aloneTimeouts;

        public Rules(int infraMaxTries, boolean aloneTimeouts) {
            this.infraMaxTries = Math.max(1, infraMaxTries);
            this.aloneTimeouts = aloneTimeouts;
        }
    }

    /** A case of the run as far as the judge is concerned. Changed only by {@link #apply}. */
    public static final class CaseState {
        public final String test;
        Phase phase = Phase.SUITE;
        int faults;
        /** Requests that ended without a result of the case (not placed, refused, cut short). */
        int unplaced;
        final Set<String> faultNodes = new LinkedHashSet<>();
        String lastFault;
        /** The row of the failed first run, kept until the run alone has its result. */
        CaseRow firstFailure;

        public CaseState(String test) {
            this.test = test;
        }

        public Phase phase() { return phase; }
        public int faults() { return faults; }
        public String lastFault() { return lastFault; }
        public CaseRow firstFailure() { return firstFailure; }
        public boolean open() { return phase == Phase.SUITE || phase == Phase.ALONE; }
    }

    /** What to do with an entry, and the row to write for it. */
    public static final class Decision {
        public final Action action;
        public final CaseRow row;
        public final String reason;

        Decision(Action action, CaseRow row, String reason) {
            this.action = action;
            this.row = row;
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
     * Judges a journal entry ({test, node, at, result}) of the case and moves its state on.
     *
     * @param testers how many testers the run may use now (a case is not given up while it failed on
     *                only one of two or more)
     */
    public Decision apply(CaseState s, JSONObject entry, int testers) {
        if (!s.open()) {
            return new Decision(Action.IGNORE, null, "the case is " + s.phase);
        }
        JSONObject result = entry.optJSONObject("result");
        JSONObject seen = result == null ? null : result.optJSONObject("regression");
        String node = entry.optString("node", "");
        String fault = fault(result, seen);
        if (fault != null) {
            s.faults++;
            s.faultNodes.add(node);
            s.lastFault = fault + (node.isEmpty() ? "" : " on " + node);
            boolean enough = s.faults >= rules.infraMaxTries
                && (s.faultNodes.size() >= Math.min(2, Math.max(1, testers)) || s.faults >= 2 * rules.infraMaxTries);
            if (enough) {
                s.phase = Phase.NOT_TESTED;
                return new Decision(Action.NOT_TESTED, null, s.faults + " system faults, last: " + s.lastFault);
            }
            return new Decision(Action.AGAIN, null, s.lastFault);
        }
        boolean timedOut = seen.optBoolean("timedOut", false);
        long when = entry.optLong("at", System.currentTimeMillis());
        ResultText text = new ResultText(CASE_FILE_PREFIX + s.test, seen.optString("result", ""), seen.optString("console", ""),
            timedOut, new Date(when));
        String env = envNode(seen);
        long elapse = seen.optLong("elapseMs", 0);
        boolean alone = s.phase == Phase.ALONE;
        CaseRow row = CaseRow.ran(CASE_FILE_PREFIX + s.test, env, elapse, text, timedOut, alone ? 1 : 0, when);
        if (text.passed()) {
            s.phase = Phase.DONE;
            return new Decision(Action.RECORD, row, alone ? "passed alone" : "passed");
        }
        if (text.hasCore()) {
            // A crash on a healthy tester is never run again (an unhealthy one was a fault above)
            s.phase = Phase.DONE;
            return new Decision(Action.RECORD, row, "crash");
        }
        if (alone || (timedOut && !rules.aloneTimeouts)) {
            s.phase = Phase.DONE;
            return new Decision(Action.RECORD, row, alone ? "failed alone too" : "timed out");
        }
        s.phase = Phase.ALONE;
        s.firstFailure = row;
        return new Decision(Action.FIRST_FAILURE, row, timedOut ? "timed out in the suite" : "failed in the suite");
    }

    /**
     * The alone runs' time is up (alone_budget_minutes): a case still waiting is recorded from its first
     * run, as CTP records a case it does not retry. Null when the case is not waiting to run alone.
     */
    public Decision budgetEnded(CaseState s) {
        if (s.phase != Phase.ALONE || s.firstFailure == null) {
            return null;
        }
        s.phase = Phase.DONE;
        return new Decision(Action.RECORD, s.firstFailure, "not run alone: the time for alone runs was up");
    }

    /**
     * A request ended without a result of the case: no try is counted (a Builder restart or a full queue is
     * no fault of the case), but a case the Builder never runs must end too. After
     * {@code 3 * infra_max_tries} such requests it is "not tested"; null until then.
     */
    public Decision unplaced(CaseState s) {
        if (!s.open()) {
            return null;
        }
        s.unplaced++;
        if (s.unplaced < 3 * rules.infraMaxTries) {
            return null;
        }
        s.phase = Phase.NOT_TESTED;
        s.lastFault = "no result in " + s.unplaced + " requests" + (s.lastFault == null ? "" : "; before: " + s.lastFault);
        return new Decision(Action.NOT_TESTED, null, s.lastFault);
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
