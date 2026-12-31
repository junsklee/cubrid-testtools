package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.CrashStore;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONObject;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The crash archives on a tester host (docs/QAHOME_REGRESSION.md, section 8): the first crashes of a SUMMARY
 * are kept in full, repeats open the first one; names are unique on the host; old archives go, and sooner when
 * the disk is short, but never a running run's and never a file the store did not make; a restart knows it all.
 */
public class CrashStoreTest {
    private static final Logger LOG = Logger.getLogger("crash-store-test");
    private static final long DAY = 24L * 3600_000;
    private static final long HOUR = 3600_000;
    private static final long GB = 1L << 30;
    private static int checks;

    private final Path home;
    private final Path dir;
    private final Path work;
    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    /** Free bytes with an empty archive directory; every archive there counts as 1 GB. */
    private final AtomicLong disk = new AtomicLong(100 * GB);
    private int asked;
    /** A deletion of the {@link #busy} store says deleted, and ends when it may go on. */
    private final Semaphore deleted = new Semaphore(0), goOn = new Semaphore(0);

    private CrashStoreTest(Path root) throws IOException {
        home = Files.createTempDirectory(root, "home");
        dir = home.resolve("ERROR_BACKUP");
        work = Files.createTempDirectory(root, "work");
    }

    public static void main(String[] args) throws Exception {
        LOG.setLevel(Level.OFF);
        Path root = Files.createTempDirectory("crash_store_test");
        try {
            new CrashStoreTest(root).firstOnesAndRepeats();
            new CrashStoreTest(root).summaries();
            new CrashStoreTest(root).snapshots();
            new CrashStoreTest(root).names();
            new CrashStoreTest(root).fullDisk();
            new CrashStoreTest(root).tooLittleToDelete();
            new CrashStoreTest(root).afterAStart();
            new CrashStoreTest(root).otherFileSystem();
            new CrashStoreTest(root).slowDeletion();
            new CrashStoreTest(root).twoNeedRoom();
            new CrashStoreTest(root).retention();
            new CrashStoreTest(root).restart();
            new CrashStoreTest(root).lostArchives();
            new CrashStoreTest(root).unusable();
            new CrashStoreTest(root).twoTesters();
            new CrashStoreTest(root).unpacked();
            new CrashStoreTest(root).unpackedForSpace();
            new CrashStoreTest(root).unpackedNotOurs();
        } finally {
            SafeIo.deleteDirectory(root.toFile());
        }
        System.out.println("CrashStoreTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ helpers

    private CrashStore store() {
        return store("8090");
    }

    private CrashStore store(String instance) {
        return store(instance, LOG);
    }

    private CrashStore store(String instance, Logger log) {
        return new CrashStore(dir, instance, 15, 20 * GB, p -> disk.get() - archives().size() * GB, now::get, log);
    }

    /** One on a busy disk, where an archive takes its time to go. */
    private CrashStore busy() {
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) {
                if (!r.getMessage().contains(" deleted: ")) return;
                deleted.release();
                goOn.acquireUninterruptibly();
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        return store("8090", log);
    }

    private List<String> archives() {
        List<String> out = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.tar.gz")) {
                for (Path p : s) out.add(p.getFileName().toString());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static String link(String core, String archive, String summary) {
        return "<!--HTMLESCAPESTART--><a class=SHELLCORE href=\"javascript:reportShellCoreIssue('" + core + "', '" + archive
            + "', '10.0.0.7', '22', 'qa', '11.5.0.2856-1b26459', 'SUMMARY: [" + summary
            + "] ' ) \"><i><font color=red>REPORT ISSUE FOR BELOW CRASH</font></i></a><!--HTMLESCAPEEND-->\n";
    }

    private static String result(String archive, String... coreAndSummary) {
        StringBuilder s = new StringBuilder("x-1 : OK\n : NOK found core file on host 10.0.0.7(/home/qa/ERROR_BACKUP/" + archive + ")\n");
        for (int i = 0; i < coreAndSummary.length; i += 2) s.append(link(coreAndSummary[i], archive, coreAndSummary[i + 1]));
        return s.toString();
    }

    private static final class Case {
        String test = "shell/_01/x/cases/x.sh";
        String name;
        String text;
        CrashStore.Claim claim;
        JSONObject crash;
    }

    /** A case that crashed: what its container asks. */
    private Case crash(CrashStore store, String run, String... coreAndSummary) {
        return crash(new Case(), store, run, coreAndSummary);
    }

    private Case crash(Case c, CrashStore store, String run, String... coreAndSummary) {
        c.name = String.format("AUTO_11.5.0.2856-1b26459_20261224_10%02d%02d", asked / 60, asked % 60);
        asked++;
        c.text = result(c.name, coreAndSummary);
        ask(store, run, c);
        return c;
    }

    private void ask(CrashStore store, String run, Case c) {
        c.claim = store.ask(run, 3, c.name, 5 * 1024 * 1024, c.text, work, c.test);
        c.text = c.text.replace(c.name, c.claim.name);
    }

    /** Its container wrote the archive and is gone. */
    private Case done(CrashStore store, Case c) throws IOException {
        archive(work, c.claim.name);
        return gone(store, c);
    }

    /** 1 GB by its size, nothing on the disk. */
    private static void archive(Path dir, String name) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(dir.resolve(name + ".tar.gz").toFile(), "rw")) {
            f.setLength(GB);
        }
    }

    private Case gone(CrashStore store, Case c) {
        c.crash = store.finish(c.claim, work, true);
        c.text = CrashStore.relink(c.text, c.claim.name, c.crash);
        return c;
    }

    // ------------------------------------------------------------------ checks

    private void firstOnesAndRepeats() throws Exception {
        CrashStore s = store();
        check(!Files.exists(dir), "nothing is created before a regression case runs");
        check(s.problem() == null && s.health().getBoolean("ok"), "but it says it can keep archives");
        s.sweep();
        check(!Files.exists(dir), "not by a sweep either");

        Case a = crash(s, "run-1", "/opt/cubrid/core.1", "cub_server f() at a.c:1");
        Case b = crash(s, "run-1", "/opt/cubrid/core.2", "cub_server f() at a.c:1");
        Case c = crash(s, "run-1", "/opt/cubrid/core.3", "cub_server f() at a.c:1");
        check(a.claim.full && b.claim.full && c.claim.full, "the first three are kept in full");
        check(s.answer(a.claim).equals("full " + a.name + "\n"), "the answer: " + s.answer(a.claim));
        Case early = crash(s, "run-1", "/opt/cubrid/core.4", "cub_server f() at a.c:1");
        check(!early.claim.full && s.answer(early.claim).contains("cub_server f() at a.c:1: see " + a.name),
            "a fourth keeps its stacks although none of them is complete: " + s.answer(early.claim));
        done(s, early);
        check(!early.crash.has("links") && early.text.contains("'/opt/cubrid/core.4', '" + early.name + "'"),
            "its link opens its own stacks until there is a complete archive: " + early.crash);
        Case other = crash(s, "run-2", "/opt/cubrid/core.9", "cub_server f() at a.c:1");
        check(other.claim.full, "another run counts for itself");

        done(s, b);
        check(b.crash.getString("kept").equals("full") && !b.crash.has("links"), "kept in full: " + b.crash);
        check(Files.exists(dir.resolve(b.name + ".tar.gz")) && !Files.exists(work.resolve(b.name + ".tar.gz")), "moved to ~/ERROR_BACKUP");
        Case d = crash(s, "run-1", "/opt/cubrid/core.4", "cub_server f() at a.c:1");
        check(!d.claim.full, "then a repeat keeps its stacks");
        String answer = s.answer(d.claim);
        check(answer.startsWith("stacks " + d.name + "\n") && answer.contains("The core file is not kept: the first 3 crashes")
            && answer.contains("cub_server f() at a.c:1: see " + b.name), "its answer says where a core is: " + answer);
        done(s, d);
        check(d.crash.getString("kept").equals("stacks") && d.crash.getString("reason").contains("same SUMMARY"), "stacks: " + d.crash);
        check(d.text.contains("reportShellCoreIssue('/opt/cubrid/core.2', '" + b.name + "', '10.0.0.7', '22', 'qa'"),
            "its link opens the first complete archive, with that archive's core: " + d.text);
        check(d.text.contains("(/home/qa/ERROR_BACKUP/" + d.name + ")"), "the text names its own archive");
        done(s, a);
        done(s, c);
        Case e = done(s, crash(s, "run-1", "/opt/cubrid/core.5", "cub_server f() at a.c:1"));
        check(e.text.contains("'/opt/cubrid/core.2', '" + b.name + "'"), "a later repeat opens the same one");
        check(s.health().getInt("archives") == 6, "six archives: " + s.health());

        // The answer came too late: the container kept its stacks
        Case late = crash(s, "run-3", "/opt/cubrid/core.1", "g()");
        Files.write(work.resolve(late.claim.name + ".tar.gz"), new byte[1]);
        late.crash = s.finish(late.claim, work, false);
        check(late.claim.full && late.crash.getString("kept").equals("stacks"), "what was archived counts, not what was allowed: " + late.crash);
        for (int i = 0; i < 3; i++) check(crash(s, "run-3", "/opt/cubrid/core.1", "g()").claim.full, "so three more are kept in full");
    }

    /** CTP also archives a failed server start or checkdb inside a case, without a core or a link. */
    private void snapshots() throws Exception {
        CrashStore s = store();
        for (int i = 0; i < 5; i++) {
            CrashStore.Claim c = s.ask("r", 3, "AUTO_SERVER-START_11.5.0.2856-1b26459_20261224_10000" + i, 1, "x-1 : OK\n", work, "shell/a.sh");
            check(c.full == i < 3, "a snapshot of one case, number " + i);
            Files.write(work.resolve(c.name + ".tar.gz"), new byte[1]);
            JSONObject o = s.finish(c, work, true);
            check(o.getJSONArray("keys").getString(0).equals("SERVER-START error in shell/a.sh") && !o.has("links"), "its key: " + o);
        }
        check(s.ask("r", 3, "AUTO_SERVER-START_11.5.0.2856-1b26459_20261224_100009", 1, null, work, "shell/b.sh").full, "another case's is no repeat");
        check(s.ask("r", 3, "AUTO_CHECKDB_11.5.0.2856-1b26459_20261224_100009", 1, null, work, "shell/a.sh").full, "nor another kind");
    }

    private void summaries() throws Exception {
        CrashStore s = store();
        for (int i = 0; i < 3; i++) done(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
        Case both = crash(s, "r", "/opt/cubrid/core.7", "f()", "/opt/cubrid/core.8", "g()");
        check(both.claim.full, "a crash with a new SUMMARY beside a known one is kept");
        done(s, both);
        Case g = crash(s, "r", "/tmp/x/core.8", "g()");
        check(g.claim.full, "g() has two to go");
        done(s, g);
        done(s, crash(s, "r", "/tmp/x/core.8", "g()"));
        Case repeat = done(s, crash(s, "r", "/opt/cubrid/core.1", "f()", "/opt/cubrid/core.2", "g()"));
        check("stacks".equals(repeat.crash.getString("kept")), "both known: stacks");
        check(repeat.text.contains("'/opt/cubrid/core.8', '" + both.name + "'"), "each link opens a crash of its own SUMMARY: " + repeat.text);
        check(repeat.crash.getJSONArray("links").length() == 2, "two links: " + repeat.crash);

        // Brackets in the SUMMARY, an empty one, and fatal errors without a core
        Case odd = done(s, crash(s, "r", "/opt/cubrid/core.1", "a[1] at b[2].c"));
        check(odd.crash.getJSONArray("crashes").getJSONObject(0).getString("summary").equals("a[1] at b[2].c"), "outermost brackets: " + odd.crash);
        Case empty = done(s, crash(s, "r", "/opt/cubrid/core.1", ""));
        check(empty.crash.getJSONArray("keys").getString(0).equals("(no summary) in shell/_01/x/cases/x.sh"), "no summary: " + empty.crash);
        // Files named core* that are no cores, too: a repeat only within its case, and each opens its own counterpart
        String[] files = {"/w/core.12", "", "/w/coredb_createdb.err", "", "/w/coredb_deletedb.err", ""};
        for (int i = 0; i < 4; i++) {
            Case other = new Case();
            other.test = "shell/_01/y/cases/y.sh";
            done(s, crash(other, s, "r", files));
            check("full".equals(other.crash.getString("kept")) == i < 3, "no summary, another case, run " + i + ": " + other.crash);
            if (i == 3) {
                check(other.text.contains("'/w/coredb_deletedb.err', 'AUTO_") && other.text.contains("'/w/coredb_createdb.err', 'AUTO_")
                    && !other.text.contains("', '" + other.claim.name + "'"), "each link opens the same file of the case's first archive: " + other.text);
            }
        }
        for (int i = 0; i < 4; i++) {
            Case fatal = new Case();
            fatal.name = "AUTO_11.5.0.2856-1b26459_20261224_11000" + i;
            fatal.text = " : NOK found fatal error on host 10.0.0.7(/home/qa/ERROR_BACKUP/" + fatal.name + ")\n== /opt/cubrid/log/server/a_" + i
                + ".err ==\nTime: 12/24/26 10:00:0" + i + ".123 - FATAL ERROR *** file ../../src/x.c, line 42 ERROR CODE = -90, Tran = " + i + "\n== end ==\n";
            ask(s, "r", fatal);
            check(fatal.claim.full == i < 3, "fatal error " + i + ": counted by its file and line");
            done(s, fatal);
            check(fatal.crash.getJSONArray("keys").getString(0).equals("FATAL ERROR *** file ../../src/x.c, line 42"), "key: " + fatal.crash);
        }
    }

    private void names() throws Exception {
        CrashStore s = store();
        s.seen("r");
        Files.createDirectories(dir);
        Files.write(dir.resolve("AUTO_11.5.0.2856-1b26459_20261224_100000.tar.gz"), new byte[1]);
        Files.createDirectories(dir.resolve("AUTO_11.5.0.2856-1b26459_20261224_100001"));
        Case a = crash(s, "r", "/opt/cubrid/core.1", "f()");
        check(a.claim.name.equals("AUTO_11.5.0.2856-1b26459_20261224_100002"), "taken names are passed over: " + a.claim.name);
        asked = 0;
        Case b = crash(s, "r", "/opt/cubrid/core.1", "f()");
        check(b.claim.name.equals("AUTO_11.5.0.2856-1b26459_20261224_100003"), "also one still being written: " + b.claim.name);
        asked = 59 * 60 + 59;
        s.release(crash(s, "r", "/opt/cubrid/core.1", "g()").claim);
        asked = 59 * 60 + 59;
        Case c = crash(s, "r", "/opt/cubrid/core.1", "g()");
        check(c.claim.name.equals("AUTO_11.5.0.2856-1b26459_20261224_110000"), "over the hour: " + c.claim.name);
        CrashStore.Claim noVersion = s.ask("r", 3, "AUTO__20261224_120000", 1, null, work, "t");
        check(noVersion.name.equals("AUTO__20261224_120000") && s.ask("r", 3, "AUTO__20261224_120000", 1, null, work, "t").name.equals("AUTO__20261224_120001"),
            "without a version in it, too");
        archive(work, noVersion.name);
        check(s.finish(noVersion, work, true).getString("kept").equals("full") && store().names().contains(noVersion.name), "and a new process knows it");
        CrashStore.Claim odd = s.ask("r", 3, "AUTO__x", 1, result("AUTO__x", "/a/core.1", "h()"), work, "t");
        check(odd.name.equals("AUTO__x"), "a name without a time stays");
        check(archives().contains("AUTO_11.5.0.2856-1b26459_20261224_100000.tar.gz"), "nothing overwritten");
    }

    private void fullDisk() throws Exception {
        CrashStore s = store();
        Case old1 = done(s, crash(s, "old", "/opt/cubrid/core.1", "f()"));
        now.addAndGet(60_000);
        Case old2 = done(s, crash(s, "old", "/opt/cubrid/core.1", "g()"));
        now.addAndGet(4 * HOUR);
        Case going = done(s, crash(s, "going", "/opt/cubrid/core.1", "f()"));
        // 5 GB to archive, 20 GB to stay free: with 27 GB (24 beside three archives) one old archive has to go
        disk.set(27 * GB);
        Case a = crash(s, "going", "/opt/cubrid/core.1", "g()");
        check(a.claim.full && !archives().contains(old1.name + ".tar.gz") && archives().contains(old2.name + ".tar.gz"),
            "the oldest archive of a run that is over makes room: " + archives());
        // what is being written counts although it is not on the disk yet
        Case b = crash(s, "going", "/opt/cubrid/core.1", "h()");
        check(!b.claim.full && b.claim.reason.contains("no room on the disk"), "no room for a second one: " + b.claim.reason);
        check(archives().contains(old2.name + ".tar.gz") && archives().contains(going.name + ".tar.gz"), "a running run's archives stay: " + archives());
        done(s, a);
        done(s, b);
        check(b.crash.getString("kept").equals("stacks") && !b.crash.has("links"), "stacks, and no first archive to open: " + b.crash);
        check(b.text.contains("'/opt/cubrid/core.1', '" + b.claim.name + "'"), "its link stays on its own archive");
        disk.set(23 * GB);
        s.sweep();
        check(archives().size() == 3 && !archives().contains(old2.name + ".tar.gz"), "below the floor the finished run's last one goes: " + archives());
        disk.set(20 * GB);
        s.sweep();
        check(archives().size() == 3, "a running run keeps its archives: " + archives());
        now.addAndGet(4 * HOUR);
        s.sweep();
        check(archives().isEmpty(), "a finished one does not: " + archives());
        disk.set(500 * GB);
        Case c = crash(s, "going", "/opt/cubrid/core.1", "f()");
        check(c.claim.full, "nothing left of the first ones: the next is a first one");
    }

    /** Deleting for space makes sense only where it reaches the floor: a suite takes more than all archives have. */
    private void tooLittleToDelete() throws Exception {
        List<String> said = new ArrayList<>();
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { if (r.getLevel() == Level.WARNING) said.add(r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        CrashStore s = new CrashStore(dir, "8090", 15, 20 * GB, p -> disk.get() - archives().size() * GB, now::get, log);
        for (int i = 0; i < 4; i++) done(s, crash(s, "old", "/opt/cubrid/core.1", "f" + i + "()"));
        now.addAndGet(4 * HOUR);
        done(s, crash(s, "going", "/opt/cubrid/core.1", "f()"));
        disk.set(20 * GB);   // 15 free, 19 with the four gone
        for (int i = 0; i < 3; i++) s.sweep();
        check(archives().size() == 5, "nothing goes when all of it is too little: " + archives());
        check(said.size() == 1 && said.get(0).equals("Free disk space is 15360 MB, 20480 MB are wanted; the 4 crash archives of finished runs have only 4096 MB and stay"),
            "said once: " + said);
        Case a = crash(s, "going", "/opt/cubrid/core.1", "g()");
        check(!a.claim.full && a.claim.reason.contains("no room on the disk") && archives().size() == 5, "nor for a new one: " + a.claim.reason);
        disk.set(23 * GB);   // 18 free: two are enough
        s.sweep();
        check(archives().size() == 3 && said.size() == 1, "as many go as it takes: " + archives());
        disk.set(5 * GB);
        s.sweep();
        check(said.size() == 2, "short again: said again");
        now.addAndGet(16 * DAY);
        s.sweep();
        check(archives().isEmpty(), "old ones go all the same");
    }

    /** A new tester process does not know which runs are going. */
    private void afterAStart() throws Exception {
        CrashStore s = store();
        done(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
        now.addAndGet(4 * HOUR);
        s.seen("r");
        CrashStore again = store();
        disk.set(20 * GB);
        again.sweep();
        now.addAndGet(2 * HOUR);
        again.sweep();
        check(archives().size() == 1, "nothing goes for space in the first 3 hours");
        now.addAndGet(HOUR + 1);
        again.sweep();
        check(archives().isEmpty(), "then it does");
    }

    /** On a busy disk an archive takes minutes to go: no case that starts waits for it, nor /health, nor a crash that needs no room. */
    private void slowDeletion() throws Exception {
        CrashStore s = busy();
        Case old = done(s, crash(s, "old", "/opt/cubrid/core.1", "f()"));
        now.addAndGet(16 * DAY);
        Case over = done(s, crash(s, "over", "/opt/cubrid/core.1", "f()"));
        now.addAndGet(4 * HOUR);
        Case more = done(s, crash(s, "over", "/opt/cubrid/core.1", "g()"));
        now.addAndGet(4 * HOUR);
        Case needs = new Case();
        Object[][] deletions = {
            {old, "too old", (Runnable) s::sweep, 100 * GB},
            {over, "too little space", (Runnable) s::sweep, 21 * GB},
            {more, "a crash needs its room", (Runnable) () -> crash(needs, s, "new", "/opt/cubrid/core.1", "k()"), 27 * GB}};
        for (Object[] d : deletions) {
            Case goes = (Case) d[0];
            disk.set((Long) d[3]);
            Thread deletes = new Thread((Runnable) d[2]);
            deletes.setDaemon(true);
            deletes.start();
            check(deleted.tryAcquire(20, TimeUnit.SECONDS), d[1] + ": one goes");
            disk.set(100 * GB);
            Case crash = new Case();
            Thread others = new Thread(() -> {
                s.seen("another");
                s.health();
                try {
                    done(s, crash(crash, s, "another", "/opt/cubrid/core.1", "f()"));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            others.setDaemon(true);
            others.start();
            others.join(20_000);
            check(!others.isAlive() && crash.crash.getString("kept").equals("full"), d[1] + ": nobody waits");
            goOn.release();
            deletes.join();
            check(!archives().contains(goes.name + ".tar.gz") && !s.names().contains(goes.name) && s.names().contains(crash.claim.name)
                && store().names().equals(s.names()), d[1] + ": it is gone, and the index knows what is there: " + s.names());
        }
        check(needs.claim.full, "a crash that made room for itself has it");
    }

    /** Two crashes find the disk full at the same time: old archives go for both, not only for the one that is first. */
    private void twoNeedRoom() throws Exception {
        CrashStore s = busy();
        for (int i = 0; i < 12; i++) done(s, crash(s, "over", "/opt/cubrid/core.1", "f" + i + "()"));
        now.addAndGet(4 * HOUR);
        disk.set(33 * GB);
        Case one = new Case(), two = new Case();
        Thread first = new Thread(() -> crash(one, s, "new", "/opt/cubrid/core.1", "g()"));
        Thread second = new Thread(() -> crash(two, s, "new", "/opt/cubrid/core.1", "h()"));
        first.setDaemon(true);
        second.setDaemon(true);
        first.start();
        check(deleted.tryAcquire(20, TimeUnit.SECONDS), "two need room: one makes it");
        second.start();
        for (int i = 0; i < 2000 && second.getState() != Thread.State.BLOCKED; i++) Thread.sleep(10);
        check(second.getState() == Thread.State.BLOCKED, "two need room: the other one waits for that");
        goOn.release(12);
        first.join();
        second.join();
        check(one.claim.full && two.claim.full, "two need room: both have it: " + one.claim.reason + two.claim.reason);
        check(archives().size() == 3, "two need room: no more goes than that takes: " + archives());
    }

    /** From another filesystem an archive is copied; the tester's /health does not wait for that. */
    private void otherFileSystem() throws Exception {
        Path shm = Paths.get("/dev/shm");
        if (!Files.isWritable(shm) || Files.getFileStore(shm).equals(Files.getFileStore(home))) {
            System.out.println("CrashStoreTest: no second filesystem here, skipped");
            return;
        }
        Path far = Files.createTempDirectory(shm, "crash_store_test");
        try {
            CrashStore s = store();
            Case a = crash(s, "r", "/opt/cubrid/core.1", "f()");
            try (RandomAccessFile f = new RandomAccessFile(far.resolve(a.claim.name + ".tar.gz").toFile(), "rw")) {
                f.setLength(100L << 20);
            }
            Thread t = new Thread(() -> a.crash = s.finish(a.claim, far, true));
            t.start();
            int asked = 0;
            while (t.isAlive()) {
                s.health();
                if (t.isAlive()) asked++;
            }
            t.join();
            check(a.crash.getString("kept").equals("full") && Files.size(dir.resolve(a.name + ".tar.gz")) == 100L << 20, "copied: " + a.crash);
            check(asked > 5, "/health answers meanwhile: " + asked + " times");
            check(!Files.exists(far.resolve(a.name + ".tar.gz")) && dir.resolve(".regression/names").toFile().list((d, n) -> n.endsWith(".part")).length == 0, "nothing else is left");
        } finally {
            SafeIo.deleteDirectory(far.toFile());
        }
    }

    private void retention() throws Exception {
        CrashStore s = store();
        Files.createDirectories(dir);
        Path others = dir.resolve("AUTO_10.2.0.8797-77f8cd7_20250101_000000.tar.gz");
        Files.write(others, new byte[1]);
        Files.setLastModifiedTime(others, java.nio.file.attribute.FileTime.fromMillis(now.get() - 700 * DAY));
        Case a = done(s, crash(s, "r1", "/opt/cubrid/core.1", "f()"));
        Files.createDirectories(dir.resolve(a.name).resolve("CUBRID"));
        Files.write(dir.resolve(a.name).resolve("CUBRID/core.1"), new byte[10]);
        now.addAndGet(14 * DAY);
        s.sweep();
        check(s.names().equals(Arrays.asList(a.name)), "14 days: kept");
        Case b = done(s, crash(s, "r2", "/opt/cubrid/core.1", "f()"));
        now.addAndGet(DAY + 1);
        s.sweep();
        check(s.names().equals(Arrays.asList(b.name)) && !Files.exists(dir.resolve(a.name)), "after 15 days it goes, with what QAHome's analysis unpacked");
        check(Files.exists(others), "a file the store did not make is not the store's to delete");
        check(store().names().equals(Arrays.asList(b.name)), "the index is rewritten");
        now.addAndGet(100 * DAY);
        s.sweep();
        check(s.names().isEmpty() && archives().size() == 1, "all of its own: " + archives());
        // someone removed an archive by hand
        Case c = done(s, crash(s, "r3", "/opt/cubrid/core.1", "f()"));
        Files.delete(dir.resolve(c.name + ".tar.gz"));
        now.addAndGet(16 * DAY);
        s.sweep();
        check(s.names().isEmpty(), "a missing archive is no error");
    }

    private void restart() throws Exception {
        CrashStore s = store();
        Case first = done(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
        done(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
        CrashStore again = store();
        check(again.names().size() == 2, "a new tester process knows the archives: " + again.names());
        done(again, crash(again, "r", "/opt/cubrid/core.1", "f()"));
        Case repeat = done(again, crash(again, "r", "/opt/cubrid/core.6", "f()"));
        check("stacks".equals(repeat.crash.getString("kept")) && repeat.text.contains("'" + first.name + "'"), "and goes on counting: " + repeat.crash);
        // a line cut by a full disk or a crash
        Files.write(dir.resolve(".regression/index-8090.jsonl"), "{\"name\":\"AUTO_x".getBytes(StandardCharsets.UTF_8),
            java.nio.file.StandardOpenOption.APPEND);
        check(store().names().size() == 4 && store().problem() == null, "a cut last line is passed over");
        CrashStore third = store();
        done(third, crash(third, "r", "/opt/cubrid/core.1", "k()"));
        check(store().names().size() == 5, "and does not swallow the next one: " + store().names());

        // the archive cannot be put in its place, or the tester stops just before that: its line is there, the archive is not
        Case stopped = crash(third, "r2", "/opt/cubrid/core.1", "f()");
        Files.createDirectories(dir.resolve(stopped.claim.name + ".tar.gz/in the way"));
        done(third, stopped);
        check(stopped.crash.getString("kept").equals("none") && third.names().size() == 5, "not kept: " + stopped.crash);
        check(new String(Files.readAllBytes(dir.resolve(".regression/index-8090.jsonl")), StandardCharsets.UTF_8).contains(stopped.claim.name),
            "the index knows an archive before it is there");
        SafeIo.deleteDirectory(dir.resolve(stopped.claim.name + ".tar.gz").toFile());
        check(store().names().size() == 5 && !store().names().contains(stopped.claim.name), "and a new process forgets one that is not");
    }

    private void lostArchives() throws Exception {
        CrashStore s = store();
        for (int i = 0; i < 3; i++) {
            Case dead = gone(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
            check(dead.crash.getString("kept").equals("none") && dead.crash.getString("reason").contains("left no archive"), "none: " + dead.crash);
        }
        Case next = crash(s, "r", "/opt/cubrid/core.1", "f()");
        check(next.claim.full, "containers that died do not use up the first ones");
        s.release(next.claim);
        s.release(next.claim);
        for (int i = 0; i < 3; i++) check(crash(s, "r", "/opt/cubrid/core.1", "f()").claim.full, "released twice counts once");
        check(!crash(s, "r", "/opt/cubrid/core.1", "f()").claim.full, "three are being written");

        Case ok = done(s, crash(s, "r2", "/opt/cubrid/core.1", "f()"));
        done(s, crash(s, "r2", "/opt/cubrid/core.1", "f()"));
        done(s, crash(s, "r2", "/opt/cubrid/core.1", "f()"));
        Case dead = gone(s, crash(s, "r2", "/opt/cubrid/core.3", "f()"));
        check(dead.crash.getString("kept").equals("none") && dead.text.contains("'/opt/cubrid/core.1', '" + ok.name + "'"),
            "a repeat without its archive still opens the first one: " + dead.crash);
    }

    private void unusable() throws Exception {
        CrashStore wrong = new CrashStore(home.resolve("crashes"), "1", 15, GB, p -> 100 * GB, now::get, LOG);
        check(wrong.problem().contains("not named ERROR_BACKUP"), "the directory's name matters to CTP: " + wrong.problem());
        check(!wrong.health().getBoolean("ok") && wrong.health().getString("problem").contains("ERROR_BACKUP"), "and /health says so");
        Files.write(dir, new byte[1]);   // a file in the directory's place
        CrashStore s = store();
        check(s.problem() != null, "a file in its place: " + s.problem());
        Case a = crash(s, "r", "/opt/cubrid/core.1", "f()");
        check(a.claim != null && !a.claim.full && a.claim.name.equals(a.name), "a crash there keeps CTP's name");
        done(s, a);
        check(a.crash.getString("kept").equals("none") && a.crash.getString("reason").contains("ERROR_BACKUP"), "and says why it is not kept: " + a.crash);
        s.sweep();
        Files.delete(dir);
        check(s.problem() == null, "repaired without a restart: " + s.problem());
        Case b = done(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
        check(b.crash.getString("kept").equals("full"), "and used again: " + b.crash);

        SafeIo.deleteDirectory(dir.toFile());   // somebody makes room by hand
        check(s.problem() == null && Files.isDirectory(dir), "deleted under a running tester, it is made again: " + s.problem());
        SafeIo.deleteDirectory(dir.toFile());
        for (int i = 0; i < 3; i++) {
            Case c = done(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
            check(c.crash.getString("kept").equals("full"), "crash " + i + " after that is kept, and the archives that are gone do not count: " + c.crash);
        }
        dir.toFile().setWritable(false);
        check(System.getProperty("user.name").equals("root") || s.problem().contains("cannot write to " + dir), "without the right to write: " + s.problem());
        check(String.valueOf(s.problem()).equals(String.valueOf(s.problem())), "in the same words each time: " + s.problem());
        dir.toFile().setWritable(true);
        check(s.problem() == null, "with it again: " + s.problem());
    }

    private void twoTesters() throws Exception {
        CrashStore a = store("8090");
        CrashStore b = store("8093");
        Case x = crash(a, "r", "/opt/cubrid/core.1", "f()");
        asked = 0;
        Case y = crash(b, "r", "/opt/cubrid/core.1", "f()");
        check(!x.claim.name.equals(y.claim.name), "two testers on a host never give one name twice: " + x.claim.name + " " + y.claim.name);
        done(a, x);
        done(b, y);
        now.addAndGet(16 * DAY);
        a.sweep();
        check(archives().equals(Arrays.asList(y.claim.name + ".tar.gz")), "each cleans up its own: " + archives());
        b.sweep();
        check(archives().isEmpty(), "both have");
    }

    // ------------------------------------------------------------------ unpacked by QAHome's analysis (F240)

    /** Free bytes where each archive is 1 GB and each unpacked one 7 GB, as a debug build's 424 MB gave 3.1 GB. */
    private CrashStore unpackedStore(Logger log) {
        return new CrashStore(dir, "8090", 15, 72, 20 * GB, p -> disk.get() - archives().size() * GB - unpackedDirs().size() * 7 * GB, now::get, log);
    }

    private List<String> unpackedDirs() {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "AUTO_*")) {
            for (Path p : s) if (Files.isDirectory(p)) out.add(p.getFileName().toString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    /** What analyze_failure.sh leaves: the archive's files with their old times, and its JSON written at the analysis. */
    private Path unpack(String name, long unpackedAt, long analysedAt) throws IOException {
        Path u = Files.createDirectories(dir.resolve(name));
        Path db = Files.createDirectories(u.resolve("CUBRID/databases"));
        try (RandomAccessFile f = new RandomAccessFile(u.resolve("core.1647").toFile(), "rw")) {
            f.setLength(7 * GB);
        }
        Files.write(db.resolve("db_lgat"), "x".getBytes(StandardCharsets.UTF_8));
        for (Path p : new Path[] {db.resolve("db_lgat"), db, u.resolve("CUBRID"), u.resolve("core.1647")}) {
            Files.setLastModifiedTime(p, FileTime.fromMillis(unpackedAt));
        }
        if (analysedAt > 0) analysed(u, analysedAt);
        else Files.setLastModifiedTime(u, FileTime.fromMillis(unpackedAt));
        return u;
    }

    private static void analysed(Path u, long at) throws IOException {
        Path json = u.resolve(u.getFileName() + "_CORE1647_CREATE.json");
        Files.write(json, "{}".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(json, FileTime.fromMillis(at));
        Files.setLastModifiedTime(u, FileTime.fromMillis(at));
    }

    /** It goes 72 hours after its last use; the archive stays; nothing the index does not name. */
    private void unpacked() throws Exception {
        CrashStore s = unpackedStore(LOG);
        Case a = done(s, crash(s, "r1", "/opt/cubrid/core.1", "f()"));
        Path u = unpack(a.claim.name, now.get() - DAY, now.get());
        Path foreign = unpack("AUTO_11.5.0.2856-1b26459_20240101_000000", now.get() - 30 * DAY, now.get() - 30 * DAY);
        s.sweep();
        check(Files.isDirectory(u), "an archive just analysed stays unpacked");
        now.addAndGet(71 * HOUR);
        s.sweep();
        check(Files.isDirectory(u), "for 71 hours");
        analysed(u, now.get());
        now.addAndGet(71 * HOUR);
        s.sweep();
        check(Files.isDirectory(u), "analysed again: 72 hours from its last use, not from the first");
        now.addAndGet(HOUR + 1);
        s.sweep();
        check(!Files.exists(u) && archives().contains(a.claim.name + ".tar.gz") && s.names().contains(a.claim.name),
            "then it goes and its archive stays: " + archives() + " " + unpackedDirs());
        check(Files.isDirectory(foreign), "never one whose archive the index does not name");
        Path again = unpack(a.claim.name, now.get() - 10 * DAY, 0);
        s.sweep();
        now.addAndGet(71 * HOUR);
        s.sweep();
        check(Files.isDirectory(again), "unpacked with old times and not analysed: 72 hours from when the store saw it");
        now.addAndGet(HOUR + 1);
        s.sweep();
        check(!Files.exists(again), "then it goes");
        now.addAndGet(16 * DAY);
        Path last = unpack(a.claim.name, now.get(), now.get());
        s.sweep();
        check(archives().isEmpty() && !Files.exists(last) && Files.isDirectory(foreign), "an old archive goes with its unpacked directory however new");
    }

    /** A short disk loses what was unpacked first, but not what a person may read now, nor an archive whose unpacked one that is. */
    private void unpackedForSpace() throws Exception {
        CrashStore s = unpackedStore(LOG);
        Case a = done(s, crash(s, "going", "/opt/cubrid/core.1", "f()"));
        now.addAndGet(HOUR);
        Case b = done(s, crash(s, "going", "/opt/cubrid/core.1", "g()"));
        Path ua = unpack(a.claim.name, now.get() - 2 * DAY, now.get() - 2 * HOUR);
        Path ub = unpack(b.claim.name, now.get() - 2 * DAY, now.get() - 2 * HOUR);
        disk.set(30 * GB);   // 14 free, 21 without one unpacked
        s.sweep();
        check(Files.isDirectory(ua) && Files.isDirectory(ub) && archives().size() == 2,
            "one found just now stays within the hour although its times are old (tar gives them, the analysis writes at its end): " + unpackedDirs());
        now.addAndGet(HOUR / 2);
        analysed(ub, now.get());
        now.addAndGet(HOUR / 2 + 1);
        s.sweep();
        check(!Files.exists(ua) && Files.isDirectory(ub) && archives().size() == 2,
            "then the one not used for an hour goes, before any archive, even of a running run; not the one read half an hour ago: " + archives() + " " + unpackedDirs());
        disk.set(26 * GB);   // 17 free
        s.sweep();
        check(Files.isDirectory(ub) && archives().size() == 2, "nor a running run's archive: " + archives());
        now.addAndGet(4 * HOUR);
        analysed(ub, now.get());
        disk.set(27 * GB);   // 18 free: both archives would be enough, the one without b's is not
        s.sweep();
        check(Files.isDirectory(ub) && archives().size() == 2, "an archive whose unpacked one was used within the hour stays too (a report may follow): " + archives());
        now.addAndGet(HOUR + 1);
        s.sweep();
        check(!Files.exists(ub) && archives().size() == 2, "an hour later the unpacked one goes first, and that is enough: " + archives());
    }

    /** Unpacked by QAHome's account: the store takes all of it or nothing, and says so once. */
    private void unpackedNotOurs() throws Exception {
        List<String> said = new ArrayList<>();
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { if (r.getLevel() == Level.WARNING) said.add(r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        CrashStore s = unpackedStore(log);
        Case a = done(s, crash(s, "r", "/opt/cubrid/core.1", "f()"));
        Path u = unpack(a.claim.name, now.get() - DAY, now.get());
        Path db = u.resolve("CUBRID/databases");
        db.toFile().setWritable(false);
        try {
            if (Files.isWritable(db)) {
                System.out.println("CrashStoreTest: unpackedNotOurs skipped (this account writes to read-only directories)");
                return;
            }
            s.sweep();
            now.addAndGet(73 * HOUR);
            for (int i = 0; i < 3; i++) s.sweep();
            check(Files.exists(u.resolve(a.claim.name + "_CORE1647_CREATE.json")) && Files.exists(u.resolve("core.1647")) && Files.exists(db.resolve("db_lgat")),
                "a directory this account may not delete all of stays whole");
            check(said.size() == 1 && said.get(0).contains("not all of it is this account's") && s.health().getInt("notDeleted") > 0, "said once: " + said);
            disk.set(25 * GB);
            s.sweep();
            check(Files.isDirectory(u) && archives().size() == 1, "nor for space, and its bytes do not count: " + archives());
            now.addAndGet(16 * DAY);
            s.sweep();
            check(archives().isEmpty() && Files.exists(u.resolve("core.1647")), "its archive goes when old, the directory stays whole for the cron line");
        } finally {
            db.toFile().setWritable(true);
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
        checks++;
    }
}
