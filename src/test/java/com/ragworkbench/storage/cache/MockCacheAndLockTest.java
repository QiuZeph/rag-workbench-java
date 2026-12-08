package com.ragworkbench.storage.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class MockCacheAndLockTest {
    @Test
    void evictsOldestQueryOnCapacityAndCountsHitAndMiss() {
        var registry = new SimpleMeterRegistry();
        var cache = new MockCacheService(registry, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        for (int i = 0; i < 1001; i++) cache.setQueryCache("key" + i, "value");
        assertThat(cache.getQueryCache("key0")).isNull();
        assertThat(cache.getQueryCache("key1")).isEqualTo("value");
        assertThat(registry.get("rag_query_cache_total").tag("result", "hit").counter().count()).isEqualTo(1);
        assertThat(registry.get("rag_query_cache_total").tag("result", "miss").counter().count()).isEqualTo(1);
    }

    @Test
    void serializesVirtualThreadsUsingTheSameKey() {
        var lock = new MockDistributedLock();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            IntStream.range(0, 100).forEach(i -> pool.submit(() -> lock.runWithLock("doc", () -> {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                Thread.yield();
                active.decrementAndGet();
            })));
        }
        assertThat(peak).hasValue(1);
    }
}
