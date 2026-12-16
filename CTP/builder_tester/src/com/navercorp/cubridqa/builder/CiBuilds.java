package com.navercorp.cubridqa.builder;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Packages the CUBRID GHA CI publishes for the commits it builds, used instead of building a
 * commit when one exists. CI's gha-ci.yml ("4. Publish") stores, per commit and mode,
 * &lt;store&gt;/&lt;ns&gt;/&lt;40-char sha&gt;/&lt;mode&gt;/CUBRID.tar.gz (a tar of /home/CUBRID, everything under
 * CUBRID/) next to build.meta (sha=, mode=, ns=, run_id=, built_at=, recipe=). The develop
 * namespace holds develop pushes (the squash-merge commits) for about 30 days, pr the heads of PRs
 * CI ran on (forks included) for about 9 days; many commits have none.
 *
 * <p>Release packages are RelWithDebInfo builds, as the Builder's. CI's debug packages are
 * optdebug builds (-O2 with asserts and every !NDEBUG path on; cubrid_rel says "optdebug build"),
 * not the Builder's -O0 debug: the per-commit record says which binary ran.
 *
 * <p>A package is untrusted data until checked: build.meta must name the commit and mode, and the
 * downloaded archive must hold only paths under CUBRID/, links that stay inside it, cubrid_rel, and
 * CUBRID/.gha-ci-build.meta naming the same commit and mode. Nothing in it is run on the Builder.
 */
public final class CiBuilds {
    public static final String DEFAULT_STORE_URL = "http://192.168.1.48:30080/builds/";
    public static final List<String> DEFAULT_NAMESPACES = Collections.unmodifiableList(java.util.Arrays.asList("develop", "pr"));
    /** Request field: whether to use CI packages (auto, only or off). */
    public static final String REQUEST_FIELD = "ciBuilds";
    /** Use a CI package when one passes the checks, otherwise build the commit. */
    public static final String AUTO = "auto";
    /** Use CI packages only: a commit without one fails as a failed build does. */
    public static final String ONLY = "only";
    /** Always build. */
    public static final String OFF = "off";
    /** Packages are well under 1 GB (about 410 MB release, 430 MB debug). */
    public static final long DEFAULT_MAX_BYTES = 2L * 1024 * 1024 * 1024;
    /** The checksum file CI puts inside the package. */
    static final String EMBEDDED_META = "CUBRID/.gha-ci-build.meta";
    static final String CUBRID_REL = "CUBRID/bin/cubrid_rel";

    private static final Pattern FULL_SHA = Pattern.compile("^[0-9a-f]{40}$");
    private static final Pattern NAMESPACE = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$");
    private static final int META_MAX_BYTES = 16 * 1024;
    /** Guards against an archive that would fill a tester's disk: CUBRID unpacks to about 1.5 GB. */
    private static final long MAX_UNPACKED_BYTES = 16L * 1024 * 1024 * 1024;
    private static final int MAX_ENTRIES = 200_000;

    private CiBuilds() {}

    /** auto, only or off; null or blank is the default. Throws IllegalArgumentException otherwise. */
    public static String parseMode(Object raw, String dflt) {
        if (raw == null || JSONObject.NULL.equals(raw) || String.valueOf(raw).trim().isEmpty()) {
            return dflt;
        }
        String v = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if (AUTO.equals(v) || ONLY.equals(v) || OFF.equals(v)) {
            return v;
        }
        throw new IllegalArgumentException("'" + REQUEST_FIELD + "' must be auto, only or off (got '" + raw + "')");
    }

    public static boolean isFullSha(String sha) {
        return sha != null && FULL_SHA.matcher(sha).matches();
    }

    public static boolean isValidNamespace(String ns) {
        return ns != null && NAMESPACE.matcher(ns).matches();
    }

