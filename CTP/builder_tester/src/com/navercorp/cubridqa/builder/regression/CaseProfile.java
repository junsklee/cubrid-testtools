package com.navercorp.cubridqa.builder.regression;

import com.navercorp.cubridqa.builder.scheduler.fleet.CaseTimes;
import com.navercorp.cubridqa.builder.scheduler.fleet.FleetCase;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToLongFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * What a Builder knows of the regression's cases: per build type, case and kind of tester how long the case takes, how much of it it
 * computes, and its memory (docs/QAHOME_REGRESSION.md, "The profile"). Written from the testers' answers, one file per Builder.
 *
 * <p>The testers' own statistics (TestStats) cannot do this: each knows only the cases it had, and none knows the others' speed.
 */
public final class CaseProfile {
    private static final Logger LOG = Logger.getLogger(CaseProfile.class.getName());
    private static final int VERSION = 1;
    /** The newest run counts at least this much: a case changes with its commit, and the average of the last three was the best guess for the next run. */
    private static final double NEWEST = 1 / 3.0;
    /** With figures of this many cases a kind of tester is known. */
    private static final int KNOWN_CASES = 100;
    /** Two kinds are compared by the cases both had; fewer say nothing. */
    private static final int COMPARED_CASES = 20;

    /** What one kind of tester says of a case. */
    static final class Figures {
        /** Those that passed. */
        int runs;
        double ms;
        /** CPU time in it, and the memory; negative: never measured (a short case can end between two samples). */
        double cpuMs = -1, meanMb = -1, peakMb = -1;
        long at;

        Figures() {
        }

        Figures(JSONArray a) {
            runs = a.getInt(0);
            ms = a.getDouble(1);
            cpuMs = a.getDouble(2);
            meanMb = a.getDouble(3);
            peakMb = a.getDouble(4);
            at = a.getLong(5);
        }

        JSONArray toJson() {
            return new JSONArray().put(runs).put(Math.round(ms)).put(Math.round(cpuMs)).put(Math.round(meanMb)).put(Math.round(peakMb)).put(at);
        }
    }

    /** A case of one build type. */
    static final class Case {
        final Map<String, Figures> kinds = new TreeMap<>();
        /** The part of its time that gets longer with a slow storage, 0 to 1; negative: not known. */
        double storage = -1;
    }

    private final Path file;
    private final Map<String, Map<String, Case>> series = new TreeMap<>();
    private long changes;
    private long saved;

    /** Reads file when there is one. One that cannot be read is kept beside the new one: it is the work of many runs. */
    public CaseProfile(Path file) {
        this.file = file;
        if (file == null || !Files.exists(file)) return;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
            read(new JSONObject(in.lines().collect(Collectors.joining())));
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "The regression's profile " + file + " cannot be read; it starts empty", e);
            series.clear();
            try {
                Files.move(file, file.resolveSibling(file.getFileName() + ".unreadable"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException again) {
                LOG.warning("It cannot be put aside either: " + again.getMessage());
            }
        }
    }

    private void read(JSONObject all) {
        if (all.getInt("v") != VERSION) throw new IllegalArgumentException("version " + all.getInt("v"));
        JSONObject types = all.getJSONObject("series");
        for (String type : types.keySet()) {
            JSONObject tests = types.getJSONObject(type);
            Map<String, Case> cases = series.computeIfAbsent(type, k -> new TreeMap<>());
            for (String test : tests.keySet()) {
                JSONObject o = tests.getJSONObject(test);
                Case c = new Case();
                c.storage = o.optDouble("storage", -1);
                JSONObject kinds = o.getJSONObject("kinds");
                for (String kind : kinds.keySet()) c.kinds.put(kind, new Figures(kinds.getJSONArray(kind)));
                cases.put(test, c);
            }
        }
    }

    /** The name of a build type's series. */
    public static String type(String buildType) {
        return "debug".equalsIgnoreCase(buildType) ? "debug" : "release";
    }

    // ------------------------------------------------------------------ writing

