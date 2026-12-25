import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Everything that can break during a daily run, broken on purpose (check_faults.sh; docs/QAHOME_REGRESSION.md, section
 * 10). Each scenario is a small run from the queue message to QAHome's import, with real testers and containers. Whatever
 * happens, its end is the same: one row for every case with the verdict the case has on a healthy system, one import.
 *
 * <p>args: lab.sh labDir dbUrl qahomeUrl qahomeDir build scenario...
 */
public class FaultsE2E extends LabClient {
    interface Scenario {
        void run() throws Exception;
    }

    static final Map<String, Scenario> ALL = new LinkedHashMap<>();
    static final String T1 = "127.0.0.1:18191", T2 = "127.0.0.1:18192";
    /** Verdicts of the cases on a healthy system. */
    static final Map<String, String> HEALTHY = new TreeMap<>();
    static String log = "ctp/result/shell_docker/current_runtime_logs/runtime.log";

    static {
        for (String c : new String[] {"nap3_1", "nap3_2", "nap3_3", "nap3_4", "nap3_5"}) HEALTHY.put(c, "OK/0/N/N");
        HEALTHY.put("flaky", "OK/1/N/N");
        HEALTHY.put("wrong", "NOK/2/N/N");
        ALL.put("container", FaultsE2E::container);
        ALL.put("dockerrun", FaultsE2E::dockerRun);
        ALL.put("tester", FaultsE2E::tester);
        ALL.put("host", FaultsE2E::host);
        ALL.put("frozen", FaultsE2E::frozen);
        ALL.put("builder", FaultsE2E::builder);
        ALL.put("runner", FaultsE2E::runner);
        ALL.put("consumer", FaultsE2E::consumer);
        ALL.put("cancel", FaultsE2E::cancel);
        ALL.put("power", FaultsE2E::power);
        ALL.put("disk", FaultsE2E::disk);
        ALL.put("slowdisk", FaultsE2E::slowDisk);
        ALL.put("memory", FaultsE2E::memory);
        ALL.put("slowdocker", FaultsE2E::slowDocker);
        ALL.put("slowio", FaultsE2E::slowIo);
        ALL.put("database", FaultsE2E::database);
        ALL.put("qahome", FaultsE2E::qahome);
        ALL.put("import", FaultsE2E::importCall);
        ALL.put("nobody", FaultsE2E::nobody);
        ALL.put("package", FaultsE2E::badPackage);
        ALL.put("two", FaultsE2E::two);
    }

    public static void main(String[] args) throws Exception {
        connect(args);
        build = args[5];
        List<String> names = new ArrayList<>(Arrays.asList(args).subList(6, args.length));
        if (names.isEmpty()) names.addAll(ALL.keySet());
        List<String> failed = new ArrayList<>();
        for (String name : names) {
            System.out.println("==== " + name);
            int before = failures;
            long t0 = System.currentTimeMillis();
            try {
                healthy();
                ALL.get(name).run();
            } catch (Throwable t) {
                t.printStackTrace(System.out);
                failures++;
                afresh();
            }
            try {
                repair();
            } catch (Throwable t) {
                t.printStackTrace(System.out);
                failures++;
            }
            if (failures > before) {
                failed.add(name);
                System.out.println("---- end of the runner's log");
                String[] l = read(new File(lab, log)).split("\n");
                for (int i = Math.max(0, l.length - 45); i < l.length; i++) System.out.println(l[i].length() > 400 ? l[i].substring(0, 400) : l[i]);
            }
            System.out.println("==== " + name + ": " + (failures == before ? "passed" : "FAILED") + " in " + (System.currentTimeMillis() - t0) / 1000 + " s");
        }
        System.out.println(failed.isEmpty() ? "FAULTS PASSED: " + names : "FAULTS FAILED: " + failed);
        System.exit(failed.isEmpty() ? 0 : 1);
    }

    // ------------------------------------------------------------------ containers and testers

    /** A container of tester 1 is killed while its case runs. */
    static void container() throws Exception {
        Run r = begin("shell");
        String c = napAt(1);
        sh("docker", "kill", c);
        r.end("a killed container");
        check(ran(c) == 2, "its case " + caseOf(c) + " ran again: " + asked());
        check(r.faults(1) == 1 && r.faults(2) == 0, "one system fault on tester 1");
        System.out.println("        " + r.line("System fault"));
    }

