package com.navercorp.cubridqa.builder.exec;

import java.util.regex.Pattern;

/**
 * The verdict of a shell case run in Docker, read from the .result file it wrote. The rule is CTP's
 * (Test.runAll and collectGeneralResult) and nothing more: "NOK" anywhere fails the case and so does a
 * blank result; everything else passes, a line like "x-1 : FAIL" or "x-1 : nok" too.
 *
 * <p>"Internal Error" is not a verdict of its own: CTP's write_nok appends those server log lines
 * below the NOK it has just written, so the NOK already decides. Matching the words failed cases
 * whose OK line contains them ("... : OK  [errlog] no FATAL or internal error in the server error log").
 */
public enum ShellVerdict {
    PASS, FAIL, BLANK,
    /** Not blank, but neither OK nor NOK: a pass, as in CTP. Reports show it as PASS* (passWithoutOk in the result). */
    PASS_WITHOUT_OK;

    private static final Pattern PASSED = Pattern.compile("(?mi)^.*:\\s*(OK|PASS)\\b");

    public static ShellVerdict of(String resultContent) {
        if (resultContent == null || resultContent.trim().isEmpty()) return BLANK;
        if (resultContent.contains("NOK")) return FAIL;
        return PASSED.matcher(resultContent).find() ? PASS : PASS_WITHOUT_OK;
    }
}
