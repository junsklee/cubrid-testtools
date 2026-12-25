package com.navercorp.cubridqa.builder.qahome;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * How long each case took in the last complete runs of its category, from QAHome's rows. The Builder starts the longest cases
 * first, but by itself it knows only what has run on the testers of the request: on new ones it goes by the cases' names.
 *
 * <p>Two or three small reads: the newest rows of {@code shell_main}, and the rows of one run at a time by its {@code main_id}.
 */
final class CaseTimes {

    /** A run is not trusted alone: with a broken build long cases end at once. The longer time of a case counts. */
    private static final int RUNS = 2;
    /** So many of the newest rows of shell_main are looked at; all categories together write about 20 a night. */
    private static final int NEWEST = 1000;
    private static final int QUERY_SECONDS = 20;

    private CaseTimes() {
    }

    /**
     * The times in ms by case, without the cases that nobody knows.
     *
     * @param before the run's own main_id
     * @param cases how many cases the run has: one with less than half as many is no daily run
     */
    static Map<String, Long> read(QahomeWriter.Connections db, String category, String build, int before, int cases) throws SQLException {
        Map<String, Long> longest = new HashMap<>();
        try (Connection c = db.open()) {
            for (int run : runs(c, category, build, before, cases)) {
                try (PreparedStatement st = c.prepareStatement("select case_file, elapse_time from shell_items where main_id=?")) {
                    st.setQueryTimeout(QUERY_SECONDS);
                    st.setInt(1, run);
                    try (ResultSet rs = st.executeQuery()) {
                        while (rs.next()) {
                            String file = rs.getString(1);
                            long ms = (long) rs.getDouble(2);   // -1: skipped
                            if (ms > 0 && file.startsWith(Judge.CASE_FILE_PREFIX)) {
                                longest.merge(file.substring(Judge.CASE_FILE_PREFIX.length()), ms, Math::max);
                            }
                        }
                    }
                }
            }
        }
        return longest;
    }

    /** The newest complete runs of the category, those of the same version first. */
    private static List<Integer> runs(Connection c, String category, String build, int before, int cases) throws SQLException {
        List<Integer> same = new ArrayList<>();
        List<Integer> others = new ArrayList<>();
        try (PreparedStatement st = c.prepareStatement(
                "select main_id, test_build, executed_scenario, success_num, fail_num from shell_main where main_id>=? and main_id<=? and category=?")) {
            st.setQueryTimeout(QUERY_SECONDS);
            st.setInt(1, before - NEWEST);
            st.setInt(2, before - 1);
            st.setString(3, category);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    int results = rs.getInt(4) + rs.getInt(5);
                    if (results * 10L >= rs.getInt(3) * 9L && results * 2L >= cases) {
                        (version(rs.getString(2)).equals(version(build)) ? same : others).add(rs.getInt(1));
                    }
                }
            }
        }
        same.sort(Collections.reverseOrder());
        others.sort(Collections.reverseOrder());
        same.addAll(others);
        return same.subList(0, Math.min(RUNS, same.size()));
    }

    /** 11.5.0 of 11.5.0.3390-d0cfb4d. */
    private static String version(String build) {
        return String.valueOf(build).replaceFirst("\\.\\d+-.*", "");
    }
}