    /** "docker run" fails three times on tester 1: once for CUBRID's configuration files, which a tester makes first, then for cases. */
    static void dockerRun() throws Exception {
        File fail = new File(lab, "tester1/docker.fail");
        lab("tester", "stop", "1");
        lab("tester", "start", "1");
        Files.write(fail.toPath(), "1\n".getBytes());
        Run r = begin("shell");
        napAt(1);
        check(read(fail).trim().equals("0"), "the container for the configuration files did not start, the next one did");
        Files.write(fail.toPath(), "2\n".getBytes());
        r.end("docker run fails");
        check(read(fail).trim().equals("0"), "docker run failed three times");
        String faults = r.line("System fault");
        check(r.faults(1) == 3 && r.faults(2) == 0, "three system faults on tester 1");
        check(faults.contains("CUBRID's configuration files could not be made: docker ended with 125: ") 
            && faults.contains("the case did not start: docker: "), "their causes: " + faults);
        onceEach();
        System.out.println("        " + faults);
    }

    /** The tester's process dies while a case runs, and is started again. */
    static void tester() throws Exception {
        Run r = begin("shell");
        String c = napAt(1);
        lab("tester", "kill", "1");
        check(containers(1).contains(c), "its container runs on without it: " + containers(1));
        lab("tester", "start", "1"); // it answers at once, and clears away beside its cases
        String named = " left behind: shell/_qdr/" + caseOf(c) + "/cases/" + caseOf(c) + ".sh";
        waitFor("the restarted tester has removed it, and names the case in its log", 30,
            () -> !containers(1).contains(c) && read(new File(lab, "log/tester1.log")).contains(named));
        r.end("a tester restarted");
        check(ran(c) == 2, "its case " + caseOf(c) + " ran again: " + asked());
        check(r.faults(1) >= 1 && !r.line("System fault").contains("another process"),
            "a system fault for what broke, and none for a case that the new process took: " + r.line("System fault"));
    }

    /** The host of tester 1 dies and stays away: tester 2 does the rest. */
    static void host() throws Exception {
        Run r = begin("shell");
        String c = napAt(1);
        lab("tester", "kill", "1");
        sh("docker", "rm", "-f", c);
        r.end("a tester gone for good");
        check(r.nodes("where test_result is not null and case_file like '%/" + caseOf(c) + ".sh'").equals("[2]"), "its case " + caseOf(c) + " ran on tester 2");
        lab("tester", "start", "1"); // the host is back: its tester clears away what the case left (repair() looks)
        waitFor("the dead tester's case directory is gone", 30, () -> caseDirs().isEmpty());
    }

    /** The process of tester 1 stands still for longer than the Builder waits: it takes connections and gives no answer. Later it goes on. */
    static void frozen() throws Exception {
        Run r = begin("shell");
        String c = napAt(1);
        lab("tester", "freeze", "1");
        sh("docker", "pause", c);
        try {
            r.end("a tester that stands still");
        } finally {
            sh("docker", "unpause", c);
            lab("tester", "thaw", "1");
        }
        check(r.line("System fault").startsWith("System fault, 1x: no answer from the tester (error: tester " + T1 + " takes connections, but has not answered for 40 s"),
            "the Builder noticed, and gave that tester no other case: " + r.line("System fault"));
        // it wakes up and answers for a case that was given to somebody else long ago
        waitFor("the end of the old container", 60, () -> containers(1).isEmpty());
        r.whole("after its late answer");
    }

    // ------------------------------------------------------------------ Builder, runner, consumer

    static void builder() throws Exception {
        Run r = begin("shell");
        napAt(1);
        lab("builder", "kill");
        Thread.sleep(3_000);
        lab("builder", "start");
        r.mayForget = true;
        r.end("the Builder restarted");
        check(log(r).contains("interrupted"), "the runner saw that its request was interrupted");
    }

    static void runner() throws Exception {
        Run r = begin("shell");
        napAt(1);
        check(sh("bash", "-c", "pkill -9 -f '" + runnerPattern() + "' && echo killed").contains("killed"), "the runner's java killed with SIGKILL");
        r.end("the runner died");
        check(log(r).contains("runner exit 137") || log(r).contains("started again"), "run_shell_docker.sh started it again");
        onceEach();
    }

