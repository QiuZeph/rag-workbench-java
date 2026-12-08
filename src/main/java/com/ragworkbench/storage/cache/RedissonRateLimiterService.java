package com.ragworkbench.storage.cache;

import com.ragworkbench.config.RagProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
public class RedissonRateLimiterService extends ConfiguredRateLimiter {
    private final RedissonClient client;
    private final ConcurrentMap<Bucket, RRateLimiter> limiters = new ConcurrentHashMap<>();

    @Autowired
    public RedissonRateLimiterService(RedissonClient client, RagProperties properties, MeterRegistry meters) {
        this(client, properties.rateLimit(), meters);
    }

    public RedissonRateLimiterService(RedissonClient client, RagProperties.RateLimit config, MeterRegistry meters) {
        super(config, meters);
        this.client = client;
    }

    @Override
    protected boolean tryAcquire(Bucket bucket, RagProperties.RateWindow window) {
        try {
            var limiter = limiters.computeIfAbsent(bucket, key -> {
                var candidate = client.getRateLimiter("rag:rate:" + key.label());
                var period = Duration.ofSeconds(window.windowSeconds());
                if (!candidate.trySetRate(RateType.OVERALL, window.permits(), period)) {
                    var current = candidate.getConfig();
                    if (current.getRateType() != RateType.OVERALL || current.getRate() != window.permits()
                            || current.getRateInterval() != period.toMillis()) {
                        candidate.setRate(RateType.OVERALL, window.permits(), period);
                    }
                }
                return candidate;
            });
            try {
                return limiter.tryAcquire();
            } catch (RuntimeException e) {
                limiters.remove(bucket, limiter);
                throw e;
            }
        } catch (RuntimeException e) {
            return true;
        }
    }
}
