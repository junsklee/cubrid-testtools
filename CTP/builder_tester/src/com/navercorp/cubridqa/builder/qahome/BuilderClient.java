package com.navercorp.cubridqa.builder.qahome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The runner's calls to the Builder (docs/QAHOME_REGRESSION.md, section 6): the case plan, a request,
 * its journal, the testers' health and a cancel. Also the HEAD of the package, which the runner checks
 * itself before anything is written to QAHome.
 *
 * <p>Every call either returns what the Builder said or throws an IOException: the runner then treats the
 * Builder as away, waits and asks again. Only org.json, so check_writer.sh can compile the package alone.
 */
public final class BuilderClient {
    /** The Builder answered, but with an error of its own (HTTP 4xx/5xx or status error). */
    public static final class Refused extends IOException {
        public final int code;

        Refused(int code, String message) {
            super(message);
            this.code = code;
        }

        /** The Builder will refuse it again: a bad request, not a passing trouble. */
        public boolean permanent() {
            return code >= 400 && code < 500;
        }
    }

    /** A page of a request's journal (GET /results). */
    public static final class Page {
        /** Results only, in journal order; the end entry is not among them. */
        public final List<JSONObject> entries;
        /** The journal number of each result, the same order as entries (after + 1, after + 2, ...). */
        public final List<Integer> numbers;
        /** {end, message} when this page holds the journal's last entry, else null. */
        public final JSONObject end;
        /** Ask from here next time. */
        public final int next;
        public final String state;
        public final String message;
        public final boolean more;
        /** Per tester counts while the Builder holds the request, else null. */
        public final JSONArray testers;
        /** Cases that no tester has got yet; -1: the Builder does not say. */
        public final int waiting;

        Page(List<JSONObject> entries, List<Integer> numbers, JSONObject end, int next, String state, String message,
             boolean more, JSONArray testers, int waiting) {
            this.entries = entries;
            this.numbers = numbers;
            this.end = end;
            this.next = next;
            this.state = state;
            this.message = message;
            this.more = more;
            this.testers = testers;
            this.waiting = waiting;
        }

        /** The request is over and this page reached the end of its journal (or it has none). */
        public boolean over() {
            return !more && !RUNNING.contains(state);
        }
    }

    private static final List<String> RUNNING = java.util.Arrays.asList("running", "queued");

    private final String base;
    private final int connectMs;
    private final int readMs;

    /** @param builderUrl http://host:port */
    public BuilderClient(String builderUrl, int connectMs, int readMs) {
        String b = builderUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (!b.matches("https?://[A-Za-z0-9.:_-]+")) {
            throw new IllegalArgumentException("not a Builder address (http://host:port): " + builderUrl);
        }
        this.base = b;
        this.connectMs = connectMs;
        this.readMs = readMs;
    }

    public BuilderClient(String builderUrl) {
        this(builderUrl, 10_000, 120_000);
    }

    public String url() {
        return base;
    }

    /**
     * POST /shell-plan: {run, skippedByMacro, skippedByList, tcCommit}.
     *
     * @param files a fix over the commit, as a request has it (regression.files), or null
     */
    public JSONObject plan(String tcCommit, String excludeMacro, String excludeFile, List<String> extraExcludes, JSONArray files)
            throws IOException {
        JSONObject body = new JSONObject().put("tcCommit", tcCommit).put("excludeMacro", excludeMacro)
            .put("excludeFile", excludeFile).put("extraExcludes", new JSONArray(extraExcludes));
        if (files != null) body.put("files", files);
        JSONObject p = ok(call("POST", "/shell-plan", body, readMs));
        if (!p.has("run") || !tcCommit.equals(p.optString("tcCommit"))) {
            throw new Refused(200, "/shell-plan answered without a plan of " + tcCommit + ": " + cut(p));
        }
        return p;
    }

