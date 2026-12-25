package com.navercorp.cubridqa.builder.test;

import com.navercorp.cubridqa.builder.exec.DockerCtl;
import com.navercorp.cubridqa.builder.regression.CubridConf;
import com.navercorp.cubridqa.builder.tester.SafeIo;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CUBRID's configuration files for the cases of a run (docs/QAHOME_REGRESSION.md, section 6): the commands are those of CTP's
 * deployment, they run once for all cases of a build, and files without the settings are not taken.
 */
public class CubridConfTest {
    /** The settings of the CTP nodes. */
    private static final String NODES = "{'cubrid':{'cubrid_port_id':'1568'},'broker1':{'BROKER_PORT':'10090','APPL_SERVER_SHM_ID':'10090'},"
        + "'broker2':{'BROKER_PORT':'13091','APPL_SERVER_SHM_ID':'13091'},'ha':{'ha_port_id':'19909'}}";
    private static final String CUBRID = "#\n# a comment, cubrid_port_id=1523\n[service]\nservice = server,broker\n\n[common]\ncubrid_port_id = 1568\n\n[@db]\ncubrid_port_id = 1\n";
    private static final String HA = "[common]\nha_port_id = 19909\n";
    private static final String BROKER = "[broker]\nMASTER_SHM_ID = 1568\n\n[%query_editor]\nBROKER_PORT = 10090\nAPPL_SERVER_SHM_ID = 10090\n\n"
        + "[%BROKER1]\nBROKER_PORT = 13091\nAPPL_SERVER_SHM_ID = 13091\n";
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("cubrid_conf_test");
        try {
            commands(root);
            onceForAll(root);
            failures(root);
        } finally {
            SafeIo.deleteDirectory(root.toFile());
        }
        System.out.println("CubridConfTest: " + checks + " checks passed");
    }

    private static String printed(String... nameAndText) {
        StringBuilder s = new StringBuilder("a word of the profile\n");
        for (int i = 0; i < nameAndText.length; i += 2) {
            s.append("@@QDR-CONF ").append(nameAndText[i]).append(' ')
                .append(Base64.getEncoder().encodeToString(nameAndText[i + 1].getBytes(StandardCharsets.UTF_8))).append('\n');
        }
        return s.toString().trim();
    }

    private static String nodes() {
        return printed("cubrid.conf", CUBRID, "cubrid_ha.conf", HA, "cubrid_broker.conf", BROKER);
    }

    private static String text(Path f) throws IOException {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
    }

    /** DeployOneNode.updateCUBRIDConfigurations of CTP, in its order. */
    private static void commands(Path root) throws Exception {
        List<String> scripts = new ArrayList<>();
        new CubridConf().install(new JSONObject(NODES), "image ctp", root.resolve("a"), script -> {
            scripts.add(script);
            return nodes();
        });
        check(scripts.size() == 1 && scripts.get(0).contains("\n"
            + "$ini -s 'common' --separator '||' -u 'cubrid_port_id=1568||' cubrid.conf\n"
            + "$ini -s 'common' --separator '||' -u 'ha_port_id=19909||' cubrid_ha.conf\n"
            + "$ini -s '%query_editor' --separator '||' -u 'APPL_SERVER_SHM_ID=10090||BROKER_PORT=10090||' cubrid_broker.conf\n"
            + "$ini -s '%BROKER1' --separator '||' -u 'APPL_SERVER_SHM_ID=13091||BROKER_PORT=13091||' cubrid_broker.conf\n"
            + "$ini -s 'broker' -u 'MASTER_SHM_ID=1568' cubrid_broker.conf\n"), "CTP's commands: " + scripts);
        check(text(root.resolve("a/conf/cubrid.conf")).equals(CUBRID) && text(root.resolve("a/conf/cubrid_ha.conf")).equals(HA)
            && text(root.resolve("a/conf/cubrid_broker.conf")).equals(BROKER), "the case has the files as they were printed");
        scripts.clear();
        String broker = "[broker]\nADMIN_LOG_FILE = log/x\nMASTER_SHM_ID = 7\n";
        new CubridConf().install(new JSONObject("{'cm':{'cm_port':'8001'},'brokercommon':{'MASTER_SHM_ID':'7','ADMIN_LOG_FILE':'log/x'}}"), "image ctp",
            root.resolve("b"), script -> {
                scripts.add(script);
                return printed("cm.conf", "[cm]\ncm_port = 8001\n", "cubrid_broker.conf", broker);
            });
        check(scripts.get(0).contains("\n"
            + "$ini -s 'cm' --separator '||' -u 'cm_port=8001||' cm.conf\n"
            + "$ini -s 'broker' --separator '||' -u 'ADMIN_LOG_FILE=log/x||MASTER_SHM_ID=7||' cubrid_broker.conf\n"
            + "$ini -s 'broker' -u 'MASTER_SHM_ID=7' cubrid_broker.conf\n"
            + "for f in cm.conf cubrid_broker.conf; do "), "a MASTER_SHM_ID of its own: " + scripts);
    }

    private static void onceForAll(Path root) throws Exception {
        CubridConf conf = new CubridConf();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger good = new AtomicInteger();
        CountDownLatch begin = new CountDownLatch(1);
        CubridConf.Shell slow = script -> {
            runs.incrementAndGet();
            Thread.sleep(300);
            return nodes();
        };
        List<Thread> cases = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Path out = root.resolve("case" + i);
            Thread t = new Thread(() -> {
                try {
                    begin.await();
                    conf.install(new JSONObject(NODES), "image ctp", out, slow);
                    if (text(out.resolve("conf/cubrid_broker.conf")).equals(BROKER)) good.incrementAndGet();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
            t.start();
            cases.add(t);
        }
        begin.countDown();
        for (Thread t : cases) t.join();
        check(runs.get() == 1 && good.get() == 16, "16 cases at once: made " + runs + " time(s), " + good + " have the files");
        conf.install(new JSONObject(NODES), "image2 ctp", root.resolve("c"), slow);
        conf.install(new JSONObject(NODES), "image ctp2", root.resolve("c"), slow);
        conf.install(new JSONObject(NODES), "image ctp", root.resolve("c"), slow);
        check(runs.get() == 3, "once more for another build or CTP: " + runs);
        for (int i = 0; i < 8; i++) conf.install(new JSONObject(NODES), "later " + i, root.resolve("c"), slow);
        conf.install(new JSONObject(NODES), "image ctp", root.resolve("c"), slow);
        check(runs.get() == 12, "the oldest are forgotten: " + runs);
    }

    /** Five cases at once, of whose containers the first ones fail. */
    private static void fail(Path root, int fail, int expectedRuns, String expected, CubridConf.Shell failing) throws Exception {
        CubridConf conf = new CubridConf();
        AtomicInteger runs = new AtomicInteger();
        List<String> said = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> cases = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Path out = root.resolve("fail" + fail + i);
            cases.add(new Thread(() -> said.add(failure(conf, out, script -> {
                // the others have come and wait for this one, or are through
                for (Thread t : cases) {
                    while (t != Thread.currentThread() && t.getState() != Thread.State.TERMINATED
                        && Arrays.stream(t.getStackTrace()).noneMatch(e -> e.getMethodName().equals("awaitDone"))) Thread.sleep(5);
                }
                if (runs.incrementAndGet() > fail) return nodes();
                return failing.run(script);
            }))));
        }
        for (Thread t : cases) t.start();
        for (Thread t : cases) t.join();
        java.util.Collections.sort(said);
        // when all fail, one that was woken late has nobody left to wait for
        check(runs.get() >= expectedRuns && runs.get() <= (fail < 9 ? expectedRuns : 5) && said.toString().equals(expected), fail + " fail: " + runs + " " + said);
        conf.install(new JSONObject(NODES), "image ctp", root.resolve("d"), script -> nodes());
        check(text(root.resolve("d/conf/cubrid_ha.conf")).equals(HA), "the next case tries again");
    }

    private static void failures(Path root) throws Exception {
        String no = "docker ended with 125: no space";
        CubridConf.Shell failing = script -> {
            throw new IOException(no);
        };
        fail(root, 1, 2, Arrays.asList(no, "no failure", "no failure", "no failure", "no failure").toString(), failing);
        fail(root, 2, 3, Arrays.asList(no, no, "no failure", "no failure", "no failure").toString(), failing);
        fail(root, 9, 3, Arrays.asList(no, no, no, no, no).toString(), failing);   // not one after the other for ever
        String late = failure(new CubridConf(), root, script -> DockerCtl.output(1, Arrays.asList("sleep", "30")));
        fail(root, 8, 1, Arrays.asList(late, late, late, late, late).toString(), script -> DockerCtl.output(1, Arrays.asList("sleep", "30")));

        String old = "[broker]\nMASTER_SHM_ID=30001\n\n[%query_editor]\nBROKER_PORT             =30000\nAPPL_SERVER_SHM_ID=10090\n[%BROKER1]\nBROKER_PORT=10090\n";
        String[][] wrong = {
            {"CTP's ini.sh said: a word of the profile", printed()},
            {"CTP's ini.sh said: ", printed("cubrid.conf", CUBRID, "cubrid_ha.conf", HA)},
            {"cubrid_broker.conf has BROKER_PORT=30000 in [%query_editor] instead of 10090", printed("cubrid.conf", CUBRID, "cubrid_ha.conf", HA, "cubrid_broker.conf", old)},
            {"cubrid_ha.conf has ha_port_id=null in [common] instead of 19909", printed("cubrid.conf", CUBRID, "cubrid_ha.conf", "[common]\n#ha_port_id=19909\n", "cubrid_broker.conf", BROKER)},
            {"cubrid_broker.conf has MASTER_SHM_ID=null in [broker] instead of 1568", printed("cubrid.conf", CUBRID, "cubrid_ha.conf", HA, "cubrid_broker.conf", BROKER.replace("[broker]", "[brokers]"))},
            {"cubrid.conf came in pieces: ", nodes().replace("@@QDR-CONF cubrid.conf ", "@@QDR-CONF cubrid.conf %")},
        };
        for (String[] w : wrong) {
            String e = failure(new CubridConf(), root, script -> w[1]);
            check(e.startsWith(w[0]), "not taken: " + e);
        }
    }

    private static String failure(CubridConf conf, Path root, CubridConf.Shell shell) {
        try {
            conf.install(new JSONObject(NODES), "image ctp", root.resolve("f"), shell);
            return "no failure";
        } catch (IOException e) {
            return e.getMessage();
        } catch (InterruptedException e) {
            return "interrupted";
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
}
