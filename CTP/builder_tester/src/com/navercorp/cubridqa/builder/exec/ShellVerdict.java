package com.navercorp.cubridqa.builder.exec;

import java.util.regex.Pattern;

/**
 * The verdict of a shell case run in Docker, read from the .result file it wrote. As in CTP
 * (Test.collectGeneralResult), any "NOK" fails the case and so does a blank result.
 *
 * <p>"Internal Error" is not a verdict of its own: CTP's write_nok appends those server log lines
 * below the NOK it has just written, so the NOK already decides. Matching the words failed cases
 * whose OK line contains them ("... : OK  [errlog] no FATAL or internal error in the server error log").
 */
public enum ShellVerdict {
    PASS, FAIL, BLANK,
    /** Not blank, but neither OK nor NOK: a pass, as in CTP. Reports show it as PASS* (passWithoutOk in the result). */
    PASS_WITHOUT_OK;

    private static final Pattern FAILED = Pattern.compile("(?mi)^.*:\\s*(NOK|FAIL)\\b");
    private static final Pattern PASSED = Pattern.compile("(?mi)^.*:\\s*(OK|PASS)\\b");

    public static ShellVerdict of(String resultContent) {
        if (resultContent == null || resultContent.trim().isEmpty()) return BLANK;
        if (resultContent.contains("NOK") || FAILED.matcher(resultContent).find()) return FAIL;
        return PASSED.matcher(resultContent).find() ? PASS : PASS_WITHOUT_OK;
    }
}