    /**
     * The whole controller dies while cases run, and its consumer is started again: with another queue before ours, whose turn
     * empties the file that had our message and removes the one that QAHome's cancel reads.
     */
    static void consumer() throws Exception {
        Run r = begin("shell");
        napAt(1);
        lab("consumer", "kill");
        check(sh("bash", "-c", "pgrep -f '" + runnerPattern() + "' || echo none").contains("none"), "no runner is left");
        Thread.sleep(3_000);
        lab("consumer", "start", "QUEUE_QDR_BEFORE");
        waitFor("the run goes on", 60, () -> log(r).contains("continue=YES"));
        String status = read(new File(lab, "ctp/common/sched/status/STATUS.TXT"));
        check(status.contains("QUEUE:QUEUE_CUBRID_QA_SHELL_LINUX\nSTART_TIME:2") && status.contains("TEST_TYPE:shell\nTEST_BUILD:" + build + "\n"),
            "QAHome can cancel it: " + status.replace('\n', '|'));
        r.end("the controller restarted");
        check(log(r).contains("continue=YES"), "in the consumer's continue mode");
        onceEach();
    }

    /** QAHome's cancel, and then the next message. */
    static void cancel() throws Exception {
        Run first = begin("shell");
        napAt(1);
        lab("cancel");
        check(sh("bash", "-c", "pgrep -f '" + runnerPattern() + "' || echo none").contains("none"), "no runner is left");
        int rows = count("select count(*) from shell_items where main_id=" + first.main);
        check(imports(first.main) == 0, "a cancelled run is not imported (it has " + rows + " rows)");
        Run r = begin("shell");
        r.end("the run after a cancelled one");
        check(count("select count(*) from shell_items where main_id=" + first.main) == rows && imports(first.main) == 0, "the cancelled run got nothing more");
        check(log(r).contains(first.msg), "its request was cancelled at the Builder: " + grep(log(r), first.msg));
    }

    /** Everything dies at once: controller, Builder, testers, containers. */
    static void power() throws Exception {
        Run r = begin("shell");
        napAt(1);
        sh("bash", "-c", "pkill -9 -s $(cat " + lab + "/run/consumer.pid); pkill -9 -s $(cat " + lab + "/run/builder.pid); pkill -9 -s $(cat " + lab + "/run/tester1.pid); pkill -9 -s $(cat "
            + lab + "/run/tester2.pid); docker ps -aq --filter 'name=^qdr-lab[12]_' | xargs -r docker rm -f");
        for (String p : new String[] {"consumer", "builder"}) lab(p, "kill");
        for (String n : new String[] {"1", "2"}) {
            lab("tester", "kill", n);
            lab("tester", "start", n);
        }
        lab("builder", "start");
        lab("consumer", "start");
        r.mayForget = true;
        r.end("everything restarted");
    }

    // ------------------------------------------------------------------ the testers' machines

    /**
     * The cases of tester 1 keep their files on a small disk: one that needs 2 GB fits only on tester 2. (A whole
     * tester on it would get no case at all: the Builder leaves out a tester whose work directory has less than 5 GB.)
     */
    static void disk() throws Exception {
        File small = new File(System.getProperty("small.disk"), "qdr-lab-disk");
        check(small.isDirectory() || small.mkdirs(), "a small file system: " + sh("df", "-m", small.getPath()).replaceAll("(?s).*\n(?=.)", "").trim());
        lab("tester", "stop", "1");
        lab("tester", "start", "1", "shell_scratch_dir=" + small, "shell_scratch_max_used_percent=0", "regression_disk_free_min_mb=100");
        try {
            Map<String, String> cases = new TreeMap<>(HEALTHY);
            cases.put("eats1", "OK/0/N/N");
            cases.put("eats2", "OK/0/N/N");
            Run r = begin("shell", cases, "scratch=tester", "extra_excludes=shell/_25_unstable shell/_qdr/holds1 shell/_qdr/holds2");
            r.end("a full disk");
            check(r.faults(1) >= 1, "system faults on tester 1: " + r.line("System fault"));
            check(r.report().matches("(?s).*System fault, \\dx: [^\\n]*free.*"), "they name the disk");
            check(r.nodes("where case_file like '%/eats_.sh'").equals("[2]"), "both big cases ran on tester 2");
            check(sh("bash", "-c", "ls -d " + small + "/test_* 2>/dev/null | wc -l").trim().equals("0"), "nothing of them is left on the small disk: "
                + sh("df", "-m", small.getPath()).replaceAll("(?s).*\n(?=.)", "").trim());
        } finally {
            lab("tester", "stop", "1");
            // an overlay's work directory belongs to root inside, so a container empties it
            sh("bash", "-c", "docker run --rm --name qdr-lab1_clean -v " + small + ":/d --entrypoint find " + System.getProperty("image") + " /d -mindepth 1 -delete; rmdir " + small);
        }
    }

