package com.ragworkbench.storage.cache;

import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
public class RedissonDistributedLock implements DistributedLock {
    private final RedissonClient client;

    public RedissonDistributedLock(RedissonClient client) {
        this.client = client;
    }

    @Override
    public <T> T runWithLock(String key, Supplier<T> work) {
        var lock = client.getLock("rag:lock:" + key);
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Lock acquisition interrupted");
        }
        Throwable primary = null;
        try {
            return work.get();
        } catch (RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            try {
                if (lock.isHeldByCurrentThread()) lock.unlock();
            } catch (RuntimeException | Error unlockFailure) {
                if (primary == null) throw unlockFailure;
                if (primary != unlockFailure) primary.addSuppressed(unlockFailure);
            }
        }
    }
}
