package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where a run is: its plan, each case's state, the Builder requests and how far their journals were
 * read. It changes only through {@link #apply} of ledger events, in the same way when the runner works
 * and when a restarted runner replays its ledger, so both reach the same state and decisions.
 *
 * <p>Events: {@code plan} (the case plan, and the rules for failed cases); {@code submit} (cases about to be sent to the Builder, under a key),
 * then {@code request} (the Builder took them: its request id) or {@code refused}; {@code entry} (an entry of a
 * request's journal, with the number of usable testers at that time); {@code ended} (a request is over: its cases
 * without a result are open again); {@code budget} (the time for alone runs is up); {@code giveup} (the open cases of
 * a phase got no result for too long). Other events of the ledger are the runner's own: {@link #isStateEvent}.
 *
 * <p>Between submit and its answer nobody knows whether the Builder has the request (the answer can get lost, the
 * runner can die). It is sent again under the same key until the Builder says so: the Builder runs a key once.
 */
public final class RunState {
    /** Cases sent to the Builder, its answer not known yet. */
    public static final class Submission {
        public final String key;
        public final Judge.Phase phase;
        public final List<String> cases;

        Submission(String key, Judge.Phase phase, List<String> cases) {
            this.key = key;
            this.phase = phase;
            this.cases = Collections.unmodifiableList(cases);
        }
    }

    private Judge judge;
    private final Map<String, Judge.CaseState> cases = new LinkedHashMap<>();
    private final List<String> skippedByMacro = new ArrayList<>();
    private final List<String> skippedByList = new ArrayList<>();
    private String tcCommit;
    private String ctpCommit = "";
    /** test -> the request it was submitted in and has no result of yet */
    private final Map<String, String> inFlight = new LinkedHashMap<>();
    /** request -> the number of the last journal entry read */
    private final Map<String, Integer> read = new LinkedHashMap<>();
    private final Map<String, String> ended = new LinkedHashMap<>();
    private final Map<String, Judge.Phase> phaseOf = new LinkedHashMap<>();
    private Submission pending;
    private int submissions;
    private boolean budgetOver;

    public RunState(Judge judge) {
        this.judge = judge;
    }

    /**
     * Applies an event; returns what the runner must do because of it (rows to write, cases given up).
     *
     * @param at where the ledger has the event
     */
    public List<Judge.Decision> apply(JSONObject event, long at) {
        String e = event.getString("e");
        switch (e) {
            case "plan":
                if (tcCommit != null) {
                    throw new IllegalStateException("the run has a plan already");
                }
                tcCommit = event.getString("tcCommit");
                judge = judge.forPlan(event.optJSONObject("rules"));
                ctpCommit = event.optString("ctpCommit");
                for (String t : strings(event.getJSONArray("run"))) cases.put(t, new Judge.CaseState(t));
                skippedByMacro.addAll(strings(event.optJSONArray("macro")));
                skippedByList.addAll(strings(event.optJSONArray("list")));
                return Collections.emptyList();
            case "submit": {
                if (pending != null) {
                    throw new IllegalStateException("submission " + pending.key + " has no answer yet");
                }
                List<String> sent = strings(event.getJSONArray("cases"));
                for (String t : sent) {
                    if (!cases.containsKey(t)) throw new IllegalArgumentException("not a case of the plan: " + t);
                }
                submissions++;
                pending = new Submission(event.getString("key"), Judge.Phase.valueOf(event.getString("phase")), sent);
                return Collections.emptyList();
            }
            case "refused":
                answered(event);
                return Collections.emptyList();
            case "request": {
                Submission s = answered(event);
                String task = event.getString("taskId");
                phaseOf.put(task, s.phase);
                read.putIfAbsent(task, 0);
                for (String t : s.cases) inFlight.put(t, task);
                return Collections.emptyList();
            }
            case "entry": {
                String task = event.getString("taskId");
                int n = event.getInt("n");
                read.merge(task, n, Math::max);
                JSONObject entry = event.getJSONObject("entry");
                String test = entry.optString("test", "");
                Judge.CaseState s = cases.get(test);
                if (s == null) {
                    return Collections.singletonList(new Judge.Decision(Judge.Action.IGNORE, null,
                        test.isEmpty() ? "an entry without a case: " + entry.optString("unreadable") : "not a case of the plan: " + test));
                }
                if (task.equals(inFlight.get(test))) {
                    inFlight.remove(test);
                }
                return Collections.singletonList(judge.apply(s, entry, event.optInt("testers", 1), at));
            }
            case "ended": {
                String task = event.getString("taskId");
                String how = event.optString("state", "done");
                ended.put(task, how);
                List<Judge.Decision> out = new ArrayList<>();
                for (java.util.Iterator<Map.Entry<String, String>> it = inFlight.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<String, String> f = it.next();
                    if (!task.equals(f.getValue())) continue;
                    it.remove();
                    Judge.CaseState s = cases.get(f.getKey());
                    s.inVain++;
                    Judge.Decision d = "done".equals(how) ? judge.unplaced(s) : null;
                    if (d != null) out.add(d);
                }
                return out;
            }
            case "budget": {
                budgetOver = true;
                if (pending != null && pending.phase == Judge.Phase.ALONE) pending = null;
                List<Judge.Decision> out = new ArrayList<>();
                for (Judge.CaseState s : cases.values()) {
                    if (inFlight.containsKey(s.test)) continue;   // its alone run is going; its result decides
                    Judge.Decision d = judge.notAlone(s, event.optString("reason", "the time for alone runs was up"));
                    if (d != null) out.add(d);
                }
                return out;
            }
            case "giveup": {
                // no result for infra_wait_minutes: a case that never ran on a healthy tester is "not
                // tested" (section 5), one that failed there is recorded from that run
                String why = event.optString("reason", "no tester could run it");
                Judge.Phase phase = Judge.Phase.valueOf(event.getString("phase"));
                if (pending != null && pending.phase == phase) pending = null;
                List<Judge.Decision> out = new ArrayList<>();
                for (Judge.CaseState s : cases.values()) {
                    if (!s.open() || s.phase != phase) continue;
                    Judge.Decision d = judge.notAlone(s, why);
                    if (d == null) {
                        s.phase = Judge.Phase.NOT_TESTED;
                        s.lastFault = why + (s.lastFault == null ? "" : "; before: " + s.lastFault);
                        d = new Judge.Decision(Judge.Action.NOT_TESTED, s.test, s.lastFault);
                    }
                    out.add(d);
                }
                for (String task : read.keySet()) {
                    if (phaseOf.get(task) != phase) continue;
                    ended.putIfAbsent(task, "given up");
                    inFlight.values().removeIf(task::equals);
                }
                return out;
            }
            default:
                throw new IllegalArgumentException("unknown ledger event " + e);
        }
    }

    private Submission answered(JSONObject event) {
        String key = event.getString("key");
        if (pending == null || !pending.key.equals(key)) {
            throw new IllegalStateException("no submission " + key + " waits for an answer");
        }
        Submission s = pending;
        pending = null;
        return s;
    }

    /** Whether an event of the ledger is for this class (the others are the runner's own). */
    public static boolean isStateEvent(JSONObject event) {
        switch (event.optString("e")) {
            case "plan": case "submit": case "request": case "refused": case "entry": case "ended": case "budget": case "giveup":
                return true;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------ questions

    public boolean planned() { return tcCommit != null; }
    public String tcCommit() { return tcCommit; }
    /** CTP's commit, the same for every request of the run; empty when the Builder named none. */
    public String ctpCommit() { return ctpCommit; }
    public List<String> skippedByMacro() { return Collections.unmodifiableList(skippedByMacro); }
    public List<String> skippedByList() { return Collections.unmodifiableList(skippedByList); }
    public int plannedCount() { return cases.size(); }
    public boolean budgetOver() { return budgetOver; }

    public Judge.CaseState state(String test) {
        return cases.get(test);
    }

    /** Cases in this phase that need a run and are in no request; none while a submission waits for its answer. */
    public List<String> toSubmit(Judge.Phase phase) {
        List<String> out = new ArrayList<>();
        for (Judge.CaseState s : cases.values()) {
            if (pending == null && s.phase == phase && !inFlight.containsKey(s.test)) out.add(s.test);
        }
        return out;
    }

    /**
     * The cases of the next request of this phase. A case that met a system fault goes to a tester where it has not
     * met one, so the cases with the same testers left make a request. First the ones that all testers can run; but
     * cases that two requests brought nothing for (a case that no tester takes, say) let the others go first.
     * Failed cases stand with the longest first: beside the suite's last cases only a few get a place, and a long one
     * that starts after all the others is what the run waits for in the end.
     */
    public List<String> nextBatch(Judge.Phase phase, List<String> usable, Set<String> slow) {
        return nextBatch(phase, usable, slow, false);
    }

    /** @param elsewhere leaves out the cases that have met a system fault on all of these testers: there are others for them, later */
    List<String> nextBatch(Judge.Phase phase, List<String> usable, Set<String> slow, boolean elsewhere) {
        Map<List<String>, List<String>> groups = new LinkedHashMap<>();
        for (String t : toSubmit(phase)) {
            if (elsewhere && cases.get(t).faultNodes.containsAll(usable)) continue;
            groups.computeIfAbsent(testersFor(Collections.singletonList(t), usable, slow), k -> new ArrayList<>()).add(t);
        }
        List<String> best = Collections.emptyList();
        int bestTries = 0;
        int bestTesters = 0;
        for (Map.Entry<List<String>, List<String>> g : groups.entrySet()) {
            int tries = Integer.MAX_VALUE;
            for (String t : g.getValue()) tries = Math.min(tries, cases.get(t).inVain / 2);
            int testers = g.getKey().size();
            if (best.isEmpty() || tries < bestTries || tries == bestTries && testers > bestTesters) {
                best = g.getValue();
                bestTries = tries;
                bestTesters = testers;
            }
        }
        if (phase == Judge.Phase.ALONE) best.sort(Comparator.comparingLong(t -> -cases.get(t).lastFailureMs));
        return best;
    }

    /** Failed cases that took at least leastMs, the longest first. Only those that have another run after the next one, should that fail too. */
    List<String> longFailed(long leastMs) {
        List<String> out = toSubmit(Judge.Phase.ALONE);
        out.removeIf(t -> !isLongFailed(t, leastMs));
        out.sort(Comparator.comparingLong(t -> -cases.get(t).lastFailureMs));
        return out;
    }

    /** Cases that failed first and passed alone, by name. */
    List<String> passedAlone() {
        List<String> out = new ArrayList<>();
        for (Judge.CaseState c : cases.values()) if (c.passedAlone()) out.add(c.test);
        Collections.sort(out);
        return out;
    }

    boolean isLongFailed(String test, long leastMs) {
        return cases.get(test).lastFailureMs >= leastMs && !judge.lastRunNext(cases.get(test));
    }

    /**
     * The usable testers where none of these cases met a system fault. While the disks of all those are slow, the quick
     * ones too where the only fault was the disk's. All usable ones when that leaves none.
     */
    public List<String> testersFor(List<String> tests, List<String> usable, Set<String> slow) {
        List<String> left = new ArrayList<>(usable);
        for (String t : tests) left.removeAll(cases.get(t).faultNodes);
        if (!left.isEmpty() && slow.containsAll(left)) {
            left = new ArrayList<>(usable);
            for (String t : tests) {
                Judge.CaseState s = cases.get(t);
                left.removeIf(n -> s.faultNodes.contains(n) && (slow.contains(n) || !s.diskNodes.contains(n)));
            }
        }
        return left.isEmpty() ? new ArrayList<>(usable) : left;
    }

    /** The submission without an answer, or null. */
    public Submission pending() {
        return pending;
    }

    /** The key for the next submission; no submission of the run had it. */
    public String nextKey() {
        return "s" + (submissions + 1);
    }

    /** Requests that have not ended, with the number of the last entry read. */
    public Map<String, Integer> following() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> r : read.entrySet()) {
            if (!ended.containsKey(r.getKey())) out.put(r.getKey(), r.getValue());
        }
        return out;
    }

    public Judge.Phase phaseOfRequest(String taskId) {
        return phaseOf.get(taskId);
    }

    public int inFlight() {
        return inFlight.size();
    }

    /** Whether every case has its end: a final row or "not tested". */
    public boolean finished() {
        for (Judge.CaseState s : cases.values()) {
            if (s.open()) return false;
        }
        return true;
    }

    /** Cases given up after system faults, with the last fault. */
    public Map<String, String> notTested() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Judge.CaseState s : cases.values()) {
            if (s.phase == Judge.Phase.NOT_TESTED) out.put(s.test, s.faults == 0 ? s.lastFault : Judge.faults(s) + ", last: " + s.lastFault);
        }
        return out;
    }

    /** How many cases are in each phase. */
    public Map<Judge.Phase, Integer> phases() {
        Map<Judge.Phase, Integer> out = new LinkedHashMap<>();
        for (Judge.Phase p : Judge.Phase.values()) out.put(p, 0);
        for (Judge.CaseState s : cases.values()) out.merge(s.phase, 1, Integer::sum);
        return out;
    }

    private static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.getString(i));
        return out;
    }
}