    /** The disk of tester 1 counts as slow all the time: no two cases at once there, no case runs alone there. */
    static void slowDisk() throws Exception {
        lab("tester", "stop", "1");
        lab("tester", "start", "1", "regression_disk_slow_ms=1", "regression_disk_slow_min_cases=1", "regression_disk_probe_seconds=1");
        waitFor("a slow disk", 30, () -> json(get("http://" + T1 + "/health")).getJSONObject("regression").getJSONObject("disk").optBoolean("slow"));
        Run r = begin("shell");
        r.end("a slow disk");
        check(r.nodes("where (case_file like '%/flaky.sh' or case_file like '%/wrong.sh')").equals("[2]"), "failed cases ran alone on the fast disk only");
        check(r.report().matches("(?s).*Disk of 127\\.0\\.0\\.1:18191: slow at [1-9].*"), "the report says so: " + r.line("Disk of 127.0.0.1:18191"));
    }

    /** Memory is always too low for two cases at once on tester 1: one is stopped and runs again later. */
    static void memory() throws Exception {
        lab("tester", "stop", "2");
        lab("tester", "stop", "1");
        lab("tester", "start", "1", "max_concurrent_tests=2", "max_concurrent_tests_heavy_queue=2", "max_concurrent_tests_post_heavy=2",
            "admission_mem_avail_floor_mb=0", "shell_evict_mem_avail_floor_mb=1000000");
        Map<String, String> cases = new TreeMap<>(HEALTHY);
        cases.put("holds1", "OK/0/N/N");
        cases.put("holds2", "OK/0/N/N");
        Run r = begin("shell", cases, "testers=" + T1, "extra_excludes=shell/_25_unstable shell/_qdr/eats1 shell/_qdr/eats2");
        r.end("memory runs short");
        check(r.faults(1) == 0, "stopping a case for memory is no system fault");
        check(r.report().contains("stopped for memory and run again"), "the report counts them: " + r.line("On " + T1));
        check(asked().get("holds1") + asked().get("holds2") > 2, "cases started again: " + asked());
    }

    /** The same while Docker needs 40 s for an answer: the tester goes on looking at its memory every second. */
    static void slowDocker() throws Exception {
        File slow = new File(lab, "tester1/docker.slow");
        Files.write(slow.toPath(), "40\n".getBytes(StandardCharsets.UTF_8));
        try {
            memory();
            JSONObject[] ev = new JSONObject[1];
            waitFor("Docker's answer", 180, () -> {
                ev[0] = json(get("http://" + T1 + "/health")).getJSONObject("concurrency").getJSONObject("memoryEviction");
                return ev[0].getInt("stopsUnderWay") == 0;
            });
            check(ev[0].getLong("evictions") > 0 && ev[0].getLong("longestStopMs") >= 30_000, "its stops took long: " + ev[0]);
            check(ev[0].getLong("longestCheckGapMs") < 5_000 && ev[0].getLong("longestFreeMs") < 15_000, "but no check did, and the memory was back at once");
        } finally {
            Files.delete(slow.toPath());
        }
    }