    /**
     * POST /build: the request's taskId. A {@link Refused} that is {@link Refused#permanent} says that the
     * Builder did not take it. After any other failure it may have: send it again with the same regression.key.
     */
    public String submit(JSONObject request) throws IOException {
        JSONObject a = ok(call("POST", "/build", request, readMs));
        String status = a.optString("status");
        String id = a.optString("taskId", "");
        if (!("accepted".equals(status) || "queued".equals(status)) || id.isEmpty()) {
            throw new Refused(200, "/build did not take the request: " + cut(a));
        }
        return id;
    }

    /** GET /results: the journal after number after, waiting up to waitMs for a first entry. */
    public Page results(String taskId, int after, long waitMs) throws IOException {
        JSONObject a = call("GET", "/results?taskId=" + enc(taskId) + "&after=" + after + "&waitMs=" + waitMs, null,
            (int) Math.min(Integer.MAX_VALUE, readMs + waitMs));
        if ("error".equals(a.optString("status")) && !a.has("state")) {
            throw new Refused(a.optInt("code", 500), "/results: " + a.optString("message", cut(a)));
        }
        try {
            return page(a, taskId, after);
        } catch (JSONException e) {
            throw new IOException("/results of " + taskId + " is not as it should be (" + e.getMessage() + "): " + cut(a));
        }
    }

