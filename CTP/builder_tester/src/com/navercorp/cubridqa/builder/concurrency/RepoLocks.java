package com.navercorp.cubridqa.builder.concurrency;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One lock per git checkout the Builder changes (the CUBRID source, the shell and SQL testcase
 * repositories). Concurrent requests fetch and check out in the same checkout: two at once failed
 * on index.lock or a ref lock, and two fetches of different branches each read the other's
 * FETCH_HEAD and pinned the wrong commit.
 */
public final class RepoLocks {

    private static final ConcurrentHashMap<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private RepoLocks() {
    }

    /** The lock of the checkout at dir (the same lock for every spelling of its path). */
    public static ReentrantLock of(File dir) {
        String key;
        try {
            key = dir.getCanonicalPath();
        } catch (IOException e) {
            key = dir.getAbsolutePath();
        }
        return LOCKS.computeIfAbsent(key, k -> new ReentrantLock(true));
    }

    /** Runs body holding the lock of the checkout at dir. */
    public static <T> T with(File dir, Callable<T> body) throws Exception {
        ReentrantLock lock = of(dir);
        lock.lockInterruptibly();
        try {
            return body.call();
        } finally {
            lock.unlock();
        }
    }
}
