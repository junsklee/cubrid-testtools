package com.navercorp.cubridqa.builder.qahome;

/** One row of {@code shell_items} or {@code shell_retry_log}. */
public final class CaseRow {

    /** {@code is_skipped}: why a case has a row although it did not run. */
    public enum Skip {
        NO("0"), BY_MACRO("1"), BY_LIST("2");

        final String code;

        Skip(String code) {
            this.code = code;
        }
    }

    final String caseFile;
    final String envNode;
    final long elapseMs;
    final boolean passed;
    final boolean timedOut;
    final boolean core;
    final String resultCont;
    /** Text for {@code shell_last_pass}. */
    final String lastPassCont;
    final Skip skip;
    /** Which run of the case it is: 0 the one in the suite, 1 and more those alone. */
    final int retryCount;
    final long endTime;

    private CaseRow(String caseFile, String envNode, long elapseMs, boolean passed, boolean timedOut, boolean core,
                    String resultCont, String lastPassCont, Skip skip, int retryCount, long endTime) {
        this.caseFile = caseFile;
        this.envNode = envNode;
        this.elapseMs = elapseMs;
        this.passed = passed;
        this.timedOut = timedOut;
        this.core = core;
        this.resultCont = resultCont;
        this.lastPassCont = lastPassCont;
        this.skip = skip;
        this.retryCount = retryCount;
        this.endTime = endTime;
    }

    /** A case that ran. */
    public static CaseRow ran(String caseFile, String envNode, long elapseMs, ResultText text, boolean timedOut,
                              int retryCount, long endTime) {
        return new CaseRow(caseFile, envNode, elapseMs, text.passed(), timedOut, text.hasCore(), text.forItem(),
                text.forLastPass(), Skip.NO, retryCount, endTime);
    }

    /** A case of the category that is not run. */
    public static CaseRow skipped(String caseFile, Skip why, long endTime) {
        return new CaseRow(caseFile, "", -1, false, false, false, "", "", why, 0, endTime);
    }

    public String caseFile() {
        return caseFile;
    }

    public boolean passed() {
        return passed;
    }

    public boolean core() {
        return core;
    }

    public boolean timedOut() {
        return timedOut;
    }

    public int retryCount() {
        return retryCount;
    }

    public String envNode() {
        return envNode;
    }

    public String resultCont() {
        return resultCont;
    }
}
