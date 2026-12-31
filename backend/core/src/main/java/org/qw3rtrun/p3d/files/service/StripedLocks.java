package org.qw3rtrun.p3d.files.service;

import java.util.concurrent.Callable;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * A fixed set of locks a key is hashed onto - a per-key lock that never has to be created or
 * cleaned up. Two keys sharing a stripe merely wait for each other; every section held here is a few
 * file-system and database round trips, never a stream of bytes.
 *
 * <p>A thread holds at most one stripe of one instance at a time. That is what keeps nesting two
 * instances deadlock-free - the file store always takes its id stripe before its hash stripe and
 * never the reverse - and why a section must not re-enter its own instance under another key.
 * JVM-local: one process owns the store, as one process owns the database file.
 */
final class StripedLocks {

    private final ReentrantLock[] stripes;

    StripedLocks(int count) {
        stripes = new ReentrantLock[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new ReentrantLock();
        }
    }

    <T> T call(Object key, Callable<T> section) throws Exception {
        var lock = stripes[Math.floorMod(key.hashCode(), stripes.length)];
        lock.lock();
        try {
            return section.call();
        } finally {
            lock.unlock();
        }
    }

    <T> T get(Object key, Supplier<T> section) {
        try {
            return call(key, section::get);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
