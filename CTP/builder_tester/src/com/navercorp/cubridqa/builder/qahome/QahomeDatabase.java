package com.navercorp.cubridqa.builder.qahome;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Properties;

/**
 * QAHome's database as CTP's configuration names it ({@code feedback_db_*}), reached through the JDBC
 * driver that CTP brings along. As in CTP the driver gets a class loader of its own.
 */
public final class QahomeDatabase implements QahomeWriter.Connections, WriteQueue.Probe {

    private final Driver driver;
    private final String url;
    private final Properties login = new Properties();

    public QahomeDatabase(File driverJar, String url, String user, String password) {
        if (!driverJar.isFile()) {
            throw new IllegalArgumentException("no JDBC driver " + driverJar);
        }
        try {
            URLClassLoader loader = new URLClassLoader(new URL[] {driverJar.toURI().toURL()}, null);
            this.driver = (Driver) Class.forName("cubrid.jdbc.driver.CUBRIDDriver", true, loader)
                    .getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot load the JDBC driver " + driverJar + ": " + e, e);
        }
        this.url = url;
        login.put("user", user);
        login.put("password", password);
    }

    /** @param ctp configuration of CTP's shell test (conf/shell_template*.conf) */
    public static QahomeDatabase of(File ctpHome, Properties ctp) {
        String url = "jdbc:cubrid:" + ctp.getProperty("feedback_db_host", "").trim() + ":"
                + ctp.getProperty("feedback_db_port", "").trim() + ":"
                + ctp.getProperty("feedback_db_name", "").trim()
                + ":::?charset=utf-8&connectTimeout=15&queryTimeout=120";   // both in seconds
        return new QahomeDatabase(new File(ctpHome, "common/lib/cubrid_jdbc.jar"), url,
                ctp.getProperty("feedback_db_user", "").trim(), ctp.getProperty("feedback_db_pwd", "").trim());
    }

    @Override
    public Connection open() throws SQLException {
        Connection conn = driver.connect(url, login);
        if (conn == null) {
            throw new SQLException("the driver does not take " + url);
        }
        return conn;
    }

    @Override
    public void check() throws SQLException {
        try (Connection conn = open();
             PreparedStatement st = conn.prepareStatement("select 1 from db_root");
             ResultSet rs = st.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("select 1 gave nothing");
            }
        }
    }

    @Override
    public String toString() {
        return url.replaceFirst("\\?.*", "");
    }
}
