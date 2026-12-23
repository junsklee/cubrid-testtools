package com.navercorp.cubridqa.builder.regression;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

/**
 * What a re-run from QAHome's failure page adds to a case: the files of a fix that is tried, and CTP's log capture,
 * which keeps the text files the case writes (docs/QAHOME_REGRESSION.md, section 11). rerun_case.sh does both inside
 * the container.
 */
public final class RerunCase {
    public static final String SCRIPT = "rerun_case.sh";
    static final String ARCHIVE = "capture.tgz";
    /** CTP keeps up to 30 MB of text a case, a few MB compressed; a larger archive does not go into the answer. */
    static final int ARCHIVE_MAX_BYTES = 8 * 1024 * 1024;

    private RerunCase() {
    }

    /** Whether the options of a case ask for any of this. */
    public static boolean wanted(JSONObject regression) {
        return regression.has("files") || regression.has("capture");
    }

    /** Puts the script and what it needs into the case's regression directory. */
    public static void install(JSONObject regression, Path out) throws IOException {
        if (!wanted(regression)) {
            return;
        }
        CaseFiles files = CaseFiles.of(regression.optJSONArray("files"));
        if (!files.isEmpty()) {
            Path fix = Files.createDirectories(out.resolve("fix"));
            StringBuilder list = new StringBuilder();
            int n = 0;
            for (Map.Entry<String, byte[]> f : files.asMap().entrySet()) {
                Files.write(fix.resolve(String.valueOf(++n)), f.getValue());
                list.append(n).append('\t').append(f.getKey()).append('\n');
            }
            Files.write(fix.resolve("list"), list.toString().getBytes(StandardCharsets.UTF_8));
        }
        RegressionOptions.Capture capture = RegressionOptions.Capture.of(regression);
        if (capture != null) {
            Files.write(out.resolve("capture.sh"), capture.script.getBytes(StandardCharsets.UTF_8));
            Files.write(out.resolve("capture.dir"), capture.dir.getBytes(StandardCharsets.UTF_8));
        }
        try (InputStream in = RerunCase.class.getResourceAsStream(SCRIPT)) {
            if (in == null) {
                throw new IOException(SCRIPT + " is not beside the tester's classes");
            }
            Files.copy(in, out.resolve(SCRIPT));
        }
    }

    /** The captured files for the answer: {tgz: base64} or {problem: why not}; null when nothing was asked or captured. */
    public static JSONObject captured(Path out) {
        Path archive = out.resolve(ARCHIVE);
        try {
            if (!Files.isRegularFile(archive)) {
                return null;
            }
            long size = Files.size(archive);
            if (size > ARCHIVE_MAX_BYTES) {
                return new JSONObject().put("problem", "the captured files are " + size + " bytes compressed (at most " + ARCHIVE_MAX_BYTES + ")");
            }
            return new JSONObject().put("tgz", Base64.getEncoder().encodeToString(Files.readAllBytes(archive)));
        } catch (IOException e) {
            return new JSONObject().put("problem", "the captured files cannot be read: " + e.getMessage());
        }
    }
}
