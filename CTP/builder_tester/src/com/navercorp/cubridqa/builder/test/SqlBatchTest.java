package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.SqlFullSuite;
import com.navercorp.cubridqa.builder.SqlShardCount;
import com.navercorp.cubridqa.builder.tester.AdmissionFit;
import com.navercorp.cubridqa.builder.tester.demand.PredictedDemand;
import com.navercorp.cubridqa.builder.exec.SqlBatch;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The full SQL suite in CTP batches, as cubridci's gha-ci runs it: the shard plan, a shard's tree,
 * CTP's summary_info read back as verdicts, and the shard request a tester receives.
 */
public class SqlBatchTest {

    public static void main(String[] args) throws Exception {
        System.out.println("=== SqlBatchTest Suite ===\n");
        testPlan();
        testPlanByTime();
        testShardCount();
        testShardAdmission();
        testLimit();
        testSummary();
        testRequestFields();
        testWithScenario();
        Path tmp = Files.createTempDirectory("sql_batch_test");
        try {
            testStageTree(tmp);
            testStageParts(tmp);
            testCaseTimes(tmp);
            testCollect(tmp);
        } finally {
            try (Stream<Path> paths = Files.walk(tmp)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        System.out.println("\n=== All SqlBatchTest tests passed! ===");
    }

    private static List<String> cases(String dir, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(String.format("%s/sub/cases/c%04d.sql", dir, i));
        }
        return out;
    }

    private static void testPlan() {
        System.out.println("Test: shards of whole top-level directories, balanced by case count");
        List<String> all = new ArrayList<>();
        all.addAll(cases("sql/_01_object", 3324));
        all.addAll(cases("sql/_13_issues", 1796));
        all.addAll(cases("sql/_23_apricot_qa", 1980));
        all.addAll(cases("sql/_27_banana_qa", 2052));
        all.addAll(cases("sql/_29_recovery", 2));
        all.addAll(cases("sql/_36_guava", 12));
        Collections.shuffle(all, new java.util.Random(7));

        List<SqlFullSuite.Shard> plan = SqlFullSuite.planShards(all, 3);
        assert plan.size() == 3 : plan.size();
        Set<String> seen = new HashSet<>();
        int total = 0;
        for (SqlFullSuite.Shard s : plan) {
            assert s.of == 3;
            for (String d : s.dirs) {
                assert seen.add(d) : "a directory in two shards: " + d;
            }
            for (String c : s.cases) {
                assert s.dirs.contains(SqlFullSuite.topLevelDir(c)) : c + " outside its shard's directories";
            }
            total += s.cases.size();
        }
        assert total == all.size() : "cases lost or duplicated: " + total;
        // Largest first into the emptiest: 3324 | 2052+12+2 | 1980+1796 -> the longest 3776
        int max = plan.stream().mapToInt(s -> s.cases.size()).max().getAsInt();
        assert max == 3776 : "longest shard " + max;
        assert "1of3".equals(plan.get(0).label()) && plan.get(0).dirs.equals(Collections.singletonList("sql/_01_object"));

        // More shards than directories: one a directory, labels padded to the count's width
        List<SqlFullSuite.Shard> wide = SqlFullSuite.planShards(all, 10);
        assert wide.size() == 6 : wide.size();
        assert "1of6".equals(wide.get(0).label());
        assert SqlFullSuite.planShards(cases("sql/_01_object", 5), 12).size() == 1;
        List<SqlFullSuite.Shard> twelve = SqlFullSuite.planShards(manyDirs(12), 12);
        assert "01of12".equals(twelve.get(0).label()) && "12of12".equals(twelve.get(11).label()) : twelve.get(0).label();
        System.out.println("  PASS");
    }

    private static List<String> manyDirs(int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.addAll(cases(String.format("sql/_%02d_dir", i), 3));
        }
        return out;
    }

