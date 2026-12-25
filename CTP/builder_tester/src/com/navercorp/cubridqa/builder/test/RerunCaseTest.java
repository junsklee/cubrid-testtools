package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.regression.CaseFiles;
import com.navercorp.cubridqa.builder.regression.RegressionOptions;
import com.navercorp.cubridqa.builder.regression.RegressionScript;
import com.navercorp.cubridqa.builder.regression.RerunCase;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * What a re-run from QAHome's failure page adds to a case: the files of a fix and CTP's log capture. The checks of
 * both, their way to the tester, and rerun_case.sh by bash with a stand-in case and capture script.
 */
public class RerunCaseTest {
    private static final String TOKEN = "0123456789abcdef";
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("rerun-case");
        try {
            files();
            options();
            script(root.resolve("a"));
            fixNotInPlace(root.resolve("b"));
            captured(root.resolve("c"));
        } finally {
            new ProcessBuilder("rm", "-rf", root.toString()).start().waitFor();
        }
        System.out.println("RerunCaseTest: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------ the files of a fix

    static JSONObject file(String path, byte[] data) throws Exception {
        StringBuilder sum = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) sum.append(String.format("%02x", b));
        return new JSONObject().put("path", path).put("sha256", sum.toString()).put("data", Base64.getEncoder().encodeToString(data));
    }

