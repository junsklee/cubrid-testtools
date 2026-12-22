package com.navercorp.cubridqa.builder.exec;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * shell_release_slot_at_script_end: the rest of a run after its script has ended (container
 * exit and removal, then the scratch and work directories) done in the background, so the
 * run's slot is free for the next run. The number of such teardowns in flight is limited; over
 * the limit the caller finishes the run in line, as without the switch.
 */
public final class SlotRelease {
    private static final Logger logger = Logger.getLogger(SlotRelease.class.getName());
    private static final Set<Path> HANDED_OVER = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger();
    private static final ExecutorService EXEC = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "shell-teardown");
        t.setDaemon(true);
        return t;
    });

    private SlotRelease() {}

    /**
     * Runs {@code teardown} in the background unless {@code maxInFlight} teardowns are already
     * running. {@code workDir}, when not null, is a test work directory the teardown removes
     * itself: {@link #takesOver(Path)} then tells the orchestrator to leave it alone.
     *
     * @return false when the limit is reached: nothing was started, the caller tears down in line
     */
    public static boolean inBackground(int maxInFlight, Path workDir, Runnable teardown) {
        if (IN_FLIGHT.incrementAndGet() > Math.max(1, maxInFlight)) {
            IN_FLIGHT.decrementAndGet();
            return false;
        }
        if (workDir != null) HANDED_OVER.add(workDir);
        try {
            EXEC.execute(() -> {
                try {
                    teardown.run();
                } catch (RuntimeException e) {
                    logger.log(Level.WARNING, "Background teardown failed", e);
                } finally {
                    IN_FLIGHT.decrementAndGet();
                }
            });
        } catch (RuntimeException rejected) {
            IN_FLIGHT.decrementAndGet();
            if (workDir != null) HANDED_OVER.remove(workDir);
            return false;
        }
        return true;
    }

    /**
     * True, once, for a work directory whose removal a background teardown has taken over: the
     * orchestrator must not delete it under a container that is still exiting.
     */
    public static boolean takesOver(Path workDir) {
        return workDir != null && HANDED_OVER.remove(workDir);
    }

    public static int inFlight() {
        return IN_FLIGHT.get();
    }
}
