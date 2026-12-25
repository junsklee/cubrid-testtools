package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.qahome.QahomeWriter;
import com.navercorp.cubridqa.builder.qahome.WriteQueue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tables in memory behind a JDBC connection, for tests of what writes to QAHome's database. It knows the
 * few forms of statement the writer uses, commits and rolls back, and can break at any step.
 */
public final class FakeQahomeDb implements QahomeWriter.Connections, WriteQueue.Probe {

    private static final Pattern INSERT = Pattern.compile("(?i)insert into (\\w+)\\s*\\(([^)]*)\\)\\s*values\\s*\\(.*\\)");
    private static final Pattern UPDATE = Pattern.compile("(?i)update (\\w+) set (.*?)\\s+where (.*)");
    private static final Pattern SELECT = Pattern.compile("(?i)select (.*?) from (\\w+)(?: where (.*?))?(?: limit \\d+)?");

    private final Map<String, List<Map<String, Object>>> tables = new HashMap<>();
    private int nextId = 100;
    private int steps;
    private int breakAt = -1;
    private boolean breakAfter;
    /** The error for an insert or update with these parameters, or null: a lock somebody holds, for instance. */
    public volatile java.util.function.BiFunction<String, Map<Integer, Object>, String> refuse;
    /** A select with this text in it fails; null: none. */
    public volatile String unreadable;
    /** While true nothing can be opened. */
    public volatile boolean away;

    /** Breaks the connection once, at the n-th statement or commit from now, before or after its effect. */
    public synchronized void breakAt(int step, boolean afterItsEffect) {
        steps = 0;
        breakAt = step;
        breakAfter = afterItsEffect;
    }

    /** Statements and commits since {@link #breakAt}. */
    public synchronized int steps() {
        return steps;
    }

    public synchronized List<Map<String, Object>> table(String name) {
        return copy(tables).computeIfAbsent(name, k -> new ArrayList<>());
    }

