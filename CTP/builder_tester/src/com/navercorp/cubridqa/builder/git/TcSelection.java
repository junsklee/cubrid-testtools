package com.navercorp.cubridqa.builder.git;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Which testcase commit each build of a request is tested with.
 *
 * <ul>
 *   <li>{@code head} (default): the head of the testcase branch, read once when the request
 *       starts, for every build. Finding the commit that broke a case needs one testcase version
 *       across the commits compared, so this stays the default.</li>
 *   <li>{@code pin}: the build's own row of the TC pin table ({@link TcPinTable}), the testcases
 *       gha-ci, Jenkins and CTP regression take for that engine commit. A PR takes the row of its
 *       merge-base with the branch it targets, the develop commit its build contains.</li>
 *   <li>{@code commit}: one testcase commit given by hash, for every build.</li>
 * </ul>
 *
 * Request fields: {@code tcSource} (head | pin | commit), {@code tcCommit} (7 to 40 hex, with
 * commit), and {@code tcSourceByCommit} ({engine commit or a prefix of it: head | pin}), which
 * overrides tcSource for the builds it names.
 */
public final class TcSelection {
    public static final String REQUEST_SOURCE = "tcSource";
    public static final String REQUEST_COMMIT = "tcCommit";
    public static final String REQUEST_BY_COMMIT = "tcSourceByCommit";
    public static final String REQUEST_RESULT = "tcSelection";

    public enum Source {
        HEAD("head"), PIN("pin"), COMMIT("commit");

        public final String id;

        Source(String id) { this.id = id; }

        public static Source parse(Object raw, Source fallback) {
            if (raw == null || String.valueOf(raw).trim().isEmpty()) {
                return fallback;
            }
            String value = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
            for (Source s : values()) {
                if (s.id.equals(value)) {
                    return s;
                }
            }
            throw new IllegalArgumentException("Unknown testcase source '" + raw + "' (head, pin or commit)");
        }
    }

    /** What the request asked for. */
    public static final class Spec {
        public final Source source;
        public final String commit;              // with COMMIT: as given (7 to 40 hex)
        public final Map<String, Source> byCommit; // engine commit (or prefix) -> HEAD | PIN

        public Spec(Source source, String commit, Map<String, Source> byCommit) {
            this.source = source;
            this.commit = commit;
            this.byCommit = Collections.unmodifiableMap(new LinkedHashMap<>(byCommit));
        }

        public static Spec of(JSONObject request) {
            Source source = Source.parse(request.opt(REQUEST_SOURCE), Source.HEAD);
            String commit = null;
            if (source == Source.COMMIT) {
                commit = request.optString(REQUEST_COMMIT, "").trim().toLowerCase(Locale.ROOT);
                if (!commit.matches("[0-9a-f]{7,40}")) {
                    throw new IllegalArgumentException("tcSource=commit needs tcCommit, a testcase commit of 7 to 40 hex: '"
                        + request.optString(REQUEST_COMMIT, "") + "'");
                }
            }
            Map<String, Source> byCommit = new LinkedHashMap<>();
            JSONObject raw = request.optJSONObject(REQUEST_BY_COMMIT);
            if (raw != null) {
                Iterator<String> keys = raw.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    String k = key.trim().toLowerCase(Locale.ROOT);
                    if (!k.matches("[0-9a-f]{7,40}")) {
                        throw new IllegalArgumentException("tcSourceByCommit names a commit of 7 to 40 hex: '" + key + "'");
                    }
                    Source s = Source.parse(raw.opt(key), null);
                    if (s != Source.HEAD && s != Source.PIN) {
                        throw new IllegalArgumentException("tcSourceByCommit takes head or pin for " + key);
                    }
                    byCommit.put(k, s);
                }
            }
            return new Spec(source, commit, byCommit);
        }