    /**
     * The disk under Builder and testers stands still again and again, for up to 45 s, and moves for a few seconds in between:
     * whatever they do with a file waits, and Docker with them. That costs time and nothing else: no tester counts as dead (the
     * lab's Builder gives one up after 20 s), no case runs twice for it.
     */
    static void slowIo() throws Exception {
        for (String t : new String[] {"1", "2"}) lab("tester", "stop", t);
        lab("builder", "stop");
        lab("slowio", "on");
        File ctl = new File(lab, "run/slowio.ctl");
        long[] stood = new long[3];   // how often, for how many ms in all, at the longest
        Thread storm = new Thread(() -> {
            Random random = new Random(11);
            try {
                for (long ms = 45_000; ; ms = 10_000 + random.nextInt(35_000)) {
                    standStill(ctl, System.currentTimeMillis() + ms);
                    stood[0]++;
                    stood[1] += ms;
                    stood[2] = Math.max(stood[2], ms);
                    Thread.sleep(ms + 1_000 + random.nextInt(4_000));
                }
            } catch (InterruptedException | IOException end) {
                // the storm is over
            }
        });
        storm.setDaemon(true);
        try {
            lab("builder", "start");
            for (String t : new String[] {"1", "2"}) lab("tester", "start", t, "regression_disk_probe_seconds=1");
            Run r = begin("shell");
            napAt(1);
            storm.start();
            // failed cases run alone once the disk is quiet; until then it is not
            waitFor("the suite's end", 1200, () -> count("select count(*) from shell_items where case_file like '%/nap%' and is_skipped='0' and main_id=" + r.main) == 5);
            storm.interrupt();
            standStill(ctl, 0);
            r.end("a disk that stands still");
            System.out.println("        it stood still " + stood[0] + " times, " + stood[1] / 1000 + " s in all, " + stood[2] / 1000 + " s at the longest");
            check(r.faults(1) == 0 && r.faults(2) == 0, "no system fault: " + r.line("On ") + " " + r.line("System fault"));
            onceEach();
        } finally {
            storm.interrupt();
            standStill(ctl, 0);
            lab("slowio", "off");
            for (String t : new String[] {"1", "2"}) lab("tester", "stop", t);
            lab("builder", "stop");
        }
    }