    public synchronized void insert(String table, Object... columnsAndValues) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < columnsAndValues.length; i += 2) {
            row.put((String) columnsAndValues[i], columnsAndValues[i + 1]);
        }
        tables.computeIfAbsent(table, k -> new ArrayList<>()).add(row);
    }

    /** Somebody else's update: this column in every row of the table. */
    public synchronized void set(String table, String column, Object value) {
        for (Map<String, Object> row : tables.getOrDefault(table, new ArrayList<>())) {
            row.put(column, value);
        }
    }

    @Override
    public void check() throws SQLException {
        open().close();
    }

    @Override
    public Connection open() throws SQLException {
        return new Client().open();
    }

    /**
     * What one process has of the database. When it ends, its connections end: a thread of a runner that "died" in a
     * test lives on, but a write it had begun must not come after the next runner has read the rows.
     */
    public final class Client implements QahomeWriter.Connections, WriteQueue.Probe {
        private boolean ended;

        public void end() {
            synchronized (FakeQahomeDb.this) {
                ended = true;
            }
        }

        @Override
        public void check() throws SQLException {
            open().close();
        }

        @Override
        public Connection open() throws SQLException {
            synchronized (FakeQahomeDb.this) {
                if (away || ended) {
                    throw new SQLException(ended ? "the process has ended" : "the database is away");
                }
                return new Session(this).connection();
            }
        }
    }

    private static Map<String, List<Map<String, Object>>> copy(Map<String, List<Map<String, Object>>> from) {
        Map<String, List<Map<String, Object>>> to = new HashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : from.entrySet()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> row : e.getValue()) {
                rows.add(new LinkedHashMap<>(row));
            }
            to.put(e.getKey(), rows);
        }
        return to;
    }

    private interface Effect {
        Object run() throws SQLException;
    }

    /** One connection: works on a copy of the tables; its commit puts those it changed in place. */
    private final class Session {
        private final Client client;
        private Map<String, List<Map<String, Object>>> mine = copy(tables);
        private final Set<String> changed = new HashSet<>();
        private boolean broken;
        private int lastId;

        Session(Client client) {
            this.client = client;
        }

        Connection connection() {
            return proxy(Connection.class, (p, m, a) -> {
                switch (m.getName()) {
                    case "prepareStatement":
                        return statement((String) a[0]);
                    case "commit":
                        return step(() -> {
                            Map<String, List<Map<String, Object>>> now = copy(mine);
                            now.keySet().retainAll(changed);
                            tables.putAll(now);
                            return null;
                        });
                    case "rollback":
                        if (broken) {
                            throw new SQLException("connection is broken");
                        }
                        synchronized (FakeQahomeDb.this) {
                            mine = copy(tables);
                        }
                        changed.clear();
                        return null;
                    case "setAutoCommit":
                    case "setTransactionIsolation":
                    case "close":
                        return null;
                    default:
                        throw new UnsupportedOperationException(m.getName());
                }
            });
        }

        private Object step(Effect effect) throws SQLException {
            synchronized (FakeQahomeDb.this) {
                if (broken || client.ended) {
                    throw new SQLException("connection is broken");
                }
                steps++;
                boolean now = steps == breakAt;
                if (now) {
                    breakAt = -1;
                    broken = true;
                    if (!breakAfter) {
                        throw new SQLException("broken before the step");
                    }
                }
                Object result = effect.run();
                if (now) {
                    throw new SQLException("broken after the step");
                }
                return result;
            }
        }

        private PreparedStatement statement(String sql) {
            Map<Integer, Object> params = new HashMap<>();
            return proxy(PreparedStatement.class, (p, m, a) -> {
                switch (m.getName()) {
                    case "setNull":
                        return params.put((Integer) a[0], null);
                    case "setQueryTimeout":
                        return null;
                    case "executeUpdate":
                        return step(() -> update(sql, params));
                    case "executeQuery":
                        return step(() -> resultSet(select(sql, params)));
                    case "close":
                        return null;
                    default:
                        if (m.getName().startsWith("set") && a.length == 2) {
                            params.put((Integer) a[0], a[1]);
                            return null;
                        }
                        throw new UnsupportedOperationException(m.getName());
                }
            });
        }

        private int update(String sql, Map<Integer, Object> params) throws SQLException {
            java.util.function.BiFunction<String, Map<Integer, Object>, String> refusal = refuse;   // it may end meanwhile
            String error = refusal == null ? null : refusal.apply(sql, params);
            if (error != null) {
                throw new SQLException(error);
            }
            Matcher ins = INSERT.matcher(sql);
            if (ins.matches()) {
                Map<String, Object> row = new LinkedHashMap<>();
                int n = 1;
                for (String column : ins.group(2).split(",")) {
                    row.put(column.trim(), params.get(n++));
                }
                String table = ins.group(1);
                if (table.equals("shell_main") || table.equals("shell_items")) {
                    lastId = nextId++;
                    row.put(table.equals("shell_main") ? "main_id" : "item_id", lastId);
                }
                mine.computeIfAbsent(table, k -> new ArrayList<>()).add(row);
                changed.add(table);
                return 1;
            }
            Matcher upd = UPDATE.matcher(sql);
            if (!upd.matches()) {
                throw new SQLException("statement not known here: " + sql);
            }
            changed.add(upd.group(1));
            String[] sets = upd.group(2).split(",");
            int rows = 0;
            for (Map<String, Object> row : mine.computeIfAbsent(upd.group(1), k -> new ArrayList<>())) {
                if (!matches(row, upd.group(3), params, sets.length + 1)) {
                    continue;
                }
                rows++;
                for (int i = 0; i < sets.length; i++) {
                    String[] set = sets[i].split("=", 2);
                    Object value = params.get(i + 1);
                    if (set[1].trim().equals("(?-start_time)")) {
                        value = ((Timestamp) value).getTime() - ((Timestamp) row.get("start_time")).getTime();
                    }
                    row.put(set[0].trim(), value);
                }
            }
            return rows;
        }

        private List<List<Object>> select(String sql, Map<Integer, Object> params) throws SQLException {
            List<List<Object>> out = new ArrayList<>();
            if (unreadable != null && sql.contains(unreadable)) {
                throw new SQLException("the query took too long");
            }
            if (sql.equals("select last_insert_id()")) {
                List<Object> one = new ArrayList<>();
                one.add(lastId);
                out.add(one);
                return out;
            }
            Matcher sel = SELECT.matcher(sql);
            if (!sel.matches()) {
                throw new SQLException("statement not known here: " + sql);
            }
            for (Map<String, Object> row : mine.computeIfAbsent(sel.group(2), k -> new ArrayList<>())) {
                if (sel.group(3) != null && !matches(row, sel.group(3), params, 1)) {
                    continue;
                }
                List<Object> values = new ArrayList<>();
                for (String column : sel.group(1).split(",")) {
                    String name = column.trim().replaceFirst(".* as ", "");
                    values.add(row.get(name));
                }
                out.add(values);
            }
            return out;
        }

        private boolean matches(Map<String, Object> row, String where, Map<Integer, Object> params, int firstParam)
                throws SQLException {
            int n = firstParam;
            for (String term : where.split("(?i) and ")) {
                Matcher m = Pattern.compile("(\\w+)(<=|>=|=)(\\?|'[^']*')").matcher(term.trim());
                if (!m.matches()) {
                    throw new SQLException("condition not known here: " + term);
                }
                Object expected = m.group(3).equals("?") ? params.get(n++) : m.group(3).replace("'", "");
                Object value = row.get(m.group(1));
                if (value == null || expected == null) {
                    return false;
                }
                int order = value instanceof Number && expected instanceof Number
                    ? Long.compare(((Number) value).longValue(), ((Number) expected).longValue())
                    : String.valueOf(value).compareTo(String.valueOf(expected));
                if (m.group(2).equals("=") ? order != 0 : m.group(2).equals("<=") ? order > 0 : order < 0) {
                    return false;
                }
            }
            return true;
        }

        private ResultSet resultSet(List<List<Object>> rows) {
            int[] at = {-1};
            Object[] last = {null};
            return proxy(ResultSet.class, (p, m, a) -> {
                switch (m.getName()) {
                    case "next":
                        return ++at[0] < rows.size();
                    case "wasNull":
                        return last[0] == null;
                    case "close":
                        return null;
                    case "getString":
                        last[0] = rows.get(at[0]).get((Integer) a[0] - 1);
                        return last[0] == null ? null : String.valueOf(last[0]);
                    case "getInt":
                        last[0] = rows.get(at[0]).get((Integer) a[0] - 1);
                        return last[0] == null ? 0 : ((Number) last[0]).intValue();
                    case "getDouble":
                        last[0] = rows.get(at[0]).get((Integer) a[0] - 1);
                        return last[0] == null ? 0.0 : ((Number) last[0]).doubleValue();
                    case "getTimestamp":
                        last[0] = rows.get(at[0]).get((Integer) a[0] - 1);
                        return last[0];
                    default:
                        throw new UnsupportedOperationException(m.getName());
                }
            });
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(FakeQahomeDb.class.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