    /** The CI mode of a Builder buildType: release or debug (CI's optdebug); null when CI publishes none. */
    public static String modeOf(String buildType) {
        String t = buildType == null ? "" : buildType.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty() || "release".equals(t)) {
            return "release";
        }
        return "debug".equals(t) ? "debug" : null;
    }

    public static String metaUrl(String storeUrl, String ns, String sha, String mode) {
        return storeUrl + ns + "/" + sha + "/" + mode + "/build.meta";
    }

    public static String packageUrl(String storeUrl, String ns, String sha, String mode) {
        return storeUrl + ns + "/" + sha + "/" + mode + "/CUBRID.tar.gz";
    }

    /** key=value lines, as build.meta has them; later keys win, other lines are ignored. */
    public static Map<String, String> parseMeta(String text) {
        Map<String, String> meta = new LinkedHashMap<>();
        if (text == null) {
            return meta;
        }
        for (String line : text.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                meta.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        return meta;
    }

    /** Null when meta names sha and mode, otherwise what is wrong. */
    static String metaMismatch(Map<String, String> meta, String sha, String mode) {
        if (!sha.equals(meta.get("sha"))) {
            return "sha=" + meta.get("sha") + ", not " + sha;
        }
        if (!mode.equals(meta.get("mode"))) {
            return "mode=" + meta.get("mode") + ", not " + mode;
        }
        return null;
    }

    /** A package build.meta vouches for. */
    public static final class Package {
        public final String namespace;
        public final String sha;
        public final String mode;
        public final String url;
        public final Map<String, String> meta;

        Package(String namespace, String sha, String mode, String url, Map<String, String> meta) {
            this.namespace = namespace;
            this.sha = sha;
            this.mode = mode;
            this.url = url;
            this.meta = Collections.unmodifiableMap(new LinkedHashMap<>(meta));
        }

        public String runId() {
            return meta.getOrDefault("run_id", "");
        }

        /** built_at as an ISO time, or as given when it is not epoch seconds. */
        public String builtAt() {
            String raw = meta.getOrDefault("built_at", "");
            try {
                return Instant.ofEpochSecond(Long.parseLong(raw)).toString();
            } catch (NumberFormatException e) {
                return raw;
            }
        }

        /** What the per-commit record and the build log say about this package. */
        public JSONObject describe() {
            return new JSONObject()
                .put("source", "ci")
                .put("namespace", namespace)
                .put("mode", mode)
                .put("binary", "debug".equals(mode) ? "optdebug" : "release")
                .put("runId", runId())
                .put("runAttempt", meta.getOrDefault("run_attempt", ""))
                .put("builtAt", builtAt())
                .put("recipe", meta.getOrDefault("recipe", ""))
                .put("package", url);
        }
    }

    /** The outcome of a lookup: the package, or why none can be used (one reason per namespace). */
    public static final class Lookup {
        public final Package pkg;
        public final List<String> reasons;

        Lookup(Package pkg, List<String> reasons) {
            this.pkg = pkg;
            this.reasons = Collections.unmodifiableList(reasons);
        }

        public String reason() {
            return reasons.isEmpty() ? "no namespace configured" : String.join("; ", reasons);
        }
    }

    /**
     * The first namespace whose build.meta names sha and mode. A namespace that does not answer, has
     * no package, or vouches for another commit or mode is passed over with its reason.
     */
    public static Lookup find(String storeUrl, List<String> namespaces, String sha, String mode, int timeoutMs) {
        List<String> reasons = new ArrayList<>();
        if (!isFullSha(sha)) {
            reasons.add("not a full 40-character commit sha: " + sha);
            return new Lookup(null, reasons);
        }
        if (mode == null) {
            reasons.add("CI publishes release and debug packages only");
            return new Lookup(null, reasons);
        }
        for (String ns : namespaces) {
            if (!isValidNamespace(ns)) {
                reasons.add(ns + ": not a namespace name");
                continue;
            }
            String url = metaUrl(storeUrl, ns, sha, mode);
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setInstanceFollowRedirects(false);
                int code = conn.getResponseCode();
                if (code == 404) {
                    reasons.add(ns + ": no package");
                    continue;
                }
                if (code != 200) {
                    reasons.add(ns + ": HTTP " + code + " for build.meta");
                    continue;
                }
                String text;
                try (InputStream in = conn.getInputStream()) {
                    text = new String(readAtMost(in, META_MAX_BYTES), StandardCharsets.UTF_8);
                }
                Map<String, String> meta = parseMeta(text);
                String mismatch = metaMismatch(meta, sha, mode);
                if (mismatch != null) {
                    reasons.add(ns + ": build.meta has " + mismatch);
                    continue;
                }
                return new Lookup(new Package(ns, sha, mode, packageUrl(storeUrl, ns, sha, mode), meta), reasons);
            } catch (IOException e) {
                reasons.add(ns + ": " + describe(e));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return new Lookup(null, reasons);
    }

    /**
     * Downloads pkg to dest through dest.part, refusing more than maxBytes, a short body, or a body
     * that would leave less than reserveBytes free. Returns the bytes written. dest is only created
     * once the whole body arrived; checking it is the caller's next step.
     */
    public static long download(Package pkg, File dest, long maxBytes, long reserveBytes, int timeoutMs,
                                BooleanSupplier cancelled) throws IOException {
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        HttpURLConnection conn = (HttpURLConnection) new URL(pkg.url).openConnection();
        try {
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(Math.max(timeoutMs, 60_000));
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP " + code + " for " + pkg.url);
            }
            long length = conn.getContentLengthLong();
            if (length > maxBytes) {
                throw new IOException("package is " + length + " bytes, over the " + maxBytes + "-byte limit");
            }
            long usable = dest.getParentFile().getUsableSpace();
            long needed = (length > 0 ? length : maxBytes) + reserveBytes;
            if (usable < needed) {
                throw new IOException("not enough disk space in " + dest.getParent() + ": " + usable
                    + " bytes free, " + needed + " needed");
            }
            long written = 0;
            try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) {
                    written += n;
                    if (written > maxBytes) {
                        throw new IOException("package exceeds the " + maxBytes + "-byte limit");
                    }
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        throw new IOException("cancelled");
                    }
                    out.write(buf, 0, n);
                }
            }
            if (length >= 0 && written != length) {
                throw new IOException("received " + written + " of " + length + " bytes");
            }
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return written;
        } finally {
            conn.disconnect();
            Files.deleteIfExists(part.toPath());
        }
    }

    /**
     * Null when archive is a CI package of sha and mode that is safe to unpack, otherwise why not.
     * Reads the whole archive once, which also checks the gzip CRC.
     */
    public static String verifyArchive(File archive, String sha, String mode) {
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(archive), 1 << 16), 1 << 16)) {
            String embedded = null;
            boolean hasCubridRel = false;
            byte[] header = new byte[512];
            String longName = null;
            String longLink = null;
            Map<String, String> pax = Collections.emptyMap();
            int entries = 0;
            long unpacked = 0;
            while (true) {
                if (!readBlock(in, header)) {
                    return "archive ends without its end marker";
                }
                if (isZero(header)) {
                    break;
                }
                if (!checksumOk(header)) {
                    return "not a tar archive (bad header checksum after " + entries + " entries)";
                }
                char type = (char) header[156];
                long size = parseSize(header);
                String name = longName != null ? longName : pax.getOrDefault("path", headerName(header));
                String link = longLink != null ? longLink : pax.getOrDefault("linkpath", cString(header, 157, 100));
                if (pax.containsKey("size")) {
                    size = Long.parseLong(pax.get("size"));
                }
                if (size < 0) {
                    return "entry with a negative size";
                }
                if (type == 'L' || type == 'K' || type == 'x') {
                    if (size > 64 * 1024) {
                        return "oversized extended header";
                    }
                    byte[] data = readData(in, size);
                    if (type == 'L') {
                        longName = cString(data, 0, data.length);
                    } else if (type == 'K') {
                        longLink = cString(data, 0, data.length);
                    } else {
                        pax = parsePax(data);
                    }
                    continue;
                }
                if (type == 'g') {
                    Map<String, String> global = parsePax(readData(in, size));
                    if (global.containsKey("path") || global.containsKey("linkpath")) {
                        return "global header naming paths";
                    }
                    continue;
                }
                longName = null;
                longLink = null;
                pax = Collections.emptyMap();
                if (++entries > MAX_ENTRIES) {
                    return "more than " + MAX_ENTRIES + " entries";
                }
                String path = normalizeEntry(name);
                if (path == null) {
                    return "entry outside CUBRID/: " + name;
                }
                switch (type) {
                    case '0': case '\0': case '7':
                        unpacked += size;
                        if (unpacked > MAX_UNPACKED_BYTES) {
                            return "unpacks to more than " + MAX_UNPACKED_BYTES + " bytes";
                        }
                        if (EMBEDDED_META.equals(path) && size <= META_MAX_BYTES) {
                            embedded = new String(readData(in, size), StandardCharsets.UTF_8);
                            size = -1;
                        } else if (CUBRID_REL.equals(path)) {
                            hasCubridRel = true;
                        }
                        break;
                    case '5':
                        break;
                    case '2':
                        if (!symlinkStaysInside(path, link)) {
                            return "link leaving CUBRID/: " + name + " -> " + link;
                        }
                        break;
                    case '1':
                        if (normalizeEntry(link) == null) {
                            return "hard link outside CUBRID/: " + name + " -> " + link;
                        }
                        break;
                    default:
                        return "unexpected entry type '" + type + "': " + name;
                }
                if (size >= 0) {
                    skipData(in, size);
                }
            }
            // The rest of the stream: padding, then the gzip trailer GZIPInputStream checks
            byte[] rest = new byte[1 << 16];
            while (in.read(rest) > 0) {
                // drain
            }
            if (!hasCubridRel) {
                return "no " + CUBRID_REL;
            }
            if (embedded == null) {
                return "no " + EMBEDDED_META;
            }
            String mismatch = metaMismatch(parseMeta(embedded), sha, mode);
            return mismatch == null ? null : EMBEDDED_META + " has " + mismatch;
        } catch (IOException | RuntimeException e) {
            return "unreadable archive: " + describe(e);
        }
    }

    /** The entry's path without a trailing slash when it is CUBRID or under CUBRID/, otherwise null. */
    static String normalizeEntry(String name) {
        if (name == null || name.isEmpty() || name.startsWith("/") || name.indexOf('\0') >= 0 || name.indexOf('\\') >= 0) {
            return null;
        }
        String p = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        String[] parts = p.split("/", -1);
        if (!"CUBRID".equals(parts[0])) {
            return null;
        }
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return null;
            }
        }
        return p;
    }

    /** Whether a symlink at path (under CUBRID/) pointing at target resolves inside CUBRID/. */
    static boolean symlinkStaysInside(String path, String target) {
        if (target == null || target.isEmpty() || target.startsWith("/") || target.indexOf('\0') >= 0) {
            return false;
        }
        Deque<String> stack = new ArrayDeque<>(java.util.Arrays.asList(path.split("/")));
        stack.removeLast();
        for (String part : target.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (stack.size() <= 1) {
                    return false;
                }
                stack.removeLast();
            } else {
                stack.addLast(part);
            }
        }
        return !stack.isEmpty() && "CUBRID".equals(stack.peekFirst());
    }

    private static String headerName(byte[] h) {
        String name = cString(h, 0, 100);
        // POSIX ustar ("ustar\0") splits long names into prefix/name; GNU ("ustar  ") does not
        boolean posix = h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r' && h[262] == 0;
        if (posix) {
            String prefix = cString(h, 345, 155);
            if (!prefix.isEmpty()) {
                return prefix + "/" + name;
            }
        }
        return name;
    }

    private static long parseSize(byte[] h) {
        if ((h[124] & 0x80) != 0) {
            // GNU base-256 for sizes over 8 GB
            long v = 0;
            for (int i = 125; i < 136; i++) {
                v = (v << 8) | (h[i] & 0xff);
            }
            return v;
        }
        return parseOctal(h, 124, 12);
    }

    private static long parseOctal(byte[] h, int off, int len) {
        long v = 0;
        int end = off + len;
        int i = off;
        while (i < end && (h[i] == ' ' || h[i] == 0)) {
            i++;
        }
        for (; i < end && h[i] >= '0' && h[i] <= '7'; i++) {
            v = (v << 3) + (h[i] - '0');
        }
        return v;
    }

    private static boolean checksumOk(byte[] h) {
        long stored = parseOctal(h, 148, 8);
        long sum = 0;
        for (int i = 0; i < 512; i++) {
            sum += (i >= 148 && i < 156) ? ' ' : (h[i] & 0xff);
        }
        return sum == stored;
    }

    private static Map<String, String> parsePax(byte[] data) {
        Map<String, String> out = new LinkedHashMap<>();
        String text = new String(data, StandardCharsets.UTF_8);
        int i = 0;
        while (i < text.length()) {
            int sp = text.indexOf(' ', i);
            if (sp < 0) {
                break;
            }
            int len;
            try {
                len = Integer.parseInt(text.substring(i, sp));
            } catch (NumberFormatException e) {
                break;
            }
            // len counts bytes; records are ASCII for the keys we read
            int end = Math.min(text.length(), i + len);
            String record = text.substring(sp + 1, end);
            if (record.endsWith("\n")) {
                record = record.substring(0, record.length() - 1);
            }
            int eq = record.indexOf('=');
            if (eq > 0) {
                out.put(record.substring(0, eq), record.substring(eq + 1));
            }
            if (len <= 0) {
                break;
            }
            i = end;
        }
        return out;
    }

    private static String cString(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && end < b.length && b[end] != 0) {
            end++;
        }
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean readBlock(InputStream in, byte[] block) throws IOException {
        int off = 0;
        while (off < block.length) {
            int n = in.read(block, off, block.length - off);
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        byte[] data = new byte[(int) size];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) {
                throw new EOFException("archive truncated");
            }
            off += n;
        }
        skipFully(in, padding(size));
        return data;
    }

    private static void skipData(InputStream in, long size) throws IOException {
        skipFully(in, size + padding(size));
    }

    private static long padding(long size) {
        return (512 - (size % 512)) % 512;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        byte[] buf = new byte[8192];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) {
                throw new EOFException("archive truncated");
            }
            n -= r;
        }
    }

    private static byte[] readAtMost(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) {
            if (out.size() + n > max) {
                throw new IOException("build.meta over " + max + " bytes");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String describe(Exception e) {
        return e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
    }
}
