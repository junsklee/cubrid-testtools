package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.scheduler.fleet.CaseTimes;
import com.navercorp.cubridqa.builder.scheduler.fleet.Fleet;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetCase;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetQueue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The rule for a simulator in another language: one command per line on stdin, so that the simulator tries the very code the Builder runs.
 * <pre>
 *   set NAME VALUE                                a figure of Fleet.Settings
 *   kind K known|new                              a kind of tester, and whether the profile has figures of it
 *   case K SECONDS CPUSECONDS MEAN PEAK STORAGE   the next case's figures on that kind; the cases are numbered from 0 per kind
 *   tester NAME KIND CPUS MEM PLACES STORAGE      "-": a storage of its own
 *   go                                            the queue is ready
 *   places NAME N | slow STORAGE 0|1 | away NAME | here NAME
 *   put NOW ID NAME                               a case went there by somebody else's choice
 *   other NOW KEY NAME SECONDS MEAN ABOVE CPUS PART   something that is not in the queue
 *   end NOW ID NAME | back ID | drop ID | otherend KEY NAME
 *   next NOW                                      answers with lines "ID NAME", then "."
 * </pre>
 */
public final class FleetRuleDriver {
    public static void main(String[] args) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "US-ASCII"));
        PrintStream out = new PrintStream(System.out, false, "US-ASCII");
        Fleet.Settings settings = new Fleet.Settings();
        Fleet fleet = new Fleet(settings);
        Map<String, List<FleetCase>> cases = new HashMap<>();
        Set<String> known = new HashSet<>(), away = new HashSet<>();
        List<String> testers = new ArrayList<>();
        Map<String, Object> others = new HashMap<>();
        FleetQueue queue = null;
        for (String line; (line = in.readLine()) != null; ) {
            String[] w = line.split(" ");
            switch (w[0]) {
                case "set": {
                    java.lang.reflect.Field f = Fleet.Settings.class.getField(w[1]);
                    if (f.getType() == boolean.class) f.setBoolean(settings, "1".equals(w[2]));
                    else if (f.getType() == int.class) f.setInt(settings, Integer.parseInt(w[2]));
                    else f.setDouble(settings, Double.parseDouble(w[2]));
                    break;
                }
                case "kind":
                    cases.put(w[1], new ArrayList<>());
                    if ("known".equals(w[2])) known.add(w[1]);
                    break;
                case "case":
                    cases.get(w[1]).add(new FleetCase(d(w[2]), d(w[3]), d(w[4]), d(w[5]), d(w[6]), true));
                    break;
                case "tester":
                    testers.add(w[1]);
                    fleet.tester(w[1], new Fleet.Machine(w[2], d(w[3]), d(w[4]), d(w[5]), "-".equals(w[6]) ? "" : w[6]));
                    break;
                case "go": {
                    List<String> names = new ArrayList<>();
                    for (int i = 0; i < cases.values().iterator().next().size(); i++) names.add(String.valueOf(i));
                    queue = new FleetQueue(fleet, testers, names, new CaseTimes() {
                        @Override
                        public FleetCase on(String kind, String test) {
                            return cases.get(kind).get(Integer.parseInt(test));
                        }

                        @Override
                        public boolean knows(String kind) {
                            return known.contains(kind);
                        }
                    });
                    break;
                }
                case "places": fleet.placesNow(w[1], d(w[2])); break;
                case "storage": fleet.settings.storageWork.put(w[1], d(w[2])); break;
                case "away": away.add(w[1]); break;
                case "here": away.remove(w[1]); break;
                case "put": queue.started(Integer.parseInt(w[2]), w[3], d(w[1])); break;
                case "other": others.put(w[2], fleet.started(w[3], d(w[1]), d(w[4]), d(w[5]), d(w[6]), d(w[7]), d(w[8]))); break;
                case "otherend": fleet.ended(w[2], others.remove(w[1])); break;
                case "end": queue.finished(Integer.parseInt(w[2]), w[3], d(w[1])); break;
                case "back": queue.back(Integer.parseInt(w[1])); break;
                case "drop": queue.dropped(Integer.parseInt(w[1])); break;
                case "next": {
                    double now = d(w[1]);
                    for (FleetQueue.Choice c; (c = queue.next(now, t -> !away.contains(t))) != null; ) {
                        queue.started(c.id, c.tester, now);
                        out.println(c.id + " " + c.tester);
                    }
                    out.println(".");
                    out.flush();
                    break;
                }
                default: throw new IllegalArgumentException(line);
            }
        }
    }

    private static double d(String s) {
        return Double.parseDouble(s);
    }
}
