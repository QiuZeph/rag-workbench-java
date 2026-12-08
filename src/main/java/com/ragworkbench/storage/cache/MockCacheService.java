package com.ragworkbench.storage.cache;

import com.ragworkbench.contract.ParseJobStatus;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "mock", matchIfMissing = true)
public class MockCacheService implements CacheService {
    private record Expiring(String payload, long expiresAt) {}

    private static final int MAX_ENTRIES = 1000;
    private final Map<String, Expiring> queries = new LinkedHashMap<>();
    private final Map<String, Expiring> hyde = new LinkedHashMap<>();
    private final Map<String, ParseJobStatus> jobs = new ConcurrentHashMap<>();
    private final Clock clock;
    private final QueryCacheMetrics metrics;

    @Autowired
    public MockCacheService(MeterRegistry meters) {
        this(meters, Clock.systemUTC());
    }

    public MockCacheService(MeterRegistry meters, Clock clock) {
        this.clock = clock;
        this.metrics = new QueryCacheMetrics(meters);
    }

    @Override
    public synchronized String getQueryCache(String key) {
        return metrics.read(get(queries, key));
    }

    @Override
    public synchronized void setQueryCache(String key, String payload, Duration ttl) {
        put(queries, key, payload, ttl);
    }

    @Override
    public synchronized String getHyde(String query) {
        return get(hyde, query);
    }

    @Override
    public synchronized void setHyde(String query, String document) {
        put(hyde, query, document, HYDE_TTL);
    }

    private String get(Map<String, Expiring> values, String key) {
        var entry = values.get(key);
        if (entry != null && entry.expiresAt() > clock.millis()) return entry.payload();
        values.remove(key);
        return null;
    }

    private void put(Map<String, Expiring> values, String key, String payload, Duration ttl) {
        values.remove(key);
        if (ttl.isZero() || ttl.isNegative()) return;
        long now = clock.millis();
        values.put(key, new Expiring(payload, now + ttl.toMillis()));
        if (values.size() <= MAX_ENTRIES) return;
        values.values().removeIf(entry -> entry.expiresAt() <= now);
        if (values.size() > MAX_ENTRIES) values.remove(values.keySet().iterator().next());
    }

    @Override
    public ParseJobStatus getJob(String docId) {
        return jobs.get(docId);
    }

    @Override
    public void setJob(ParseJobStatus status) {
        jobs.put(status.docId(), status);
    }

    @Override
    public void deleteJob(String docId) {
        jobs.remove(docId);
    }

    @Override
    public boolean health() {
        return true;
    }
}
