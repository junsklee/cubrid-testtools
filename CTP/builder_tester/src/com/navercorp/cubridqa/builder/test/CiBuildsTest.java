package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.Builder;
import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.BuilderTask;
import com.navercorp.cubridqa.builder.CiBuilds;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * CI packages (ciBuilds): the GHA CI build store looked up, downloaded and checked in place of a
 * build, and how requests, the Builder's caches and the per-commit record treat them.
 */
public class CiBuildsTest {

    private static final String A = "89c0e7a6e231a33a5b7469ef7a01f58ef52d5ead";
    private static final String B = "54889835409b74be896a763a3ea26e73f2cc210c";
    private static final String C = "26bcd520212aa9a1d8a1f25757256a1ee93926d9";
    private static final String D = "3e155bab9e51b3ce88270ba8afe6d6a86641021a";

    public static void main(String[] args) throws Exception {
        System.out.println("=== CiBuildsTest Suite ===\n");
        testModesAndMeta();
        Path tmp = Files.createTempDirectory("ci_builds_test");
        try {
            testArchiveChecks(tmp);
            testConfig(tmp);
            testValidation(tmp);
            Store store = new Store(tmp);
            try {
                testLookup(store);
                testDownload(store, tmp);
                testBuilderTask(store, tmp);
            } finally {
                store.server.stop(0);
            }
        } finally {
            try (Stream<Path> paths = Files.walk(tmp)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        System.out.println("\n=== All CiBuildsTest tests passed! ===");
    }

    private static void testModesAndMeta() {
        System.out.println("Test: request modes, build types and build.meta");
        assert CiBuilds.AUTO.equals(CiBuilds.parseMode(null, CiBuilds.AUTO));
        assert CiBuilds.OFF.equals(CiBuilds.parseMode(" ", CiBuilds.OFF)) : "blank is the default";
        assert CiBuilds.ONLY.equals(CiBuilds.parseMode(" Only ", CiBuilds.AUTO));
        assert CiBuilds.OFF.equals(CiBuilds.parseMode("off", CiBuilds.AUTO));
        for (Object bad : new Object[] {"ci", "build", true, 1}) {
            try {
                CiBuilds.parseMode(bad, CiBuilds.AUTO);
                throw new AssertionError("accepted " + bad);
            } catch (IllegalArgumentException expected) {
                assert expected.getMessage().contains("auto, only or off");
            }
        }
        assert "release".equals(CiBuilds.modeOf(null)) && "release".equals(CiBuilds.modeOf("Release"));
        assert "debug".equals(CiBuilds.modeOf("debug")) : "debug requests take CI's optdebug package";
        assert CiBuilds.modeOf("coverage") == null && CiBuilds.modeOf("profile") == null;
        assert CiBuilds.isFullSha(A) && !CiBuilds.isFullSha("89c0e7a") && !CiBuilds.isFullSha(A.toUpperCase());
        assert CiBuilds.isValidNamespace("develop") && !CiBuilds.isValidNamespace("../pr") && !CiBuilds.isValidNamespace("");

        Map<String, String> meta = CiBuilds.parseMeta("sha=" + A + "\nmode=debug\nns=develop\nrun_id=49468047917\n"
            + "built_at=1797311368\nrecipe=cubridci/cubridci:develop|-m optdebug\ngarbage\n");
        assert A.equals(meta.get("sha")) && "debug".equals(meta.get("mode"));
        assert "cubridci/cubridci:develop|-m optdebug".equals(meta.get("recipe")) : "values keep '|' and spaces";
        assert CiBuilds.packageUrl("http://s/builds/", "pr", A, "release").equals("http://s/builds/pr/" + A + "/release/CUBRID.tar.gz");
        System.out.println("  PASS");
    }

    /** What verifyArchive accepts: the CI layout; what it refuses: anything that could land outside it. */
    private static void testArchiveChecks(Path tmp) throws Exception {
        System.out.println("Test: archive checks");
        String longDir = "CUBRID/share/" + String.join("/", Collections.nCopies(7, "deep_directory_name"));
        for (String format : new String[] {"gnu", "pax", "ustar"}) {
            Path ok = archive(tmp, "ok_" + format, A, "release", format, root -> {
                Files.createDirectories(root.resolve("CUBRID/lib"));
                Files.write(root.resolve("CUBRID/lib/libx.so.1"), new byte[1000]);
                Files.createSymbolicLink(root.resolve("CUBRID/lib/libx.so"), Paths.get("libx.so.1"));
                Files.createDirectories(root.resolve("CUBRID/cci/include"));
                Files.write(root.resolve("CUBRID/cci/include/h.h"), "h".getBytes(StandardCharsets.UTF_8));
                Files.createDirectories(root.resolve("CUBRID/include"));
                Files.createSymbolicLink(root.resolve("CUBRID/include/h.h"), Paths.get("../cci/include/h.h"));
                Files.createDirectories(root.resolve(longDir));
                Files.write(root.resolve(longDir + "/file.txt"), "x".getBytes(StandardCharsets.UTF_8));
            });
            String problem = CiBuilds.verifyArchive(ok.toFile(), A, "release");
            assert problem == null : format + " archive refused: " + problem;
        }

        expectRefused(archive(tmp, "wrong_sha", B, "release", "gnu", root -> { }), A, "release", "sha=" + B);
        expectRefused(archive(tmp, "wrong_mode", A, "release", "gnu", root -> { }), A, "debug", "mode=release");
        expectRefused(archive(tmp, "no_meta", null, null, "gnu", root -> { }), A, "release", "no CUBRID/.gha-ci-build.meta");
        expectRefused(archive(tmp, "no_rel", A, "release", "gnu",
            root -> Files.delete(root.resolve("CUBRID/bin/cubrid_rel"))), A, "release", "no CUBRID/bin/cubrid_rel");
        expectRefused(archive(tmp, "link_out", A, "release", "gnu",
            root -> Files.createSymbolicLink(root.resolve("CUBRID/bin/evil"), Paths.get("../../etc/passwd"))), A, "release", "link leaving");
        expectRefused(archive(tmp, "link_abs", A, "release", "gnu",
            root -> Files.createSymbolicLink(root.resolve("CUBRID/bin/evil"), Paths.get("/etc/passwd"))), A, "release", "link leaving");
        expectRefused(archive(tmp, "other_top", A, "release", "gnu", root -> {
            Files.createDirectories(root.resolve("other"));
            Files.write(root.resolve("other/x"), "x".getBytes(StandardCharsets.UTF_8));
        }), A, "release", "entry outside CUBRID/: other");

        // A Builder package (_install/CUBRID) is not a CI package
        Path builderRoot = Files.createDirectories(tmp.resolve("builder_layout/_install/CUBRID/bin"));
        Files.write(builderRoot.resolve("cubrid_rel"), "x".getBytes(StandardCharsets.UTF_8));
        Path builderPkg = tmp.resolve("builder_layout.tar.gz");
        run(tmp.resolve("builder_layout"), "tar", "-czf", builderPkg.toString(), "_install");
        expectRefused(builderPkg, A, "release", "entry outside CUBRID/: _install");

        // A member named CUBRID/../x
        Path dots = Files.createDirectories(tmp.resolve("dots"));
        Files.write(dots.resolve("x"), "x".getBytes(StandardCharsets.UTF_8));
        Path dotsPkg = tmp.resolve("dots.tar.gz");
        run(dots, "tar", "-czf", dotsPkg.toString(), "-P", "--transform", "s,^x$,CUBRID/../x,", "x");
        expectRefused(dotsPkg, A, "release", "entry outside CUBRID/: CUBRID/../x");

        Path garbage = tmp.resolve("garbage.tar.gz");
        Files.write(garbage, "not gzip".getBytes(StandardCharsets.UTF_8));
        expectRefused(garbage, A, "release", "unreadable archive");

        // Cut short: the gzip stream ends early
        byte[] whole = Files.readAllBytes(tmp.resolve("ok_gnu.tar.gz"));
        Path cut = tmp.resolve("cut.tar.gz");
        Files.write(cut, Arrays.copyOf(whole, whole.length / 2));
        assert CiBuilds.verifyArchive(cut.toFile(), A, "release") != null : "truncated archive accepted";
        System.out.println("  PASS");
    }

    private static void testConfig(Path tmp) throws Exception {
        System.out.println("Test: configuration");
        BuilderConfig dflt = config(tmp, "dflt", "");
        assert CiBuilds.AUTO.equals(dflt.getCiBuildsDefault());
        assert CiBuilds.DEFAULT_STORE_URL.equals(dflt.getCiBuildStoreUrl());
        assert Arrays.asList("develop", "pr").equals(dflt.getCiBuildNamespaces());
        assert dflt.getCiBuildMaxBytes() == CiBuilds.DEFAULT_MAX_BYTES;

        BuilderConfig set = config(tmp, "set", "ci_builds=OFF\nci_build_store_url=http://store:1/b\n"
            + "ci_build_namespaces=pr, develop ,../x,pr\nci_build_max_mb=512\n");
        assert CiBuilds.OFF.equals(set.getCiBuildsDefault());
        assert "http://store:1/b/".equals(set.getCiBuildStoreUrl()) : "store URL ends with /";
        assert Arrays.asList("pr", "develop").equals(set.getCiBuildNamespaces()) : set.getCiBuildNamespaces();
        assert set.getCiBuildMaxBytes() == 512L << 20;
        assert CiBuilds.AUTO.equals(config(tmp, "bad", "ci_builds=sometimes\n").getCiBuildsDefault()) : "invalid is auto";
        System.out.println("  PASS");
    }

    private static void testValidation(Path tmp) throws Exception {
        System.out.println("Test: Builder validation of ciBuilds");
        Builder builder = bareBuilder(tmp);
        JSONObject only = commits().put("ciBuilds", "ONLY");
        validate(builder, only);
        assert "only".equals(only.getString("ciBuilds")) : "normalized: " + only;
        validate(builder, commits().put("ciBuilds", "off"));
        validate(builder, commits().put("ciBuilds", "auto").put("commitBuildMode", "baseline_cherrypick"));
        validate(builder, commits()); // absent: the Builder's default
        expectInvalid(builder, commits().put("ciBuilds", "ci"), "auto, only or off");
        expectInvalid(builder, commits().put("ciBuilds", "only").put("commitBuildMode", "baseline_cherrypick"),
            "needs commitBuildMode checkout");
        expectInvalid(builder, commits().put("ciBuilds", "only").put("use_baseline_cherrypick", true),
            "needs commitBuildMode checkout");
        expectInvalid(builder, base().put("ciBuilds", "only").put("officialBuilds", new JSONArray().put("11.5.0.2856-1b26459")),
            "official builds");
        expectInvalid(builder, base().put("ciBuilds", "only").put("buildOnly", true).put("commits", new JSONArray().put("abc1234")),
            "build-only");
        // A PR head is built as it is, whatever commitBuildMode says
        validate(builder, base().put("ciBuilds", "only").put("prNumber", 9101).put("commitBuildMode", "baseline_cherrypick")
            .put("tests", new JSONArray().put("shell/_01/x/cases/x.sh")));
        System.out.println("  PASS");
    }

    private static void testLookup(Store store) {
        System.out.println("Test: store lookup");
        List<String> ns = Arrays.asList("develop", "pr");
        CiBuilds.Lookup a = CiBuilds.find(store.url, ns, A, "release", 2000);
        assert a.pkg != null && "develop".equals(a.pkg.namespace) : a.reason();
        assert "49468047917".equals(a.pkg.runId()) && a.pkg.builtAt().startsWith("2026-12-15T") : a.pkg.describe();
        assert a.pkg.url.equals(store.url + "develop/" + A + "/release/CUBRID.tar.gz");
        JSONObject described = a.pkg.describe();
        assert "ci".equals(described.getString("source")) && "release".equals(described.getString("binary"));

        CiBuilds.Lookup c = CiBuilds.find(store.url, ns, C, "debug", 2000);
        assert c.pkg != null && "pr".equals(c.pkg.namespace) : "fork PR head from pr/: " + c.reason();
        assert "optdebug".equals(c.pkg.describe().getString("binary"));
        assert c.reasons.size() == 1 && c.reasons.get(0).startsWith("develop: no package") : c.reasons;

        CiBuilds.Lookup b = CiBuilds.find(store.url, ns, B, "release", 2000);
        assert b.pkg == null : "develop's build.meta names another commit, pr has none";
        assert b.reason().contains("develop: build.meta has sha=" + A) && b.reason().contains("pr: HTTP 500") : b.reason();

        CiBuilds.Lookup none = CiBuilds.find(store.url, ns, D, "release", 2000);
        assert none.pkg == null && "develop: no package; pr: no package".equals(none.reason()) : none.reason();
        assert CiBuilds.find(store.url, ns, "89c0e7a", "release", 2000).reason().contains("not a full 40-character");
        assert CiBuilds.find(store.url, ns, A, null, 2000).reason().contains("release and debug packages only");
        assert CiBuilds.find("http://127.0.0.1:1/builds/", ns, A, "release", 2000).reason().contains("develop: ")
            : "refused connection";
        assert store.requests.stream().noneMatch(r -> r.endsWith("CUBRID.tar.gz")) : "lookups download nothing";
        System.out.println("  PASS");
    }

    private static void testDownload(Store store, Path tmp) throws Exception {
        System.out.println("Test: bounded download");
        CiBuilds.Package pkg = CiBuilds.find(store.url, Arrays.asList("develop"), A, "release", 2000).pkg;
        Path dir = Files.createDirectories(tmp.resolve("dl"));
        File dest = dir.resolve("cubrid_89c0e7a.tar.gz").toFile();
        long bytes = CiBuilds.download(pkg, dest, 1L << 30, 0, 2000, () -> false);
        assert bytes == Files.size(store.packageOf(A, "release")) && dest.length() == bytes;
        assert CiBuilds.verifyArchive(dest, A, "release") == null;
        assert !new File(dest.getPath() + ".part").exists();

        File small = dir.resolve("small.tar.gz").toFile();
        expectDownloadFailure(pkg, small, 100, 0, () -> false, "over the 100-byte limit");
        expectDownloadFailure(pkg, small, 1L << 30, Long.MAX_VALUE / 2, () -> false, "not enough disk space");
        expectDownloadFailure(pkg, small, 1L << 30, 0, () -> true, "cancelled");
        CiBuilds.Package missing = CiBuilds.find(store.url, Arrays.asList("develop"), A, "release", 2000).pkg;
        Field url = CiBuilds.Package.class.getDeclaredField("url");
        url.setAccessible(true);
        url.set(missing, store.url + "develop/" + D + "/release/CUBRID.tar.gz");
        expectDownloadFailure(missing, small, 1L << 30, 0, () -> false, "HTTP 404");
        System.out.println("  PASS");
    }

    /** BuilderTask: a package is fetched once, reused from work_dir, recorded, and kept apart from Builder builds. */
    private static void testBuilderTask(Store store, Path tmp) throws Exception {
        System.out.println("Test: BuilderTask fetch, reuse and per-commit record");
        Path work = Files.createDirectories(tmp.resolve("task_work"));
        BuilderConfig cfg = config(tmp, "task", "work_dir=" + work + "\nci_build_store_url=" + store.url + "\n");
        clearStaticBuildCache();

        long downloadsBefore = store.downloads();
        BuilderTask task = task(cfg, CiBuilds.AUTO);
        Object outcome = useCiPackage(task, "89c0e7a", A, "release");
        String pkg = (String) field(outcome, "pkg");
        assert pkg != null : "no package: " + field(outcome, "reason");
        File pkgFile = new File(pkg);
        assert pkgFile.getParentFile().getName().startsWith("build_89c0e7a_ci_") && pkgFile.getName().equals("cubrid_89c0e7a.tar.gz");
        JSONObject meta = new JSONObject(new String(Files.readAllBytes(Paths.get(pkg + ".meta.json")), StandardCharsets.UTF_8));
        assert "ci".equals(meta.getString("source")) && A.equals(meta.getString("commit")) && meta.getLong("bytes") == pkgFile.length();
        JSONObject record = sources(task).getJSONObject("89c0e7a");
        assert "ci".equals(record.getString("source")) && "develop".equals(record.getString("namespace"))
            && "49468047917".equals(record.getString("runId")) && !record.getBoolean("cached") : record;
        long downloads = store.downloads();
        assert downloads == downloadsBefore + 1;

        // Another request: reused from work_dir (the in-memory cache cleared, as after a restart)
        clearStaticBuildCache();
        BuilderTask again = task(cfg, CiBuilds.AUTO);
        assert pkg.equals(field(useCiPackage(again, A, A, "release"), "pkg"));
        assert sources(again).getJSONObject(A).getBoolean("cached") : sources(again);
        assert store.downloads() == downloads : "downloaded again";

        // A package whose size no longer matches its record is not reused
        Files.write(pkgFile.toPath(), new byte[10], java.nio.file.StandardOpenOption.APPEND);
        clearStaticBuildCache();
        String refetched = (String) field(useCiPackage(task(cfg, CiBuilds.AUTO), A, A, "release"), "pkg");
        assert refetched != null && !refetched.equals(pkg) && store.downloads() == downloads + 1;

        // Builder-build cache lookups never return a CI package
        Method disk = BuilderTask.class.getDeclaredMethod("findExistingBuildPackageOnDisk", String.class, String.class, String.class, String.class);
        disk.setAccessible(true);
        assert disk.invoke(task, "89c0e7a", "release", "history", A) == null : "CI package served as a build";

        // Debug takes CI's optdebug package; a package that fails its check is deleted
        Object debug = useCiPackage(task, C, C, "debug");
        assert field(debug, "pkg") != null && "pr".equals(sources(task).getJSONObject(C).getString("namespace"));
        assert "optdebug".equals(sources(task).getJSONObject(C).getString("binary"));
        Object bad = useCiPackage(task, B, B, "debug");
        assert field(bad, "pkg") == null && ((String) field(bad, "reason")).contains("failed its check: CUBRID/.gha-ci-build.meta has sha=")
            : field(bad, "reason");
        File[] leftovers = work.toFile().listFiles(f -> f.getName().startsWith("build_" + B.substring(0, 7)));
        assert leftovers != null && leftovers.length == 0 : "rejected package left in work_dir";

        // auto: no package, so the commit is built (useCiPackage records nothing; the build path does)
        Object missing = useCiPackage(task, D, D, "release");
        assert field(missing, "pkg") == null && "develop: no package; pr: no package".equals(field(missing, "reason"));
        assert !sources(task).has(D);
        Object coverage = useCiPackage(task, A, A, "coverage");
        assert ((String) field(coverage, "reason")).contains("not coverage");
        Object shortSha = useCiPackage(task, "abc1234", "abc1234", "release");
        assert ((String) field(shortSha, "reason")).contains("not in the Builder's repository");

        // only: no package is a failure, recorded with its reason
        BuilderTask only = task(cfg, CiBuilds.ONLY);
        assert field(useCiPackage(only, D, D, "release"), "pkg") == null;
        JSONObject failed = sources(only).getJSONObject(D);
        assert "ci".equals(failed.getString("source")) && failed.getString("error").contains("no package") : failed;

        // off: nothing looked up
        int before = store.requests.size();
        Object off = useCiPackage(task(cfg, CiBuilds.OFF), A, A, "release");
        assert field(off, "pkg") == null && field(off, "reason") == null && store.requests.size() == before;
        System.out.println("  PASS");
    }

    // ---- fake store ----

    /** The GHA CI build store, as nginx serves it: build.meta and CUBRID.tar.gz per commit and mode. */
    private static final class Store {
        final HttpServer server;
        final String url;
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        private final Map<String, Path> packages = new ConcurrentHashMap<>();
        private final Map<String, String> metas = new ConcurrentHashMap<>();

        Store(Path tmp) throws Exception {
            put(tmp, "develop", A, "release", A, "release");
            put(tmp, "develop", A, "debug", A, "debug");
            put(tmp, "pr", C, "debug", C, "debug");
            // develop's entry for B names A (a stale or crossed entry); pr answers 500
            metas.put("develop/" + B + "/release", meta(A, "release", "develop"));
            // B debug in develop: build.meta right, the package inside wrong
            put(tmp, "develop", B, "debug", A, "debug");
            metas.put("develop/" + B + "/debug", meta(B, "debug", "develop"));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/builds/", exchange -> {
                String path = exchange.getRequestURI().getPath().substring("/builds/".length());
                requests.add(exchange.getRequestMethod() + " " + path);
                if (path.startsWith("pr/" + B + "/")) {
                    exchange.sendResponseHeaders(500, -1);
                } else if (path.endsWith("/build.meta") && metas.containsKey(path.substring(0, path.length() - "/build.meta".length()))) {
                    byte[] body = metas.get(path.substring(0, path.length() - "/build.meta".length())).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else if (path.endsWith("/CUBRID.tar.gz") && packages.containsKey(path.substring(0, path.length() - "/CUBRID.tar.gz".length()))) {
                    byte[] body = Files.readAllBytes(packages.get(path.substring(0, path.length() - "/CUBRID.tar.gz".length())));
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
                exchange.close();
            });
            server.start();
            url = "http://127.0.0.1:" + server.getAddress().getPort() + "/builds/";
        }

        private void put(Path tmp, String ns, String sha, String mode, String embeddedSha, String embeddedMode) throws Exception {
            String key = ns + "/" + sha + "/" + mode;
            packages.put(key, archive(tmp, "store_" + ns + "_" + sha.substring(0, 7) + "_" + mode, embeddedSha, embeddedMode, "gnu", root -> { }));
            metas.put(key, meta(sha, mode, ns));
        }

        Path packageOf(String sha, String mode) {
            return packages.get("develop/" + sha + "/" + mode);
        }

        long downloads() {
            return requests.stream().filter(r -> r.endsWith("CUBRID.tar.gz")).count();
        }

        private static String meta(String sha, String mode, String ns) {
            return "sha=" + sha + "\nmode=" + mode + "\nns=" + ns + "\nrun_id=49468047917\nrun_attempt=1\n"
                + "built_at=1797311360\nrecipe=cubridci/cubridci:develop|" + ("debug".equals(mode) ? "-m optdebug" : "") + "\nworkflow=gha-ci\n";
        }
    }

    // ---- helpers ----

    private interface RootSetup {
        void apply(Path root) throws Exception;
    }

    /** A CI-like package: CUBRID/bin/cubrid_rel and (unless sha is null) CUBRID/.gha-ci-build.meta. */
    private static Path archive(Path tmp, String name, String sha, String mode, String format, RootSetup setup) throws Exception {
        Path root = Files.createDirectories(tmp.resolve(name + "_root"));
        Files.createDirectories(root.resolve("CUBRID/bin"));
        Files.write(root.resolve("CUBRID/bin/cubrid_rel"), "#!/bin/sh\necho CUBRID\n".getBytes(StandardCharsets.UTF_8));
        if (sha != null) {
            Files.write(root.resolve("CUBRID/.gha-ci-build.meta"), ("sha=" + sha + "\nmode=" + mode + "\nns=develop\n")
                .getBytes(StandardCharsets.UTF_8));
        }
        setup.apply(root);
        List<String> top = new ArrayList<>();
        try (Stream<Path> entries = Files.list(root)) {
            entries.forEach(p -> top.add(p.getFileName().toString()));
        }
        Collections.sort(top);
        Path out = tmp.resolve(name + ".tar.gz");
        List<String> cmd = new ArrayList<>(Arrays.asList("tar", "--format=" + format, "-czf", out.toString()));
        cmd.addAll(top);
        run(root, cmd.toArray(new String[0]));
        return out;
    }

    private static void expectRefused(Path archive, String sha, String mode, String expected) {
        String problem = CiBuilds.verifyArchive(archive.toFile(), sha, mode);
        assert problem != null && problem.contains(expected) : archive.getFileName() + ": '" + problem + "' should contain '" + expected + "'";
    }

    private static void expectDownloadFailure(CiBuilds.Package pkg, File dest, long max, long reserve,
                                              java.util.function.BooleanSupplier cancelled, String expected) {
        try {
            CiBuilds.download(pkg, dest, max, reserve, 2000, cancelled);
            throw new AssertionError("download should fail: " + expected);
        } catch (IOException e) {
            assert e.getMessage().contains(expected) : "'" + e.getMessage() + "' should contain '" + expected + "'";
        }
        assert !dest.exists() && !new File(dest.getPath() + ".part").exists() : "partial download left behind";
    }

    private static BuilderConfig config(Path tmp, String name, String extra) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("conf_" + name));
        Files.createDirectories(dir.resolve("src"));
        Files.createDirectories(dir.resolve("tc"));
        Path conf = dir.resolve("builder.conf");
        String base = "cubrid_src_dir=" + dir.resolve("src") + "\nshell_tc_dir=" + dir.resolve("tc") + "\n";
        if (!extra.contains("work_dir=")) {
            base += "work_dir=" + dir.resolve("work") + "\n";
        }
        Files.write(conf, (base + extra).getBytes(StandardCharsets.UTF_8));
        return new BuilderConfig(conf.toString());
    }

