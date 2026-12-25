package com.navercorp.cubridqa.builder.regression;

import com.navercorp.cubridqa.builder.exec.DockerCtl;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.regex.Pattern;

/**
 * CUBRID's configuration files as a CTP node has them. CTP's deployment writes the controller's settings (the ports, as a
 * rule) into the build's files with its ini.sh, which also gives every line another form, and puts the result into
 * $CUBRID/conf before each case (DeployOneNode.updateCUBRIDConfigurations, Test.resetCUBRID_linux). Some cases depend on
 * that: they name a port, or their sed fits only one of the two forms.
 *
 * <p>Here CTP's commands run once per image, CTP and settings, because each of them starts Java: in a container of its
 * own, while the cases that need the files wait. The files stay in memory, and every case gets them in its work directory.
 */
public final class CubridConf {
    /** Field of the "regression" object: {group: {key: value}}, as default.GROUP.KEY=VALUE in CTP's configuration. */
    public static final String FIELD = "cubridConf";
    /** The directory of the files in {@link RegressionScript#OUT}. */
    public static final String DIR = "conf";

    /** CTP's groups with the section and the file of each, in the order CTP writes them. */
    private static final String[][] GROUPS = {
        {"cubrid", "common", "cubrid.conf"},
        {"ha", "common", "cubrid_ha.conf"},
        {"cm", "cm", "cm.conf"},
        {"broker1", "%query_editor", "cubrid_broker.conf"},
        {"broker2", "%BROKER1", "cubrid_broker.conf"},
        {"brokercommon", "broker", "cubrid_broker.conf"},
    };
    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9_.,:/%@+*() -]{1,200}");
    private static final String MARK = "@@QDR-CONF ";
    private static final int KEPT = 8;
    /** How often a case that waited for another one's container asks again when that fails. */
    private static final int AGAIN = 2;

    /** Runs a script in a container of the image that has CTP in /workspace/CTP, and returns what it prints. */
    public interface Shell {
        String run(String script) throws IOException, InterruptedException;
    }

    /** What was made, and what is being made, by image, CTP and settings; the oldest goes. */
    private final Map<String, FutureTask<Map<String, byte[]>>> made = new LinkedHashMap<>();

    /** @throws IllegalArgumentException when the settings are not of the form of {@link #FIELD} */
    static void check(JSONObject settings) {
        Set<String> known = new LinkedHashSet<>();
        for (String[] g : GROUPS) known.add(g[0]);
        for (String group : settings.keySet()) {
            JSONObject o = settings.optJSONObject(group);
            require(known.contains(group) && o != null, "the groups are " + known + ", each an object: " + group);
            for (String key : o.keySet()) {
                require(KEY.matcher(key).matches() && o.get(key) instanceof String && VALUE.matcher(o.getString(key)).matches(),
                    "bad setting " + group + "." + key + "=" + o.get(key));
            }
        }
    }

    private static void require(boolean ok, String problem) {
        if (!ok) throw new IllegalArgumentException(FIELD + ": " + problem);
    }

    /**
     * Puts the files with these settings into out/conf.
     *
     * @param base  names the image and the CTP
     * @param shell is used by the first case that asks for them, and the others wait for it. When it fails, one of those
     *              tries with its own, and so on: a Docker that was late once must not end all cases that start just now.
     *              One that did not answer at all in its time is not asked again
     */
    public void install(JSONObject settings, String base, Path out, Shell shell) throws IOException, InterruptedException {
        Map<String, byte[]> files = files(settings, base + ' ' + script(settings), shell);
        Path dir = Files.createDirectories(out.resolve(DIR));
        for (Map.Entry<String, byte[]> f : files.entrySet()) Files.write(dir.resolve(f.getKey()), f.getValue());
    }

    private Map<String, byte[]> files(JSONObject settings, String key, Shell shell) throws IOException, InterruptedException {
        for (int again = AGAIN; ; again--) {
            FutureTask<Map<String, byte[]>> mine = new FutureTask<>(() -> files(settings, shell.run(script(settings))));
            FutureTask<Map<String, byte[]>> task;
            synchronized (made) {
                task = made.get(key);
                if (task == null) {
                    made.put(key, task = mine);
                    Iterator<?> oldest = made.keySet().iterator();
                    while (made.size() > KEPT) {
                        oldest.next();
                        oldest.remove();
                    }
                }
            }
            if (task == mine) mine.run();
            try {
                return task.get();
            } catch (ExecutionException e) {
                synchronized (made) {
                    made.remove(key, task);
                }
                Throwable why = e.getCause();
                if (task != mine && again > 0 && !(why instanceof DockerCtl.NoAnswer)) continue;   // that one took its whole limit
                throw new IOException(why.getMessage() == null ? why.toString() : why.getMessage(), why);
            }
        }
    }

    /** CTP's commands on the build's files, then the files. */
    static String script(JSONObject settings) {
        StringBuilder s = new StringBuilder("set -e\ncd /opt/cubrid/conf\nini=/workspace/CTP/bin/ini.sh\n");
        for (String[] g : GROUPS) {
            JSONObject o = settings.optJSONObject(g[0]);
            if (o == null || o.length() == 0) continue;
            s.append("$ini -s '").append(g[1]).append("' --separator '||' -u '");
            for (String key : new TreeSet<>(o.keySet())) s.append(key).append('=').append(o.getString(key)).append("||");
            s.append("' ").append(g[2]).append('\n');
        }
        String id = masterShmId(settings);
        if (id != null) s.append("$ini -s 'broker' -u 'MASTER_SHM_ID=").append(id).append("' cubrid_broker.conf\n");
        s.append("for f in ").append(String.join(" ", files(settings))).append("; do printf '").append(MARK)
            .append("%s %s\\n' $f \"$(base64 -w 0 $f)\"; done\n");
        return s.toString();
    }

    /** CTP gives the brokers' master the number of CUBRID's port when no other is set. */
    private static String masterShmId(JSONObject settings) {
        JSONObject broker = settings.optJSONObject("brokercommon");
        if (broker != null && broker.has("MASTER_SHM_ID")) return broker.getString("MASTER_SHM_ID");
        JSONObject cubrid = settings.optJSONObject("cubrid");
        return cubrid == null || !cubrid.has("cubrid_port_id") ? null : cubrid.getString("cubrid_port_id");
    }

    /** The names of the files that the settings change. */
    private static Set<String> files(JSONObject settings) {
        Set<String> files = new LinkedHashSet<>();
        for (String[] g : GROUPS) if (settings.has(g[0])) files.add(g[2]);
        if (masterShmId(settings) != null) files.add("cubrid_broker.conf");
        return files;
    }

    /** The files out of what the script printed. Every setting must be in its file: ini.sh ends with 0 after some errors, too. */
    static Map<String, byte[]> files(JSONObject settings, String printed) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (String line : printed.split("\n")) {
            String[] w = line.trim().split(" ");
            if (!line.startsWith(MARK) || w.length != 3) continue;
            try {
                files.put(w[1], Base64.getDecoder().decode(w[2]));
            } catch (IllegalArgumentException e) {
                throw new IOException(w[1] + " came in pieces: " + e.getMessage());
            }
        }
        if (!files.keySet().equals(files(settings))) throw new IOException("CTP's ini.sh said: " + printed);
        for (String[] g : GROUPS) {
            JSONObject o = settings.optJSONObject(g[0]);
            if (o != null) for (String key : o.keySet()) written(files, g[2], g[1], key, o.getString(key));
        }
        String id = masterShmId(settings);
        if (id != null) written(files, "cubrid_broker.conf", "broker", "MASTER_SHM_ID", id);
        return files;
    }

    private static void written(Map<String, byte[]> files, String file, String section, String key, String value) throws IOException {
        String now = "";
        String found = null;
        for (String line : new String(files.get(file), StandardCharsets.UTF_8).split("\n")) {
            String l = line.trim();
            int eq = l.indexOf('=');
            if (l.startsWith("[")) now = l;
            else if (now.equals("[" + section + "]") && eq > 0 && l.substring(0, eq).trim().equals(key)) found = l.substring(eq + 1).trim();
        }
        if (!value.trim().equals(found)) throw new IOException(file + " has " + key + "=" + found + " in [" + section + "] instead of " + value);
    }
}
