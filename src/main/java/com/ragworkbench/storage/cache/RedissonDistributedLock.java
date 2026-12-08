package com.ragworkbench.storage.cache;

import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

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
        lock.lock();
        try {
            return work.get();
        } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
        }
    }
}