    static JSONObject file(String path, String text) throws Exception {
        return file(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void files() throws Exception {
        check(CaseFiles.of(null).isEmpty() && CaseFiles.of(new JSONArray()).isEmpty(), "no files");
        byte[] binary = new byte[256];
        for (int i = 0; i < 256; i++) binary[i] = (byte) i;
        JSONArray two = new JSONArray().put(file("shell/a/cases/a.sh", "#!/bin/bash\n")).put(file("shell/a/cases/a.dat", binary));
        CaseFiles f = CaseFiles.of(two);
        check(f.asMap().keySet().toString().equals("[shell/a/cases/a.sh, shell/a/cases/a.dat]")
            && Arrays.equals(f.asMap().get("shell/a/cases/a.dat"), binary), "every byte comes through, in the order given");
        check(f.toJson().similar(two), "and goes on as it came");

        for (String path : new String[] {"", "/etc/passwd", "../x", "a/../b", "a/./b", "a//b", "a/", ".git/config", "a/.git/x", "-a", "a b", "a'b",
            "a$b", "a\nb", "a\tb", "\u00e4"}) {
            check(refused(new JSONArray().put(file(path, "x"))), "the path '" + path + "' is refused");
        }
        for (String path : new String[] {"a", "shell/x..y/.hidden", "a/b@1+2=3,4~5-6"}) {
            check(!refused(new JSONArray().put(file(path, "x"))), "the path '" + path + "' is fine");
        }
        check(refused(new JSONArray().put(file("a", "x").put("sha256", "00"))), "a wrong checksum is refused");
        check(refused(new JSONArray().put(file("a", "x").put("data", "%%%"))), "so is garbled data");
        check(refused(new JSONArray().put("a")), "and something that is no file");
        check(refused(new JSONArray().put(file("a", "x")).put(file("a", "y"))), "and a path that is there twice");
        JSONArray many = new JSONArray();
        for (int i = 0; i < CaseFiles.MAX_FILES; i++) many.put(file("f" + i, "x"));
        check(!refused(many) && refused(new JSONArray(many.toString()).put(file("one_more", "x"))), "at most " + CaseFiles.MAX_FILES + " files");
        check(!refused(new JSONArray().put(file("a", new byte[CaseFiles.MAX_FILE_BYTES])))
            && refused(new JSONArray().put(file("a", new byte[CaseFiles.MAX_FILE_BYTES + 1]))), "a file's size has its limit");
        JSONArray large = new JSONArray();
        for (int i = 0; i < 4; i++) large.put(file("f" + i, new byte[CaseFiles.MAX_FILE_BYTES]));
        check(!refused(large) && refused(large.put(file("one_more", "x"))), "and all of them together");
    }

    private static boolean refused(JSONArray files) {
        try {
            CaseFiles.of(files);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    // ------------------------------------------------------------------ the request's options

    private static JSONObject request() {
        return new JSONObject("{'officialBuilds':['11.5.0.3390-d0cfb4d'],'regression':{'run':'rerun_7_0a1b2c3d',"
            + "'packageUrl':'http://store/CUBRID-11.5.0.3390-d0cfb4d-Linux.x86_64.tar.gz'}}");
    }

    private static void options() throws Exception {
        JSONObject plain = RegressionOptions.of(request()).forTester("shell/a.sh");
        check(!plain.has("files") && !plain.has("capture") && !RerunCase.wanted(plain), "a daily run asks for neither");
        JSONObject r = request();
        JSONObject capture = new JSONObject().put("dir", "ctp_rerun_work/batch_7").put("script", "echo capture\n");
        r.getJSONObject("regression").put("files", new JSONArray().put(file("shell/a/cases/a.sh", "x"))).put("capture", capture);
        JSONObject t = RegressionOptions.of(r).forTester("shell/a.sh");
        check(t.getJSONArray("files").similar(r.getJSONObject("regression").getJSONArray("files")) && t.getJSONObject("capture").similar(capture)
            && RerunCase.wanted(t), "files and capture reach the tester");
        r.getJSONObject("regression").getJSONArray("files").getJSONObject(0).put("sha256", "0");
        check(optionsRefused(r), "a garbled file is refused with the request");
        for (String dir : new String[] {"", "/tmp/x", "../x", "a/../b", "a b", "$(id)", "a\"b", "a/b/c/d/e"}) {
            r = request();
            r.getJSONObject("regression").put("capture", new JSONObject().put("dir", dir).put("script", "x"));
            check(optionsRefused(r), "capture.dir '" + dir + "' is refused");
        }
        r = request();
        r.getJSONObject("regression").put("capture", new JSONObject().put("dir", "a").put("script", " "));
        check(optionsRefused(r), "a capture without a script is refused");
    }

    private static boolean optionsRefused(JSONObject request) {
        try {
            RegressionOptions.of(request);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    // ------------------------------------------------------------------ in the container

    /** A container's directories below ws, a case that writes a log, removes it and leaves another file. */
    private static JSONObject workspace(Path ws, String... files) throws Exception {
        Path cases = ws.resolve("tc/shell/_01/x/cases");
        Files.createDirectories(cases);
        Files.createDirectories(ws.resolve("CTP/shell/init_path"));
        Files.createDirectories(ws.resolve("home"));
        Files.createDirectories(ws.resolve("regression"));
        write(cases.resolve("x.sh"), "echo first line is here\necho line $LINENO: $(cat helper.txt)\necho gone > gone.log\nrm gone.log\n"
            + "echo left > left.log\necho 'x-1 : OK' >> x.result\n");
        cases.resolve("x.sh").toFile().setExecutable(true);
        write(cases.resolve("helper.txt"), "old helper");
        // what crash_check.sh would do: the after-case check
        write(ws.resolve("regression/crash_check.sh"), "exit 0\n");
        JSONArray list = new JSONArray();
        for (int i = 0; i < files.length; i += 2) list.put(file(files[i], files[i + 1]));
        // a stand-in for CTP's capture script: it keeps what rm removes, and at the end what is left
        String capture = "d=$HOME/ctp_rerun_work/batch_7/capture/$(pwd | tr / _); mkdir -p \"$d/files\"; pwd > \"$d/case_dir\"\n"
            + "rm() { cp \"$@\" \"$d/files/\"; command rm \"$@\"; }\n"
            + "trap 'cp left.log \"$d/files/\"' EXIT\n";
        JSONObject o = new JSONObject().put("capture", new JSONObject().put("dir", "ctp_rerun_work/batch_7").put("script", capture));
        if (files.length > 0) o.put("files", list);
        return o;
    }

    private static String run(Path ws, int[] exit) throws Exception {
        String s = "export TESTCASE_ROOT=" + ws.resolve("tc") + " TESTCASE_DIR=" + ws.resolve("tc/shell/_01/x/cases")
            + " init_path=" + ws.resolve("CTP/shell/init_path") + "\n"
            + RegressionScript.body("x.sh", TOKEN, null).replace("/workspace", ws.toString());
        write(ws.resolve("run.sh"), s);
        ProcessBuilder pb = new ProcessBuilder("bash", ws.resolve("run.sh").toString()).redirectErrorStream(true);
        pb.environment().put("HOME", ws.resolve("home").toString());
        Process p = pb.start();
        p.getOutputStream().close();
        String out = text(p.getInputStream());
        check(p.waitFor(60, TimeUnit.SECONDS), "the script ends");
        exit[0] = p.exitValue();
        return out;
    }

    private static void script(Path ws) throws Exception {
        JSONObject o = workspace(ws, "shell/_01/x/cases/helper.txt", "new helper", "shell/_01/y/cases/y.sh", "echo a new case\n");
        RerunCase.install(o, ws.resolve("regression"));
        int[] exit = new int[1];
        String out = run(ws, exit);
        check(exit[0] == 0, "the script ends well: " + out);
        check(out.contains("first line is here") && out.contains("line 2: new helper"),
            "the case ran with the fix's file, and its lines have their numbers: " + out);
        check("echo a new case\n".equals(text(ws.resolve("tc/shell/_01/y/cases/y.sh"))), "a new file is there too");
        Path script = ws.resolve("tc/shell/_01/x/cases/x.sh");
        check(text(script).startsWith("[ -f \"$HOME/ctp_rerun_work/batch_7/capture.sh\" ] && . \"$HOME/ctp_rerun_work/batch_7/capture.sh\"; echo first line")
            && Files.isExecutable(script), "the case sources the capture script as with CTP: " + text(script));
        JSONObject c = RerunCase.captured(ws.resolve("regression"));
        check(c != null && c.has("tgz"), "the captured files come back: " + c);
        Path to = Files.createDirectories(ws.resolve("unpacked"));
        Files.write(to.resolve("c.tgz"), Base64.getDecoder().decode(c.getString("tgz")));
        check(new ProcessBuilder("tar", "xzf", "c.tgz").directory(to.toFile()).start().waitFor() == 0, "as an archive");
        Path kept = to.resolve("capture/" + (ws + "/tc/shell/_01/x/cases").replace('/', '_'));
        check(text(kept.resolve("files/gone.log")).equals("gone\n") && text(kept.resolve("files/left.log")).equals("left\n")
            && text(kept.resolve("case_dir")).trim().equals(ws + "/tc/shell/_01/x/cases"), "what the case removed and what it left are in it");

        // without a capture: only the fix; the case's script stays as it is
        Path ws2 = ws.resolveSibling("a2");
        JSONObject o2 = workspace(ws2, "shell/_01/x/cases/helper.txt", "new helper");
        o2.remove("capture");
        RerunCase.install(o2, ws2.resolve("regression"));
        String out2 = run(ws2, exit);
        check(exit[0] == 0 && out2.contains("line 2: new helper") && text(ws2.resolve("tc/shell/_01/x/cases/x.sh")).startsWith("echo first"),
            "a fix without capture: " + out2);
        check(RerunCase.captured(ws2.resolve("regression")) == null, "nothing captured");
        // neither: nothing is installed
        Path ws3 = ws.resolveSibling("a3");
        workspace(ws3);
        RerunCase.install(new JSONObject(), ws3.resolve("regression"));
        String out3 = run(ws3, exit);
        check(exit[0] == 0 && out3.contains("line 2: old helper") && !Files.exists(ws3.resolve("regression/" + RerunCase.SCRIPT)),
            "a daily run has none of it: " + out3);
    }

    /** A fix that cannot be written: the case must not run, or its result would say something about the old files. */
    private static void fixNotInPlace(Path ws) throws Exception {
        JSONObject o = workspace(ws, "shell/_01/x/cases/helper.txt/below_a_file", "x");
        RerunCase.install(o, ws.resolve("regression"));
        int[] exit = new int[1];
        String out = run(ws, exit);
        check(exit[0] == 3 && out.contains("cannot write the fix file shell/_01/x/cases/helper.txt/below_a_file") && !out.contains("first line"),
            "the case does not run: " + exit[0] + " " + out);
    }

    private static void captured(Path out) throws Exception {
        Files.createDirectories(out);
        check(RerunCase.captured(out) == null, "no archive");
        Path archive = out.resolve("capture.tgz");
        Files.write(archive, new byte[8 * 1024 * 1024]);
        check(RerunCase.captured(out).has("tgz"), "up to 8 MB go into the answer");
        Files.write(archive, new byte[8 * 1024 * 1024 + 1]);
        JSONObject c = RerunCase.captured(out);
        check(!c.has("tgz") && c.getString("problem").contains("8388609 bytes"), "more does not, and the answer says so: " + c);
    }

    // ------------------------------------------------------------------ plumbing

    private static void write(Path file, String text) throws Exception {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static String text(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("WRONG: " + what);
        checks++;
    }
}
