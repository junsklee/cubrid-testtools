package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Where a run is: its plan, each case's state, the Builder requests and how far their journals were
 * read. It changes only through {@link #apply} of ledger events, in the same way when the runner works
 * and when a restarted runner replays its ledger, so both reach the same state and decisions.
 *
 * <p>Events: {@code plan} (the case plan), {@code request} (cases submitted to a Builder request),
 * {@code entry} (an entry of a request's journal, with the number of usable testers at that time),
 * {@code ended} (a request is over: its cases without a result are open again, no try counted; after
 * {@code 3 * infra_max_tries} such ends a case is "not tested", Judge.unplaced),
 * {@code budget} (the time for alone runs is up), {@code giveup} (nothing could run for too long: every open
 * case is "not tested"). Other events of the ledger are the runner's own: {@link #isStateEvent}.
 */
public final class RunState {
    private final Judge judge;
    private final Map<String, Judge.CaseState> cases = new LinkedHashMap<>();
    private final List<String> skippedByMacro = new ArrayList<>();
    private final List<String> skippedByList = new ArrayList<>();
    private String tcCommit;
    /** test -> the request it was submitted in and has no result of yet */
    private final Map<String, String> inFlight = new LinkedHashMap<>();
    /** request -> the number of the last journal entry read */
    private final Map<String, Integer> read = new LinkedHashMap<>();
    private final Map<String, String> ended = new LinkedHashMap<>();
    private final Map<String, String> phaseOf = new LinkedHashMap<>();
    private boolean budgetOver;

    public RunState(Judge judge) {
        this.judge = judge;
    }

    /** Applies an event; returns what the runner must do because of it (rows to write, cases given up). */
    public List<Judge.Decision> apply(JSONObject event) {
        String e = event.getString("e");
        switch (e) {
            case "plan":
                if (tcCommit != null) {
                    throw new IllegalStateException("the run has a plan already");
                }
                tcCommit = event.getString("tcCommit");
                for (String t : strings(event.getJSONArray("run"))) cases.put(t, new Judge.CaseState(t));
                skippedByMacro.addAll(strings(event.optJSONArray("macro")));
                skippedByList.addAll(strings(event.optJSONArray("list")));
                return Collections.emptyList();
            case "request": {
                String task = event.getString("taskId");
                phaseOf.put(task, event.getString("phase"));
                read.putIfAbsent(task, 0);
                for (String t : strings(event.getJSONArray("cases"))) {
                    if (!cases.containsKey(t)) throw new IllegalArgumentException("not a case of the plan: " + t);
                    inFlight.put(t, task);
                }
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
                    return Collections.singletonList(new Judge.Decision(Judge.Action.IGNORE, null, "not a case of the plan: " + test));
                }
                if (task.equals(inFlight.get(test))) {
                    inFlight.remove(test);
                }
                return Collections.singletonList(judge.apply(s, entry, event.optInt("testers", 1)));
            }
            case "ended": {
                String task = event.getString("taskId");
                ended.put(task, event.optString("state", "done"));
                List<Judge.Decision> out = new ArrayList<>();
                for (java.util.Iterator<Map.Entry<String, String>> it = inFlight.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<String, String> f = it.next();
                    if (!task.equals(f.getValue())) continue;
                    it.remove();
                    Judge.Decision d = judge.unplaced(cases.get(f.getKey()));
                    if (d != null) out.add(d);
                }
                return out;
            }
            case "budget": {
                budgetOver = true;
                List<Judge.Decision> out = new ArrayList<>();
                for (Judge.CaseState s : cases.values()) {
                    if (inFlight.containsKey(s.test)) continue;   // its alone run is going; its result decides
                    Judge.Decision d = judge.budgetEnded(s);
                    if (d != null) out.add(d);
                }
                return out;
            }
            case "giveup": {
                // nothing could run for infra_wait_minutes: every open case is "not tested" (section 5)
                String why = event.optString("reason", "no tester could run it");
                List<Judge.Decision> out = new ArrayList<>();
                for (Judge.CaseState s : cases.values()) {
                    if (!s.open()) continue;
                    s.phase = Judge.Phase.NOT_TESTED;
                    s.lastFault = why + (s.lastFault == null ? "" : "; before: " + s.lastFault);
                    out.add(new Judge.Decision(Judge.Action.NOT_TESTED, null, s.lastFault));
                }
                inFlight.clear();
                for (String task : read.keySet()) ended.putIfAbsent(task, "given up");
                return out;
            }
            default:
                throw new IllegalArgumentException("unknown ledger event " + e);
        }
    }

    /** Whether an event of the ledger is for this class (the others are the runner's own). */
    public static boolean isStateEvent(JSONObject event) {
        switch (event.optString("e")) {
            case "plan": case "request": case "entry": case "ended": case "budget": case "giveup":
                return true;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------ questions

    public boolean planned() { return tcCommit != null; }
    public String tcCommit() { return tcCommit; }
    public List<String> skippedByMacro() { return Collections.unmodifiableList(skippedByMacro); }
    public List<String> skippedByList() { return Collections.unmodifiableList(skippedByList); }
    public int plannedCount() { return cases.size(); }
    public boolean budgetOver() { return budgetOver; }

    public Judge.CaseState state(String test) {
        return cases.get(test);
    }

    /** Cases in this phase that need a run and are in no request. */
    public List<String> toSubmit(Judge.Phase phase) {
        List<String> out = new ArrayList<>();
        for (Judge.CaseState s : cases.values()) {
            if (s.phase == phase && !inFlight.containsKey(s.test)) out.add(s.test);
        }
        return out;
    }

    /** Requests that have not ended, with the number of the last entry read. */
    public Map<String, Integer> following() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> r : read.entrySet()) {
            if (!ended.containsKey(r.getKey())) out.put(r.getKey(), r.getValue());
        }
        return out;
    }

    public String phaseOfRequest(String taskId) {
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
            if (s.phase == Judge.Phase.NOT_TESTED) out.put(s.test, s.faults == 0 ? s.lastFault : s.faults + " system faults, last: " + s.lastFault);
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