    private static void testLimit() {
        System.out.println("Test: the suite limited to some top-level directories");
        List<String> all = new ArrayList<>(cases("sql/_01_object", 3));
        all.addAll(cases("sql/_01_objects", 2)); // a prefix of another name is not that directory
        all.addAll(cases("sql/_13_issues", 4));
        assert SqlFullSuite.limitTo(all, new HashSet<>(Arrays.asList("sql/_01_object"))).size() == 3;
        assert SqlFullSuite.limitTo(all, Collections.emptySet()).size() == 9;
        assert SqlFullSuite.isTopLevelDir("sql/_01_object");
        assert !SqlFullSuite.isTopLevelDir("sql/_01_object/sub") && !SqlFullSuite.isTopLevelDir("sql/config")
            && !SqlFullSuite.isTopLevelDir("sql/_..") && !SqlFullSuite.isTopLevelDir("shell/_01");
        assert "sql/_13_issues".equals(SqlFullSuite.topLevelDir("sql/_13_issues/_a/cases/x.sql"));
        System.out.println("  PASS");
    }

    private static void testSummary() throws Exception {
        System.out.println("Test: summary_info read back as verdicts, and the verdicts file");
        String summary = "total:3\nsuccess:2\nfail:1\ntotalTime:900ms\nSiteRunTimes:0times\n"
            + "/home/cubrid-testcases/sql/_01_object/a/cases/x.sql:ok    674ms\n"
            + "/home/cubrid-testcases/sql/_01_object/a/cases/y.sql:nok    12ms\n"
            + "/home/cubrid-testcases/sql/_01_object/a/cases/with space.sql:ok    3ms\n"
            + "/home/cubrid-testcases/sql/_01_object/a/cases/z.sql:    5ms\n"; // neither ok nor nok: skipped
        Method parse = SqlBatch.class.getDeclaredMethod("parse", String.class, String.class, Map.class);
        parse.setAccessible(true);
        Map<String, SqlBatch.Verdict> v = new java.util.LinkedHashMap<>();
        parse.invoke(null, summary, "/home/cubrid-testcases", v);
        assert v.size() == 3 : v.keySet();
        assert v.get("sql/_01_object/a/cases/x.sql").ok && v.get("sql/_01_object/a/cases/x.sql").ms == 674;
        assert !v.get("sql/_01_object/a/cases/y.sql").ok;
        assert v.containsKey("sql/_01_object/a/cases/with space.sql");

        // A VM's tree: another root, found by the sql/ component
        Map<String, SqlBatch.Verdict> vm = new java.util.LinkedHashMap<>();
        parse.invoke(null, "/home/shell/x/batch_1of2/cubrid-testcases/sql/_13_issues/b/cases/q.sql:nok    9ms\n",
            "/elsewhere", vm);
        assert vm.containsKey("sql/_13_issues/b/cases/q.sql") : vm.keySet();

        Map<String, SqlBatch.Verdict> back = SqlBatch.fromTsv(SqlBatch.toTsv(v) + "garbage line\nsql/x\tmaybe\t1\n");
        assert back.size() == 3 && !back.get("sql/_01_object/a/cases/y.sql").ok && back.get("sql/_01_object/a/cases/x.sql").ms == 674;
        System.out.println("  PASS");
    }

    private static void testRequestFields() {
        System.out.println("Test: a shard request on the tester");
        JSONObject json = new JSONObject().put("testPath", "sqlbatch:1of2").put("buildPackage", "http://x/p.tar.gz")
            .put("testType", "sql").put("sqlBatch", new JSONObject().put("shard", "1of2")
                .put("dirs", new JSONArray().put("sql/_01_object").put("sql/../etc").put("sql/_13_issues/sub").put("sql/_13_issues"))
                .put("timeoutMinutes", 90));
        TestRequest r = new TestRequest(json);
        assert r.isSqlBatch();
        // a directory one level below a top-level one is a shard part (sql_batch_plan=time); ".." never
        assert r.getSqlBatchDirs().equals(Arrays.asList("sql/_01_object", "sql/_13_issues/sub", "sql/_13_issues")) : r.getSqlBatchDirs();
        JSONObject deep = new JSONObject().put("testPath", "sqlbatch:1of1").put("buildPackage", "p").put("testType", "sql")
            .put("sqlBatch", new JSONObject().put("shard", "1of1").put("dirs", new JSONArray()
                .put("sql/_13_issues/a/b").put("sql/_13_issues/..").put("sql/_13_issues/.git").put("sql/x")));
        assert new TestRequest(deep).getSqlBatchDirs().isEmpty() : new TestRequest(deep).getSqlBatchDirs();
        assert "1of2".equals(r.getSqlBatchShard()) && r.getSqlBatchTimeoutMinutes() == 90;
        assert r.getSqlBatchMemoryLimitMb() == 4096 : "a shard is always memory-capped, 4 GB by default";
        json.getJSONObject("sqlBatch").put("memoryLimitMb", 6144);
        assert new TestRequest(json).getSqlBatchMemoryLimitMb() == 6144;
        json.getJSONObject("sqlBatch").put("memoryLimitMb", 10);
        assert new TestRequest(json).getSqlBatchMemoryLimitMb() == 1024 : "never below 1 GB";
        assert !new TestRequest(new JSONObject().put("testPath", "sql/_01/cases/a.sql").put("buildPackage", "p")
            .put("testType", "sql")).isSqlBatch();
        // A shell request never is a shard
        assert !new TestRequest(json.put("testType", "shell")).isSqlBatch();
        System.out.println("  PASS");
    }

