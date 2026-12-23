package com.navercorp.cubridqa.builder.regression;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Files that replace or join those of the testcase commit for one request: the fix a QAHome user runs again
 * before it is a pull request ("Rerun Fix", docs/QAHOME_REGRESSION.md, section 11). Every container of the
 * request writes them over its own view of the checkout. The rules are CTP's (rerun_common.sh: rerun_fix_check).
 */
public final class CaseFiles {
    public static final int MAX_FILES = 20;
    public static final int MAX_FILE_BYTES = 512 * 1024;
    public static final int MAX_TOTAL_BYTES = 2 * 1024 * 1024;
    public static final CaseFiles NONE = new CaseFiles(Collections.<String, byte[]>emptyMap());

    /** path in the repository -> content, in the order given */
    private final Map<String, byte[]> files;

    private CaseFiles(Map<String, byte[]> files) {
        this.files = files;
    }

    /** From [{path, sha256, data (base64)}]; null: none. */
    public static CaseFiles of(JSONArray list) {
        if (list == null || list.length() == 0) {
            return NONE;
        }
        if (list.length() > MAX_FILES) {
            throw new IllegalArgumentException("files: " + list.length() + " files (at most " + MAX_FILES + ")");
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        long total = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject f = list.optJSONObject(i);
            String path = f == null ? "" : f.optString("path");
            if (!plain(path)) {
                throw new IllegalArgumentException("files: unsafe path " + path);
            }
            byte[] data;
            try {
                data = Base64.getDecoder().decode(f.optString("data"));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("files: " + path + " came garbled");
            }
            total += data.length;
            if (data.length > MAX_FILE_BYTES || total > MAX_TOTAL_BYTES) {
                throw new IllegalArgumentException("files: too large (" + path + ": " + data.length + " bytes, " + total + " bytes so far)");
            }
            if (!sha256(data).equals(f.optString("sha256"))) {
                throw new IllegalArgumentException("files: " + path + " does not match its checksum");
            }
            if (files.put(path, data) != null) {
                throw new IllegalArgumentException("files: " + path + " is there twice");
            }
        }
        return new CaseFiles(Collections.unmodifiableMap(files));
    }

    /** A relative path of plain characters, without an empty, ".", ".." or ".git" part. */
    static boolean plain(String path) {
        return path.matches("[A-Za-z0-9_][A-Za-z0-9._/@+=,~-]*") && !("/" + path + "/").matches(".*/(|\\.|\\.\\.|\\.git)/.*");
    }

    public boolean isEmpty() {
        return files.isEmpty();
    }

    public Map<String, byte[]> asMap() {
        return files;
    }

    public JSONArray toJson() {
        JSONArray list = new JSONArray();
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            list.put(new JSONObject().put("path", f.getKey()).put("sha256", sha256(f.getValue()))
                .put("data", Base64.getEncoder().encodeToString(f.getValue())));
        }
        return list;
    }

    static String sha256(byte[] data) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return Arrays.toString(files.keySet().toArray());
    }
}