        /** The source of one build: its tcSourceByCommit entry, else the request's. */
        public Source sourceOf(String buildKey) {
            String key = buildKey == null ? "" : buildKey.toLowerCase(Locale.ROOT);
            for (Map.Entry<String, Source> e : byCommit.entrySet()) {
                if (!key.isEmpty() && (key.startsWith(e.getKey()) || e.getKey().startsWith(key))) {
                    return e.getValue();
                }
            }
            return source;
        }
    }

    /** One build of the request: the commit it is reported under, and the engine commit whose row a pin reads. */
    public static final class Build {
        public final String key;
        public final String engine;
        public final String label; // how messages name it, e.g. "PR #9130 (merge-base 1a2b3c4)"

        public Build(String key, String engine, String label) {
            this.key = key;
            this.engine = engine;
            this.label = label;
        }

        public Build(String key) {
            this(key, key, abbreviate(key));
        }
    }

    /** The testcase commit one build is tested with. */
    public static final class Entry {
        public final Build build;
        public final Source source;
        public final String tcCommit;
        public final TcPinTable.Row pin; // with PIN

        Entry(Build build, Source source, String tcCommit, TcPinTable.Row pin) {
            this.build = build;
            this.source = source;
            this.tcCommit = tcCommit;
            this.pin = pin;
        }

        /** As CTP's prepare_tc prints a checkout: [checkout] repo @ branch|pin engine state|commit -> sha */
        public String checkoutLine(String repo, String branch) {
            String chosen;
            switch (source) {
                case PIN:
                    chosen = "pin " + pin.engine() + " " + pin.state();
                    break;
                case COMMIT:
                    chosen = "commit";
                    break;
                default:
                    chosen = branch;
            }
            return "[checkout] " + repo + " @ " + chosen + " -> " + tcCommit + "  (build " + build.label + ")";
        }

        public JSONObject toJSON() {
            JSONObject o = new JSONObject()
                .put("commit", build.key)
                .put("engine", build.engine)
                .put("source", source.id)
                .put("tcCommit", tcCommit);
            if (pin != null) {
                o.put("pin", new JSONObject()
                    .put("engine", pin.engine())
                    .put("build", pin.build())
                    .put("state", pin.state())
                    .put("merged", pin.merged())
                    .put("pr", pin.pr())
                    .put("branch", pin.branch()));
            }
            return o;
        }
    }

    private TcSelection() {}

    /** Whether any build takes a pin (then the table is read). */
    public static boolean needsPins(Spec spec, List<Build> builds) {
        for (Build b : builds) {
            if (spec.sourceOf(b.key) == Source.PIN) {
                return true;
            }
        }
        return false;
    }

    /**
     * The testcase commit of every build.
     *
     * @param head the branch head (40 hex), read once for the request
     * @param explicitCommit with COMMIT, that commit as 40 hex (verified to exist by the caller)
     * @param table the pin table, or null when no build takes a pin
     * @throws IllegalArgumentException naming every build that cannot get its commit, so the
     *         request stops before anything is built
     */
    public static List<Entry> resolve(List<Build> builds, Spec spec, String tcBranch, String repo,
                                      String head, String explicitCommit, TcPinTable table) {
        List<Entry> entries = new ArrayList<>();
        List<String> noRow = new ArrayList<>();
        for (Build b : builds) {
            Source source = spec.sourceOf(b.key);
            if (source == Source.PIN) {
                if (!TcPinTable.pinsApplyTo(tcBranch)) {
                    throw new IllegalArgumentException("A TC pin is for the develop and feature/* testcase branches, as in CTP's "
                        + "prepare_tc; this request's testcase branch is " + tcBranch + ". Take its head or a commit instead.");
                }
                TcPinTable.Row row = table.find(b.engine);
                if (row == null) {
                    noRow.add(b.label);
                    continue;
                }
                String tc = row.testcaseCommit(repo);
                if (tc == null) {
                    throw new IllegalArgumentException("The TC pin row of " + abbreviate(row.engine()) + " has no " + repo + " commit");
                }
                entries.add(new Entry(b, source, tc, row));
            } else if (source == Source.COMMIT) {
                entries.add(new Entry(b, source, explicitCommit, null));
            } else {
                entries.add(new Entry(b, Source.HEAD, head, null));
            }
        }
        if (!noRow.isEmpty()) {
            StringBuilder msg = new StringBuilder("The TC pin table has no row for ")
                .append(String.join(", ", noRow)).append('.');
            TcPinTable.Row oldest = table.oldest("develop");
            if (oldest != null) {
                msg.append(" Its develop rows start at ").append(oldest.build()).append(" (").append(oldest.merged())
                    .append("); older commits and commits off develop and feature/* have none.");
            }
            msg.append(" Take the testcase branch head or a commit for ").append(noRow.size() == 1 ? "it." : "them.");
            throw new IllegalArgumentException(msg.toString());
        }
        return entries;
    }

    /** The distinct testcase commits, in build order. */
    public static Set<String> distinctCommits(List<Entry> entries) {
        Set<String> out = new LinkedHashSet<>();
        for (Entry e : entries) {
            out.add(e.tcCommit);
        }
        return out;
    }

    /** The testcase commit of a build key (exact, else a prefix match either way), or null. */
    public static String commitFor(JSONObject selection, String buildKey) {
        if (selection == null || buildKey == null) {
            return null;
        }
        JSONArray entries = selection.optJSONArray("entries");
        if (entries == null) {
            return null;
        }
        String key = buildKey.toLowerCase(Locale.ROOT);
        String prefixMatch = null;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.getJSONObject(i);
            String k = e.optString("commit", "").toLowerCase(Locale.ROOT);
            if (k.isEmpty()) {
                continue;
            }
            if (k.equals(key)) {
                return e.optString("tcCommit", null);
            }
            if (prefixMatch == null && (k.startsWith(key) || key.startsWith(k))) {
                prefixMatch = e.optString("tcCommit", null);
            }
        }
        return prefixMatch;
    }

    public static JSONObject toJSON(String repo, String branch, String head, Spec spec, TcPinTable table, List<Entry> entries) {
        JSONArray list = new JSONArray();
        for (Entry e : entries) {
            list.put(e.toJSON());
        }
        JSONObject o = new JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("head", head)
            .put("source", spec.source.id)
            .put("entries", list);
        if (spec.commit != null) {
            o.put("commit", spec.commit);
        }
        if (table != null && !table.tableCommit().isEmpty()) {
            o.put("pinTableCommit", table.tableCommit());
        }
        return o;
    }

    static String abbreviate(String sha) {
        return sha == null ? "" : sha.substring(0, Math.min(10, sha.length()));
    }
}