    private static void testWithScenario() throws Exception {
        System.out.println("Test: a VM's SQL conf pointed at the shard's tree");
        Class<?> vm = Class.forName("com.navercorp.cubridqa.builder.exec.VmSqlExecutor");
        Method m = vm.getDeclaredMethod("withScenario", String.class, String.class);
        m.setAccessible(true);
        String conf = "[sql]\n# The location of your testing scenario\nscenario=${HOME}/cubrid-testcases/sql\ndata_file=x\n";
        String out = (String) m.invoke(null, conf, "/w/batch_1of2/cubrid-testcases/sql");
        assert out.contains("\nscenario=/w/batch_1of2/cubrid-testcases/sql\n") && !out.contains("${HOME}/cubrid-testcases") : out;
        assert out.endsWith("data_file=x\n") : out;
        String none = (String) m.invoke(null, "[sql]\ndata_file=x", "/t/sql");
        assert none.endsWith("data_file=x\nscenario=/t/sql\n") : none;
        System.out.println("  PASS");
    }

    private static void testStageTree(Path tmp) throws Exception {
        System.out.println("Test: a shard's tree is sql/ without the other shards' directories");
        Path repo = tmp.resolve("repo");
        for (String f : new String[] {"sql/_01_object/a/cases/x.sql", "sql/_01_object/a/answers/x.answer",
                "sql/_13_issues/b/cases/y.sql", "sql/config/daily_regression_test_exclude_list_ha_repl.conf",
                "sql/README.md", "shell/_01/cases/s.sh"}) {
            Path p = repo.resolve(f);
            Files.createDirectories(p.getParent());
            Files.write(p, "x".getBytes(StandardCharsets.UTF_8));
        }
        Path target = tmp.resolve("tree");
        int n = SqlBatch.stageShardTree(repo, Arrays.asList("sql/_01_object"), target);
        assert n == 1 : n;
        assert Files.isRegularFile(target.resolve("sql/_01_object/a/answers/x.answer"));
        assert !Files.exists(target.resolve("sql/_13_issues")) : "another shard's directory";
        assert Files.isRegularFile(target.resolve("sql/config/daily_regression_test_exclude_list_ha_repl.conf"))
            && Files.isRegularFile(target.resolve("sql/README.md")) : "non-shard entries stay, as keep dir leaves them";
        assert !Files.exists(target.resolve("shell"));
        // Staging again starts from scratch
        assert SqlBatch.stageShardTree(repo, Arrays.asList("sql/_13_issues"), target) == 1;
        assert !Files.exists(target.resolve("sql/_01_object"));
        for (String bad : new String[] {"sql/_99_missing", "sql/_01_object/missing", "sql/_01_object/a/cases",
                "sql/.hidden", "sql/_01_object/..", "sql/_01_object/.x"}) {
            try {
                SqlBatch.stageShardTree(repo, Arrays.asList(bad), target);
                throw new AssertionError("staged " + bad);
            } catch (java.io.IOException expected) {
                // refused
            }
        }
        System.out.println("  PASS");
    }

