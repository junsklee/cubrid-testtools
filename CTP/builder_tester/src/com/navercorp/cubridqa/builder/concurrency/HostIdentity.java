package com.navercorp.cubridqa.builder.concurrency;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether a tester address is this machine. A tester on the Builder's host competes with its
 * compiles for CPU and disk (TesterLimits). Requests name testers by the host's public address
 * (192.168.2.154:8090 on the Builder at 192.168.2.154), which InetAddress.getLocalHost() alone
 * does not always return, so every interface address counts.
 */
public final class HostIdentity {

    private static final long CACHE_MS = 60_000L;
    private static volatile Set<String> localAddresses = Collections.emptySet();
    private static volatile long resolvedAtMs;
    private static final ConcurrentHashMap<String, Boolean> HOSTS = new ConcurrentHashMap<>();
    private static volatile long hostsResetAtMs;

    private HostIdentity() {
    }

    /** "host" of "host[:port]". */
    public static String hostOf(String worker) {
        if (worker == null) {
            return "";
        }
        int colon = worker.lastIndexOf(':');
        return colon > 0 ? worker.substring(0, colon) : worker;
    }

    /** "port" of "host[:port]", or dflt. */
    public static int portOf(String worker, int dflt) {
        if (worker == null) {
            return dflt;
        }
        int colon = worker.lastIndexOf(':');
        if (colon <= 0) {
            return dflt;
        }
        try {
            return Integer.parseInt(worker.substring(colon + 1));
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /** Whether host names this machine (loopback, its hostname, or any interface address). */
    public static boolean isLocal(String host) {
        if (host == null || host.trim().isEmpty()) {
            return false;
        }
        String h = host.trim();
        if ("localhost".equalsIgnoreCase(h) || h.startsWith("127.") || "::1".equals(h)) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - hostsResetAtMs > CACHE_MS) {
            HOSTS.clear();
            hostsResetAtMs = now;
        }
        return HOSTS.computeIfAbsent(h, HostIdentity::resolveLocal);
    }

    private static boolean resolveLocal(String host) {
        Set<String> mine = addresses();
        if (mine.contains(host)) {
            return true;
        }
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a.isLoopbackAddress() || mine.contains(a.getHostAddress())) {
                    return true;
                }
            }
        } catch (Exception ignore) {
            // unknown host: not this one
        }
        return false;
    }

    private static Set<String> addresses() {
        long now = System.currentTimeMillis();
        if (now - resolvedAtMs < CACHE_MS && !localAddresses.isEmpty()) {
            return localAddresses;
        }
        Set<String> found = new HashSet<>();
        try {
            InetAddress self = InetAddress.getLocalHost();
            found.add(self.getHostAddress());
            found.add(self.getHostName());
        } catch (Exception ignore) {
        }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    String a = addrs.nextElement().getHostAddress();
                    int zone = a.indexOf('%');
                    found.add(zone > 0 ? a.substring(0, zone) : a);
                }
            }
        } catch (Exception ignore) {
        }
        localAddresses = Collections.unmodifiableSet(found);
        resolvedAtMs = now;
        return localAddresses;
    }
}
