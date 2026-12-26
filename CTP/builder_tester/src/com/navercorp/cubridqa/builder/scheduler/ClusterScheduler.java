package com.navercorp.cubridqa.builder.scheduler;

import com.navercorp.cubridqa.builder.BuilderConfig;
import com.navercorp.cubridqa.builder.concurrency.BuildGate;
import com.navercorp.cubridqa.builder.concurrency.HostIdentity;
import com.navercorp.cubridqa.builder.regression.CaseProfile;
import com.navercorp.cubridqa.builder.scheduler.fleet.Fleet;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What every request of this Builder shares to put its tests on testers: one tester directory
 * (one poller, one record of dispatches not yet in the testers' figures), the tester limits and
 * the slot ledger with its fair turns. One per Builder process ({@link #get}); tests make their own.
 */
public final class ClusterScheduler {

    private static volatile ClusterScheduler instance;

    /** The Builder's scheduler, created on first use. */
    public static ClusterScheduler get(BuilderConfig config) {
        ClusterScheduler s = instance;
        if (s == null) {
            synchronized (ClusterScheduler.class) {
                s = instance;
                if (s == null) {
                    s = new ClusterScheduler(config, BuildGate.get(), colocatedPredicate(config));
                    instance = s;
                }
            }
        }
        return s;
    }

    /** The Builder's scheduler if one was created (for /status), else null. */
    public static ClusterScheduler peek() {
        return instance;
    }

    private final NodeDirectory directory;
    private final TesterLimits limits;
    private final SlotArbiter arbiter;
    private final BuilderConfig config;
    private Fleet fleet;
    private CaseProfile profile;

    public ClusterScheduler(BuilderConfig config, BuildGate gate, Predicate<String> colocated) {
        this.config = config;
        long poll = config != null ? config.getSchedulingNodePollIntervalSeconds() : 5;
        long stale = config != null ? config.getSchedulingNodeStaleThresholdSeconds() : 30;
        this.directory = new NodeDirectory(Collections.<String>emptyList(), poll, stale, config);
        this.limits = new TesterLimits(gate, colocated,
            config != null ? config.getBuildColocatedTesterShare() : 0.5,
            config != null && config.isBuildColocatedHeavyTests(),
            (config != null ? config.getVmTesterAffinityIdleSeconds() : 120) * 1000L,
            (config != null ? config.getVmTesterAffinityMaxMinutes() : 60) * 60_000L);
        this.arbiter = new SlotArbiter(limits);
        limits.attach(directory, arbiter);
        directory.addPollListener(arbiter::kick);
        if (gate != null) {
            gate.addListener(arbiter::kick);
        }
        directory.start();
    }

    /**
     * Testers that share this Builder's host: build_colocated_testers when set, else the Docker
     * tester (tester_port) on any address of this host.
     */
    public static Predicate<String> colocatedPredicate(BuilderConfig config) {
        Set<String> explicit = new HashSet<>();
        if (config != null) {
            for (String n : config.getBuildColocatedTesters()) {
                explicit.add(n);
            }
        }
        final int testerPort = config != null ? config.getTesterPort() : 8090;
        if (!explicit.isEmpty()) {
            return node -> explicit.contains(node)
                || (!node.contains(":") && explicit.contains(node + ":" + testerPort));
        }
        return node -> HostIdentity.portOf(node, testerPort) == testerPort && HostIdentity.isLocal(HostIdentity.hostOf(node));
    }

    public NodeDirectory directory() {
        return directory;
    }

    public SlotArbiter arbiter() {
        return arbiter;
    }

    public TesterLimits limits() {
        return limits;
    }

    /** The books of the testers for regression_scheduling=fleet: all regression requests share them. */
    public synchronized Fleet fleet() {
        if (fleet == null) {
            Fleet.Settings settings = new Fleet.Settings();
            if (config != null) {
                settings.storageWork.putAll(config.getRegressionStorageWork());
                if (config.isRegressionLongCaseQuiet()) settings.quietShare = config.getRegressionLongCaseShare();
            }
            fleet = new Fleet(settings);
        }
        return fleet;
    }

    /** What this Builder knows of the regression's cases; it keeps it when regression_profile_file is set. */
    public synchronized CaseProfile profile() {
        if (profile == null) {
            profile = new CaseProfile(config == null ? null : config.getRegressionProfileFile());
        }
        return profile;
    }

    /** A request starts using nodes (they are polled from now on). */
    public void useNodes(Collection<String> nodes) {
        directory.useNodes(nodes);
    }

    public void releaseNodes(Collection<String> nodes) {
        directory.releaseNodes(nodes);
    }

    /** For /status and /health. */
    public JSONObject toJSON() {
        JSONObject json = arbiter.toJSON();
        JSONObject nodes = json.getJSONObject("nodes");
        for (String node : nodes.keySet()) {
            JSONObject n = nodes.getJSONObject(node);
            TesterLimits.Caps c = limits.caps(node);
            n.put("heavyCap", c.heavy).put("peakCap", c.peak);
            if (limits.isColocated(node)) {
                n.put("colocated", true);
                if (limits.isThrottledByBuild(node)) {
                    n.put("throttledByBuild", true);
                }
            }
            int most = limits.quietLimit(node);
            if (most >= 0) {
                n.put("quietLimit", most);
            }
            String owner = limits.affinityOwner(node);
            if (owner != null && c.peak <= 1) {
                n.put("keptFor", owner);
            }
        }
        json.put("polled", new JSONArray(directory.getPolledNodes()));
        return json;
    }
}