    /** The longest a list of shards takes on k slots, each slot taking the next shard in order. */
    private static long makespan(List<SqlFullSuite.Shard> order, Map<String, Long> ms, int k) {
        long[] free = new long[k];
        long end = 0;
        for (SqlFullSuite.Shard s : order) {
            int i = 0;
            for (int j = 1; j < k; j++) if (free[j] < free[i]) i = j;
            long t = SqlFullSuite.SHARD_FIXED_MS;
            for (String c : s.cases) t += ms.getOrDefault(c, SqlFullSuite.DEFAULT_CASE_MS);
            free[i] += t;
            end = Math.max(end, free[i]);
        }
        return end;
    }

    private static void testPlanByTime() {
        System.out.println("Test: shards planned by measured time (sql_batch_plan=time)");
        assert "sql/_36_guava/cbrd_27299".equals(SqlFullSuite.unitOf("sql/_36_guava/cbrd_27299/cases/x.sql"));
        assert "sql/_01_x/cases".equals(SqlFullSuite.unitOf("sql/_01_x/cases/a.sql"));
        assert "sql/_13_issues/_26_2h".equals(SqlFullSuite.unitOf("sql/_13_issues/_26_2h/bug1/cases/a.sql"));

        // func45's shape: a big top-level directory by count whose cases are fast, and a small one by
        // count (sql/_36_guava) holding the slowest units
        List<String> all = new ArrayList<>();
        Map<String, Long> ms = new java.util.HashMap<>();
        for (int u = 0; u < 20; u++) {
            for (int i = 0; i < 150; i++) {
                String c = String.format("sql/_01_object/u%02d/cases/c%03d.sql", u, i);
                all.add(c);
                ms.put(c, 50L);
            }
        }
        for (int u = 0; u < 8; u++) {
            for (int i = 0; i < 10; i++) {
                String c = String.format("sql/_36_guava/g%02d/cases/c%03d.sql", u, i);
                all.add(c);
                ms.put(c, 12_000L);
            }
        }
        for (int i = 0; i < 40; i++) {
            String c = String.format("sql/_02_small/cases/c%03d.sql", i);
            all.add(c);
            ms.put(c, 100L);
        }
        List<SqlFullSuite.Shard> plan = SqlFullSuite.planShardsByTime(all, 6, ms);
        assert plan.size() == 6 : plan.size();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < plan.size(); i++) {
            SqlFullSuite.Shard s = plan.get(i);
            assert s.index == i + 1 && s.of == 6 && s.label().equals((i + 1) + "of6") : s.label();
            if (i > 0) assert plan.get(i - 1).predictedMs >= s.predictedMs : "longest first";
            long t = SqlFullSuite.SHARD_FIXED_MS;
            for (String c : s.cases) {
                assert seen.add(c) : "a case in two shards: " + c;
                t += ms.get(c);
            }
            assert t == s.predictedMs : t + " vs " + s.predictedMs;
            for (String c : s.cases) {
                boolean named = false;
                for (String d : s.dirs) named |= c.startsWith(d + "/");
                assert named : c + " is not under " + s.dirs;
            }
        }
        assert seen.size() == all.size() : "every case in one shard";
        boolean wholeSmall = false;
        for (SqlFullSuite.Shard s : plan) wholeSmall |= s.dirs.contains("sql/_02_small");
        assert wholeSmall : "a top-level directory whose units are all in one shard is named whole";
        boolean splitGuava = false;
        for (SqlFullSuite.Shard s : plan) for (String d : s.dirs) splitGuava |= d.startsWith("sql/_36_guava/");
        assert splitGuava : "the slow top-level directory is split";
        long byTime = makespan(plan, ms, 6);
        List<SqlFullSuite.Shard> dirs = SqlFullSuite.planShards(all, 10);
        long byDirs = makespan(dirs, ms, 6);
        assert byTime * 2 < byDirs : "time-balanced " + byTime + " ms vs dirs " + byDirs + " ms on 6 slots";
        long ideal = SqlFullSuite.SHARD_FIXED_MS;
        for (long v : ms.values()) ideal += v / 6;
        assert byTime < ideal * 1.25 : byTime + " vs " + ideal;

