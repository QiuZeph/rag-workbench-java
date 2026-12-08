package com.ragworkbench.storage.cache;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "mock", matchIfMissing = true)
public class MockDistributedLock implements DistributedLock {
    private static final class Entry {
        private final ReentrantLock lock = new ReentrantLock();
        // Updated only inside the map's atomic compute for this key.
        private int references;
    }

    private final ConcurrentHashMap<String, Entry> locks = new ConcurrentHashMap<>();

    @Override
    public <T> T runWithLock(String key, Supplier<T> work) {
        var entry = locks.compute(key, (id, current) -> {
            var selected = current == null ? new Entry() : current;
            selected.references++;
            return selected;
        });
        boolean acquired = false;
        try {
            entry.lock.lockInterruptibly();
            acquired = true;
            return work.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Lock acquisition interrupted");
        } finally {
            try {
                if (acquired) entry.lock.unlock();
            } finally {
                locks.compute(key, (id, current) -> --current.references == 0 ? null : current);
            }
        }
    }
}