    /** Whatever Builder and testers do with files waits until then. */
    static void standStill(File ctl, long until) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(ctl, "rw")) {
            f.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(until).array());
        }
    }

    // ------------------------------------------------------------------ QAHome's side

    /** QAHome's database is away for a while in the middle of the run. */
    static void database() throws Exception {
        Run r = begin("shell");
        waitFor("a few rows", 60, () -> count("select count(*) from shell_items where is_skipped='0' and main_id=" + r.main) >= 2);
        cubrid("cubrid broker stop");
        try {
            long until = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < until) Thread.sleep(500);
            check(log(r).contains("write failed") && !log(r).contains("runner exit"), "the run goes on without it: " + last(log(r)));
        } finally {
            cubrid("cubrid broker start");
        }
        r.end("the database was away");
        check(!read(new File(lab, "ctp/result/shell_docker/" + r.msg + "/run.jsonl")).contains("\"e\":\"gap\""), "every row was written when it was due, none by a later start");
        onceEach();
    }

    /** QAHome's web server is away when the run ends. */
    static void qahome() throws Exception {
        String sh = new File(new File(labSh).getParentFile(), "local_qahome.sh").getPath();
        Run r = begin("shell");
        sh("bash", sh, "stop");
        try {
            waitFor("an import that fails", 120, () -> grep(log(r), "import").matches("(?s).*(refused|no answer|again|waiting).*"));
            Thread.sleep(2_000);
            check(!finished(r) && imports(r.main) == 0, "the run waits for QAHome: " + last(log(r)));
        } finally {
            sh("bash", sh, "start");
        }
        r.end("QAHome was away");
        onceEach();
    }

    /**
     * QAHome stands still when the import is called, and the runner dies while it waits for the answer. QAHome refuses a second
     * import only once the first has written its row: called again now, it would import the run twice.
     */
    static void importCall() throws Exception {
        String pid = read(new File(qahomeDir, "tomcat.pid")).trim();
        check(sh("bash", "-c", "tr '\\0' ' ' < /proc/" + pid + "/cmdline").contains("catalina.base=" + qahomeDir), "the local QAHome is process " + pid);
        Run r = begin("shell");
        File ledger = new File(lab, "ctp/result/shell_docker/" + r.msg + "/run.jsonl");
        sh("kill", "-STOP", pid);
        try {
            waitFor("the import call", 300, () -> read(ledger).contains("\"e\":\"import\""));
            Thread.sleep(1_500);
            check(imports(r.main) == 0 && sh("bash", "-c", "pkill -9 -f '" + runnerPattern() + "' && echo killed").contains("killed"), "the runner's java killed while it waits for QAHome's answer");
            waitFor("the next runner", 60, () -> log(r).contains("nobody knows how the last call of the import ended"));
            Thread.sleep(6_000);    // it has looked again by now
        } finally {
            sh("kill", "-CONT", pid);
        }
        r.end("QAHome stood still and the runner died");
        check(read(ledger).split("\"e\":\"import\"", -1).length == 2, "the import was called once");
        onceEach();
    }

    // ------------------------------------------------------------------ when it cannot be done

    /** All testers die and stay away: what was tested is imported, the rest is "not tested" and nothing is a failure. */
    static void nobody() throws Exception {
        Run r = begin("shell", HEALTHY, "infra_wait_minutes=1", "lease_minutes=2", "import_min_percent=10");
        waitFor("two rows", 60, () -> count("select count(*) from shell_items where is_skipped='0' and main_id=" + r.main) >= 2);
        lab("tester", "kill", "1");
        lab("tester", "kill", "2");
        removeContainers();
        waitFor("the run's end", 300, () -> finished(r));
        Map<String, String> got = outcomes(r.main);
        int tested = 0;
        boolean asExpected = true;
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> e : r.expected.entrySet()) {
            String g = got.get(e.getKey());
            if (g == null) missing.add(e.getKey());
            else if (!e.getValue().startsWith("skipped")) tested++;
            // a failed case that could not run again as often as it should is recorded from its last run
            asExpected &= g == null || g.equals(e.getValue()) || (HEALTHY.get(e.getKey()).matches("N?OK/[12]/.*") && g.matches("NOK/[01]/N/N"));
        }
        check(asExpected, "what was tested has its verdict, nothing else: " + got);
        check(!missing.isEmpty() && tested >= 2 && imports(r.main) == 1, tested + " tested and imported, " + missing + " not");
        String comment = one("select comment from shell_main where msg_id=?", r.msg);
        for (String m : missing) check(comment.contains(m), "shell_main's comment names " + m);
        String[] n = rows("select total_scenario, executed_scenario, success_num + fail_num, test_rate from shell_main where main_id=" + r.main).get(0);
        check(n[1].equals(String.valueOf(HEALTHY.size())) && n[2].equals(String.valueOf(tested)) && Double.parseDouble(n[3]) < 100, "shell_main counts them: total/to run/run/test_rate " + String.join("/", n));
        check(r.report().contains("Not tested: " + missing.size()) && mailed(r), "the report says so, and the owner got a mail");
        for (String t : new String[] {"1", "2"}) lab("tester", "start", t);   // they are back, and clear away what their cases left
        waitFor("the dead testers' case directories are gone", 30, () -> caseDirs().isEmpty());
    }

    /** The build's package is no package: no case can run anywhere, and QAHome gets no failure. */
    static void badPackage() throws Exception {
        String other = "11.5.0.3391-bad0bad";
        lab("build", other, "bad0bad000000000000000000000000000000000");
        String good = build;
        build = other;
        Run r;
        try {
            r = begin("shell", HEALTHY, "infra_wait_minutes=1");
        } finally {
            build = good;
        }
        waitFor("the run's end", 300, () -> finished(r));
        Map<String, String> got = outcomes(r.main);
        got.values().removeIf(v -> v.startsWith("skipped"));
        check(got.isEmpty() && imports(r.main) == 0, "no row, no import: " + got);
        check(r.report().contains("Not tested: " + HEALTHY.size()) && mailed(r), "the owner got a mail: " + r.line("Outcome") + "; " + r.line("System fault"));
    }

    /** Both messages of a build are in the queue at once. */
    static void two() throws Exception {
        Run a = begin("shell");
        String msg = field(lab("send", "shell_debug", build), "MSG_ID (\\S+)");
        a.end("the first of two messages");
        resetCounter();
        Run b = new Run("shell_debug", msg, HEALTHY);
        b.end("the second of two messages");
    }

    // ------------------------------------------------------------------ a run

    static final class Run {
        final String category, msg;
        final int main;
        final Map<String, String> expected = new TreeMap<>();
        /** What a case at work had found out may be gone with the Builder: "flaky" passes then as if it had never failed. */
        boolean mayForget;

        Run(String category, String msg, Map<String, String> cases) throws Exception {
            this.category = category;
            this.msg = msg;
            expected.putAll(cases);
            // of the repository's cases those that this run leaves out
            for (String c : new String[] {"eats1", "eats2", "holds1", "holds2", "x"}) if (!cases.containsKey(c)) expected.put(c, "skipped 2");
            waitFor("shell_main of message " + msg, 240, () -> mainId(msg) > 0);
            main = mainId(msg);
        }

        /** Waits for the message's end, and then everything must be as if nothing had happened. */
        void end(String what) throws Exception {
            waitFor("the end of the run", 400, () -> finished(this));
            whole(what);
        }

        void whole(String what) throws Exception {
            Map<String, String> got = outcomes(main);
            boolean forgot = mayForget && "OK/0/N/N".equals(got.get("flaky")) && asked().get("flaky") == 2;
            if (forgot) expected.put("flaky", "OK/0/N/N");
            check(got.equals(expected), what + ": every case has its row and its verdict" + (got.equals(expected) ? "" : ": expected " + expected + ", got " + got));
            int run = 0, ok = 0;
            for (String v : expected.values()) {
                if (v.startsWith("skipped")) continue;
                run++;
                if (v.startsWith("OK")) ok++;
            }
            check(numbers(main).startsWith(expected.size() + "/" + run + "/0/" + (expected.size() - run) + "/" + ok + "/" + (run - ok) + "/N 100"), what + ": shell_main's numbers: " + numbers(main));
            check(count("select count(*) from shell_main where msg_id='" + msg + "'") == 1 && imports(main) == 1, what + ": one shell_main, imported once");
            check(retried(main).toString().equals(forgot ? "[wrong, wrong]" : "[flaky, wrong, wrong]"), what + ": shell_retry_log has the failed runs: " + retried(main));
            check(report().contains("Outcome: IMPORTED (exit 0)") && report().contains("Not tested: 0") && !report().contains("Accounting"), what + ": the report: " + line("Outcome") + ", " + line("Not tested"));
        }

        String report() throws Exception {
            return read(new File(lab, "ctp/result/shell_docker/" + msg + "/report.txt"));
        }

        String line(String start) throws Exception {
            StringBuilder b = new StringBuilder();
            for (String l : report().split("\n")) if (l.startsWith(start)) b.append(b.length() == 0 ? "" : " | ").append(l);
            return b.toString();
        }

        /** The system faults the report counts on this tester. */
        int faults(int tester) throws Exception {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("On 127\\.0\\.0\\.1:1819" + tester + ": \\d+ results?, (\\d+) system fault").matcher(report());
            return m.find() ? Integer.parseInt(m.group(1)) : -1;
        }

        /** The testers of these rows. */
        String nodes(String where) throws Exception {
            TreeSet<String> s = new TreeSet<>();
            for (String[] r : rows("select env_node from shell_items " + where + " and main_id=" + main)) s.add(r[0].replaceAll(".*@127\\.0\\.0\\.(\\d+):.*", "$1"));
            return s.toString();
        }
    }

    static Run begin(String category) throws Exception {
        return begin(category, HEALTHY);
    }

    static Run begin(String category, Map<String, String> cases, String... conf) throws Exception {
        List<String> c = new ArrayList<>(Arrays.asList("conf", "testers=" + T1 + "," + T2, "case_timeout_minutes=2", "lease_minutes=5", "infra_wait_minutes=5",
            "tester_wait_minutes=1", "runner_restart_pause_seconds=1", "extra_excludes=shell/_25_unstable shell/_qdr/eats1 shell/_qdr/eats2 shell/_qdr/holds1 shell/_qdr/holds2"));
        c.addAll(Arrays.asList(conf));
        lab(c.toArray(new String[0]));
        resetCounter();
        String msg = field(lab("send", category, build), "MSG_ID (\\S+)");
        return new Run(category, msg, cases);
    }

    static boolean finished(Run r) throws Exception {
        return one("select consume_flag from msg_sended where msg_id=?", r.msg).equals("FINISHED");
    }

    static String log(Run r) throws Exception {
        String all = read(new File(lab, log));
        int from = all.indexOf("message " + r.msg);
        return from < 0 ? "" : all.substring(from);
    }

    static boolean mailed(Run r) throws Exception {
        return read(new File(lab, "log/mail.txt")).contains(r.msg);
    }

    static String grep(String text, String what) {
        StringBuilder b = new StringBuilder();
        for (String l : text.split("\n")) if (l.contains(what)) b.append(l).append('\n');
        return b.toString();
    }

    static String last(String text) {
        String[] l = text.trim().split("\n");
        return l[l.length - 1];
    }

    // ------------------------------------------------------------------ the lab's testers

    static List<String> containers(int tester) throws Exception {
        String s = sh("docker", "ps", "-a", "--filter", "name=^qdr-lab" + tester + "_", "--format", "{{.Names}}").trim();
        return s.isEmpty() ? new ArrayList<>() : Arrays.asList(s.split("\n"));
    }

    static void removeContainers() throws Exception {
        sh("bash", "-c", "docker ps -aq --filter 'name=^qdr-lab[12]_' | xargs -r docker rm -f");
    }

    static String caseOf(String container) {
        return container.replaceAll("^qdr-lab\\d_(.*)_[^_]+$", "$1");
    }

    static int ran(String container) throws Exception {
        return asked().getOrDefault(caseOf(container), 0);
    }

    /** Waits until one of the nap cases sleeps in a container of this tester, and names the container. */
    static String napAt(int tester) throws Exception {
        String[] found = new String[1];
        waitFor("a case at work on tester " + tester, 120, () -> {
            for (String c : containers(tester)) if (caseOf(c).startsWith("nap") && ran(c) > 0) found[0] = c;
            return found[0] != null;
        });
        return found[0];
    }

    /** No case ran more often than its verdict needs. */
    static void onceEach() throws Exception {
        Map<String, Integer> expected = new TreeMap<>();
        for (Map.Entry<String, String> e : HEALTHY.entrySet()) expected.put(e.getKey(), 1 + Integer.parseInt(e.getValue().split("/")[1]));   // OK/1/...: repeated once
        check(asked().equals(expected), "no case ran more often than needed: " + asked());
    }

    static void cubrid(String command) throws Exception {
        System.out.println("        " + command + ": " + last(sh("bash", "-c", ". " + System.getProperty("cubrid.env") + "; " + command + " < /dev/null")));
    }

    static boolean up(String process) throws Exception {
        return grep(lab("status"), process + ": runs").length() > 0;
    }

    /** Builder, both testers with their usual settings, and the consumer run. */
    static void healthy() throws Exception {
        if (!up("builder")) lab("builder", "start");
        for (String n : new String[] {"1", "2"}) if (!up("tester" + n)) lab("tester", "start", n);
        if (!up("consumer")) lab("consumer", "start");
    }

    /** A scenario broke off: its run goes no further, or it would be in the way of the next one. */
    static void afresh() {
        try {
            lab("cancel");
            lab("builder", "kill");
            removeContainers();
        } catch (Exception e) {
            e.printStackTrace(System.out);
        }
    }

    /** After a scenario: nothing of it is left, and testers with other settings are gone. */
    static void repair() throws Exception {
        waitFor("no container of the lab", 60, () -> containers(1).isEmpty() && containers(2).isEmpty());
        Collection<String> usual = new ArrayList<>();
        for (int n = 1; n <= 2; n++) {
            File conf = new File(lab, "tester" + n + "/tester.conf");
            // lab.sh writes its own lines last but for those a scenario added
            if (conf.isFile() && !read(conf).trim().endsWith("regression_finish_minutes=3")) lab("tester", "stop", String.valueOf(n));
            else if (up("tester" + n)) usual.add("tester" + n);
        }
        // a tester that has just come back still clears up after its old case
        for (int i = 0; i < 40 && !caseDirs().isEmpty(); i++) Thread.sleep(500);
        String left = caseDirs();
        check(left.isEmpty(), "no case directory is left: " + left);
        if (!left.isEmpty()) {
            System.out.println(sh("bash", "-c", "for d in " + left.replace('\n', ' ') + "; do cat $d/.regression_owner; echo; find $d -printf '%TT %u %s %P\\n' | head -n 30; done;"
                + " grep -i 'remove\\|left behind' " + lab + "/log/tester[12].log | tail -n 20"));
        }
    }

    /** An empty one does not count: a tester killed just before it began with a case leaves it to the daily sweep. */
    static String caseDirs() throws Exception {
        return sh("bash", "-c", "find " + lab + "/tester[12]/work -mindepth 1 -maxdepth 1 -name 'test_*' ! -empty 2>/dev/null || true").trim();
    }
}
