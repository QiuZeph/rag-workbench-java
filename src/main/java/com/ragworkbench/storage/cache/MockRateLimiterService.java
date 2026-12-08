package com.ragworkbench.storage.cache;

import com.ragworkbench.config.RagProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "mock", matchIfMissing = true)
public class MockRateLimiterService extends ConfiguredRateLimiter {
    private final Clock clock;
    private final Map<Bucket, ArrayDeque<Long>> uses = new EnumMap<>(Bucket.class);

    @Autowired
    public MockRateLimiterService(RagProperties properties, MeterRegistry meters) {
        this(properties.rateLimit(), meters, Clock.systemUTC());
    }

    public MockRateLimiterService(RagProperties.RateLimit config, MeterRegistry meters, Clock clock) {
        super(config, meters);
        this.clock = clock;
    }

    @Override
    protected synchronized boolean tryAcquire(Bucket bucket, RagProperties.RateWindow window) {
        var times = uses.computeIfAbsent(bucket, b -> new ArrayDeque<>());
        long now = clock.millis();
        long expired = now - window.windowSeconds() * 1000L;
        while (!times.isEmpty() && times.getFirst() <= expired) times.removeFirst();
        if (times.size() >= window.permits()) return false;
        times.addLast(now);
        return true;
    }
}
