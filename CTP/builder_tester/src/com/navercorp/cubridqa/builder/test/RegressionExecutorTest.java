package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.BuildStamp;
import com.navercorp.cubridqa.builder.Tester;
import com.navercorp.cubridqa.builder.cache.BuildCache;
import com.navercorp.cubridqa.builder.config.Config;
import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.docker.DockerImageBuilder;
import com.navercorp.cubridqa.builder.exec.DockerCtl;
import com.navercorp.cubridqa.builder.exec.MemoryEviction;
import com.navercorp.cubridqa.builder.exec.RegressionExecutor;
import com.navercorp.cubridqa.builder.git.ShellTcSync;
import com.navercorp.cubridqa.builder.regression.DiskProbe;
import com.navercorp.cubridqa.builder.regression.RegressionScript;
import com.navercorp.cubridqa.builder.regression.SharedCtp;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import com.navercorp.cubridqa.builder.tester.TestOrchestrator;
import com.navercorp.cubridqa.builder.tester.TestRequest;
import com.navercorp.cubridqa.builder.tester.TestResult;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.BindException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * RegressionExecutor around its cases: what is left and removed when a tester is killed or docker fails, which runs
 * memory eviction may take, and what waits for a slow disk. "docker" is a stand-in, first in the PATH of a Java process of
 * its own for each step.
 */
