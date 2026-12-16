package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.git.TcPinTable;
import com.navercorp.cubridqa.builder.git.TcSelection;
import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Testcase commit per build: the TC pin table as read_tc_pin reads it, and head / pin / commit
 * selection, per request and per build. Pass --network to also read the real tc-pin branch.
 */
public class TcSelectionTest {
    private static final String E1 = "71fa3bcf8437261706c2dcfc94e7bcfd856803c0"; // develop, follow
    private static final String E2 = "bcd8e54448be160528850060edc971b031c31267"; // develop, final
    private static final String E3 = "e4171bf914c6b425fae5def4c4d76e38dee5f861"; // develop, final, other TC
    private static final String F1 = "1f221d20f0d901df31aa65909d4d2c4e3e8cbe38"; // feature
    private static final String OLD = "5ef242227323eb0276d4a8c31f2a7514e7a33cc7"; // not in the table
    private static final String TC_A = "778d1baef754c9d2e3452808ef0d3ceb194a5ccf";
    private static final String TC_B = "0c30cc3e9c988b04072e5a68b056dce1bf369a48";
    private static final String TC_F = "f8a510f882bf3075788185dbb02277160be68c17";
    private static final String PX_A = "59196bceee3ec4d9c88be516ef227353bf000130";
    private static final String HEAD = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String EXPLICIT = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String HDR = "engine\tpr\tbuild\tmerged\tcubrid-testcases\tcubrid-testcases-private-ex\tcubrid-testcases-private\tstate\n";
    private static int passed;

    public static void main(String[] args) throws Exception {
        System.out.println("=== TcSelectionTest Suite ===\n");
        TcPinTable table = sampleTable();
        tableRows(table);
        findRules(table);
        specParsing();
        headForAll(table);
        pinEach(table);
        mixed(table);
        explicitCommit(table);
        noRowStopsTheRequest(table);
        pinOnReleaseBranch(table);
        missingColumn();
        commitForBuild();
        checkoutLines(table);
        if (Arrays.asList(args).contains("--network")) {
            realTable();
        }
        System.out.println("\n=== All TcSelectionTest tests passed (" + passed + " checks) ===");
    }

