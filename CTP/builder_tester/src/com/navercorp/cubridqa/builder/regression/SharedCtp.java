package com.navercorp.cubridqa.builder.regression;

import com.navercorp.cubridqa.builder.ctp.CtpProvisioner;
import com.navercorp.cubridqa.builder.exec.EnvScriptFactory;
import com.navercorp.cubridqa.builder.tester.SafeIo;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * CTP for regression cases: one directory per commit for all of them. A copy for each case is over 500 files, two thirds of all
 * that a tester's disk creates and removes around a case. A container has the directory read-only, and the case writes into an
 * overlay of its own above it ({@link RegressionScript#ownCtp}).
 */
public final class SharedCtp {
    /** Longer than any case takes: what nobody asked for all this time is in no container. */
    static final long KEEP_MS = TimeUnit.DAYS.toMillis(2);

    private final CtpProvisioner provisioner;
    private final Path workDir;
    private final String prefix;
    private final Path root;
    private final Map<String, Long> asked = new HashMap<>();

    /** One commit's CTP on this host. */
    public static final class Dir {
        /** For the container's /workspace/CTP. */
        public final Path ctp;
        /** CTP's own shell_utils.sh; the one in ctp calls the crash check (CaseCrashes.redirect). */
        public final Path shellUtils;

        private Dir(Path dir) {
            ctp = dir.resolve("CTP");
            shellUtils = dir.resolve("shell_utils.sh");
        }
    }

    /** @param process this process of the tester: the directories of another one with its port are left behind */
    public SharedCtp(CtpProvisioner provisioner, Path workDir, int testerPort, String process) {
        this.provisioner = provisioner;
        this.workDir = workDir;
        this.prefix = "ctp_regression_" + testerPort + "_";
        this.root = workDir.resolve(prefix + process);
    }

    /** @param commit the run's CTP; null: the head of the tester's ctp_sql_ref */
    public synchronized Dir of(String commit, Logger log) throws IOException, InterruptedException {
        CtpProvisioner.CtpPayload payload = null;
        if (commit == null || !asked.containsKey(commit)) {
            payload = provisioner.payloadOf(commit, log);
            commit = payload.baseSha;
        }
        Path path = root.resolve(commit.replaceAll("[^0-9A-Za-z]", "_"));
        Dir dir = new Dir(path);
        if (!Files.isRegularFile(dir.shellUtils) || !Files.isRegularFile(dir.ctp.resolve("shell/init_path/shell_utils.sh"))) {
            // the first case with it, or somebody has emptied the work directory
            if (payload == null) payload = provisioner.payloadOf(commit, log);
            Path part = root.resolve("part");
            SafeIo.deleteDirectory(part.toFile());
            SafeIo.deleteDirectory(path.toFile());
            Dir fresh = new Dir(part);
            EnvScriptFactory.stageCtpResources(payload.ctpDir, fresh.ctp, log);
            CaseCrashes.redirect(fresh.ctp.resolve("shell/init_path"), fresh.shellUtils, RegressionScript.OUT);
            Files.move(part, path, StandardCopyOption.ATOMIC_MOVE);
        }
        asked.put(commit, System.currentTimeMillis());
        return dir;
    }

    /** Removes the commits no case asked for in two days. */
    public synchronized void sweep(long now) {
        for (Iterator<Map.Entry<String, Long>> it = asked.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() > KEEP_MS) {
                SafeIo.deleteDirectory(root.resolve(e.getKey().replaceAll("[^0-9A-Za-z]", "_")).toFile());
                it.remove();
            }
        }
    }

    /** Removes what earlier processes of this tester left; their containers must be gone. */
    public void removeLeftovers() {
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(workDir, prefix + "*")) {
            for (Path d : dirs) {
                if (!d.equals(root)) SafeIo.deleteDirectory(d.toFile());
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            // no work directory yet
        }
    }
}
