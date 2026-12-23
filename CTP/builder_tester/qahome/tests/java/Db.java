import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small helpers for the checks against a local database. Reads text byte by byte (iso-8859-1). */
final class Db {

    static final String URL = System.getProperty("db.url");

    static {
        if (URL == null || !URL.contains("127.0.0.1") && !URL.contains("localhost")) {
            throw new IllegalStateException("db.url must be a local database: " + URL);
        }
        try {
            Class.forName("cubrid.jdbc.driver.CUBRIDDriver");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private Db() {
    }

    static Connection open() throws SQLException {
        return DriverManager.getConnection(URL + "?charset=iso-8859-1", "dba", "");
    }

    static void run(String... statements) throws SQLException {
        try (Connection c = open()) {
            for (String s : statements) {
                try (PreparedStatement st = c.prepareStatement(s)) {
                    st.executeUpdate();
                }
            }
        }
    }

    /** Rows as maps from column to value. */
    static List<Map<String, Object>> rows(String sql, Object... args) throws SQLException {
        try (Connection c = open(); PreparedStatement st = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                st.setObject(i + 1, args[i]);
            }
            List<Map<String, Object>> out = new ArrayList<>();
            try (ResultSet rs = st.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        row.put(md.getColumnLabel(i), rs.getObject(i));
                    }
                    out.add(row);
                }
            }
            return out;
        }
    }

    static String brief(Object v) {
        if (v == null) {
            return "null";
        }
        String s = v.toString();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(s.length(), 160); i++) {
            char ch = s.charAt(i);
            sb.append(ch < 32 || ch > 126 ? String.format("\\x%02x", (int) ch) : String.valueOf(ch));
        }
        return "'" + sb + (s.length() > 160 ? "...' (" + s.length() + " characters)" : "'");
    }
}
