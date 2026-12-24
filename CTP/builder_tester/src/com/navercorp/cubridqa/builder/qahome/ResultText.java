package com.navercorp.cubridqa.builder.qahome;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/**
 * The text CTP stores for a finished case, and the verdict it draws from that text.
 *
 * <p>QAHome's case pages, its crash links and its comparison with the last passed run all read this
 * text, so it must be CTP's to the character (CTP: {@code Test.runAll}, {@code collectGeneralResult},
 * {@code FeedbackDB.trimResultContent}).
 */
public final class ResultText {

    public static final String CONSOLE_HEADER =
            "============================= CONSOLE OUTPUT =============================";
    /** Longer texts keep their first and last half. Counted in characters, as CTP does. */
    static final int MAX_CHARS = 128 * 1024;

    private final List<String> items = new ArrayList<>();
    private final String console;
    private final long leftOut;

    public ResultText(String caseFile, String resultFile, String console, boolean timedOut, Date when) {
        this(caseFile, resultFile, console, 0, timedOut, when);
    }

    /**
     * @param caseFile   the case as CTP names it, {@code cubrid-testcases-private-ex/shell/.../cases/x.sh}
     * @param resultFile content of {@code x.result} after CTP's after-case check, null when there is none
     * @param console    what {@code sh x.sh 2>&1} printed, null for nothing
     * @param leftOut    how many characters longer that was before the tester shortened it
     * @param timedOut   whether the case was stopped at its timeout
     * @param when       time of the judgement (CTP writes it into the text of a blank result)
     */
    public ResultText(String caseFile, String resultFile, String console, long leftOut, boolean timedOut, Date when) {
        this.leftOut = leftOut;
        this.console = console == null ? "" : console.trim();
        if (timedOut) {
            items.add(" : NOK timeout");
        }
        String result = resultFile == null ? "" : resultFile.trim();
        if (result.isEmpty()) {
            int cases = caseFile.lastIndexOf("cases");
            String dir = caseFile.substring(0, cases + 5);
            String name = caseFile.substring(cases + 6).replaceFirst("\\.sh$", ".result");
            items.add(" : NOK blank result - " + when + " - " + dir + "\\" + name);
            items.add(" : NOK blank result");
        }
        for (String line : result.split("\n")) {
            if (!line.trim().isEmpty()) {
                items.add(line);
            }
        }
    }

    public List<String> items() {
        return Collections.unmodifiableList(items);
    }

    /** A case passes when none of its lines contains {@code NOK}. */
    public boolean passed() {
        return items.stream().noneMatch(i -> i.contains("NOK"));
    }

    /** What QAHome shows as a crash: a core file, or a FATAL ERROR in the server's log. */
    public boolean hasCore() {
        return items.stream()
                .anyMatch(i -> i.contains("NOK found core file") || i.contains("NOK found fatal error"));
    }

    /** {@code shell_items.result_cont}: the lines of the result, for a failed case also its console output. */
    public String forItem() {
        return passed() ? trim(lines(), 0) : trim(withConsole(), leftOut);
    }

    /** {@code shell_last_pass.result_cont}: with the console output also for a passed case, never shortened. */
    public String forLastPass() {
        return passed() && console.isEmpty() ? lines() : withConsole();
    }

    private String lines() {
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            sb.append(item).append('\n');
        }
        return sb.toString();
    }

    private String withConsole() {
        return lines() + CONSOLE_HEADER + "\n" + console;
    }

    private static String trim(String text, long leftOut) {
        int length = text.length();
        if (length <= MAX_CHARS) {
            return text;
        }
        return text.substring(0, MAX_CHARS / 2)
                + "\n********** THE CONTENT LENGTH IS" + (length + leftOut) + "(TRIMMED) **********\n"
                + text.substring(length - MAX_CHARS / 2);
    }
}