    static TcPinTable sampleTable() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("develop/11.5.0.tsv", HDR
            + E1 + "\t8493\t11.5.0.3520\t2026-12-16T13:03:20Z\t" + TC_A + "\t" + PX_A + "\tc1\tfollow\n"
            + E2 + "\t9130\t11.5.0.3519\t2026-12-16T12:20:47Z\t" + TC_A + "\t" + PX_A + "\tc1\tfinal\n"
            + "\n"
            + E3 + "\t8986\t11.5.0.3320\t2026-12-09T05:55:16Z\t" + TC_B + "\t" + PX_A + "\tc1\tfinal\n");
        files.put("feature/package/11.5.0.tsv", HDR
            + F1 + "\t-\t11.5.0.3771\t2026-12-14T03:59:19Z\t" + TC_F + "\t" + PX_A + "\tc2\tfollow\n");
        files.put("README.md", "engine\tnot\ta table\n");
        return TcPinTable.parse("cafe", files);
    }

    static void tableRows(TcPinTable t) {
        check(t.rows().size() == 4, "4 rows from the .tsv files only");
        TcPinTable.Row r = t.find(E1);
        check(r.build().equals("11.5.0.3520") && r.state().equals("follow") && r.pr().equals("8493"), "row columns by header name");
        check(TC_A.equals(r.testcaseCommit("cubrid-testcases")) && PX_A.equals(r.testcaseCommit("cubrid-testcases-private-ex")),
            "testcase commit of each repository column");
        check(r.testcaseCommit("cubrid-testcases-private") == null, "a column that is not 40 hex is no commit");
        check(r.branch().equals("develop") && t.find(F1).branch().equals("feature/package"), "engine branch from the file's directory");
        check(t.oldest("develop").build().equals("11.5.0.3320") && t.newest("develop").build().equals("11.5.0.3520"), "oldest and newest row");
        check(t.branches().equals(Arrays.asList("develop", "feature/package")), "branches of the table");
        check(TcPinTable.pinsApplyTo("develop") && TcPinTable.pinsApplyTo("feature/package")
            && !TcPinTable.pinsApplyTo("release/11.4") && !TcPinTable.pinsApplyTo("tc/pr-8052"), "pins apply to develop and feature/* only");
    }

    static void findRules(TcPinTable t) {
        check(t.find(E1.substring(0, 7)).engine().equals(E1), "7-hex prefix finds the row");
        check(t.find(E1.toUpperCase()).engine().equals(E1), "case-insensitive");
        check(t.find(OLD) == null, "a commit without a row -> null");
        check(t.find(F1).engine().equals(F1), "every file is read: a feature row without naming the branch");
        expectFail(() -> t.find("abc"), "7 to 40 hex", "fewer than 7 hex is refused");
        expectFail(() -> t.find("develop"), "7 to 40 hex", "a branch name is refused");
        Map<String, String> files = new LinkedHashMap<>();
        files.put("develop/a.tsv", HDR + "1234567aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t-\tb1\tm\t" + TC_A + "\tx\tx\tfinal\n"
            + "1234567bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\t-\tb2\tm\t" + TC_A + "\tx\tx\tfinal\n");
        TcPinTable two = TcPinTable.parse("", files);
        expectFail(() -> two.find("1234567"), "more than one row", "a prefix naming two rows is an error, as in read_tc_pin");
    }

    static void specParsing() {
        TcSelection.Spec d = TcSelection.Spec.of(new JSONObject());
        check(d.source == TcSelection.Source.HEAD && d.byCommit.isEmpty(), "no field -> head for every build");
        TcSelection.Spec p = TcSelection.Spec.of(new JSONObject().put("tcSource", "PIN"));
        check(p.source == TcSelection.Source.PIN, "tcSource is case-insensitive");
        expectFail(() -> TcSelection.Spec.of(new JSONObject().put("tcSource", "latest")), "Unknown testcase source", "unknown source refused");
        expectFail(() -> TcSelection.Spec.of(new JSONObject().put("tcSource", "commit")), "needs tcCommit", "commit without tcCommit refused");
        expectFail(() -> TcSelection.Spec.of(new JSONObject().put("tcSource", "commit").put("tcCommit", "zz12345")),
            "needs tcCommit", "non-hex tcCommit refused");
        TcSelection.Spec c = TcSelection.Spec.of(new JSONObject().put("tcSource", "commit").put("tcCommit", "ABCDEF1"));
        check("abcdef1".equals(c.commit), "tcCommit kept lower-case");
        TcSelection.Spec m = TcSelection.Spec.of(new JSONObject()
            .put("tcSourceByCommit", new JSONObject().put(E1.substring(0, 8), "pin").put(E2, "head")));
        check(m.sourceOf(E1) == TcSelection.Source.PIN, "byCommit key a prefix of the build");
        check(m.sourceOf(E2.substring(0, 7)) == TcSelection.Source.HEAD, "build key a prefix of the byCommit key (official builds)");
        check(m.sourceOf(E3) == TcSelection.Source.HEAD, "builds not named take the request's source");
        expectFail(() -> TcSelection.Spec.of(new JSONObject().put("tcSourceByCommit", new JSONObject().put(E1, "commit"))),
            "head or pin", "per build: head or pin only");
        expectFail(() -> TcSelection.Spec.of(new JSONObject().put("tcSourceByCommit", new JSONObject().put("develop", "pin"))),
            "7 to 40 hex", "per build: a commit key");
    }

    static List<TcSelection.Build> builds(String... commits) {
        List<TcSelection.Build> out = new ArrayList<>();
        for (String c : commits) {
            out.add(new TcSelection.Build(c));
        }
        return out;
    }

    static void headForAll(TcPinTable t) {
        List<TcSelection.Entry> e = TcSelection.resolve(builds(E1, OLD, E3), TcSelection.Spec.of(new JSONObject()),
            "develop", "cubrid-testcases", HEAD, null, null);
        check(e.size() == 3 && TcSelection.distinctCommits(e).size() == 1 && e.get(1).tcCommit.equals(HEAD),
            "head: every build, even one without a row, on the one head (n:1)");
        check(!TcSelection.needsPins(TcSelection.Spec.of(new JSONObject()), builds(E1)), "head reads no table");
        List<TcSelection.Entry> rel = TcSelection.resolve(builds(E1), TcSelection.Spec.of(new JSONObject()),
            "release/11.4", "cubrid-testcases", HEAD, null, null);
        check(rel.get(0).tcCommit.equals(HEAD), "head works on any testcase branch");
    }

    static void pinEach(TcPinTable t) {
        TcSelection.Spec pin = TcSelection.Spec.of(new JSONObject().put("tcSource", "pin"));
        List<TcSelection.Entry> e = TcSelection.resolve(builds(E1, E2, E3), pin, "develop", "cubrid-testcases", HEAD, null, t);
        check(e.get(0).tcCommit.equals(TC_A) && e.get(1).tcCommit.equals(TC_A) && e.get(2).tcCommit.equals(TC_B),
            "pin: each build its own row's commit");
        check(TcSelection.distinctCommits(e).size() == 2, "3 builds -> 2 testcase commits (n:m)");
        List<TcSelection.Entry> px = TcSelection.resolve(builds(E1), pin, "develop", "cubrid-testcases-private-ex", HEAD, null, t);
        check(px.get(0).tcCommit.equals(PX_A), "the repository's own column");
        List<TcSelection.Entry> f = TcSelection.resolve(builds(F1), pin, "develop", "cubrid-testcases", HEAD, null, t);
        check(f.get(0).tcCommit.equals(TC_F) && f.get(0).pin.branch().equals("feature/package"), "a feature build's row");
        // A PR takes the row of its merge-base, reported under its head
        TcSelection.Build pr = new TcSelection.Build("ffffffffffffffffffffffffffffffffffffffff", E3, "PR #1 (merge-base e4171bf914)");
        List<TcSelection.Entry> p = TcSelection.resolve(java.util.Collections.singletonList(pr), pin, "develop",
            "cubrid-testcases", HEAD, null, t);
        check(p.get(0).tcCommit.equals(TC_B) && p.get(0).build.key.startsWith("ffff"), "PR: merge-base row, under the head commit");
        check(TcSelection.needsPins(pin, builds(E1)), "pin reads the table");
    }

    static void mixed(TcPinTable t) {
        TcSelection.Spec spec = TcSelection.Spec.of(new JSONObject()
            .put("tcSourceByCommit", new JSONObject().put(E3, "pin")));
        List<TcSelection.Entry> e = TcSelection.resolve(builds(E1, OLD, E3), spec, "develop", "cubrid-testcases", HEAD, null, t);
        check(e.get(0).source == TcSelection.Source.HEAD && e.get(0).tcCommit.equals(HEAD), "unnamed build: head");
        check(e.get(1).tcCommit.equals(HEAD), "build without a row on head is fine");
        check(e.get(2).source == TcSelection.Source.PIN && e.get(2).tcCommit.equals(TC_B), "named build: its pin");
        TcSelection.Spec headOne = TcSelection.Spec.of(new JSONObject().put("tcSource", "pin")
            .put("tcSourceByCommit", new JSONObject().put(OLD, "head")));
        List<TcSelection.Entry> e2 = TcSelection.resolve(builds(E1, OLD), headOne, "develop", "cubrid-testcases", HEAD, null, t);
        check(e2.get(0).tcCommit.equals(TC_A) && e2.get(1).tcCommit.equals(HEAD), "pin request, one build kept on head");
    }

    static void explicitCommit(TcPinTable t) {
        TcSelection.Spec spec = TcSelection.Spec.of(new JSONObject().put("tcSource", "commit").put("tcCommit", "bbbbbbb"));
        List<TcSelection.Entry> e = TcSelection.resolve(builds(E1, OLD), spec, "release/11.4", "cubrid-testcases", HEAD, EXPLICIT, null);
        check(e.get(0).tcCommit.equals(EXPLICIT) && e.get(1).tcCommit.equals(EXPLICIT), "commit: every build on the given commit");
        JSONObject json = TcSelection.toJSON("cubrid-testcases", "release/11.4", HEAD, spec, null, e);
        check(json.getString("source").equals("commit") && json.getString("commit").equals("bbbbbbb")
            && json.getJSONArray("entries").length() == 2, "recorded as tcSelection");
    }

    static void noRowStopsTheRequest(TcPinTable t) {
        TcSelection.Spec pin = TcSelection.Spec.of(new JSONObject().put("tcSource", "pin"));
        try {
            TcSelection.resolve(builds(E1, OLD, "0123456789"), pin, "develop", "cubrid-testcases", HEAD, null, t);
            check(false, "no row must stop the request");
        } catch (IllegalArgumentException e) {
            String m = e.getMessage();
            check(m.contains(OLD.substring(0, 10)) && m.contains("0123456789"), "every build without a row is named: " + m);
            check(m.contains("11.5.0.3320") && m.contains("2026-12-09"), "says where the develop rows start");
        }
    }

    static void pinOnReleaseBranch(TcPinTable t) {
        TcSelection.Spec pin = TcSelection.Spec.of(new JSONObject().put("tcSource", "pin"));
        expectFail(() -> TcSelection.resolve(builds(E1), pin, "release/11.4", "cubrid-testcases", HEAD, null, t),
            "develop and feature/*", "pin on a release testcase branch refused");
    }

    static void missingColumn() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("develop/a.tsv", "engine\tbuild\tcubrid-testcases\tstate\n" + E1 + "\tb\t" + TC_A + "\tfinal\n");
        TcPinTable t = TcPinTable.parse("", files);
        TcSelection.Spec pin = TcSelection.Spec.of(new JSONObject().put("tcSource", "pin"));
        expectFail(() -> TcSelection.resolve(builds(E1), pin, "develop", "cubrid-testcases-private-ex", HEAD, null, t),
            "has no cubrid-testcases-private-ex commit", "row without the repository's column refused");
    }

    static void commitForBuild() {
        JSONObject sel = new JSONObject().put("entries", new org.json.JSONArray()
            .put(new JSONObject().put("commit", E1).put("tcCommit", TC_A))
            .put(new JSONObject().put("commit", "e4171bf").put("tcCommit", TC_B)));
        check(TC_A.equals(TcSelection.commitFor(sel, E1)), "exact build key");
        check(TC_A.equals(TcSelection.commitFor(sel, E1.substring(0, 9))), "build reported under a prefix");
        check(TC_B.equals(TcSelection.commitFor(sel, E3)), "entry under a short key (official build)");
        check(TcSelection.commitFor(sel, OLD) == null && TcSelection.commitFor(null, E1) == null, "unknown -> null (request-wide commit)");
    }

    static void checkoutLines(TcPinTable t) {
        TcSelection.Spec pin = TcSelection.Spec.of(new JSONObject().put("tcSource", "pin"));
        TcSelection.Entry p = TcSelection.resolve(builds(E2), pin, "develop", "cubrid-testcases", HEAD, null, t).get(0);
        check(p.checkoutLine("cubrid-testcases", "develop").startsWith("[checkout] cubrid-testcases @ pin " + E2 + " final -> " + TC_A),
            "pin line as prepare_tc prints it");
        TcSelection.Entry h = TcSelection.resolve(builds(E2), TcSelection.Spec.of(new JSONObject()), "develop",
            "cubrid-testcases", HEAD, null, null).get(0);
        check(h.checkoutLine("cubrid-testcases", "develop").startsWith("[checkout] cubrid-testcases @ develop -> " + HEAD),
            "head line names the branch");
        JSONObject j = p.toJSON();
        check(j.getString("source").equals("pin") && j.getJSONObject("pin").getString("build").equals("11.5.0.3519"),
            "entry JSON carries the row");
    }

    static void realTable() throws Exception {
        File dir = Files.createTempDirectory("tc_pin_net").toFile();
        try {
            TcPinTable t = TcPinTable.load(dir, TcPinTable.DEFAULT_URL, 0L, Logger.getLogger("t"));
            check(t.tableCommit().matches("[0-9a-f]{40}") && t.rows().size() > 100, "real tc-pin: " + t.rows().size() + " rows");
            TcPinTable.Row r = t.find(E1.substring(0, 7));
            check(r != null && r.build().equals("11.5.0.3520") && r.testcaseCommit("cubrid-testcases-private-ex") != null,
                "real row of 71fa3bc (11.5.0.3520)");
            check(t.find(OLD.substring(0, 7)) != null || t.oldest("develop") != null, "oldest develop row: " + t.oldest("develop").build());
            check(TcPinTable.load(dir, TcPinTable.DEFAULT_URL, 60_000L, null) == t, "a young read is reused");
        } finally {
            new ProcessBuilder("rm", "-rf", dir.getAbsolutePath()).start().waitFor();
        }
    }

    interface Body { void run() throws Exception; }

    static void expectFail(Body body, String fragment, String what) {
        try {
            body.run();
            check(false, what + " (no error)");
        } catch (Exception e) {
            check(e.getMessage() != null && e.getMessage().contains(fragment), what + " [" + e.getMessage() + "]");
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
        passed++;
        System.out.println("  ok  " + what);
    }
}
