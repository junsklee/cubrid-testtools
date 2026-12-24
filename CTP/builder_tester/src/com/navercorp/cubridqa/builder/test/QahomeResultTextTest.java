package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.CaseRow;
import com.navercorp.cubridqa.builder.qahome.ResultText;

import java.util.Date;

/** The text and verdict QAHome gets for a case (ResultText). CTP's own output is the expectation. */
public class QahomeResultTextTest {

    private static final String CASE = "cubrid-testcases-private-ex/shell/_06_issues/bug_1/cases/bug_1.sh";
    private static final String HEADER =
            "============================= CONSOLE OUTPUT =============================";
    private static int passed;

    public static void main(String[] args) {
        System.out.println("=== QahomeResultTextTest ===\n");
        passedCase();
        failedCase();
        blankResult();
        timeout();
        crash();
        longText();
        System.out.println("\n=== QahomeResultTextTest: " + passed + " checks passed ===");
    }

    private static ResultText text(String result, String console, boolean timedOut) {
        return new ResultText(CASE, result, console, timedOut, new Date(0));
    }

    private static void passedCase() {
        ResultText t = text("bug_1-1 : OK\n\n  bug_1-2 : OK\n", "some output\n", false);
        check(t.passed() && !t.hasCore(), "lines without NOK pass");
        equal(t.forItem(), "bug_1-1 : OK\n  bug_1-2 : OK\n", "a passed case shows its result lines only");
        equal(t.forLastPass(), "bug_1-1 : OK\n  bug_1-2 : OK\n" + HEADER + "\nsome output",
                "as last passed run it also keeps the console");
        equal(text("x : OK", null, false).forLastPass(), "x : OK\n", "no console, no header");
    }

    private static void failedCase() {
        ResultText t = text("bug_1-1 : OK\nbug_1-2 : NOK\n", "\n line 1\nline 2 \n", false);
        check(!t.passed() && !t.hasCore(), "one NOK line fails the case");
        equal(t.forItem(), "bug_1-1 : OK\nbug_1-2 : NOK\n" + HEADER + "\nline 1\nline 2",
                "a failed case shows result and console, the console without blanks around it");
        check(!text("KNOKX", "", false).passed(), "NOK anywhere in a line counts, as in CTP");
        check(text("nok", "NOK", false).passed(), "small letters and the console do not");
    }

    private static void blankResult() {
        ResultText missing = text(null, "sh: not found", false);
        ResultText empty = text(" \n\n", "sh: not found", false);
        check(!missing.passed() && !missing.hasCore(), "no result file fails the case");
        equal(missing.forItem(), empty.forItem(), "an empty file is the same as none");
        equal(missing.items().get(0), " : NOK blank result - " + new Date(0)
                + " - cubrid-testcases-private-ex/shell/_06_issues/bug_1/cases\\bug_1.result", "first line as CTP writes it");
        equal(missing.items().get(1), " : NOK blank result", "second line");
        check(missing.items().size() == 2, "nothing more");
    }

    private static void timeout() {
        ResultText t = text("bug_1-1 : OK", "out", true);
        check(!t.passed(), "a timeout fails the case whatever the result says");
        equal(t.items().get(0), " : NOK timeout", "the timeout line comes first");
        equal(t.items().get(1), "bug_1-1 : OK", "then what the case wrote before");
        check(text("", "", true).items().size() == 3, "a timeout without a result also has the blank lines");
    }

    private static void crash() {
        check(text("bug_1 : NOK found core file on host 10.0.0.1", "", false).hasCore(), "a core line is a crash");
        check(text("bug_1 : NOK found fatal error on host", "", false).hasCore(), "a fatal error line too");
        check(!text("bug_1 : NOK", "NOK found core file", false).hasCore(), "text on the console is not");
        CaseRow row = CaseRow.ran(CASE, "n", 5, text("a : NOK found core file", "", false), false, 0, 0);
        check(row.core() && !row.passed(), "the row carries both");
    }

    private static void longText() {
        int max = 128 * 1024;
        StringBuilder sb = new StringBuilder();
        while (sb.length() < max + 10) {
            sb.append("0123456789");
        }
        String console = sb.toString();
        String full = "x : NOK\n" + HEADER + "\n" + console;
        String cut = text("x : NOK", console, false).forItem();
        equal(cut, full.substring(0, max / 2) + "\n********** THE CONTENT LENGTH IS" + full.length()
                + "(TRIMMED) **********\n" + full.substring(full.length() - max / 2), "a long text keeps both ends");
        equal(text("x : NOK", console, false).forLastPass(), full, "the last passed run is never cut");
        equal(new ResultText(CASE, "x : NOK", console, 1_000_000, false, new Date(0)).forItem(), cut.replace("LENGTH IS" + full.length(),
            "LENGTH IS" + (full.length() + 1_000_000)), "what the tester left out counts");
        equal(new ResultText(CASE, "x : OK\n" + console, "", 1_000_000, false, new Date(0)).forItem(), text("x : OK\n" + console, "", false).forItem(),
            "a passed case shows no console");
        String fits = console.substring(0, max - ("x : NOK\n" + HEADER + "\n").length());
        check(text("x : NOK", fits, false).forItem().length() == max, "exactly the limit is not cut");
    }

    private static void equal(String got, String expected, String what) {
        if (!expected.equals(got)) {
            throw new AssertionError("FAIL: " + what + "\nexpected: " + head(expected) + "\ngot:      " + head(got));
        }
        check(true, what);
    }

    private static String head(String s) {
        return s == null ? "null" : s.length() > 400 ? s.substring(0, 400) + "... (" + s.length() + ")" : s;
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("FAIL: " + what);
        }
        passed++;
        System.out.println("  ok: " + what);
    }
}
