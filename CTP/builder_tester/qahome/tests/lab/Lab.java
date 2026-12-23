import com.navercorp.cubridqa.scheduler.common.Message;
import com.navercorp.cubridqa.scheduler.common.SendMessage;
import com.navercorp.cubridqa.scheduler.producer.Configure;
import com.sun.net.httpserver.HttpServer;

import org.apache.activemq.broker.BrokerService;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * The Java side of lab.sh: QAHome's message queue and package store on this machine, and the build system's part
 * before a daily run (the build's row in QAHome's database, the message).
 *
 * <pre>
 * hub BROKER_URL STORE_PORT REPO_DIR COUNTER   an ActiveMQ broker in memory, REPO_DIR as http://127.0.0.1:PORT/REPO_ROOT/, and
 *                                      http://COUNTER/NAME (COUNTER: docker0's address:port; ":port" when there is none);
 *                                      http://COUNTER/-reset lets all of them start at 1 again
 * tables                               what the test database lacks for messages: msg_sended.tc_pin (no DDL file has it)
 * build BUILD                          cubrid_build has a row of the build
 * send SCENARIO BUILD URL DROP_DIR     the message CTP's producer sends for a build of store_01, recorded in msg_sended
 * </pre>
 *
 * send and build read conf/common.conf of $CTP_HOME (the lab's), as CTP's own tools do.
 */
public class Lab {
    static final String QUEUE = "QUEUE_CUBRID_QA_SHELL_LINUX";

    public static void main(String[] args) throws Exception {
        switch (args.length == 0 ? "" : args[0]) {
            case "hub": hub(args[1], Integer.parseInt(args[2]), new File(args[3]).getCanonicalFile(), args[4]); return;
            case "tables": tables(); return;
            case "build": build(args[1]); return;
            case "send": send(args[1], args[2], args[3], args[4]); return;
            default: throw new IllegalArgumentException("hub | tables | build | send");
        }
    }

    private static void hub(String brokerUrl, int port, File repo, String counter) throws Exception {
        if (!brokerUrl.startsWith("tcp://127.0.0.1:")) throw new IllegalArgumentException("not local: " + brokerUrl);
        BrokerService broker = new BrokerService();
        broker.setBrokerName("lab");
        broker.setPersistent(false);
        broker.setUseJmx(false);
        broker.setUseShutdownHook(true);
        broker.addConnector(new URI(brokerUrl));
        broker.start();
        broker.waitUntilStarted();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        http.createContext("/REPO_ROOT/", ex -> {
            File f = new File(repo, ex.getRequestURI().getPath().substring("/REPO_ROOT/".length())).getCanonicalFile();
            boolean there = f.isFile() && f.getPath().startsWith(repo.getPath() + File.separator);
            boolean head = ex.getRequestMethod().equals("HEAD");
            System.out.println(ex.getRequestMethod() + " " + ex.getRequestURI() + " " + (there ? 200 : 404));
            if (there && head) ex.getResponseHeaders().add("Content-Length", String.valueOf(f.length()));
            ex.sendResponseHeaders(there ? 200 : 404, there && !head ? f.length() : -1);
            if (there && !head) {
                try (InputStream in = Files.newInputStream(f.toPath()); OutputStream out = ex.getResponseBody()) {
                    byte[] b = new byte[1 << 16];
                    for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
                }
            }
            ex.close();
        });
        http.setExecutor(Executors.newCachedThreadPool());
        http.start();
        if (!counter.startsWith(":")) {
            HttpServer count = HttpServer.create(new InetSocketAddress(counter.replaceAll(":.*", ""), Integer.parseInt(counter.replaceAll(".*:", ""))), 0);
            Map<String, Integer> asked = new HashMap<>();
            count.createContext("/", ex -> {
                String name = ex.getRequestURI().getPath().substring(1);
                int n;
                synchronized (asked) {
                    if (name.equals("-reset")) asked.clear();
                    n = asked.merge(name, 1, Integer::sum);
                    System.out.println("count " + System.currentTimeMillis() + " " + name + " " + n);
                }
                byte[] b = (n + "\n").getBytes();
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            count.start();
        }
        System.out.println("hub: broker " + brokerUrl + ", store http://127.0.0.1:" + port + "/REPO_ROOT/ = " + repo);
        broker.waitUntilStopped();
        http.stop(0);
    }

    private static Connection db() throws Exception {
        Configure c = new Configure();
        String url = c.getProperty("qahome_db_url");
        if (!url.startsWith("jdbc:cubrid:127.0.0.1:")) throw new IllegalArgumentException("not local: " + url);
        Connection db = DriverManager.getConnection(url, c.getProperty("qahome_db_user"), c.getProperty("qahome_db_pwd", ""));
        db.setAutoCommit(true);
        return db;
    }

    private static void tables() throws Exception {
        try (Connection db = db(); Statement st = db.createStatement()) {
            try (ResultSet rs = st.executeQuery("select count(*) from db_attribute where class_name='msg_sended' and attr_name='tc_pin'")) {
                rs.next();
                if (rs.getInt(1) > 0) return;
            }
            st.executeUpdate("alter table msg_sended add column tc_pin varchar(4096)");
            System.out.println("added msg_sended.tc_pin");
        }
    }

    private static void build(String build) throws Exception {
        try (Connection db = db(); PreparedStatement there = db.prepareStatement("select count(*) from cubrid_build where build_id=?")) {
            there.setString(1, build);
            try (ResultSet rs = there.executeQuery()) {
                rs.next();
                if (rs.getInt(1) > 0) return;
            }
            String version = build.replaceAll("^(\\d+\\.\\d+)\\..*", "$1");
            try (PreparedStatement ins = db.prepareStatement(
                "insert into cubrid_build(id, version_id, build_id, build_type, got_time) select nvl(max(id), 0) + 1, ?, ?, 'general', sysdatetime from cubrid_build")) {
                ins.setString(1, "RB-" + version + ".0");
                ins.setString(2, build);
                ins.executeUpdate();
            }
        }
    }

    /** The keys and values of the real daily messages (msg_sended, March 2025). */
    private static void send(String scenario, String build, String url, String drop) throws Exception {
        boolean debug = scenario.endsWith("_debug");
        long now = System.currentTimeMillis();
        long created = new File(drop, url.replaceAll(".*/", "")).lastModified();
        String line = "RB-" + build.replaceAll("^(\\d+\\.\\d+\\.\\d+)\\..*", "$1");
        Message m = new Message(QUEUE, "Test for build " + build + " by CUBRID QA Team, China");
        String[][] props = {
            {"BUILD_ABSOLUTE_PATH", drop}, {"BUILD_BIT", "64"}, {"BUILD_CREATE_TIME", String.valueOf(created)},
            {"BUILD_GENERATE_MSG_WAY", "AUTO"}, {"BUILD_ID", build}, {"BUILD_IS_FROM_GIT", "1"},
            {"BUILD_PACKAGE_PATTERN", "CUBRID-{1}-linux.x86_64" + (debug ? "-debug" : "") + ".sh"}, {"BUILD_SCENARIOS", scenario},
            {"BUILD_SCENARIO_BRANCH_GIT", "develop"}, {"BUILD_SEND_DELAY", String.valueOf((now - created) / 1000)},
            {"BUILD_SEND_TIME", String.valueOf(now)}, {"BUILD_STORE_ID", "store_01"}, {"BUILD_SVN_BRANCH", line},
            {"BUILD_SVN_BRANCH_NEW", line}, {"BUILD_TYPE", "general"}, {"BUILD_URLS", url}, {"BUILD_URLS_CNT", "0"}, {"BUILD_URLS_KR", url}};
        for (String[] p : props) m.setProperty(p[0], p[1]);
        m.setPriority(4);
        SendMessage send = new SendMessage(new Configure().getProperties());
        send.addMessage(m);
        send.send();
        System.out.println("MSG_ID " + m.getMsgId());
    }
}