        // Unknown cases weigh the known mean; no history at all weighs every case the same
        Map<String, Long> partial = new java.util.HashMap<>();
        partial.put(all.get(0), 1_000L);
        partial.put(all.get(1), 3_000L);
        List<SqlFullSuite.Shard> one = SqlFullSuite.planShardsByTime(all.subList(0, 4), 1, partial);
        assert one.get(0).predictedMs == SqlFullSuite.SHARD_FIXED_MS + 1_000 + 3_000 + 2 * 2_000 : one.get(0).predictedMs;
        List<SqlFullSuite.Shard> blind = SqlFullSuite.planShardsByTime(all, 4, null);
        int min = Integer.MAX_VALUE, max = 0;
        for (SqlFullSuite.Shard s : blind) {
            min = Math.min(min, s.cases.size());
            max = Math.max(max, s.cases.size());
        }
        assert max - min <= 150 : "without history the shards hold about as many cases: " + min + ".." + max;
        assert SqlFullSuite.planShardsByTime(all.subList(0, 3), 8, ms).size() == 1 : "never more shards than units";
        System.out.println("  PASS");
    }

    private static void testShardCount() {
        System.out.println("Test: how many shards, from free slots, free memory and the work (SqlShardCount)");
        long suite = 38L * 60_000;   // func45's suite: about 38 min of case time
        java.util.function.Function<SqlShardCount.Tester[], List<SqlShardCount.Tester>> list = Arrays::asList;
        // func45 idle: 28 slots, 27 GiB free; measured shard peak 1,500 MiB -> 1,875 counted
        long mem = SqlShardCount.shardMemMb(1500, 4096);
        assert mem == 1875 && SqlShardCount.shardMemMb(-1, 4096) == 4096;
        SqlShardCount.Decision d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {
            new SqlShardCount.Tester("f45", 28, 0, 27_000)}), mem, suite, 475, 16, 0, 0);
        assert d.shards == 11 : "the work sets it: one shard per 3.5 min of cases -> " + d.why;
        assert d.perTester.get(0) == 13 : "memory: (27,000 - 2,048) / 1,875 = 13 at once -> " + d.why;
        // Before any shard was measured: 4 GiB a shard
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("f45", 28, 0, 27_000)}),
            4096, suite, 475, 16, 0, 0);
        assert d.shards == 6 && d.perTester.get(0) == 6 : d.why;
        // A busy tester: 24 of 28 slots running a shell suite
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("f45", 28, 24, 27_000)}),
            mem, suite, 475, 16, 0, 0);
        assert d.shards == 4 && d.perTester.get(0) == 4 : d.why;
        // The cap of the configuration, a small suite, and a fixed count
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 64, 0, 200_000)}),
            mem, 300L * 60_000, 475, 16, 0, 0);
        assert d.shards == 16 : d.why;
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 28, 0, 27_000)}),
            mem, 5L * 60_000, 475, 16, 0, 0);
        assert d.shards == 2 : "5 min of cases are worth 2 shards: " + d.why;
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 28, 0, 27_000)}),
            mem, suite, 3, 16, 0, 0);
        assert d.shards == 3 : "never more shards than units";
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 28, 0, 27_000)}),
            mem, suite, 475, 16, 9, 2);
        assert d.shards == 9 && d.perTester.get(0) == 2 : "sql_batch_shards and sql_batch_per_tester when set: " + d.why;
        // Two testers, one without memory to spare; a tester that reports no memory counts by slots
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 8, 0, 9_000),
            new SqlShardCount.Tester("b", 8, 0, 2_500), new SqlShardCount.Tester("c", 2, 0, -1)}), mem, suite, 475, 16, 0, 0);
        assert d.perTester.equals(Arrays.asList(3, 0, 2)) && d.shards == 5 : d.why;
        // Nothing free anywhere: one shard, queued on the first tester
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 8, 8, 1_000)}),
            mem, suite, 475, 16, 0, 0);
        assert d.shards == 1 && d.perTester.get(0) == 1 : d.why;
        // sql_batch_count_typical_peak (func45 17 December, M2): 23,202 MiB free, largest peak 3,672
        // (x 1.25 over the 4,096 limit), shard peaks 2,459-3,665 (mean about 2,935)
        long first = SqlShardCount.shardMemMb(3672, 4096);
        assert first == 4096 : first;
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("f45", 28, 0, 23_202)}),
            first, suite * 2, 475, 16, 0, 0);
        assert d.shards == 5 : "switch off: (23,202 - 2,048) / 4,096 = 5 -> " + d.why;
        long rest = SqlShardCount.typicalMemMb(2935, first);
        assert rest == 3229 : rest;
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("f45", 28, 0, 23_202)}),
            first, rest, suite * 2, 475, 16, 0, 0);
        assert d.shards == 6 && d.why.contains("3229 MiB each after the first")
            : "one at 4,096 and the rest at 3,229: 1 + (21,154 - 4,096) / 3,229 = 6 -> " + d.why;
        assert SqlShardCount.typicalMemMb(-1, first) == first : "no typical peak yet: every shard alike";
        assert SqlShardCount.typicalMemMb(4000, first) == first : "never more than the first shard's count";
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("f45", 28, 0, 5_000)}),
            first, rest, suite * 2, 475, 16, 0, 0);
        assert d.shards == 1 && d.perTester.get(0) == 1 && d.why.contains(" 0 at once") : "the first shard does not fit (2,952 MiB budget): one, queued -> " + d.why;
        System.out.println("  PASS");
    }

    /**
     * Work list 3a (16 December): the shard count must not plan more shards than the testers'
     * admission bookkeeping takes. func45 on 16 December: 16 cores, 31,884 MiB (x 0.80 = 25,507 MiB
     * effective), MemAvailable about 27 GiB idle; the builder planned 6 by MemAvailable, the tester
     * admitted 5 (4,096 MiB at confidence 0 needs 6,963 MiB free), the 6th waited 7.5 min.
     */
    private static void testShardAdmission() {
        System.out.println("Test: the shard count takes the testers' admission (SqlShardCount + AdmissionFit)");
        long suite = 38L * 60_000;
        // The measured peak is capped at the container limit: 3,693 x 1.25 = 4,617 > 4,096
        assert SqlShardCount.shardMemMb(3693, 4096) == 4096 : SqlShardCount.shardMemMb(3693, 4096);
        assert SqlShardCount.shardMemMb(1500, 4096) == 1875;
        // What a shard declares: by default as before; with the switch and a peak: peak x 1.25 (capped) at confidence 1
        SqlShardCount.ShardDemand def = SqlShardCount.shardDemand(3693, 4096, false);
        assert def.memMb == 4096 && def.confidence == 0.0 && def.cpuPct == 200.0 : def;
        SqlShardCount.ShardDemand none = SqlShardCount.shardDemand(-1, 4096, true);
        assert none.memMb == 4096 && none.confidence == 0.0 : "no peak yet: as the default " + none;
        SqlShardCount.ShardDemand peak = SqlShardCount.shardDemand(3693, 4096, true);
        assert peak.memMb == 4096 && peak.confidence == 1.0 : peak;
        SqlShardCount.ShardDemand small = SqlShardCount.shardDemand(2000, 4096, true);
        assert small.memMb == 2500 && small.confidence == 1.0 : small;
        assert def.fitQuery(28).equals("fitMemMb=4096&fitCpuPct=200.0&fitConfidence=0.00&fitMax=28") : def.fitQuery(28);

        // The tester side, on func45's numbers: the demand as the tester reads the request's "predicted"
        AdmissionFit.Room f45 = new AdmissionFit.Room(16_000 * 1.5, 31_884 * 0.80, 5000, 5000, 50_000, 1000, 750, 750);
        assert AdmissionFit.count(f45, demandOf(def), 28) == 5 : "func45 16 Dec: five of 4,096 MiB at confidence 0";
        assert Math.round(AdmissionFit.requiredMemMb(demandOf(def))) == 6963;
        assert AdmissionFit.count(f45, demandOf(peak), 28) == 6 : "booked at the limit, confidence 1: six";
        assert AdmissionFit.count(f45, demandOf(small), 28) == 10 : "2,500 MiB at confidence 1 (3,000 needed; 25,507 - 9 x 2,500 = 3,007): "
            + AdmissionFit.count(f45, demandOf(small), 28);
        assert AdmissionFit.count(f45, demandOf(small), 4) == 4 : "never more than asked";

        // The builder: MemAvailable says 6, the admission says 5 -> 5 shards, all at once
        java.util.function.Function<SqlShardCount.Tester[], List<SqlShardCount.Tester>> list = Arrays::asList;
        SqlShardCount.Decision d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {
            new SqlShardCount.Tester("f45", 28, 0, 27_000, 5)}), 4096, suite, 475, 16, 0, 0);
        assert d.shards == 5 && d.perTester.get(0) == 5 : d.why;
        assert d.why.contains("admission takes [5]") : d.why;
        // An older tester (no admission answer) keeps the old count
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {
            new SqlShardCount.Tester("f45", 28, 0, 27_000)}), 4096, suite, 475, 16, 0, 0);
        assert d.shards == 6 && d.why.contains("admission takes [?]") : d.why;
        // The admission answer never raises the count above slots or memory
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {
            new SqlShardCount.Tester("f45", 28, 24, 27_000, 9)}), 4096, suite, 475, 16, 0, 0);
        assert d.shards == 4 : "4 free slots: " + d.why;
        // Two testers: one whose bookkeeping is full (a shell suite reserved it) gets none
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 28, 3, 27_000, 0),
            new SqlShardCount.Tester("b", 28, 0, 27_000, 5)}), 4096, suite, 475, 16, 0, 0);
        assert d.perTester.equals(Arrays.asList(0, 5)) && d.shards == 5 : d.why;
        // Nothing admitted anywhere: still one shard, queued on the first tester
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("a", 28, 3, 27_000, 0)}),
            4096, suite, 475, 16, 0, 0);
        assert d.shards == 1 && d.perTester.get(0) == 1 : d.why;
        // With the switch on and a measured peak, func45 idle plans 6 and admits 6
        d = SqlShardCount.decide(list.apply(new SqlShardCount.Tester[] {new SqlShardCount.Tester("f45", 28, 0, 27_000,
            AdmissionFit.count(f45, demandOf(peak), 28))}), SqlShardCount.shardMemMb(3693, 4096), suite, 475, 16, 0, 0);
        assert d.shards == 6 && d.perTester.get(0) == 6 : d.why;
        System.out.println("  PASS");
    }

    /** The demand exactly as the tester reads it from a shard request's (and /health's) "predicted". */
    private static PredictedDemand demandOf(SqlShardCount.ShardDemand sd) {
        return PredictedDemand.fromRequest(new org.json.JSONObject().put("predicted", new org.json.JSONObject()
            .put("memMb", sd.memMb).put("cpuPct", sd.cpuPct).put("confidence", sd.confidence)), null);
    }

    private static void testStageParts(Path tmp) throws Exception {
        System.out.println("Test: a shard owning part of a top-level directory");
        Path repo = tmp.resolve("repo_parts");
        for (String f : new String[] {"sql/_36_guava/u1/cases/a.sql", "sql/_36_guava/u1/cases/b.sql",
                "sql/_36_guava/u1/answers/a.answer", "sql/_36_guava/u2/cases/c.sql", "sql/_36_guava/u2/answers/c.answer",
                "sql/_36_guava/common/data.txt", "sql/_36_guava/cases/top.sql", "sql/_01_object/x/cases/d.sql",
                "sql/config/exclude.conf"}) {
            Path p = repo.resolve(f);
            Files.createDirectories(p.getParent());
            Files.write(p, "x".getBytes(StandardCharsets.UTF_8));
        }
        Path target = tmp.resolve("tree_parts");
        assert SqlBatch.stageShardTree(repo, Arrays.asList("sql/_36_guava/u1"), target) == 2;
        assert Files.isRegularFile(target.resolve("sql/_36_guava/u1/cases/b.sql"));
        assert !Files.exists(target.resolve("sql/_36_guava/u2/cases/c.sql")) : "another shard's case";
        assert !Files.exists(target.resolve("sql/_36_guava/cases/top.sql")) : "another part's case";
        assert Files.isRegularFile(target.resolve("sql/_36_guava/u2/answers/c.answer"))
            && Files.isRegularFile(target.resolve("sql/_36_guava/common/data.txt")) : "support files stay";
        assert !Files.exists(target.resolve("sql/_01_object")) && Files.isRegularFile(target.resolve("sql/config/exclude.conf"));
        assert SqlBatch.stageShardTree(repo, Arrays.asList("sql/_36_guava/u2", "sql/_36_guava/cases", "sql/_01_object"), target) == 3;
        assert !Files.exists(target.resolve("sql/_36_guava/u1/cases/a.sql"));
        assert SqlBatch.stageShardTree(repo, Arrays.asList("sql/_36_guava", "sql/_36_guava/u1"), target) == 4
            : "the whole directory wins over a part of it";
        System.out.println("  PASS");
    }

    private static void testCaseTimes(Path tmp) throws Exception {
        System.out.println("Test: the cases' measured times (SqlCaseTimes)");
        Path base = tmp.resolve("state/sql_case_times.tsv");
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.fileFor(base, "release").equals(base);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.fileFor(base, "debug").getFileName().toString()
            .equals("sql_case_times_debug.tsv");
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.load(base).isEmpty() : "no file: no history";
        Map<String, Long> run1 = new java.util.HashMap<>();
        run1.put("sql/_01_object/a/cases/x.sql", 100L);
        run1.put("sql/_01_object/a/cases/y.sql", 3_000L);
        run1.put("shell/_01/cases/s.sh", 5L);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, run1) == 2 : "only SQL case paths";
        Map<String, Long> run2 = new java.util.HashMap<>();
        run2.put("sql/_01_object/a/cases/x.sql", 300L);
        run2.put("sql/_01_object/a/cases/z.sql", 50L);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, run2) == 3;
        Files.write(base, "garbage\nsql/_01_object/a/cases/w.sql\tnot-a-number\n".getBytes(StandardCharsets.UTF_8),
            java.nio.file.StandardOpenOption.APPEND);
        Map<String, Long> t = com.navercorp.cubridqa.builder.SqlCaseTimes.load(base);
        assert t.size() == 3 && t.get("sql/_01_object/a/cases/x.sql") == 200L && t.get("sql/_01_object/a/cases/y.sql") == 3_000L
            && t.get("sql/_01_object/a/cases/z.sql") == 50L : t;
        assert !Files.exists(base.resolveSibling("sql_case_times.tsv.tmp")) : "written by a move";
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardPeakMb(base) == -1 : "no shard measured yet";
        com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, null, 1_400);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardPeakMb(base) == 1_400;
        com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, new java.util.HashMap<>(), 1_000);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardPeakMb(base) == 1_200 : "halfway down to a lower peak";
        com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, null, 2_000);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardPeakMb(base) == 2_000 : "never under the last measured";
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.load(base).size() == 3 : "the peak line is not a case";
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardTypicalMb(base) == -1 : "no typical peak yet";
        com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, null, 3_000, 2_400);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardTypicalMb(base) == 2_400;
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardPeakMb(base) == 3_000;
        com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, null, 2_000, 3_000);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardTypicalMb(base) == 2_700 : "typical folded halfway";
        com.navercorp.cubridqa.builder.SqlCaseTimes.update(base, null, 2_200);
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.loadShardTypicalMb(base) == 2_700 : "kept by an update without one";
        assert com.navercorp.cubridqa.builder.SqlCaseTimes.load(base).size() == 3 : "the typical line is not a case";
        System.out.println("  PASS");
    }

    private static void testCollect(Path tmp) throws Exception {
        System.out.println("Test: verdicts from this run's summary_info files only");
        Path result = tmp.resolve("result");
        Path old = result.resolve("y2026/m10/run_a/sql/_01_object/summary_info");
        Path now = result.resolve("y2026/m11/run_b/sql/_13_issues/summary_info");
        Files.createDirectories(old.getParent());
        Files.createDirectories(now.getParent());
        Files.write(old, "/t/sql/_01_object/a/cases/x.sql:nok    1ms\n".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3_600_000));
        long since = System.currentTimeMillis() - 60_000;
        Files.write(now, "/t/sql/_13_issues/b/cases/y.sql:ok    2ms\n".getBytes(StandardCharsets.UTF_8));
        Map<String, SqlBatch.Verdict> v = SqlBatch.collect(result, since, "/t");
        assert v.size() == 1 && v.containsKey("sql/_13_issues/b/cases/y.sql") : v.keySet();
        assert SqlBatch.collect(tmp.resolve("missing"), since, "/t").isEmpty();
        System.out.println("  PASS");
    }
}