public class RegressionExecutorTest {
    private static final Logger LOG = Logger.getLogger("regression-executor-test");
    private static final String CASE = "shell/_01/x/cases/x.sh";
    private static int checks;

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            try {
                step(args[0], new File(args[1]).toPath());
            } catch (Throwable t) {
                t.printStackTrace();
                System.exit(1);   // the threads of a tester would go on
            }
            System.exit(0);
        }
        Path root = Files.createTempDirectory("regression_executor_test");
        try {
            address(root.resolve("address"));
            killedBeforeDockerRun(root.resolve("killed"));
            secondTester(root.resolve("second"));
            answersAlways(root.resolve("answers"));
            evictedOnlyWhileItRuns(root.resolve("evicted"));
            stopped(root.resolve("stopped"));
            statsHang(root.resolve("stats"));
            noCheckout(root.resolve("checkout"));
            ctpOfTheRun(root.resolve("ctp"));
            newImage(root.resolve("image"));
            badImage(root.resolve("badimage"));
            noDocker(root.resolve("nodocker"));
            clientGone(root.resolve("client"));
            filesInRam(root.resolve("ram"));
            diskHangs(root.resolve("diskhangs"));
            unreadable(root.resolve("unreadable"));
            dockerHangs(root.resolve("hangs"));
            notRemoved(root.resolve("notremoved"));
            notCleaned(root.resolve("notcleaned"));
            leftoversSoon(root.resolve("soon"));
            housekeepingPauses(root.resolve("pauses"));
            slowAround(root.resolve("slow"));
        } finally {
            SafeIo.deleteDirectory(root.toFile());
        }
        System.out.println("RegressionExecutorTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ the stage

    /**
     * Directories, a configuration and the docker of a tester.
     *
     * @param container what a container does, in bash: $W is its /workspace, $C the CTP it shares with others, say START, say END 0 and say DONE print the
     *                  markers of its script (DONE after a good check), until FILE waits for a file, phase NAME says where it is
     */
    private static void stage(Path dir, String container) throws Exception {
        for (String d : new String[] {"bin", "home/cubrid-testtools/CTP/shell/init_path", "work", "cases/shell/_01/x/cases", "src"}) {
            Files.createDirectories(dir.resolve(d));
        }
        write(dir.resolve("home/cubrid-testtools/CTP/shell/init_path/shell_utils.sh"), "true\n");
        write(dir.resolve("cases/" + CASE), "true\n");
        write(dir.resolve("tester.conf"), "work_dir=" + dir.resolve("work") + "\ncubrid_src_dir=" + dir.resolve("src") + "\nshell_tc_dir="
            + dir.resolve("cases") + "\ntester_port=18990\ntester_advertised_address=executor-test:18990\nregression_ssh_host=10.9.8.7\n"
            + "tc_checkout_mode=shared\n");
        write(dir.resolve("container.sh"), container);
        write(dir.resolve("bin/docker"), "#!/bin/bash\ncd " + dir + "\necho \"$*\" >> docker.log\ncase \"$1\" in\n"
            + "info) echo /;;\n"
            + "ps) [ ! -f ps ] || cat ps;;\n"
            + "kill) sleep 3; kill -9 $(cat pid); rm -rf cgroup/memory/docker/*;;\n"   // it writes the container's state to the disk first
            + "stats) [ ! -f statshang ] || { rm statshang; exec sleep 60; }\n"
            + "  [ ! -f name ] || echo \"$(cat name)|5%|500MiB / 1GiB|0B / 0B|0B / 0B\";;\n"
            + "rm) [ ! -f stuck ] || { echo 'Error response from daemon: could not kill container'; exit 1; }\n"
            + "  [ ! -s going ] || { sed -i 1d going; echo 'Error response from daemon: removal of container cafe01 is already in progress'; exit 1; }\n"
            + "  [ ! -f going ] || { echo 'Error response from daemon: No such container: cafe01'; exit 1; };;\n"
            + "run)\n"
            + "  S=$(printf '%s\\n' \"$@\" | sed -n 's|:/scratch$||p')\n"   // ShellScratch: root removes what the case's root left
            + "  if [ -n \"$S\" ]; then ls -A $S/.. >> beside; [ -f stuck ] || { chmod -R u+w \"$S\"; find \"$S\" -mindepth 1 -delete; }; exit; fi\n"
            + "  W=$(printf '%s\\n' \"$@\" | sed -n 's|:/workspace$||p'); T=$(sed -n \"s/^printf '.n@@QDR-START.* '\\(.*\\)'$/\\1/p\" $W/run_test.sh); cp $W/run_test.sh script\n"
            + "  C=$(printf '%s\\n' \"$@\" | sed -n 's|:/workspace/CTP:ro$||p')\n"
            + "  printf '%s\\n' \"$@\" | grep -A 1 -x -- --name | tail -n 1 > name\n"
            + "  say() { [ $1 != DONE ] || echo 0 > $W/regression/final_check.exit; printf '\\n@@QDR-%s@@\\n' \"$1 $T${2:+ $2}\"; }\n"
            + "  until_() { for i in {1..3000}; do [ ! -f $1 ] && [ -f container.sh ] || return 0; sleep 0.05; done; }\n"   // no wait outlives the test
            + "  phase() { echo $1 > phase; }\n"
            // RegressionScript.endsOnALine: a line from the tester ends all processes of the container (only a stopped one has a file pid)
            + "  exec 3<&0; ( (read -r line <&3 && [ -f pid ] && { kill -9 $(cat pid); rm -rf cgroup/memory/docker/*; }) > /dev/null 2>&1 & ); exec 3<&-\n"
            + "  . ./container.sh;;\n"
            + "esac\n");
        dir.resolve("bin/docker").toFile().setExecutable(true);
    }

    /** Runs {@link #step} in a process of its own; returns its exit code. */
    private static int run(String step, Path dir) throws Exception {
        return run(step, dir, dir.resolve("bin") + ":" + System.getenv("PATH"));
    }

    private static int run(String step, Path dir, String path) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-ea", "-Duser.home=" + dir.resolve("home"),
            "-Dshell.scratch.sys.block=" + dir.resolve("sys"), "-Dbt.cgroup.root=" + dir.resolve("cgroup"), "-Dbt.docker.stats.limit.seconds=2",
            "-Dbt.health.lists.seconds=1",
            "-cp", System.getProperty("java.class.path"), RegressionExecutorTest.class.getName(), step, dir.toString());
        pb.environment().put("PATH", path);
        if (Files.exists(dir.resolve("minute"))) pb.command().add(1, "-Dbt.regression.minute.ms=" + text(dir.resolve("minute")));
        if (Files.exists(dir.resolve("proc"))) pb.command().add(1, "-Dbt.proc.root=" + dir.resolve("proc"));
        File out = dir.resolve(step + ".out").toFile();
        Process p = pb.redirectErrorStream(true).redirectOutput(out).start();
        int exit = p.waitFor(3, TimeUnit.MINUTES) ? p.exitValue() : -1;
        p.destroyForcibly();
        System.out.print(text(out.toPath()));
        return exit;
    }

    public static class Images {
        private final Runnable build;

        Images(Runnable build) {
            this.build = build;
        }

        public Boolean hasImage(String commit, String variant) {
            return Boolean.TRUE;
        }

        public String getOrBuildImage(String commit, String variant, Path pkg) {
            build.run();
            return "the-image";
        }
    }

    private static RegressionExecutor executor(Path dir, Runnable build) throws Exception {
        Config config = new Config(dir.resolve("tester.conf").toString());
        return new RegressionExecutor(config, new BuildCache(dir.resolve("work")), cases(config, dir), new Images(build), null);
    }

    private static ShellTcSync cases(Config config, Path dir) {
        return new ShellTcSync(config) {
            @Override
            public Path prepareSharedCheckout(Logger l, String r, String b, String c) {
                return dir.resolve("cases");
            }
        };
    }

    private static JSONObject request() {
        return new JSONObject().put("testName", "x").put("testPath", CASE).put("testScript", "x.sh").put("requestId", "r1")
            .put("commit", "unknown").put("commitShort", "unknown").put("buildType", "release")
            .put("buildPackage", "http://localhost/CUBRID-1-Linux.x86_64.tar.gz")
            .put("regression", new JSONObject().put("run", "run1").put("build", "1").put("caseTimeoutMinutes", 1));
    }

    // ------------------------------------------------------------------ the address in crash links

    private static void address(Path dir) throws Exception {
        stage(dir, "");
        String conf = text(dir.resolve("tester.conf")).replaceAll("regression_ssh_host=.*\n|tester_advertised_address=.*\n", "");
        String[][] cases = {
            {"regression_ssh_host=10.9.8.7\ntester_advertised_address=192.0.2.5:18990\n", "10.9.8.7", ""},
            {"tester_advertised_address=192.0.2.5:18990\n", "192.0.2.5", ""},
            {"tester_advertised_address=127.0.0.2:18990\n", "127.0.0.2", "127.0.0.2 is a loopback address; "},
            {"regression_ssh_host=[no-name]\n", "[no-name]", "cannot resolve [no-name]"}};
        for (String[] c : cases) {
            write(dir.resolve("tester.conf"), conf + c[0]);
            JSONObject a = executor(dir, () -> { }).health().getJSONObject("address");
            check(a.getString("host").equals(c[1]) && a.getString("problem").startsWith(c[2]) && a.getString("problem").isEmpty() == c[2].isEmpty(),
                c[0] + " -> " + a);
        }
        write(dir.resolve("tester.conf"), conf);
        check(executor(dir, () -> { }).health().getJSONObject("address").getString("host").matches("[0-9.]+"), "the host's own address");
    }

    // ------------------------------------------------------------------ killed before docker run

    private static void killedBeforeDockerRun(Path dir) throws Exception {
        stage(dir, "");
        check(run("killed", dir) == 9, "the tester is killed while it builds the image");
        List<Path> left = caseDirectories(dir);
        JSONObject owner = new JSONObject(text(left.get(0).resolveSibling(".regression_owner")));
        check(left.size() == 1 && owner.getString("tester").equals("executor-test:18990") && !owner.getString("process").isEmpty()
            && owner.getString("case").equals(CASE)
            && owner.getString("image").isEmpty() && owner.getString("scratch").isEmpty(), "its case's directory says whose it is: " + owner);
        // another tester's, and one that is not known to be anybody's
        for (String[] other : new String[][] {{"other", new JSONObject(owner.toString()).put("tester", "executor-test:18991").toString()}, {"nobody", "{\"tes"}}) {
            Path d = Files.createDirectories(dir.resolve("work/test_" + other[0] + "/regression_1"));
            write(d.resolveSibling(".regression_owner"), other[1]);
        }
        check(run("next", dir) == 0, "the next tester starts");
        check(!Files.exists(left.get(0).getParent()), "it removes the directory");
        check(Files.exists(dir.resolve("work/test_other/regression_1")) && Files.exists(dir.resolve("work/test_nobody/regression_1")), "and nothing else");
    }

    private static List<Path> caseDirectories(Path dir) throws Exception {
        List<Path> all = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dir.resolve("work"), 2)) {
            s.filter(p -> p.getFileName().toString().startsWith("regression_")).forEach(all::add);
        }
        return all;
    }

    /**
     * A tester started by mistake while another one has its port leaves that one's cases alone. And what was left days ago, as by
     * a host that was off over a weekend, goes with root's files and the scratch directory, not only in part with the daily sweep.
     */
    private static void secondTester(Path dir) throws Exception {
        stage(dir, "");
        write(dir.resolve("ps"), "cafe01 another-process\n");
        Path work = Files.createDirectories(dir.resolve("work/test_1/regression_1"));
        Path scratch = Files.createDirectories(dir.resolve("scratch/regression_1"));
        rootsFile(work);
        rootsFile(scratch);
        try (ServerSocket first = new ServerSocket(0)) {
            write(dir.resolve("tester.conf"), text(dir.resolve("tester.conf")) + "tester_port=" + first.getLocalPort() + "\n");
            write(work.resolveSibling(".regression_owner"), new JSONObject().put("tester", "executor-test:18990").put("process", "another")
                .put("image", "img").put("scratch", scratch.toString()).toString());
            check(work.getParent().toFile().setLastModified(System.currentTimeMillis() - 3 * 86_400_000L), "three days old");
            check(run("start", dir) == 3, "the port is taken");
        }
        check(!text(dir.resolve("docker.log")).contains("rm -f") && Files.exists(work.resolve("roots/file")) && Files.exists(scratch), "it ends no case: "
            + text(dir.resolve("docker.log")));
        write(dir.resolve("going"), "1\n2\n");   // the container ends by itself meanwhile, and Docker removes it
        check(run("start", dir) == 0, "the port is free");
        check(text(dir.resolve("docker.log")).contains("rm -f cafe01\n") && !Files.exists(work.getParent()) && !Files.exists(scratch),
            "now they are left behind, and go");
        check(text(dir.resolve("going")).isEmpty(), "Docker was asked until the container was gone");
    }

    /** What the tester's account cannot delete. */
    private static void rootsFile(Path dir) throws Exception {
        write(Files.createDirectories(dir.resolve("roots")).resolve("file"), "");
        check(dir.resolve("roots").toFile().setWritable(false), "a directory of another");
    }

    // ------------------------------------------------------------------ /alive and /health

    /** While the disk hangs, and Docker with it, the tester says that it is there: a Builder without an answer gives up the cases that run here. */
    private static void answersAlways(Path dir) throws Exception {
        stage(dir, "");
        write(dir.resolve("bin/docker"), text(dir.resolve("bin/docker")).replace("info) echo /;;\n",
            "info) echo /;;\nimages) for i in {1..3000}; do [ -f hang ] || break; sleep 0.05; done; cat images;;\n"));
        write(dir.resolve("images"), "cubrid-test:one\n<none>:<none>\n");
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        write(dir.resolve("tester.conf"), text(dir.resolve("tester.conf")) + "tester_port=" + port + "\nstats_enabled=false\nshell_evict_mem_avail_floor_mb=7168\n");
        write(Files.createDirectories(dir.resolve("proc")).resolve("meminfo"), "MemAvailable: 8388608 kB\nDirty: 4096 kB\nWriteback: 2048 kB\n");
        check(run("answers", dir) == 0, "/alive and /health answer");
    }

    private static void answers(Path dir) throws Exception {
        System.setProperty("tester.project.root", dir.toString());
        Config config = new Config(dir.resolve("tester.conf").toString());
        Tester tester = new Tester(config);
        String url = "http://127.0.0.1:" + config.getTesterPort();
        write(dir.resolve("hang"), "");
        tester.start();
        asked(url, "Docker hangs");
        JSONObject guard = new JSONObject();
        for (int i = 0; i < 300 && guard.optLong("unwrittenMb") != 6; i++) {
            Thread.sleep(100);
            guard = get(url + "/health").getJSONObject("concurrency").getJSONObject("memoryEviction");
        }
        check(guard.optLong("unwrittenMb") == 6 && guard.getLong("memAvailMb") == 8192, "the memory guard looks at the memory and at what waits for the disk: " + guard);
        JSONObject jvm = get(url + "/health").getJSONObject("jvm");
        check(jvm.getLong("heapUsedMb") <= jvm.getLong("heapMb") && jvm.getLong("heapMb") <= jvm.getLong("heapMaxMb") && jvm.getLong("heapMaxMb") > 0
            && jvm.has("youngCollections") && jvm.has("fullCollections") && jvm.has("youngCollectionMs") && jvm.has("fullCollectionMs"), "what the heap costs: " + jvm);
        write(dir.resolve("images"), "cubrid-test:two\n");
        Files.createDirectories(dir.resolve("work/cache"));
        write(dir.resolve("work/cache/p.tar.gz"), "");
        Files.delete(dir.resolve("hang"));
        String lists = "";
        for (int i = 0; i < 300 && !lists.equals("[\"cubrid-test:two\"] [\"p.tar.gz\"]"); i++) {
            Thread.sleep(100);
            JSONObject h = get(url + "/health");
            lists = h.getJSONObject("images").getJSONArray("present") + " " + h.getJSONObject("packages").getJSONArray("present");
        }
        check(lists.equals("[\"cubrid-test:two\"] [\"p.tar.gz\"]"), "the lists of the last look: " + lists);

        Field orchestrator = Tester.class.getDeclaredField("testOrchestrator");
        orchestrator.setAccessible(true);
        Field store = RegressionExecutor.class.getDeclaredField("crashes");
        store.setAccessible(true);
        Object crashes = store.get(((TestOrchestrator) orchestrator.get(tester)).getRegressionExecutor());
        CountDownLatch held = new CountDownLatch(1), over = new CountDownLatch(1);
        Thread archive = new Thread(() -> {
            synchronized (crashes) {
                held.countDown();
                try {
                    over.await();
                } catch (InterruptedException e) {
                    LOG.warning(e.toString());
                }
            }
        });
        archive.start();
        held.await();
        check(asked(url, "a crash archive is written").getBoolean("ok"), "archives can be kept");
        check(dir.resolve("home").toFile().setWritable(false), "and now they cannot");
        over.countDown();
        try {
            for (int i = 0; i < 300 && get(url + "/health").getJSONObject("regression").getJSONObject("crashes").getBoolean("ok"); i++) Thread.sleep(100);
            JSONObject last = get(url + "/health").getJSONObject("regression").getJSONObject("crashes");
            check(!last.getBoolean("ok"), "the state of the archives is looked up again: " + last);
        } finally {
            dir.resolve("home").toFile().setWritable(true);
        }
    }

    /** Asks more than once: a second question must not wait for the first either. Returns what /health says of the crash archives. */
    private static JSONObject asked(String url, String meanwhile) throws Exception {
        JSONObject h = null;
        for (int i = 0; i < 3; i++) {
            check(get(url + "/alive").getString("startedAt").equals(BuildStamp.startedAt()), meanwhile + ": which process it is");
            h = get(url + "/health").getJSONObject("regression");
            check(h.getBoolean("diskOk") && h.getLong("workDirFreeMb") > 0, meanwhile + ": " + h);
        }
        return h.getJSONObject("crashes");
    }

    private static JSONObject get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20_000);
        c.setReadTimeout(20_000);
        try (InputStream in = c.getInputStream(); java.util.Scanner s = new java.util.Scanner(in, "UTF-8").useDelimiter("\\A")) {
            return new JSONObject(s.next());
        }
    }

    // ------------------------------------------------------------------ memory eviction

    /** Short of memory a tester may end a running case and start it again, but not one that is over or has crashed. */
    private static void evictedOnlyWhileItRuns(Path dir) throws Exception {
        stage(dir, "ID=$(printf '%064d' 7); G=cgroup/memory/docker/$ID; mkdir -p $G; printf 'total_rss 734003200\ntotal_shmem 0\n' > $G/memory.stat; echo 4711 > $G/cgroup.procs\n"
            + "printf %s $ID > $(printf '%s\n' \"$@\" | grep -A 1 -x -- --cidfile | tail -n 1)\n"
            + "say START; phase dumps; until_ dumped; phase runs; until_ crash\n"
            + "echo ': NOK found core file on host h(a)' > $W/regression/result; phase crashed; until_ end\n"
            + "rm $W/regression/result; say END 0; phase ended; until_ done; say DONE\n");
        write(Files.createDirectories(dir.resolve("proc/4711")).resolve("status"), "CoreDumping:\t1\n");
        check(run("evict", dir) == 0, "only while it runs");
        String docker = text(dir.resolve("docker.log"));
        check(docker.contains("run --rm -i ") && docker.contains(" --init ") && docker.contains(" --oom-score-adj=500 "),
            "its container listens to the tester, ends with its script, and is the kernel's first choice: " + docker);
        check(docker.contains(" --ulimit nofile=327680:327680 ") && docker.contains(" --sysctl net.core.somaxconn=2048 "), "limits as on a CTP node: " + docker);
        String script = text(dir.resolve("script"));
        check(script.startsWith("#!/bin/bash\n" + RegressionScript.endsOnALine()), "that is the first thing its script does: " + script.substring(0, 200));
    }

    private static void evict(Path dir) throws Exception {
        // log only: it says which run it would end
        MemoryEviction eviction = new MemoryEviction(7168, 11264, 2, 0, 1, 1, true, () -> 100, c -> { }, System::currentTimeMillis);
        Thread other = new Thread(() -> {
            eviction.begin("another", 0);
            MemoryEviction.attach("another", () -> 300.0);   // less than the case has, so the case goes first
        });
        other.start();
        other.join();
        List<String> wrong = new ArrayList<>();
        Thread watch = new Thread(() -> {
            try {
                await(dir, "dumps");
                Thread.sleep(1000);   // the tester reads the container's id
                for (int i = 0; i < 5; i++) if (!chosen(eviction).equals("another")) wrong.add("while a process writes its core");
                write(dir.resolve("proc/4711/status"), "CoreDumping:\t0\n");
                write(dir.resolve("dumped"), "");
                await(dir, "runs");
                while (!chosen(eviction).equals("the case")) Thread.sleep(50);
                write(dir.resolve("crash"), "");
                await(dir, "crashed");
                Thread.sleep(1000);   // the case's own loop looks for its result, five times a second
                for (int i = 0; i < 5; i++) if (chosen(eviction).equals("the case")) wrong.add("after a crash");
                write(dir.resolve("end"), "");
                await(dir, "ended");
                Thread.sleep(1000);   // the tester reads the container's output
                for (int i = 0; i < 5; i++) if (chosen(eviction).equals("the case")) wrong.add("after its end");
                write(dir.resolve("done"), "");
            } catch (Exception e) {
                wrong.add(e.toString());
            }
        });
        watch.setDaemon(true);
        watch.start();
        MemoryEviction.Run run = eviction.begin("the case", 0);
        TestResult result = executor(dir, () -> { }).execute(new TestRequest(request()), Files.createTempDirectory(dir.resolve("work"), "test_"), LOG);
        eviction.end(run);
        watch.join(1000);
        System.out.println(result.getStatus() + " " + wrong);
        if (watch.isAlive() || !wrong.isEmpty()) System.exit(1);
    }

    /**
     * A case is stopped while Docker is slow: what it holds is known without docker stats, nobody waits for docker kill, and the
     * case runs again, unless its answer was there before the kill was: a crash that was found once must not get lost.
     */
    private static void stopped(Path dir) throws Exception {
        String runs = "echo $$ > pid; G=cgroup/memory/docker/$ID; mkdir -p $G; printf 'rss 1\ntotal_rss 734003200\ntotal_shmem 0\n' > $G/memory.stat\n"
            + "printf %s $ID > $(printf '%s\n' \"$@\" | grep -A 1 -x -- --cidfile | tail -n 1); say START; sleep 0.5; phase runs; until_ go\n";
        for (String[] c : new String[][] {
            {"runs", "exec sleep 60\n", "false the container ended while the case ran"},
            {"crashed", "echo ': NOK found core file on host h(a)' > $W/regression/result; phase now; exec sleep 60\n", "true "},
            {"over", "echo 'x-1 : OK' > $W/regression/result; say END 0; sleep 0.3; say DONE; phase now; exec sleep 60\n", "true "},
            {"itself", "echo 'x-1 : OK' > $W/regression/result; say END 0; sleep 0.3; say DONE; phase now; rm -rf $G; exit 0\n", "true "}}) {
            Path d = dir.resolve(c[0]);
            stage(d, "ID=$(printf '%064d' 7)\n" + runs + c[1]);
            if (c[0].equals("itself")) write(d.resolve("bin/docker"), text(d.resolve("bin/docker")).replace("kill) sleep 3; kill -9 $(cat pid);", "kill) sleep 3;"));
            check(run("stop", d) == 0, c[0] + ": the check did not wait");
            String out = text(d.resolve("stop.out"));
            check(out.contains("\nanswer: " + c[2] + "\n"), c[0] + ": " + c[2]);
            check(out.contains(" (container ") && out.contains(", 700 MiB, running "), "what it held, from its control group");
        }
    }

    private static void stop(Path dir) throws Exception {
        java.util.concurrent.atomic.AtomicLong avail = new java.util.concurrent.atomic.AtomicLong(9000);
        java.util.concurrent.Executor own = MemoryEviction.ownThread("memory-eviction-stop");
        MemoryEviction eviction = new MemoryEviction(7168, 11264, 2, 10_000, 60_000, 1, false, avail::get, c -> TestOrchestrator.stopEvicted(c, LOG),
            System::currentTimeMillis, stop -> own.execute(() -> {
                try {
                    // the case gets on between the choice and its end
                    write(dir.resolve("go"), "");
                    if (text(dir.resolve("container.sh")).contains("phase now")) await(dir, "now");
                } catch (Exception e) {
                    LOG.warning(e.toString());
                }
                stop.run();
            }));
        Thread other = new Thread(() -> {
            eviction.begin("another", 0);
            MemoryEviction.attach("another", () -> 300.0);
        });
        other.start();
        other.join();
        List<String> wrong = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread watch = new Thread(() -> {
            try {
                await(dir, "runs");
                if (!chosen(eviction).equals("none")) wrong.add("9,000 MiB are enough");
                avail.set(7000);
                for (int i = 0; i < 30; i++) {
                    long t = System.nanoTime();
                    String c = chosen(eviction);
                    if (System.nanoTime() - t > 1_000_000_000L) wrong.add("check " + i + " waited");
                    if (!c.equals(i == 0 ? "the case" : "none")) wrong.add("check " + i + ": " + c);
                    Thread.sleep(100);
                }
            } catch (Exception e) {
                wrong.add(e.toString());
            }
        });
        watch.start();
        MemoryEviction.Run run = eviction.begin("the case", 0);
        TestResult result = executor(dir, () -> { }).execute(new TestRequest(request()), Files.createTempDirectory(dir.resolve("work"), "test_"), LOG);
        boolean evicted = eviction.end(run);
        watch.join(10_000);
        long freed = eviction.longestFreeMs();
        if (freed <= 0 || freed >= 2500) wrong.add("the memory was back after " + freed + " ms: it must not wait for docker kill");
        JSONObject answer = TestOrchestrator.convertToJSONObject(result);
        System.out.println("wrong: " + wrong + "\nanswer: " + TestOrchestrator.cameToItsEnd(answer) + " " + answer.getJSONObject("regression").optString("fault"));
        if (!evicted || watch.isAlive() || !wrong.isEmpty()) System.exit(1);
    }

    /** docker stats hangs with one container for all of them: it is ended, and the next round has figures again. */
    private static void statsHang(Path dir) throws Exception {
        stage(dir, "say START; for i in {1..100}; do [ ! -f seen ] || break; sleep 0.1; done; say END 0; say DONE\n");
        write(dir.resolve("statshang"), "");
        check(run("statistics", dir) == 0, "figures after a round that hung");
    }

    private static void statistics(Path dir) throws Exception {
        MemoryEviction eviction = new MemoryEviction(7168, 11264, 2, 0, 1, 1, true, () -> 7000, c -> { }, System::currentTimeMillis);
        Thread other = new Thread(() -> {
            eviction.begin("another", 0);
            MemoryEviction.attach("another", () -> 300.0);
        });
        other.start();
        other.join();
        Thread watch = new Thread(() -> {
            try {
                while (!chosen(eviction).equals("the case")) Thread.sleep(50);
                write(dir.resolve("seen"), "");
            } catch (Exception e) {
                LOG.warning(e.toString());
            }
        });
        watch.setDaemon(true);
        watch.start();
        eviction.begin("the case", 0);
        executor(dir, () -> { }).execute(new TestRequest(request()), Files.createTempDirectory(dir.resolve("work"), "test_"), LOG);
        if (Files.exists(dir.resolve("statshang")) || !Files.exists(dir.resolve("seen"))) System.exit(1);
    }

    private static String chosen(MemoryEviction eviction) {
        MemoryEviction.Run r = eviction.check();
        return r == null ? "none" : r.testKey();
    }

    private static void await(Path dir, String phase) throws Exception {
        while (!Files.exists(dir.resolve("phase")) || !text(dir.resolve("phase")).equals(phase + "\n")) Thread.sleep(20);
    }

    // ------------------------------------------------------------------ no checkout

    /** The case's commit is not in the tester's clone and cannot be fetched: the tester's trouble, no result of the case. */
    private static void noCheckout(Path dir) throws Exception {
        stage(dir, "");
        for (String[] git : new String[][] {{"init", "-q"}, {"remote", "add", "origin", "file://" + dir.resolve("away")}}) {
            List<String> cmd = new ArrayList<>(java.util.Arrays.asList("git", "-C", dir.resolve("cases").toString()));
            cmd.addAll(java.util.Arrays.asList(git));
            check(new ProcessBuilder(cmd).inheritIO().start().waitFor() == 0, "git " + git[0]);
        }
        check(run("checkout", dir) == 0, "the answer");
        JSONObject answer = new JSONObject(text(dir.resolve("answer")));
        JSONObject seen = answer.getJSONObject("regression");
        check(seen.getString("fault").startsWith("testcase checkout failed: ") && !seen.getBoolean("caseRan")
            && answer.getString("status").equals("environment_error"), "a system fault: " + answer);
        check(!Files.exists(dir.resolve("name")), "no container ran");
        check(!seen.optString("image").isEmpty(), "the answer names the image of the build: " + seen);
    }

    /**
     * The run names its CTP commit; a commit the tester's own configuration pins would judge its cases by other rules. All cases
     * have it from one directory, in which their calls of the crash functions go to the crash check.
     */
    private static void ctpOfTheRun(Path dir) throws Exception {
        stage(dir, "cp $C/shell/init_path/version .; echo $C >> shared; cp $W/regression/shell_utils.sh ctps; cp $C/shell/init_path/shell_utils.sh changed\n"
            + "say START; [ -d $W/CTP ] && [ -z \"$(ls -A $W/CTP)\" ] && echo 'x-1 : OK' > $W/regression/result; say END 0; say DONE\n");
        for (String other : new String[] {"18990_0123", "18991_0123"}) Files.createDirectories(dir.resolve("work/ctp_regression_" + other + "/a/CTP"));
        Path repo = Files.createDirectories(dir.resolve("ctp-repo"));
        String[] commits = new String[2];
        for (int i = 0; i < 2; i++) {
            String sh = (i > 0 ? "" : "git init -q . && mkdir -p CTP/bin CTP/common CTP/conf CTP/sql CTP/isolation CTP/shell/init_path && touch CTP/bin/f "
                + "CTP/common/f CTP/conf/f CTP/sql/f CTP/isolation/f && echo true > CTP/shell/init_path/shell_utils.sh && ")
                + "echo " + i + " > CTP/shell/init_path/version && git add -A && git -c user.name=t -c user.email=t@localhost commit -q -m c && git rev-parse HEAD > ../head";
            check(new ProcessBuilder("bash", "-c", sh).directory(repo.toFile()).inheritIO().start().waitFor() == 0, "a CTP repository, commit " + i);
            commits[i] = text(dir.resolve("head")).trim();
        }
        write(dir.resolve("tester.conf"), text(dir.resolve("tester.conf")) + "ctp_sql_repo=" + repo + "\nctp_sql_ref=master\nctp_sql_pin=" + commits[0] + "\n");
        write(dir.resolve("run-ctp"), commits[1]);
        check(run("ctp", dir) == 0, "the answer");
        check(text(dir.resolve("version")).equals("1\n"), "the run's CTP is in the container: " + text(dir.resolve("version")));
        String[] shared = text(dir.resolve("shared")).split("\n");
        check(shared.length == 2 && shared[0].equals(shared[1]) && Files.exists(new File(shared[0]).toPath().resolve("shell/init_path/version")),
            "one directory for both cases, and it stays: " + String.join(" ", shared));
        check(text(dir.resolve("ctps")).equals("true\n"), "the crash check has CTP's own functions: " + text(dir.resolve("ctps")));
        String changed = text(dir.resolve("changed"));
        check(changed.startsWith("true\n") && changed.split("bash /workspace/regression/crash_check.sh ", -1).length == 3, "the case has those that call it: " + changed);
        check(caseDirectories(dir).isEmpty(), "nothing else stays");
        check(!Files.exists(dir.resolve("work/ctp_regression_18990_0123")) && Files.exists(dir.resolve("work/ctp_regression_18991_0123/a")),
            "what an earlier process of this tester left goes, another tester's does not");
    }

    /** The directory is made again when somebody has emptied the work directory, and goes when no case asked for it in two days. */
    private static void sharedCtp(SharedCtp shared, String commit) throws Exception {
        SharedCtp.Dir d = shared.of(commit, LOG);
        Path utils = d.ctp.resolve("shell/init_path/shell_utils.sh");
        for (Path lost : new Path[] {d.shellUtils, utils, d.ctp.getParent()}) {
            SafeIo.deleteDirectory(lost.toFile());
            check(shared.of(commit, LOG).ctp.equals(d.ctp) && text(d.shellUtils).equals("true\n") && text(utils).split("crash_check.sh", -1).length == 3,
                "whole again after " + lost.getFileName() + " was gone");
        }
        long day = 86_400_000L;
        shared.sweep(System.currentTimeMillis() + day);
        check(Files.exists(utils), "a case may still have it");
        shared.sweep(System.currentTimeMillis() + 3 * day);
        check(!Files.exists(d.ctp.getParent()), "nobody has it any more");
        check(Files.exists(shared.of(commit, LOG).shellUtils) && Files.exists(utils), "and it comes back");
        check(shared.of(null, LOG).ctp.getParent().getParent().equals(d.ctp.getParent().getParent()), "without a commit: the head of the tester's branch");
    }

    /** The cases of a new build start as soon as its image is there: what Docker has to delete then may take it minutes. */
    private static void newImage(Path dir) throws Exception {
        stage(dir, "");
        write(dir.resolve("tester.conf"), text(dir.resolve("tester.conf")) + "build_cache_size=1\nimage_evict_grace_minutes=0\n");
        write(dir.resolve(image("old")), "");
        write(dir.resolve("minute"), "250");
        write(dir.resolve("bin/docker"), "#!/bin/bash\ncd " + dir + "\ncase \"$1\" in\n"
            + "images) echo " + image("old") + ";;\n"
            + "image) [ ! -f hangs ] || exec sleep 60; case \"$5\" in cubrid-test:*) [ -f \"$5\" ];; esac || { echo Error: No such image: $5; exit 1; }; echo sha256:0123456789abcdef;;\n"
            + "run) echo \"$*\" >> runs;;\n"
            + "commit) touch \"${@: -1}\"; echo \"${@: -1}\" >> done;;\n"
            + "rm|rmi) touch busy; for i in {1..3000}; do [ ! -f go ] && [ -f busy ] || break; sleep 0.05; done; rm -f \"$3\"; echo \"$*\" >> done;;\n"
            + "esac\n");
        check(run("image", dir) == 0, "only who wants the old image waits");
        check(text(dir.resolve("done")).matches("(?s)" + image("new") + "\nrm -f cubrid_img_new_\\S+\nrmi -f " + image("old") + "\n" + image("old") + "\n.*"),
            "nothing is forgotten: " + text(dir.resolve("done")));
        check(text(dir.resolve("runs")).matches("(run --name cubrid_img_\\S+ --label builder_tester.regression_tester=executor-test:18990 --label builder_tester.regression_process=[0-9a-f]+ -v .*\n){2}"),
            "the containers in which images are made are the tester's, too: " + text(dir.resolve("runs")));
    }

    /** A build whose image cannot be made: its cases get that answer together, and the cases of another build do not wait for them. */
    private static void badImage(Path dir) throws Exception {
        stage(dir, "");
        write(dir.resolve("bin/docker"), "#!/bin/bash\ncd " + dir + "\ncase \"$1\" in\n"
            + "image) case \"$5\" in cubrid-test:*) [ -f \"$5\" ];; esac || { echo Error: No such image: $5; exit 1; }; echo sha256:0123456789abcdef;;\n"
            + "commit) touch \"${@: -1}\";;\n"
            + "run) case \"$3\" in cubrid_img_bad_*) echo x >> tries; for i in {1..1200}; do [ ! -f go ] || break; sleep 0.05; done; [ ! -f mends ] || { [ $(wc -l < tries) = 2 ] && exit 0; }; echo no mirror; exit 1;; esac;;\n"
            + "esac\n");
        check(run("badimage", dir) == 0, "one try for all who wait");
    }

    private static String image(String build) {
        return "cubrid-test:" + build + "_v_0123456789ab";
    }

    /** A case gets the image of its build, as RegressionExecutor does it. */
    private static Thread gets(DockerImageBuilder images, String build, Path pkg, List<String> got) {
        Thread t = new Thread(() -> {
            try {
                got.add(images.getOrBuildImage(build, "v", images.hasImage(build, "v") ? null : pkg));
            } catch (IOException e) {
                got.add(e.toString());
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    // ------------------------------------------------------------------ docker fails

    /** Docker cannot even be started: a system fault, and nothing goes on or stays behind. */
    private static void noDocker(Path dir) throws Exception {
        stage(dir, "");
        Path scratch = Files.createDirectories(dir.resolve("scratch"));
        write(dir.resolve("tester.conf"), text(dir.resolve("tester.conf")) + "shell_scratch_dir=" + scratch + "\n");
        check(run("case", dir, Files.createDirectories(dir.resolve("empty")).toString()) == 0, "the answer");
        String fault = new JSONObject(text(dir.resolve("answer"))).getJSONObject("regression").getString("fault");
        check(fault.startsWith("the tester could not run the case: ") && fault.contains("docker"), "a system fault: " + fault);
        check(scratch.toFile().list().length == 0, "its scratch directory is gone");
    }

    /** docker run can end without its container: then the container is ended too, for the case runs again elsewhere. */
    private static void clientGone(Path dir) throws Exception {
        stage(dir, "say START; kill -9 $$\n");
        check(run("case", dir) == 0, "the answer");
        String fault = new JSONObject(text(dir.resolve("answer"))).getJSONObject("regression").getString("fault");
        String rm = "rm -f " + text(dir.resolve("name"));
        check(fault.equals("the container ended while the case ran") && text(dir.resolve("docker.log")).contains(rm), "its container goes: " + fault);
        for (int exit = 0; exit < 2; exit++) {
            Files.delete(dir.resolve("docker.log"));
            write(dir.resolve("container.sh"), "say START; echo 'x-1 : OK' > $W/regression/result; say END 0; say DONE; exit " + exit + "\n");
            check(run("case", dir) == 0 && new JSONObject(text(dir.resolve("answer"))).getString("status").equals("pass"), "the case passes");
            rm = "rm -f " + text(dir.resolve("name"));
            check(text(dir.resolve("docker.log")).contains(rm) == (exit != 0), "docker run ended with " + exit);
        }
    }

    /** Which cases have their files on the RAM device, and one that refuses writes while a case runs. */
    private static void filesInRam(Path dir) throws Exception {
        stage(dir, "say START; echo 'x-1 : OK' > $W/regression/result; [ ! -f refuse ] || echo '0 4 0 0' > $(cat refuse);"
            + " [ ! -f shut ] || mv $(cat shut) $(cat shut).off; [ ! -f gone ] || rm $(cat gone); say END 0; say DONE\n");
        Path scratch = Files.createDirectories(dir.resolve("scratch"));
        write(dir.resolve("tester.conf"), text(dir.resolve("tester.conf")) + "shell_scratch_dir=" + scratch + "\nshell_scratch_max_case_write_mb=4096\n");
        Path io = Files.createDirectories(dir.resolve("sys").resolve(Files.getFileStore(dir).name().substring("/dev/".length()))).resolve("io_stat");
        write(io, "0 0 0 0\n");
        String[][] cases = {{"100", "false", "true"}, {"5000", "false", "false"}, {"-1", "false", "false"}, {"100", "true", "false"}};
        for (String[] c : cases) {
            write(dir.resolve("writes"), c[0]);
            write(dir.resolve("alone"), c[1]);
            Files.deleteIfExists(dir.resolve("docker.log"));
            check(ramAnswer(dir).getJSONObject("health").getBoolean("scratch") == Boolean.parseBoolean(c[2])
                && text(dir.resolve("docker.log")).contains(scratch + "/") == Boolean.parseBoolean(c[2]), "writes " + c[0] + " MiB, alone " + c[1]);
        }
        write(dir.resolve("alone"), "false");
        write(dir.resolve("refuse"), io.toString());
        String fault = ramAnswer(dir).getString("fault");
        check(fault.equals("the RAM device under the case's files refused 4 write(s) while it ran"), "a system fault: " + fault);
        JSONObject again = ramAnswer(dir);
        check(again.getString("fault").isEmpty() && !again.getJSONObject("health").getBoolean("scratch"), "it runs again on the disk, and counts");
        check(scratch.toFile().list().length == 0, "nothing is left on the device");

        // F238: full, the device's filesystem shut itself down before the case ended; it cannot be asked for its device any more
        write(io, "0 0 0 0\n");   // made anew
        write(dir.resolve("shut"), scratch.toString());
        fault = ramAnswer(dir).getString("fault");
        check(fault.equals("the RAM device under the case's files refused 4 write(s) while it ran"), "the count by the device's name: " + fault);
        Files.delete(dir.resolve("shut"));
        Path off = scratch.resolveSibling("scratch.off");
        try (java.util.stream.Stream<Path> w = Files.walk(off)) {
            w.sorted(java.util.Comparator.reverseOrder()).filter(p -> !p.equals(off)).forEach(p -> p.toFile().delete());
        }
        Files.move(off, scratch);
        // the device itself went away while the case ran
        write(io, "0 0 0 0\n");
        write(dir.resolve("gone"), io.toString());
        fault = ramAnswer(dir).getString("fault");
        check(fault.equals("the RAM device under the case's files was gone when it ended"), "a device that went: " + fault);
        Files.delete(dir.resolve("gone"));
        Files.delete(dir.resolve("refuse"));
        write(io, "0 0 0 0\n");
        check(ramAnswer(dir).getString("fault").isEmpty(), "a device that stayed and took every write: no fault");
    }

    private static JSONObject ramAnswer(Path dir) throws Exception {
        check(run("case", dir) == 0, "the answer");
        return new JSONObject(text(dir.resolve("answer"))).getJSONObject("regression");
    }

    /** What the tester's disk did while a case ran is in its answer; half a second excuses the failure of a run alone here. */
    private static void diskHangs(Path dir) throws Exception {
        stage(dir, "say START; echo 'x-1 : NOK' > $W/regression/result; sleep 1; say END 0; say DONE\n");
        write(dir.resolve("tester.conf"), text(dir.resolve("tester.conf")) + "regression_disk_alone_stall_ms=500\n");
        for (String alone : new String[] {"false", "true"}) {
            write(dir.resolve("alone"), alone);
            check(run("diskhangs", dir) == 0, "the answer");
            JSONObject seen = new JSONObject(text(dir.resolve("answer"))).getJSONObject("regression");
            check(seen.getJSONObject("health").getLong("diskSyncMaxMs") >= 1000, "how long a write waited: " + seen.getJSONObject("health"));
            check(seen.getString("fault").startsWith("the disk hung while the case ran alone (") == Boolean.parseBoolean(alone)
                && seen.getString("fault").isEmpty() != Boolean.parseBoolean(alone), "alone " + alone + ": " + seen.getString("fault"));
        }
        write(dir.resolve("limit"), "");
        check(run("diskhangs", dir) == 0, "the answer");
        JSONObject seen = new JSONObject(text(dir.resolve("answer"))).getJSONObject("regression");
        check(seen.getBoolean("timedOut") && seen.getBoolean("diskFault") && seen.getString("fault").matches("the disk was slow in \\d+% of the time .*, and the case timed out"),
            "it reached its time limit: " + seen);
    }

    /** A result that cannot be read is no blank one. */
    private static void unreadable(Path dir) throws Exception {
        stage(dir, "say START; mkdir $W/regression/result; say END 0; say DONE\n");
        check(run("case", dir) == 0, "the answer");
        String fault = new JSONObject(text(dir.resolve("answer"))).getJSONObject("regression").getString("fault");
        check(fault.startsWith("the case's result cannot be read: "), "a system fault: " + fault);
    }

    private static void dockerHangs(Path dir) throws Exception {
        stage(dir, "");
        List<String> docker = new ArrayList<>(java.util.Arrays.asList(dir.resolve("bin/docker").toString(), "info"));
        check(DockerCtl.output(60, docker).equals("/"), "what it says");
        write(dir.resolve("bin/docker"), "#!/bin/bash\necho no such container; exit 1\n");
        check(outputFails(60, docker).equals("docker ended with 1: no such container"), "its error");
        write(dir.resolve("bin/docker"), "#!/bin/bash\necho a word; exec sleep 100\n");
        long start = System.nanoTime();
        check(outputFails(1, docker).equals("docker did not answer in 1 s") && System.nanoTime() - start < 20_000_000_000L, "no answer in time");
    }

    /** Docker does not remove a case's container: the case's answer comes all the same, the housekeeping removes it later. */
    private static void notRemoved(Path dir) throws Exception {
        stage(dir, "say START; mkdir $W/roots; touch $W/roots/file; chmod 555 $W/roots; kill -9 $$\n");
        write(dir.resolve("stuck"), "");
        check(run("stuck", dir) == 0, "removed later");
        String fault = new JSONObject(text(dir.resolve("answer"))).getJSONObject("regression").getString("fault");
        check(fault.equals("the container ended while the case ran"), "its answer: " + fault);
        // or by the next process of the tester: Docker hung, and both were restarted
        write(dir.resolve("stuck"), "");
        check(run("left", dir) == 0 && caseDirectories(dir).size() == 1, "left again");
        Files.delete(dir.resolve("stuck"));
        Files.delete(dir.resolve("beside"));
        check(run("next", dir) == 0 && caseDirectories(dir).isEmpty() && dir.resolve("work").toFile().list((d, n) -> n.startsWith("test_")).length == 0,
            "the next process removes them");
        check(text(dir.resolve("beside")).contains(".regression_owner\n"), "root's files go before the word whose they are: " + text(dir.resolve("beside")));
        for (String[] rm : new String[][] {{"exec sleep 10", "false"}, {"echo Error: No such container: c; exit 1", "true"}, {"echo busy; exit 1", "false"},
            {"echo removal of container c is already in progress; exit 1", "false"}}) {
            write(dir.resolve("bin/docker"), "#!/bin/bash\n" + rm[0] + "\n");
            check(run("remove", dir) == 0 && text(dir.resolve("remove.out")).endsWith("removed: " + rm[1] + "\n"), rm[0]);
        }
        for (String[] kill : new String[][] {{"exec sleep 60", "false"}, {"echo Error: No such container: c; exit 1", "true"}, {"echo container c is not running; exit 1", "true"},
            {"echo busy; exit 1", "false"}, {"echo c", "true"}}) {
            write(dir.resolve("bin/docker"), "#!/bin/bash\n" + kill[0] + "\n");
            long start = System.nanoTime();
            check(run("kill", dir) == 0 && text(dir.resolve("kill.out")).endsWith("killed: " + kill[1] + "\n") && System.nanoTime() - start < 30_000_000_000L, kill[0]);
        }
    }

    private static String outputFails(int seconds, List<String> command) throws Exception {
        try {
            return "worked: " + DockerCtl.output(seconds, command);
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    /** A case that ended well can leave files that only root can delete, and that may not work at once: nothing is forgotten. */
    private static void notCleaned(Path dir) throws Exception {
        stage(dir, "say START; mkdir $W/roots; touch $W/roots/file; chmod 555 $W/roots; echo 'x-1 : OK' > $W/regression/result; say END 0; say DONE\n");
        check(run("case", dir) == 0 && new JSONObject(text(dir.resolve("answer"))).getString("status").equals("pass"), "it passes");
        check(caseDirectories(dir).isEmpty() && text(dir.resolve("beside")).contains(".regression_owner\n"), "as root");
        write(dir.resolve("stuck"), "");
        check(run("stuck", dir) == 0, "removed later");
        check(new JSONObject(text(dir.resolve("answer"))).getString("status").equals("pass"), "it passes all the same");
    }

    /** Docker is too busy to remove what an earlier process left behind: it is asked again soon, for the containers run beside the new cases. */
    private static void leftoversSoon(Path dir) throws Exception {
        stage(dir, "");
        write(dir.resolve("ps"), "cafe01 another-process\n");
        write(dir.resolve("stuck"), "");
        write(dir.resolve("minute"), "2000");
        write(Files.createDirectories(dir.resolve("work/test_1")).resolve(".regression_owner"),
            new JSONObject().put("tester", "executor-test:18990").put("process", "another").toString());
        check(run("soon", dir) == 0, "they go when Docker has time");
    }

    /** What fails at every try is tried after a pause, not all the time. */
    private static void housekeepingPauses(Path dir) throws Exception {
        stage(dir, "");
        Path work = Files.createDirectories(dir.resolve("work/test_1/regression_1"));
        write(work.resolveSibling(".regression_owner"), "{\"tester\":\"executor-test:18990\",\"process\":\"another\",\"scratch\":\"no\\u0000path\"}");
        check(run("housekeeping", dir) == 0, "it runs");
        int failed = text(dir.resolve("housekeeping.out")).split("Cleaning up crash archives failed", -1).length - 1;
        check(failed == 1, "failed once: " + failed);
    }

    // ------------------------------------------------------------------ a busy disk

    /** Docker fails, and what comes after a case takes its time: the case's result comes all the same. */
    private static void slowAround(Path dir) throws Exception {
        String ok = "say START; echo 'x-1 : OK' > $W/regression/result; ";
        String counted = "echo 0 > $W/regression/cores.found; ";
        String[][] cases = {   // the container, bt.regression.minute.ms with regression_finish_minutes=2, the step, status and fault
            {"timeout", ok + "until_ ended; sleep 1; say END 137; " + counted + "say DONE\n", "4000", "overdue", "fail", ""},
            {"refuses", ok + "exec sleep 100\n", "500", "overdue", "execution_error", "the case could not be ended after its timeout"},
            {"cores", ok + "say END 0; sleep 6; " + counted + "sleep 1; say DONE\n", "2000", "case", "pass", ""},
            {"check", ok + "say END 0; " + counted + "exec sleep 100\n", "1000", "case", "execution_error", "CTP's after-case check did not finish"},
            {"health", ok + "say END 0; " + counted + "say DONE; phase done; until_ go\n", "60000", "goes", "pass", ""},
            {"container", ok + "say END 0; " + counted + "say DONE; exec sleep 100\n", "1000", "case", "pass", ""},
            {"stuck", ok + "say END 0; " + counted + "say DONE; exec sleep 100\n", "1000", "stuck", "pass", ""}};
        for (String[] c : cases) {
            Path d = dir.resolve(c[0]);
            stage(d, c[1]);
            // ending a case fails three times (always for "refuses"), and then takes longer than the case has left
            write(d.resolve("bin/docker"), text(d.resolve("bin/docker")).replace("\nesac\n",
                "\nexec) echo >> tries; [ $(wc -l < tries) = " + (c[0].equals("refuses") ? 0 : 4) + " ] || { echo busy; exit 1; }; sleep 5; touch ended;;\nesac\n"));
            write(d.resolve("tester.conf"), text(d.resolve("tester.conf")) + "regression_finish_minutes=2\n");
            write(d.resolve("minute"), c[2]);
            if (c[3].equals("stuck")) write(d.resolve("stuck"), "");
            check(run(c[3], d) == 0, c[0] + ": it ends");
            JSONObject answer = new JSONObject(text(d.resolve("answer")));
            JSONObject seen = answer.getJSONObject("regression");
            check(answer.getString("status").equals(c[4]) && seen.getString("fault").equals(c[5]) && seen.getBoolean("timedOut") == c[3].equals("overdue")
                && seen.getString("result").equals("x-1 : OK\n"), c[0] + ": " + answer);
            boolean goes = !c[1].endsWith("sleep 100\n");
            check(text(d.resolve("docker.log")).contains("rm -f " + text(d.resolve("name"))) != goes, c[0] + ": its container is removed when it does not go");
        }
    }

    private static boolean healthRuns() {
        return Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals("regression-health") && t.isAlive());
    }

    // ------------------------------------------------------------------ in the process of a step

    private static void step(String step, Path dir) throws Exception {
        switch (step) {
            case "killed": {
                Path work = Files.createTempDirectory(dir.resolve("work"), "test_");
                executor(dir, () -> Runtime.getRuntime().halt(9)).execute(new TestRequest(request()), work, LOG);
                break;
            }
            case "next": {
                RegressionExecutor next = executor(dir, () -> { });
                if (!next.removeLeftovers(LOG)) throw new AssertionError("Docker did not answer");
                break;
            }
            case "start": {
                System.setProperty("tester.project.root", dir.toString());
                try {
                    new Tester(new Config(dir.resolve("tester.conf").toString()));
                } catch (BindException e) {
                    Thread.sleep(1000);
                    System.exit(3);
                }
                for (int i = 0; i < 200 && Files.exists(dir.resolve("work/test_1")); i++) Thread.sleep(50);
                break;
            }
            case "answers":
                answers(dir);
                break;
            case "evict":
                evict(dir);
                break;
            case "stop":
                stop(dir);
                break;
            case "statistics":
                statistics(dir);
                break;
            case "checkout": {
                Config config = new Config(dir.resolve("tester.conf").toString());
                RegressionExecutor e = new RegressionExecutor(config, new BuildCache(dir.resolve("work")), new ShellTcSync(config), new Images(() -> { }), null);
                JSONObject r = request().put("shellTcBranch", "develop").put("shellTcCommit", "0123456789012345678901234567890123456789");
                TestResult answer = e.execute(new TestRequest(r), Files.createTempDirectory(dir.resolve("work"), "test_"), LOG);
                write(dir.resolve("answer"), TestOrchestrator.convertToJSONObject(answer).toString());
                break;
            }
            case "ctp": {
                Config config = new Config(dir.resolve("tester.conf").toString());
                CtpProvisioner ctp = new CtpProvisioner(config);
                RegressionExecutor e = new RegressionExecutor(config, new BuildCache(dir.resolve("work")), cases(config, dir), new Images(() -> { }), ctp);
                check(e.removeLeftovers(LOG), "Docker answers");
                String commit = text(dir.resolve("run-ctp"));
                for (int i = 0; i < 2; i++) {
                    TestResult answer = e.execute(new TestRequest(request().put("ctpSqlBaseSha", commit)), Files.createTempDirectory(dir.resolve("work"), "test_"), LOG);
                    check(answer.getStatus().equals("pass"), "case " + i + ": " + TestOrchestrator.convertToJSONObject(answer));
                }
                String others = ctp.preparePayload(commit, LOG).baseSha;
                check(others.equals(config.getCtpSqlPin()), "other requests keep to the pin: " + others);
                sharedCtp(new SharedCtp(ctp, dir.resolve("work"), 18990, "p"), commit);
                break;
            }
            case "image": {
                Config config = new Config(dir.resolve("tester.conf").toString());
                DockerImageBuilder images = new DockerImageBuilder(config);
                new RegressionExecutor(config, new BuildCache(dir.resolve("work")), cases(config, dir), images, null);
                Path pkg = dir.resolve("package");
                List<String> got = java.util.Collections.synchronizedList(new ArrayList<>());
                Thread first = gets(images, "new", pkg, got), second = gets(images, "new", pkg, got);
                first.join(30_000);
                second.join(30_000);
                check(got.equals(Arrays.asList(image("new"), image("new"))), "both cases have it: " + got);
                Thread late = gets(images, "old", pkg, got);
                for (int i = 0; i < 600 && late.isAlive() && Arrays.stream(late.getStackTrace()).noneMatch(e -> e.getMethodName().equals("awaitDone")); i++) Thread.sleep(50);
                check(late.isAlive(), "Docker deletes the image that this one wants: " + got);
                write(dir.resolve("go"), "");
                late.join(30_000);
                check(got.size() == 3 && got.get(2).equals(image("old")) && Files.exists(dir.resolve(image("old"))), "it is built again, and stays: " + got);
                write(dir.resolve("hangs"), "");
                String why = "";
                try {
                    images.hasImage("new", "v");
                } catch (java.io.UncheckedIOException e) {
                    why = e.getMessage();
                }
                check(why.endsWith("docker did not answer in 5 s"), "a Docker that hangs holds no case for ever: " + why);
                break;
            }
            case "badimage": {
                DockerImageBuilder images = new DockerImageBuilder(new Config(dir.resolve("tester.conf").toString()));
                Path pkg = dir.resolve("package"), tries = dir.resolve("tries");
                List<String> bad = java.util.Collections.synchronizedList(new ArrayList<>()), good = java.util.Collections.synchronizedList(new ArrayList<>());
                List<Thread> cases = new ArrayList<>();
                for (int i = 0; i < 4; i++) cases.add(gets(images, "bad", pkg, bad));
                for (int i = 0; i < 600 && !Files.exists(tries); i++) Thread.sleep(50);
                // the others wait, for the image (awaitDone) or, as it was once, for a lock
                for (int i = 0; i < 200 && cases.stream().filter(t -> t.getState() == Thread.State.BLOCKED
                    || Arrays.stream(t.getStackTrace()).anyMatch(e -> e.getMethodName().equals("awaitDone"))).count() < 3; i++) Thread.sleep(50);
                gets(images, "good", pkg, good).join(20_000);
                check(good.equals(Arrays.asList(image("good"))) && bad.isEmpty(), "another build has its image while this one is tried: " + good + bad);
                write(dir.resolve("go"), "");
                for (Thread t : cases) t.join(30_000);
                check(bad.size() == 4 && new java.util.HashSet<>(bad).size() == 1 && bad.get(0).contains("no mirror"), "all four have the one answer: " + bad);
                check(text(tries).equals("x\n"), "one try, not one for each: " + text(tries));
                gets(images, "bad", pkg, bad).join(30_000);
                check(bad.size() == 5 && text(tries).equals("x\nx\n"), "who asks later tries anew: " + text(tries));
                // the case that makes the image is cancelled: the one that waits for it makes it itself
                Files.delete(dir.resolve("go"));
                Files.delete(tries);
                List<String> cut = java.util.Collections.synchronizedList(new ArrayList<>());
                Thread maker = gets(images, "bad", pkg, cut);
                for (int i = 0; i < 600 && !Files.exists(tries); i++) Thread.sleep(50);
                Thread waits = gets(images, "bad", pkg, cut);
                for (int i = 0; i < 200 && Arrays.stream(waits.getStackTrace()).noneMatch(e -> e.getMethodName().equals("awaitDone")); i++) Thread.sleep(50);
                maker.interrupt();
                write(dir.resolve("mends"), "");
                write(dir.resolve("go"), "");
                maker.join(30_000);
                waits.join(30_000);
                check(cut.size() == 2 && cut.get(0).contains("Interrupted") && cut.get(1).equals(image("bad")), "who waited for a cancelled case makes it: " + cut);
                String none = "";
                try {
                    images.getOrBuildImage("none", "v", null);
                } catch (IOException e) {
                    none = e.getMessage();
                }
                check(none.equals("No Docker image " + image("none") + " and no build package to build it from"), "nothing to build from: " + none);
                break;
            }
            case "goes": {
                boolean[] ended = new boolean[1];
                Thread watch = new Thread(() -> {
                    try {
                        await(dir, "done");
                        for (int i = 0; i < 100 && healthRuns(); i++) Thread.sleep(100);
                        ended[0] = !healthRuns();
                        write(dir.resolve("go"), "");
                    } catch (Exception e) {
                        LOG.warning(e.toString());
                    }
                });
                watch.setDaemon(true);
                watch.start();
                step("case", dir);
                check(ended[0], "what the disk does while the container goes is not the case's own");
                break;
            }
            case "overdue":
            case "case": {
                JSONObject r = request();
                r.getJSONObject("regression").put("scratch", "tester").put("caseTimeoutMinutes", step.equals("overdue") ? 0 : 1);
                if (Files.exists(dir.resolve("writes"))) {
                    r.put("observedWriteMb", Long.parseLong(text(dir.resolve("writes"))));
                    r.getJSONObject("regression").put("alone", Boolean.parseBoolean(text(dir.resolve("alone"))));
                }
                TestResult answer = executor(dir, () -> { }).execute(new TestRequest(r), Files.createTempDirectory(dir.resolve("work"), "test_"), LOG);
                write(dir.resolve("answer"), TestOrchestrator.convertToJSONObject(answer).toString());
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    if (t.getName().equals("regression-health") && t.isAlive()) t.join(1000);
                    if (t.getName().equals("regression-health") && t.isAlive()) throw new AssertionError("its health thread goes on");
                }
                break;
            }
            case "diskhangs": {
                RegressionExecutor e = executor(dir, () -> { });
                DiskProbe hangs = new DiskProbe(n -> {
                    try { Thread.sleep(600_000); } catch (InterruptedException x) { throw new IOException(x); }
                }, "/work", 10_000, 10_000, 60_000, 4, 500, 0, System::nanoTime);
                hangs.start();
                for (int i = 0; i < 1000 && hangs.slowTotalMs() == 0; i++) Thread.sleep(10);
                java.lang.reflect.Field disk = RegressionExecutor.class.getDeclaredField("disk");
                disk.setAccessible(true);
                disk.set(e, hangs);
                JSONObject r = request();
                r.getJSONObject("regression").put("alone", Boolean.parseBoolean(text(dir.resolve("alone"))));
                if (Files.exists(dir.resolve("limit"))) r.getJSONObject("regression").put("caseTimeoutMinutes", 0);
                TestResult answer = e.execute(new TestRequest(r), Files.createTempDirectory(dir.resolve("work"), "test_"), LOG);
                write(dir.resolve("answer"), TestOrchestrator.convertToJSONObject(answer).toString());
                break;
            }
            case "stuck":
            case "left": {
                RegressionExecutor e = executor(dir, () -> { });
                Path work = Files.createTempDirectory(dir.resolve("work"), "test_");
                TestResult answer = e.execute(new TestRequest(request()), work, LOG);
                write(dir.resolve("answer"), TestOrchestrator.convertToJSONObject(answer).toString());
                boolean container = !text(dir.resolve("container.sh")).endsWith("say DONE\n");   // it hangs, too
                String rm = "rm -f " + text(dir.resolve("name"));
                check(text(dir.resolve("docker.log")).contains(rm) == container && caseDirectories(dir).size() == 1, "they are left");
                check(Files.exists(work.resolve(".regression_owner")) && Files.exists(work.resolve("KEEP_WORKSPACE")), "the caller does not delete the rest");
                if (step.equals("left")) break;
                Files.delete(dir.resolve("stuck"));
                Files.delete(dir.resolve("docker.log"));
                e.startHousekeeping(LOG);
                for (int i = 0; i < 200 && Files.exists(work); i++) Thread.sleep(50);
                check(text(dir.resolve("docker.log")).contains(rm) == container && !Files.exists(work), "the housekeeping removes them");
                break;
            }
            case "soon": {
                java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
                Logger log = new Logger("soon", null) {   // no memory for a moment: the housekeeping goes on
                    @Override
                    public void log(java.util.logging.LogRecord r) {
                        if (!once.getAndSet(true)) throw new OutOfMemoryError("unable to create new native thread");
                        LOG.log(r);
                    }
                };
                executor(dir, () -> { }).startHousekeeping(log);
                String no = "Could not remove the regression containers left behind";
                for (int i = 0; i < 600 && !text(dir.resolve("soon.out")).contains(no); i++) Thread.sleep(50);
                check(text(dir.resolve("soon.out")).contains(no) && Files.exists(dir.resolve("work/test_1")), "Docker does not remove them at first");
                Files.delete(dir.resolve("stuck"));
                for (int i = 0; i < 600 && Files.exists(dir.resolve("work/test_1")); i++) Thread.sleep(50);
                check(!Files.exists(dir.resolve("work/test_1")), "it is asked again long before the next sweep");
                break;
            }
            case "remove":
                System.out.println("removed: " + DockerCtl.remove(1, "c", LOG));
                break;
            case "kill":
                System.out.println("killed: " + DockerCtl.kill(1, "c", LOG));
                break;
            case "housekeeping":
                executor(dir, () -> { }).startHousekeeping(LOG);
                Thread.sleep(2000);
                break;
            default:
                throw new IllegalArgumentException(step);
        }
    }

    private static void write(Path file, String text) throws Exception {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
    }
}