    /**
     * A case has run to its end on a tester of this kind. One that failed may have ended early or late: its figures stand only until
     * the first run that passes.
     *
     * @param cpuPercent average CPU use (100: one CPU); like the memory in MB negative when it was not measured
     */
    public synchronized void ran(String type, String test, String kind, boolean passed, long ms, double cpuPercent, double meanMb, double peakMb, long now) {
        if (ms <= 0 || kind == null || kind.isEmpty()) return;
        Figures f = of(type, test).kinds.computeIfAbsent(kind, k -> new Figures());
        if (f.runs == 0) f.cpuMs = f.meanMb = f.peakMb = -1;
        else if (!passed) return;
        if (passed) f.runs++;
        double newest = Math.max(NEWEST, 1.0 / Math.max(1, f.runs));
        f.ms += (ms - f.ms) * newest;
        if (cpuPercent >= 0) f.cpuMs = f.cpuMs < 0 ? ms * cpuPercent / 100 : f.cpuMs + (ms * cpuPercent / 100 - f.cpuMs) * newest;
        if (meanMb > 0) f.meanMb = f.meanMb < 0 ? meanMb : f.meanMb + (meanMb - f.meanMb) * newest;
        // the most it ever needed, forgotten slowly: too little is worse here than too much
        if (peakMb > 0) f.peakMb = Math.max(peakMb, f.peakMb - Math.max(0, f.peakMb - peakMb) * .1);
        f.at = now;
        changes++;
    }

    /** Whether there are figures of a case from this kind of tester. */
    public synchronized boolean has(String type, String test, String kind) {
        Case c = series.getOrDefault(type, Collections.emptyMap()).get(test);
        return c != null && c.kinds.containsKey(kind);
    }

    private Case of(String type, String test) {
        return series.computeIfAbsent(type, k -> new TreeMap<>()).computeIfAbsent(test, k -> new Case());
    }