    private static BuilderTask task(BuilderConfig cfg, String mode) throws Exception {
        BuilderTask task = new BuilderTask("t", new JSONObject(), cfg, null);
        Field logger = BuilderTask.class.getDeclaredField("taskLogger");
        logger.setAccessible(true);
        logger.set(task, Logger.getLogger("CiBuildsTest"));
        Field m = BuilderTask.class.getDeclaredField("ciBuildsMode");
        m.setAccessible(true);
        m.set(task, mode);
        return task;
    }

    private static Object useCiPackage(BuilderTask task, String commit, String full, String buildType) throws Exception {
        Method m = BuilderTask.class.getDeclaredMethod("useCiPackage", String.class, String.class, String.class);
        m.setAccessible(true);
        return m.invoke(task, commit, full, buildType);
    }

    private static JSONObject sources(BuilderTask task) throws Exception {
        Field f = BuilderTask.class.getDeclaredField("buildSources");
        f.setAccessible(true);
        return (JSONObject) f.get(task);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @SuppressWarnings("unchecked")
    private static void clearStaticBuildCache() throws Exception {
        Field f = BuilderTask.class.getDeclaredField("buildCache");
        f.setAccessible(true);
        ((Map<String, String>) f.get(null)).clear();
    }

    private static Builder bareBuilder(Path tmp) throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeType.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Builder builder = (Builder) unsafeType.getMethod("allocateInstance", Class.class)
            .invoke(unsafeField.get(null), Builder.class);
        Field f = Builder.class.getDeclaredField("config");
        f.setAccessible(true);
        f.set(builder, config(tmp, "builder", ""));
        return builder;
    }

