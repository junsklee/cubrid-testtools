package com.navercorp.cubridqa.builder.git;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * The TC pin table: for each engine commit of develop and feature/**, the testcase commits that
 * test it, on the tc-pin branch of CUBRID/cubrid as {@code <engine branch>/<VERSION>.tsv} (a header
 * row naming the columns, newest row on top). gha-ci, Jenkins and CTP regression read the same table
 * (CTP common/script/read_tc_pin; CUBRIDQA-1735), so a request that takes a pin tests an engine
 * commit with exactly the testcases those runs take for it.
 *
 * <p>The rules follow read_tc_pin: an engine commit is 7 to 40 hex and names the row whose engine
 * column starts with it; every file is read, so the engine branch need not be known; a commit that
 * names more than one row is an error.
 */
public final class TcPinTable {
    public static final String DEFAULT_URL = "https://github.com/CUBRID/cubrid.git";
    public static final String BRANCH = "tc-pin";
    private static final String LOCAL_REF = "refs/builder-tester/tc-pin";
    private static final long FETCH_TIMEOUT_SEC = 60;
    private static final int FETCH_ATTEMPTS = 3;

    /** One row of the table. */
    public static final class Row {
        public final String file;
        public final Map<String, String> columns;

        Row(String file, Map<String, String> columns) {
            this.file = file;
            this.columns = Collections.unmodifiableMap(columns);
        }

        public String engine() { return columns.getOrDefault("engine", ""); }
        public String state() { return columns.getOrDefault("state", ""); }
        public String build() { return columns.getOrDefault("build", ""); }
        public String merged() { return columns.getOrDefault("merged", ""); }
        public String pr() { return columns.getOrDefault("pr", ""); }

        /** The engine branch: the file's directory, e.g. develop or feature/package. */
        public String branch() {
            int slash = file.lastIndexOf('/');
            return slash > 0 ? file.substring(0, slash) : "";
        }

        /** The commit of a testcase repository (its column), or null when the row has none. */
        public String testcaseCommit(String repo) {
            String sha = columns.get(repo);
            return sha != null && sha.matches("[0-9a-f]{40}") ? sha : null;
        }
    }

    private final String tableCommit;
    private final List<Row> rows;

    private TcPinTable(String tableCommit, List<Row> rows) {
        this.tableCommit = tableCommit;
        this.rows = Collections.unmodifiableList(rows);
    }

    /** The commit of the tc-pin branch this table was read at ("" when parsed from text). */
    public String tableCommit() { return tableCommit; }

    public List<Row> rows() { return rows; }