    /** Writes the file when something changed since the last time. */
    public void save() {
        if (file == null) return;
        synchronized (file) {                                 // the copy too: else an older one could be written after a newer one
            JSONObject all;
            long now;
            synchronized (this) {
                if (changes == saved) return;
                now = changes;
                all = toJson();
            }
            Path part = file.resolveSibling(file.getFileName() + ".part");
            try {
                if (file.getParent() != null) Files.createDirectories(file.getParent());
                try (Writer out = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(part)), StandardCharsets.UTF_8)) {
                    all.write(out);
                }
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                synchronized (this) {
                    saved = now;
                }
            } catch (IOException | RuntimeException e) {
                LOG.warning("The regression's profile cannot be written to " + file + ": " + e.getMessage());
            }
        }
    }

    private JSONObject toJson() {
        JSONObject types = new JSONObject();
        for (Map.Entry<String, Map<String, Case>> s : series.entrySet()) {
            JSONObject tests = new JSONObject();
            for (Map.Entry<String, Case> e : s.getValue().entrySet()) {
                Case c = e.getValue();
                JSONObject kinds = new JSONObject();
                for (Map.Entry<String, Figures> k : c.kinds.entrySet()) kinds.put(k.getKey(), k.getValue().toJson());
                JSONObject o = new JSONObject().put("kinds", kinds);
                if (c.storage >= 0) o.put("storage", Math.round(c.storage * 1000) / 1000.0);
                tests.put(e.getKey(), o);
            }
            types.put(s.getKey(), tests);
        }
        return new JSONObject().put("v", VERSION).put("fields", "kinds: [runs, ms, CPU ms, mean MB, peak MB, last run]").put("series", types);
    }

    // ------------------------------------------------------------------ reading

    /** How many cases of a build type have figures. */
    public synchronized int cases(String type) {
        return series.getOrDefault(type, Collections.emptyMap()).size();
    }

    /**
     * The figures of a build type as they are now. A run keeps its view: what it learns meanwhile it learns by itself (FleetQueue).
     *
     * @param before how long a case took elsewhere, in ms, for one the profile does not know; 0: nobody knows
     */
    public synchronized CaseTimes view(String type, ToLongFunction<String> before) {
        return new View(series.getOrDefault(type, Collections.emptyMap()), before);
    }

    private static final class View implements CaseTimes {
        private final Map<String, Map<String, Figures>> cases = new HashMap<>();
        private final Map<String, Double> storage = new HashMap<>();
        private final Map<String, Integer> perKind = new HashMap<>();
        private final Map<String, double[]> ratios = new HashMap<>();
        private final ToLongFunction<String> before;
        private final double longMs, usualStorage, meanMb, peakMb;

        View(Map<String, Case> all, ToLongFunction<String> before) {
            this.before = before;
            List<Double> ms = new ArrayList<>(), mean = new ArrayList<>(), peak = new ArrayList<>(), parts = new ArrayList<>();
            for (Map.Entry<String, Case> e : all.entrySet()) {
                Map<String, Figures> kinds = new HashMap<>();
                for (Map.Entry<String, Figures> k : e.getValue().kinds.entrySet()) {
                    Figures from = k.getValue(), f = new Figures(from.toJson());
                    if (f.ms <= 0) continue;
                    kinds.put(k.getKey(), f);
                    perKind.merge(k.getKey(), 1, Integer::sum);
                    ms.add(f.ms);
                    if (f.meanMb > 0) mean.add(f.meanMb);
                    if (f.peakMb > 0) peak.add(f.peakMb);
                }
                if (kinds.isEmpty()) continue;
                cases.put(e.getKey(), kinds);
                if (e.getValue().storage >= 0) {
                    storage.put(e.getKey(), e.getValue().storage);
                    parts.add(e.getValue().storage);
                }
            }
            longMs = at(ms, .95, 300_000);
            meanMb = at(mean, .5, 400);
            peakMb = at(peak, .5, 700);
            usualStorage = at(parts, .5, .3);
        }

        private static double at(List<Double> values, double part, double none) {
            if (values.isEmpty()) return none;
            Collections.sort(values);
            return values.get((int) Math.min(values.size() - 1, part * values.size()));
        }

        @Override
        public boolean knows(String kind) {
            return perKind.getOrDefault(kind, 0) >= KNOWN_CASES;
        }

        @Override
        public FleetCase on(String kind, String test) {
            Map<String, Figures> kinds = cases.getOrDefault(test, Collections.emptyMap());
            Figures f = kinds.get(kind);
            double waits = 1, computes = 1;
            if (f == null) {
                String from = null;
                for (Map.Entry<String, Figures> k : kinds.entrySet()) {
                    if (f == null || k.getValue().runs > f.runs || k.getValue().runs == f.runs && k.getKey().compareTo(from) < 0) {
                        from = k.getKey();
                        f = k.getValue();
                    }
                }
                if (f != null) {
                    double[] r = ratio(from, kind);
                    waits = r[0];
                    computes = r[1];
                }
            }
            double part = storage.getOrDefault(test, usualStorage);
            if (f == null) {
                // Nobody knows it: a long one, that starts early
                long told = before == null ? 0 : before.applyAsLong(test);
                double ms = told > 0 ? told : longMs;
                return new FleetCase(ms / 1000, ms / 2000, meanMb, peakMb, part * ms / 1000, false);
            }
            double cpuMs = f.cpuMs < 0 ? f.ms / 4 : f.cpuMs, computing = Math.min(1, cpuMs / f.ms);
            double ms = f.ms * (waits * (1 - computing) + computes * computing);
            double mean = f.meanMb > 0 ? f.meanMb : meanMb, peak = f.peakMb > 0 ? f.peakMb : Math.max(mean, peakMb);
            return new FleetCase(ms / 1000, cpuMs * computes / 1000, mean, peak, part * ms / 1000, true);
        }

        /** How many times as long cases take on the kind {@code to}: those that mostly wait, and those that mostly compute. */
        private double[] ratio(String from, String to) {
            return ratios.computeIfAbsent(from + "\n" + to, k -> {
                List<Double> waits = new ArrayList<>(), computes = new ArrayList<>();
                for (Map<String, Figures> c : cases.values()) {
                    Figures a = c.get(from), b = c.get(to);
                    if (a == null || b == null || a.ms < 5_000) continue;
                    (a.cpuMs > a.ms / 2 ? computes : waits).add(b.ms / a.ms);
                }
                return new double[] {waits.size() < COMPARED_CASES ? 1 : at(waits, .5, 1), computes.size() < COMPARED_CASES ? 1 : at(computes, .5, 1)};
            });
        }
    }
}