    private static Page page(JSONObject a, String taskId, int after) throws IOException {
        JSONArray raw = a.getJSONArray("entries");
        int next = a.getInt("next");
        List<JSONObject> entries = new ArrayList<>();
        List<Integer> numbers = new ArrayList<>();
        JSONObject end = null;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject e = raw.getJSONObject(i);
            if (e.has("end")) {
                end = e;
                continue;
            }
            entries.add(e);
            numbers.add(after + i + 1);
        }
        if (next != after + raw.length()) {
            throw new Refused(200, "/results of " + taskId + " after " + after + " gave " + raw.length() + " entries but next " + next);
        }
        return new Page(entries, numbers, end, next, a.getString("state"), a.optString("message", ""), a.optBoolean("more", false),
            a.optJSONArray("testers"), a.optInt("waiting", -1));
    }

    /** Whether the Builder leaves slow disks out where a request asks for it (quickDiskFirst), as it said with the testers' health: an older one does not. */
    volatile boolean quickDiskFirst;
    /** Whether cases wait at the Builder until a tester can start them (regression_scheduling=fleet), and not at a tester. */
    volatile boolean oneQueue;

    /** GET /testers: each node's /health, or {error} for one that does not answer. */
    public Map<String, JSONObject> testers(List<String> nodes) throws IOException {
        Map<String, JSONObject> out = new LinkedHashMap<>();
        if (nodes.isEmpty()) {
            return out;
        }
        JSONObject a = ok(call("GET", "/testers?ips=" + enc(String.join(",", nodes)), null, readMs));
        JSONObject t = a.optJSONObject("testers");
        if (t == null) {
            throw new IOException("/testers answered without testers: " + cut(a));
        }
        quickDiskFirst = a.optBoolean("quickDiskFirst");
        oneQueue = a.optBoolean("oneQueue");
        for (String n : nodes) {
            JSONObject h = t.optJSONObject(n);
            out.put(n, h != null ? h : new JSONObject().put("error", "the Builder did not ask it"));
        }
        return out;
    }

    /** POST /queue/remove: cancels a request; true when the Builder had it queued or running. */
    public boolean remove(String taskId) throws IOException {
        return remove(new JSONObject().put("taskId", taskId));
    }

    /** The same for a request whose id is not known: the one that was sent under this run and key, if it arrived. */
    public boolean removeKey(String run, String key) throws IOException {
        return remove(new JSONObject().put("run", run).put("key", key));
    }

    private boolean remove(JSONObject which) throws IOException {
        JSONObject a = call("POST", "/queue/remove", which, readMs);
        String status = a.optString("status");
        if ("error".equals(status) && a.optInt("code", 0) >= 500) {
            throw new Refused(a.optInt("code"), "/queue/remove: " + a.optString("message", cut(a)));
        }
        return status.startsWith("cancel") || "removed".equals(status) || "ok".equals(status);
    }

    /**
     * Why a tester cannot take regression cases, or null. A core setting that hides cores is not a reason:
     * the run goes on and its report says that crashes are found only through FATAL ERROR lines (section 8).
     */
    public static String testerProblem(JSONObject health) {
        if (health == null) {
            return "no answer";
        }
        if (health.has("error")) {
            return "does not answer: " + health.optString("error");
        }
        String status = health.optString("status", "");
        if (!status.isEmpty() && !"healthy".equals(status)) {
            return "says it is " + status;
        }
        JSONObject r = health.optJSONObject("regression");
        if (r == null) {
            return "runs a tester without regression support";
        }
        JSONObject disk = diskSpeed(health);
        if (disk != null && !disk.optString("problem").isEmpty()) {
            return "its disk hangs: " + disk.getString("problem");
        }
        if (!r.optBoolean("diskOk", true)) {
            return "free disk " + r.optLong("workDirFreeMb") + " MB, below " + r.optLong("diskFreeMinMb") + " MB";
        }
        return null;
    }

    /** What the tester says about the speed of its disk (regression.DiskProbe.health), or null. */
    public static JSONObject diskSpeed(JSONObject health) {
        JSONObject r = health == null ? null : health.optJSONObject("regression");
        return r == null ? null : r.optJSONObject("disk");
    }

    /** How many tests this tester takes at once now; 1 when it does not say. */
    static int places(JSONObject health) {
        JSONObject c = health.optJSONObject("concurrency");
        return Math.max(1, c == null ? 1 : c.optInt("max", 1));
    }

    /** What the report must say about a usable tester, or null: cores are not found there, or not kept. */
    public static String testerWarning(JSONObject health) {
        JSONObject r = health == null ? null : health.optJSONObject("regression");
        if (r == null) {
            return null;
        }
        List<String> w = new ArrayList<>();
        JSONObject cores = r.optJSONObject("cores");
        if (cores != null && !cores.optBoolean("ok", true)) {
            w.add("core files are not found there (" + cores.optString("problem") + "): crashes only through FATAL ERROR lines");
        }
        JSONObject archives = r.optJSONObject("crashes");
        if (archives != null && !archives.optBoolean("ok", true)) {
            w.add("crash archives are not kept there (" + archives.optString("problem") + ")");
        }
        JSONObject address = r.optJSONObject("address");
        if (address != null && !address.optString("problem").isEmpty()) {
            w.add("QAHome may not find its crash archives (" + address.getString("problem") + ")");
        }
        return w.isEmpty() ? null : String.join("; ", w);
    }

    /** HEAD of the package: null when it is there, else why not. */
    public String packageProblem(String packageUrl) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(packageUrl).openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            c.disconnect();
            return code == 200 ? null : "HTTP " + code;
        } catch (IOException | RuntimeException e) {
            return String.valueOf(e);
        }
    }

    // ------------------------------------------------------------------ plumbing

    private static JSONObject ok(JSONObject a) throws Refused {
        if ("error".equals(a.optString("status"))) {
            throw new Refused(a.optInt("code", 500), a.optString("message", cut(a)));
        }
        return a;
    }

    /** The answer as JSON; an HTTP error comes back as {status: error, code, message}. */
    private JSONObject call(String method, String path, JSONObject body, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(timeoutMs);
        try {
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            String text = in == null ? "" : read(in);
            JSONObject a;
            try {
                a = new JSONObject(text);
            } catch (JSONException e) {
                if (code < 400) {
                    throw new IOException(method + " " + path + ": not JSON: " + cut(text));
                }
                a = new JSONObject().put("status", "error").put("message", "HTTP " + code + ": " + cut(text));
            }
            if (code >= 400) {
                a.put("status", "error").put("code", code);
                if (!a.has("message")) a.put("message", "HTTP " + code);
            }
            return a;
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = i.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String cut(Object o) {
        String s = String.valueOf(o);
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    static List<String> list(JSONArray a) {
        if (a == null) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        return out;
    }
}
