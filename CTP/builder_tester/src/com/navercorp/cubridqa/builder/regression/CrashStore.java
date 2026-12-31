package com.navercorp.cubridqa.builder.regression;

import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.FileVisitResult;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The crash archives of regression runs on this tester host (docs/QAHOME_REGRESSION.md, section 8): the
 * {@code ~/ERROR_BACKUP} of the account QAHome logs in to.
 *
 * <p>A container in which CTP's check found a crash asks what to keep ({@link #ask}, through CaseCrashes). Per
 * run, the first crashes with a SUMMARY are kept as CTP keeps them; repeats keep their stacks, and the link QAHome
 * shows for them opens the first archive ({@link #finish}). Archives go after {@code keepDays}, the oldest sooner when that
 * brings the free disk space back above its floor, but none of a run that is still going ({@link #sweep}).
 * QAHome's "Analyze Failure" unpacks an archive beside it (about seven times its size); that directory goes after
 * {@code unpackedKeepHours} without use, and before any archive when the disk is short: the archive can give it again.
 * Only one this account unpacked itself is deleted, and only whole.
 *
 * <p>Only archives named in the store's own index are ever deleted: whatever else is in the directory is not
 * the store's. Everything the store needs after a restart is in {@code .regression} in that directory. Nothing
 * is created before the first regression case runs here.
 */
public final class CrashStore {
    /** The name CTP gives the directory; analyze_failure.sh of CTP looks there. */
    public static final String DIR_NAME = "ERROR_BACKUP";
    /** A run is taken for finished when none of its cases ran here for this long. */
    static final long RUN_IDLE_MS = 3 * 60 * 60_000L;
    /** An unpacked archive touched within this time may be read by a person now: it does not go for space. */
    static final long UNPACKED_BUSY_MS = 60 * 60_000L;
    /** regression_crash_unpacked_keep_hours by default: from a Friday's analysis to a Monday's report. */
    public static final int DEFAULT_UNPACKED_KEEP_HOURS = 72;
    /** The key of a crash without a core: it has no SUMMARY, its first FATAL ERROR line stands in. */
    private static final String FATAL = "FATAL ERROR";

    /** The version in it is empty when cubrid_rel gave CTP none. */
    private static final Pattern NAME = Pattern.compile("(AUTO_[A-Za-z0-9_.-]*_)([0-9]{8}_[0-9]{6})");
    /** do_save_snapshot_by_type: a failed recovery or checkdb, archived without a core. */
    private static final Pattern SNAPSHOT = Pattern.compile("AUTO_([A-Z]+(?:-[A-Z]+)*)_.*");
    private static final Pattern LINK = Pattern.compile(
        "reportShellCoreIssue\\('([^']*)', '([^']*)', '([^']*)', '([^']*)', '([^']*)', '([^']*)', '([^']*)'");

    /** Free bytes of the filesystem of a path; -1 when unknown. */
    public interface Space {
        long free(Path path);
    }

    /** A core that CTP's check gave a link: its path in the container and its SUMMARY. */
    public static final class Crash {
        public final String core;
        public final String summary;

        Crash(String core, String summary) {
            this.core = core;
            this.summary = summary;
        }
    }

    /** What a container was told, and what became of it. */
    public static final class Claim {
        public final String run;
        public final String name;
        public final boolean full;
        /** Why only the stacks are kept; empty for a full archive. */
        public final String reason;
        private final String test;
        private final List<Crash> crashes;
        private final Set<String> keys;
        private final long reservedBytes;
        private boolean released;

        Claim(String run, String test, String name, boolean full, String reason, List<Crash> crashes, Set<String> keys,
              long reservedBytes) {
            this.run = run;
            this.test = test;
            this.name = name;
            this.full = full;
            this.reason = reason;
            this.crashes = crashes;
            this.keys = keys;
            this.reservedBytes = reservedBytes;
        }
    }

    /** A kept archive (an entry of the index). */
    private static final class Kept {
        String name;
        String run;
        long at;
        boolean full;
        long bytes;
        String test;
        List<Crash> crashes = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();

        JSONObject toJson() {
            JSONArray c = new JSONArray();
            for (Crash x : crashes) c.put(new JSONObject().put("core", x.core).put("summary", x.summary));
            return new JSONObject().put("name", name).put("run", run).put("at", at).put("full", full).put("bytes", bytes)
                .put("test", test).put("crashes", c).put("keys", new JSONArray(keys));
        }

        static Kept of(JSONObject o) {
            Kept k = new Kept();
            k.name = o.getString("name");
            if (!NAME.matcher(k.name).matches()) throw new JSONException("not an archive name: " + k.name);
            k.run = o.getString("run");
            k.at = o.getLong("at");
            k.full = o.getBoolean("full");
            k.bytes = o.optLong("bytes");
            k.test = o.optString("test");
            JSONArray c = o.optJSONArray("crashes");
            for (int i = 0; c != null && i < c.length(); i++) {
                k.crashes.add(new Crash(c.getJSONObject(i).getString("core"), c.getJSONObject(i).getString("summary")));
            }
            JSONArray s = o.optJSONArray("keys");
            for (int i = 0; s != null && i < s.length(); i++) k.keys.add(s.getString(i));
            return k;
        }
    }

    private final Path dir;
    private final Path own;
    private final Path index;
    private final int keepDays;
    private final long unpackedKeepMs;
    private final long floorBytes;
    private final Space space;
    private final LongSupplier clock;
    private final Logger log;

    private final Map<String, Kept> archives = new LinkedHashMap<>();
    /** run|key -> names of the full archives being written now */
    private final Map<String, List<String>> writing = new HashMap<>();
    /** Without the store's lock: every case says when it starts that its run goes on, and must not wait for a disk. */
    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();
    /** Who deletes archives holds this and not the store's lock, for on a busy disk it takes minutes. */
    private final Object deleting = new Object();
    private final long started;
    private boolean saidTooLittle;
    private long reservedBytes;
    private volatile boolean opened;
    private boolean indexRead;
    private String problem;
    private volatile int notDeleted;
    /** Under the lock {@code deleting}: when the store first saw an unpacked archive, those not ours, those said once. */
    private final Map<String, Long> unpackedSeen = new HashMap<>();
    private final Set<String> unpackedStuck = new HashSet<>();
    private final Set<String> unpackedSaid = new HashSet<>();

    /** @param instance tells the testers of one host apart (its port): each keeps an index of its own archives */
    public CrashStore(Path errorBackup, String instance, int keepDays, long floorBytes, Logger log) {
        this(errorBackup, instance, keepDays, DEFAULT_UNPACKED_KEEP_HOURS, floorBytes, log);
    }

    /** @param unpackedKeepHours an archive unpacked by QAHome's analysis stays unpacked this long after its last use */
    public CrashStore(Path errorBackup, String instance, int keepDays, int unpackedKeepHours, long floorBytes, Logger log) {
        this(errorBackup, instance, keepDays, unpackedKeepHours, floorBytes, CrashStore::usable, System::currentTimeMillis, log);
    }

    public CrashStore(Path errorBackup, String instance, int keepDays, long floorBytes, Space space, LongSupplier clock, Logger log) {
        this(errorBackup, instance, keepDays, DEFAULT_UNPACKED_KEEP_HOURS, floorBytes, space, clock, log);
    }

    public CrashStore(Path errorBackup, String instance, int keepDays, int unpackedKeepHours, long floorBytes, Space space,
                      LongSupplier clock, Logger log) {
        this.dir = errorBackup.toAbsolutePath().normalize();
        this.own = dir.resolve(".regression");
        this.index = own.resolve("index-" + instance.replaceAll("[^A-Za-z0-9_-]", "_") + ".jsonl");
        this.keepDays = keepDays;
        this.unpackedKeepMs = unpackedKeepHours * 60 * 60_000L;
        this.floorBytes = floorBytes;
        this.space = space;
        this.clock = clock;
        this.started = clock.getAsLong();
        this.log = log;
        if (Files.exists(own)) {
            open();
        }
    }

    /** Free bytes of the nearest existing directory at or above path. */
    static long usable(Path path) {
        Path p = path;
        while (p != null && !Files.exists(p)) p = p.getParent();
        try {
            return p == null ? -1 : Files.getFileStore(p).getUsableSpace();
        } catch (IOException | SecurityException e) {
            return -1;
        }
    }

    /** The account's home directory, which is {@code ~} in CTP's text. */
    public Path home() {
        return dir.getParent();
    }

    public Path directory() {
        return dir;
    }

    /** Why archives cannot be kept here, or null. Before the first case this only looks. */
    public synchronized String problem() {
        if (opened) {
            if (problem != null || !Files.isWritable(dir) || !Files.isWritable(own.resolve("names"))) {
                open();   // repaired, or deleted under a running tester
            }
            return problem;
        }
        if (badName() != null) {
            return badName();
        }
        Path p = dir;
        while (p != null && !Files.exists(p)) p = p.getParent();
        return p != null && Files.isDirectory(p) && Files.isWritable(p) ? null : "cannot write to " + dir;
    }

    private String badName() {
        return DIR_NAME.equals(String.valueOf(dir.getFileName())) && dir.getParent() != null ? null
            : dir + " is not named " + DIR_NAME + ": CTP's analysis looks for ~/" + DIR_NAME;
    }

    private void open() {
        opened = true;
        problem = badName();
        if (problem != null) {
            return;
        }
        try {
            Files.createDirectories(own.resolve("names"));
            Files.delete(Files.createTempFile(own, "probe", null));
            Files.delete(Files.createTempFile(dir, ".probe", null));
        } catch (IOException | SecurityException e) {
            problem = "cannot write to " + dir + ": " + String.valueOf(e).replaceAll("probe\\d+", "probe");   // the same words at every look
            return;
        }
        if (indexRead) {
            return;
        }
        indexRead = true;
        if (!Files.exists(index)) {
            return;
        }
        try {
            String text = new String(Files.readAllBytes(index), StandardCharsets.UTF_8);
            boolean whole = text.isEmpty() || text.endsWith("\n");
            for (String line : text.split("\n")) {
                if (line.trim().isEmpty()) continue;
                try {
                    Kept k = Kept.of(new JSONObject(line));
                    if (Files.exists(dir.resolve(k.name + ".tar.gz"))) archives.put(k.name, k);
                    else whole = false;
                } catch (JSONException e) {
                    whole = false;
                    log.warning("Crash archives: unreadable line in " + index + " skipped");
                }
            }
            if (!whole) writeIndex();   // a cut last line would swallow the next one
        } catch (IOException e) {
            indexRead = false;
            problem = "cannot read " + index + ": " + e;
        }
    }

    // ------------------------------------------------------------------ one crash

    /** The links CTP's check wrote for the archive into a result text. */
    static List<Crash> crashes(String result, String archive) {
        List<Crash> out = new ArrayList<>();
        Matcher m = LINK.matcher(result == null ? "" : result);
        while (m.find()) {
            if (m.group(2).equals(archive)) {
                out.add(new Crash(m.group(1), summary(m.group(7))));
            }
        }
        return out;
    }

    /** The text between the outermost brackets, as QAHome takes it (ReportShellCoreIssueAction). */
    static String summary(String title) {
        int a = title.indexOf('[');
        int b = title.lastIndexOf(']');
        return (a >= 0 && b > a ? title.substring(a + 1, b) : title).trim();
    }

    /** What makes a core a repeat of another: its SUMMARY; one without a SUMMARY only repeats one of the same case. */
    private static String key(Crash c, String test) {
        return c.summary.isEmpty() ? "(no summary) in " + test : c.summary;
    }

    /** The keys of all that a crash consists of; a snapshot, too, only repeats one of the same case. */
    private static Set<String> keys(List<Crash> crashes, String result, String asked, String test) {
        Set<String> keys = new LinkedHashSet<>();
        for (Crash c : crashes) keys.add(key(c, test));
        Matcher m = SNAPSHOT.matcher(asked);
        if (m.matches()) keys.add(m.group(1) + " error in " + test);
        if (keys.isEmpty()) {
            int i = result == null ? -1 : result.indexOf("FATAL ERROR ");
            String line = i < 0 ? "" : result.substring(i, endOfLine(result, i));
            int code = line.indexOf("ERROR CODE");
            line = (code > 0 ? line.substring(0, code) : line).trim();
            keys.add(line.isEmpty() ? FATAL : line.length() > 300 ? line.substring(0, 300) : line);
        }
        return keys;
    }

    private static int endOfLine(String s, int from) {
        int e = s.indexOf('\n', from);
        return e < 0 ? s.length() : e;
    }

    /** A case of the run runs here: its archives are not deleted for space. */
    public void seen(String run) {
        if (!opened) {
            synchronized (this) {
                if (!opened) open();
            }
        }
        lastSeen.put(run, clock.getAsLong());
    }

    /**
     * What a container may keep of its crash.
     *
     * @param run    the run's id
     * @param max    full archives per SUMMARY and run
     * @param asked  the name CTP gave the archive
     * @param needKb the size of what CTP would copy
     * @param result the case's result text so far, null when there is none
     * @param work   where the container writes the archive
     * @param test   the case
     */
    public Claim ask(String run, int max, String asked, long needKb, String result, Path work, String test) {
        seen(run);
        List<Crash> crashes = crashes(result, asked);
        Set<String> keys = keys(crashes, result, asked, test);
        long need = needKb * 1024;
        long made = 0;
        while (true) {
            long wanted;
            synchronized (this) {
                String no = refused(run, max, keys);
                wanted = no == null ? floorBytes + reservedBytes + need : 0;
                if (no == null) no = noRoom(need, work);
                if (no == null || wanted <= made) {
                    String name = uniqueName(asked);
                    long reserve = no == null ? need : 0;
                    if (no == null) {
                        for (String k : keys) writing.computeIfAbsent(run + "|" + k, x -> new ArrayList<>()).add(name);
                        reservedBytes += reserve;
                    }
                    return new Claim(run, test, name, no == null, no == null ? "" : no, crashes, keys, reserve);
                }
            }
            freeSpace(wanted);   // without the lock: another crash may take the room made here, then there is more to make
            made = wanted;
        }
    }

    /** Why a crash keeps only its stacks however much room there is, or null. */
    private String refused(String run, int max, Set<String> keys) {
        String no = problem();
        if (no != null) return no;
        for (String k : keys) {
            if (complete(run, k).size() + writing(run, k).size() < max) return null;
        }
        return "the first " + max + " crashes of this run with the same SUMMARY are kept in full";
    }

    private List<String> writing(String run, String key) {
        return writing.getOrDefault(run + "|" + key, Collections.emptyList());
    }

    /** The claim's archive is no longer being written. */
    public synchronized void release(Claim c) {
        if (!c.released && c.full) {
            for (String k : c.keys) {
                writing.computeIfPresent(c.run + "|" + k, (x, names) -> {
                    names.remove(c.name);
                    return names.isEmpty() ? null : names;
                });
            }
            reservedBytes -= c.reservedBytes;
        }
        c.released = true;
    }

    /** The answer file of a claim: the mode and the name, then the text that stands in for a core not kept. */
    public synchronized String answer(Claim c) {
        StringBuilder s = new StringBuilder(c.full ? "full " : "stacks ").append(c.name).append('\n');
        if (!c.full) {
            s.append("The core file is not kept: ").append(c.reason).append(".\n");
            for (String k : c.keys) {
                List<Kept> first = complete(c.run, k);
                List<String> next = writing(c.run, k);
                String see = !first.isEmpty() ? first.get(0).name : !next.isEmpty() ? next.get(0) : null;
                if (see != null) s.append(k).append(": see ").append(see).append('\n');
            }
        }
        return s.toString();
    }

    /** Full archives of the run with this SUMMARY, oldest first. */
    private List<Kept> complete(String run, String key) {
        List<Kept> out = new ArrayList<>();
        for (Kept k : archives.values()) {
            if (k.full && k.run.equals(run) && k.keys.contains(key) && Files.exists(dir.resolve(k.name + ".tar.gz"))) out.add(k);
        }
        return out;
    }

    private String noRoom(long need, Path work) {
        long free = Math.min(known(space.free(work)), known(space.free(dir)));
        return free == Long.MAX_VALUE || free - reservedBytes - need >= floorBytes ? null
            : "no room on the disk (" + mb(free) + " MB free, the archive needs up to " + mb(need) + " MB, "
                + mb(floorBytes) + " MB must stay free)";
    }

    private static long known(long free) {
        return free < 0 ? Long.MAX_VALUE : free;
    }

    private static long mb(long bytes) {
        return bytes / (1024 * 1024);
    }

    /** CTP's name has the time to the second; containers side by side can crash in the same one. */
    private String uniqueName(String asked) {
        Matcher m = NAME.matcher(asked);
        if (!m.matches() || problem != null) {
            return asked;
        }
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd_HHmmss");
        long t;
        try {
            t = f.parse(m.group(2)).getTime();
        } catch (ParseException e) {
            return asked;
        }
        for (int i = 0; i < 3600; i++, t += 1000) {
            String name = m.group(1) + f.format(new Date(t));
            if (archives.containsKey(name) || Files.exists(dir.resolve(name)) || Files.exists(dir.resolve(name + ".tar.gz"))) {
                continue;
            }
            try {
                Files.createFile(own.resolve("names").resolve(name));   // also against another tester on this host
                return name;
            } catch (FileAlreadyExistsException e) {
                // taken
            } catch (IOException e) {
                return name;
            }
        }
        return asked;
    }

    /**
     * The container is gone: takes its archive over. Returns what the tester's answer says of the crash:
     * {@code archive}, {@code kept} (full, stacks or none), {@code reason}, {@code crashes} and, for a repeat,
     * {@code links}: where the link of a core points instead of the case's own archive.
     *
     * @param from the directory the container wrote the archive to
     * @param full whether it wrote a full archive, as far as it says; without its answer in time it keeps the stacks
     */
    public JSONObject finish(Claim c, Path from, boolean full) {
        Path file = from.resolve(c.name + ".tar.gz");
        Path part = own.resolve("names").resolve(c.name + ".part");   // what a killed tester leaves goes with the old names
        String failed = !Files.isRegularFile(file) ? "the container left no archive" + (c.reason.isEmpty() ? "" : "; " + c.reason)
            : problem();
        if (failed == null) {
            // Without the lock: from another filesystem this copies, which takes minutes for a big one
            try {
                try {
                    Files.move(file, part, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.copy(file, part, StandardCopyOption.REPLACE_EXISTING);
                    Files.delete(file);
                }
            } catch (IOException | SecurityException e) {
                failed = notMoved(c, e);
                part.toFile().delete();
            }
        }
        return finish(c, part, failed, full);
    }

    private String notMoved(Claim c, Exception e) {
        String reason = "the archive could not be moved to " + dir + ": " + e;
        log.warning("Crash archive " + c.name + ": " + reason);
        return reason;
    }

    /** @param failed why there is no part, or null */
    private synchronized JSONObject finish(Claim c, Path part, String failed, boolean full) {
        release(c);
        long now = clock.getAsLong();
        lastSeen.put(c.run, now);
        String reason = failed != null ? failed : c.reason;
        String kept = "none";
        if (failed == null) {
            try {
                Kept k = new Kept();
                k.name = c.name;
                k.run = c.run;
                k.at = now;
                k.full = c.full && full;
                k.bytes = Files.size(part);
                k.test = c.test;
                k.crashes.addAll(c.crashes);
                k.keys.addAll(c.keys);
                archives.put(k.name, k);
                try {
                    // Before the archive is there: one that no index names is never deleted
                    Files.write(index, (k.toJson() + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException e) {
                    log.warning("Crash archives: the index could not be written: " + e);
                }
                Files.move(part, dir.resolve(c.name + ".tar.gz"), StandardCopyOption.ATOMIC_MOVE);
                kept = k.full ? "full" : "stacks";
            } catch (IOException | SecurityException e) {
                archives.remove(c.name);
                reason = notMoved(c, e);
            }
        }
        JSONArray list = new JSONArray();
        for (Crash x : c.crashes) list.put(new JSONObject().put("core", x.core).put("summary", x.summary));
        JSONObject out = new JSONObject().put("archive", c.name).put("kept", kept).put("reason", reason)
            .put("keys", new JSONArray(c.keys)).put("crashes", list);
        if (!"full".equals(kept)) {
            JSONArray links = new JSONArray();
            for (Crash x : c.crashes) {
                for (Kept first : complete(c.run, key(x, c.test))) {
                    String core = coreOf(first, x);
                    if (core == null) continue;
                    links.put(new JSONObject().put("core", x.core).put("toArchive", first.name).put("toCore", core));
                    break;
                }
            }
            if (links.length() > 0) out.put("links", links);
        }
        return out;
    }

    /** The core of k that x repeats: of several with its SUMMARY the one with its name, but for the pid. */
    private static String coreOf(Kept k, Crash x) {
        String any = null;
        for (Crash c : k.crashes) {
            if (!c.summary.equals(x.summary)) continue;
            if (c.core.replaceAll("[0-9]+", "").equals(x.core.replaceAll("[0-9]+", ""))) return c.core;
            if (any == null) any = c.core;
        }
        return any;
    }

    /** The result text with the links of a repeat's cores opening the first archive ({@code links} of finish). */
    public static String relink(String result, String archive, JSONObject crash) {
        JSONArray links = crash.optJSONArray("links");
        String s = result;
        for (int i = 0; s != null && links != null && i < links.length(); i++) {
            JSONObject l = links.getJSONObject(i);
            s = s.replace("reportShellCoreIssue('" + l.getString("core") + "', '" + archive + "',",
                "reportShellCoreIssue('" + l.getString("toCore") + "', '" + l.getString("toArchive") + "',");
        }
        return s;
    }

    // ------------------------------------------------------------------ retention

    /** Deletes what is older than keepDays, and the oldest when that brings the disk back above its floor. */
    public void sweep() {
        synchronized (deleting) {
            if (!opened || problem() != null) {
                return;
            }
            notDeleted = 0;
            long now = clock.getAsLong();
            long old = now - keepDays * 24L * 60 * 60_000L;
            boolean changed = false;
            for (Kept k : kept()) {
                if (k.at < old && !going(k.run, k.at, now)) changed |= delete(k, "older than " + keepDays + " days");
            }
            try (DirectoryStream<Path> names = Files.newDirectoryStream(own.resolve("names"))) {
                for (Path n : names) {
                    if (Files.getLastModifiedTime(n).toMillis() < old) Files.delete(n);
                }
            } catch (IOException e) {
                log.fine("Crash archives: old names: " + e);
            }
            if (changed) writeIndex();
            Set<String> names = new HashSet<>();
            for (Kept k : kept()) {
                names.add(k.name);
                Path u = unpacked(k.name);
                if (u == null) {
                    forgetUnpacked(k.name);
                } else if (now - lastUse(k.name, u, now) < unpackedKeepMs) {
                    continue;
                } else if (unpackedStuck.contains(k.name)) {
                    notDeleted++;   // still there for /health, but not looked through again every few minutes
                } else {
                    deleteUnpacked(k.name, u, "not used for " + unpackedKeepMs / (60 * 60_000L) + " hours; its archive stays");
                }
            }
            unpackedSeen.keySet().retainAll(names);
            unpackedStuck.retainAll(names);
            unpackedSaid.retainAll(names);
            freeSpace(floorBytes);
            lastSeen.values().removeIf(t -> now - t > 10 * RUN_IDLE_MS);
        }
    }

    private synchronized List<Kept> kept() {
        return new ArrayList<>(archives.values());
    }

    /** Deletes the oldest archives of runs that are over until the disk has this much free space; none if all are too little. */
    private void freeSpace(long wanted) {
        synchronized (deleting) {
            long now = clock.getAsLong();
            long free = space.free(dir);
            if (free < 0 || free >= wanted) {
                saidTooLittle = false;
                return;
            }
            // First what QAHome's analysis unpacked, least lately used first: its archive can give it again. Not one
            // found within the hour: tar gives it old times, and the analysis writes in it only at its end.
            List<Object[]> folders = new ArrayList<>();
            for (Kept k : kept()) {
                Path u = unpacked(k.name);
                long used = u == null ? Long.MAX_VALUE : lastUse(k.name, u, now);
                if (now - used >= UNPACKED_BUSY_MS && !unpackedStuck.contains(k.name)) folders.add(new Object[] {k.name, u, used});
            }
            folders.sort((a, b) -> Long.compare((Long) a[2], (Long) b[2]));
            for (Object[] f : folders) {
                if (!deleteUnpacked((String) f[0], (Path) f[1], "free disk space is " + mb(free) + " MB; its archive stays")) continue;
                free = space.free(dir);
                if (free < 0 || free >= wanted) {
                    saidTooLittle = false;
                    return;
                }
            }
            List<Kept> over = new ArrayList<>();
            long bytes = 0;
            for (Kept k : kept()) {
                // after a start nobody knows which runs are going
                if (going(k.run, Math.max(k.at, started), now)) continue;
                // nor one whose unpacked archive was used within the hour: "Submit To Jira" may follow
                Path u = unpacked(k.name);
                if (u != null && now - lastUse(k.name, u, now) < UNPACKED_BUSY_MS) continue;
                over.add(k);
                bytes += k.bytes;
            }
            if (free + bytes < wanted) {
                if (!saidTooLittle) {
                    log.warning("Free disk space is " + mb(free) + " MB, " + mb(wanted) + " MB are wanted; the " + over.size()
                        + " crash archives of finished runs have only " + mb(bytes) + " MB and stay");
                }
                saidTooLittle = true;
                return;
            }
            saidTooLittle = false;
            over.sort((a, b) -> Long.compare(a.at, b.at));
            boolean changed = false;
            for (Kept k : over) {
                changed |= delete(k, "free disk space is " + mb(free) + " MB");
                free = space.free(dir);
                if (free < 0 || free >= wanted) break;
            }
            if (changed) writeIndex();
        }
    }

    /** Whether the run may still be going: a case of it ran here lately. */
    private boolean going(String run, long at, long now) {
        return now - Math.max(at, lastSeen.getOrDefault(run, 0L)) < RUN_IDLE_MS;
    }

    /** The archive, and the directory QAHome's analysis unpacked it to. */
    private boolean delete(Kept k, String why) {
        try {
            Files.deleteIfExists(dir.resolve(k.name + ".tar.gz"));
        } catch (IOException | SecurityException e) {
            notDeleted++;
            log.warning("Crash archive " + k.name + " could not be deleted: " + e);
            return false;
        }
        Path u = unpacked(k.name);
        if (u != null) deleteUnpacked(k.name, u, why);
        synchronized (this) {
            archives.remove(k.name);
        }
        log.info("Crash archive " + k.name + " deleted: " + why);
        return true;
    }

    /** The directory QAHome's analysis unpacked an archive of the index to, or null. */
    private Path unpacked(String name) {
        Path u = dir.resolve(name);
        return Files.isDirectory(u, LinkOption.NOFOLLOW_LINKS) ? u : null;
    }

    /** The last time the analysis wrote in it: its own time and that of its entries (tar gives the unpacked ones their old times). */
    private static long touched(Path u) {
        long t = 0;
        try {
            t = Files.getLastModifiedTime(u, LinkOption.NOFOLLOW_LINKS).toMillis();
            try (DirectoryStream<Path> s = Files.newDirectoryStream(u)) {
                for (Path p : s) t = Math.max(t, Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis());
            }
        } catch (IOException | SecurityException e) {
            // what could be read
        }
        return t;
    }

    /** Its last use as far as the store knows: not before it saw it first, for an unpacked archive keeps its old time. */
    private long lastUse(String name, Path u, long now) {
        return Math.max(unpackedSeen.computeIfAbsent(name, x -> now), touched(u));
    }

    /**
     * Whether all of it is this account's and can go: every entry its own, every directory open to it. The analysis
     * runs as QAHome's account; where that is not the tester's user, the files are not ours, and a directory deleted
     * in part would be worse than one left whole: analyze_failure.sh takes an existing one for unpacked and then misses
     * its core. The root setup's cron line deletes those (qahome/bin/tester_root_setup.sh).
     */
    private static boolean mine(Path u) {
        boolean[] ok = {true};
        String me = System.getProperty("user.name");
        try {
            Files.walkFileTree(u, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                    ok[0] = ours(d, me) && Files.isWritable(d) && Files.isExecutable(d) && Files.isReadable(d);
                    return ok[0] ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                    ok[0] = ours(f, me);
                    return ok[0] ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) {
                    if (e instanceof NoSuchFileException) return FileVisitResult.CONTINUE;   // gone meanwhile
                    ok[0] = false;
                    return FileVisitResult.TERMINATE;
                }
            });
        } catch (IOException | SecurityException | UnsupportedOperationException e) {
            return false;
        }
        return ok[0];
    }

    private static boolean ours(Path p, String me) throws IOException {
        try {
            return me != null && me.equals(Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName());
        } catch (NoSuchFileException e) {
            return true;   // gone meanwhile
        }
    }

    private void forgetUnpacked(String name) {
        unpackedSeen.remove(name);
        unpackedStuck.remove(name);
        unpackedSaid.remove(name);
    }

    /** The directory only, and only all of it; whether its archive stays is the caller's. */
    private boolean deleteUnpacked(String name, Path u, String why) {
        String no = null;
        if (!mine(u)) {
            no = "not all of it is this account's; the root setup's cron line deletes it";
            unpackedStuck.add(name);   // not looked through again
        } else {
            SafeIo.deleteDirectory(u.toFile());   // what fails here is tried again at the next sweep
            if (Files.exists(u, LinkOption.NOFOLLOW_LINKS)) no = "it could not be deleted";
        }
        if (no != null) {
            notDeleted++;
            if (unpackedSaid.add(name)) {   // once, not at every sweep
                log.warning("The unpacked crash archive " + u + " stays (" + why + "): " + no);
            }
            return false;
        }
        forgetUnpacked(name);
        log.info("The unpacked crash archive " + u + " deleted: " + why);
        return true;
    }

    private synchronized void writeIndex() {
        StringBuilder s = new StringBuilder();
        for (Kept k : archives.values()) s.append(k.toJson()).append('\n');
        try {
            Path tmp = own.resolve(index.getFileName() + ".tmp");   // each tester of the host has its own
            Files.write(tmp, s.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, index, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warning("Crash archives: the index could not be written: " + e);
        }
    }

    /** For the tester's /health. */
    public synchronized JSONObject health() {
        String p = problem();
        long bytes = 0;
        for (Kept k : archives.values()) bytes += k.bytes;
        long free = space.free(dir);
        return new JSONObject().put("dir", dir.toString()).put("ok", p == null).put("problem", p == null ? "" : p)
            .put("archives", archives.size()).put("mb", mb(bytes)).put("freeMb", free < 0 ? -1 : mb(free))
            .put("floorMb", mb(floorBytes)).put("notDeleted", notDeleted).put("unpackedKeepHours", unpackedKeepMs / (60 * 60_000L));
    }

    /** Names of the archives in the index, oldest first (for tests and the report). */
    public synchronized List<String> names() {
        return Collections.unmodifiableList(new ArrayList<>(archives.keySet()));
    }
}