    /**
     * Parses the table from its files (path -> content). Only *.tsv files are read; a file's
     * first line whose first column is "engine" names the columns.
     */
    public static TcPinTable parse(String tableCommit, Map<String, String> files) {
        List<Row> rows = new ArrayList<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            if (!file.getKey().endsWith(".tsv")) {
                continue;
            }
            String[] header = null;
            for (String line : file.getValue().split("\r?\n")) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                String[] cells = line.split("\t", -1);
                if ("engine".equals(cells[0])) {
                    header = cells;
                    continue;
                }
                if (header == null) {
                    continue;
                }
                Map<String, String> columns = new LinkedHashMap<>();
                for (int i = 0; i < header.length && i < cells.length; i++) {
                    columns.put(header[i].trim(), cells[i].trim());
                }
                rows.add(new Row(file.getKey(), columns));
            }
        }
        return new TcPinTable(tableCommit == null ? "" : tableCommit, rows);
    }

    /**
     * The row of an engine commit (7 to 40 hex), or null when the table has none.
     *
     * @throws IllegalArgumentException for a value that is not 7 to 40 hex, or one that names
     *         more than one row
     */
    public Row find(String engine) {
        String e = engine == null ? "" : engine.trim().toLowerCase();
        if (!e.matches("[0-9a-f]{7,40}")) {
            throw new IllegalArgumentException("An engine commit for the TC pin table is 7 to 40 hex: " + engine);
        }
        Row found = null;
        for (Row row : rows) {
            if (row.engine().startsWith(e)) {
                if (found != null && !found.engine().equals(row.engine())) {
                    throw new IllegalArgumentException(engine + " names more than one row of the TC pin table");
                }
                found = row;
            }
        }
        return found;
    }

    /** The oldest row of an engine branch (by its merged time), or null. */
    public Row oldest(String branch) {
        Row oldest = null;
        for (Row row : rows) {
            if (row.branch().equals(branch) && (oldest == null || row.merged().compareTo(oldest.merged()) < 0)) {
                oldest = row;
            }
        }
        return oldest;
    }

    /** The newest row of an engine branch (by its merged time), or null. */
    public Row newest(String branch) {
        Row newest = null;
        for (Row row : rows) {
            if (row.branch().equals(branch) && (newest == null || row.merged().compareTo(newest.merged()) > 0)) {
                newest = row;
            }
        }
        return newest;
    }

    /** The engine branches of the table, e.g. develop, feature/package. */
    public List<String> branches() {
        List<String> branches = new ArrayList<>();
        for (Row row : rows) {
            if (!branches.contains(row.branch())) {
                branches.add(row.branch());
            }
        }
        return branches;
    }

    /**
     * Whether a testcase branch takes pins: develop and feature/**, as CTP's prepare_tc reads the
     * table only for them (their rows hold commits of the testcases' develop line).
     */
    public static boolean pinsApplyTo(String tcBranch) {
        return "develop".equals(tcBranch) || (tcBranch != null && tcBranch.startsWith("feature/"));
    }

    // ---- reading the table from GitHub, cached briefly for every request of this Builder ----

    private static final Object LOAD_LOCK = new Object();
    private static volatile TcPinTable cached;
    private static volatile long cachedAtMs;
    private static volatile String cachedUrl;

    /**
     * The table as the tc-pin branch holds it now. A read younger than maxAgeMs is reused, so a
     * dashboard showing pins and the requests it sends do not each fetch it; a request passes 0
     * and always reads the branch afresh.
     *
     * @param cacheRepo a directory for a bare repository holding the branch (made when missing)
     */
    public static TcPinTable load(File cacheRepo, String url, long maxAgeMs, Logger log) throws IOException {
        String source = url == null || url.trim().isEmpty() ? DEFAULT_URL : url.trim();
        synchronized (LOAD_LOCK) {
            TcPinTable table = cached;
            if (table != null && source.equals(cachedUrl) && System.currentTimeMillis() - cachedAtMs <= maxAgeMs) {
                return table;
            }
            table = fetch(cacheRepo, source, log);
            cached = table;
            cachedUrl = source;
            cachedAtMs = System.currentTimeMillis();
            return table;
        }
    }

    private static TcPinTable fetch(File cacheRepo, String url, Logger log) throws IOException {
        if (!new File(cacheRepo, "HEAD").isFile()) {
            if (!cacheRepo.isDirectory() && !cacheRepo.mkdirs()) {
                throw new IOException("Cannot make " + cacheRepo);
            }
            git(cacheRepo, 30, "init", "-q", "--bare");
        }
        String failure = null;
        for (int attempt = 1; attempt <= FETCH_ATTEMPTS; attempt++) {
            try {
                // A ref of its own, not FETCH_HEAD: two requests may read the table at once
                git(cacheRepo, FETCH_TIMEOUT_SEC, "fetch", "-q", "--no-tags", "--depth", "1", url,
                    "+refs/heads/" + BRANCH + ":" + LOCAL_REF);
                failure = null;
                break;
            } catch (IOException e) {
                failure = e.getMessage();
                if (log != null) {
                    log.warning("Fetch of the TC pin table attempt " + attempt + "/" + FETCH_ATTEMPTS + " failed: " + failure);
                }
                try {
                    Thread.sleep(2000L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while reading the TC pin table", ie);
                }
            }
        }
        if (failure != null) {
            throw new IOException("Cannot read the TC pin table (" + BRANCH + " of " + url + "): " + failure);
        }
        String commit = git(cacheRepo, 30, "rev-parse", "--verify", LOCAL_REF + "^{commit}").trim();
        Map<String, String> files = new LinkedHashMap<>();
        for (String path : git(cacheRepo, 30, "ls-tree", "-r", "--name-only", LOCAL_REF).split("\n")) {
            path = path.trim();
            if (path.endsWith(".tsv")) {
                files.put(path, git(cacheRepo, 30, "show", LOCAL_REF + ":" + path));
            }
        }
        return parse(commit, files);
    }

    private static String git(File dir, long timeoutSec, String... args) throws IOException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(dir).redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            } catch (IOException ignore) {
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("git " + args[0] + " took longer than " + timeoutSec + "s");
            }
            reader.join(5000);
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted: git " + args[0], e);
        }
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        if (p.exitValue() != 0) {
            throw new IOException("git " + String.join(" ", args) + " exited " + p.exitValue() + ": " + text.trim());
        }
        return text;
    }
}