    private static JSONObject base() {
        return new JSONObject().put("callbackUrl", "http://127.0.0.1:1/callback")
            .put("workerIps", new JSONArray().put("localhost"));
    }

    private static JSONObject commits() {
        return base().put("commits", new JSONArray().put("abc1234")).put("tests", new JSONArray().put("shell/_01/x/cases/x.sh"));
    }

    private static void validate(Builder builder, JSONObject request) throws Exception {
        Method m = Builder.class.getDeclaredMethod("validateRequest", JSONObject.class);
        m.setAccessible(true);
        try {
            m.invoke(builder, request);
        } catch (InvocationTargetException e) {
            throw new AssertionError("valid request refused: " + request + ": " + e.getCause().getMessage(), e.getCause());
        }
    }

    private static void expectInvalid(Builder builder, JSONObject request, String expected) throws Exception {
        Method m = Builder.class.getDeclaredMethod("validateRequest", JSONObject.class);
        m.setAccessible(true);
        try {
            m.invoke(builder, request);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            assert cause instanceof IllegalArgumentException : "client error expected, got " + cause;
            assert cause.getMessage().contains(expected) : "'" + cause.getMessage() + "' should contain '" + expected + "'";
            return;
        }
        throw new AssertionError("should be refused (" + expected + "): " + request);
    }

    private static void run(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        for (int n; (n = p.getInputStream().read(chunk)) > 0; ) {
            buf.write(chunk, 0, n);
        }
        String out = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        assert p.waitFor() == 0 : Arrays.toString(cmd) + ": " + out;
    }
}
