package com.ragworkbench.storage.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ParseJobStatus;
import io.micrometer.core.instrument.MeterRegistry;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
public class RedisCacheService implements CacheService {
    private static final String QUERY_PREFIX = "rag:qcache:";
    private static final String HYDE_PREFIX = "rag:hyde:";
    private static final String JOB_PREFIX = "rag:job:";

    private final RedissonClient client;
    private final ObjectMapper json;
    private final QueryCacheMetrics metrics;

    public RedisCacheService(RedissonClient client, ObjectMapper json, MeterRegistry meters) {
        this.client = client;
        this.json = json;
        this.metrics = new QueryCacheMetrics(meters);
    }

    @Override
    public String getQueryCache(String key) {
        try {
            return metrics.read(bucket(QUERY_PREFIX + key).get());
        } catch (RuntimeException e) {
            metrics.error();
            return null;
        }
    }

    @Override
    public void setQueryCache(String key, String payload, Duration ttl) {
        try {
            var bucket = bucket(QUERY_PREFIX + key);
            if (ttl.isZero() || ttl.isNegative()) {
                bucket.delete();
            } else {
                bucket.set(payload, ttl);
            }
        } catch (RuntimeException e) {
            metrics.error();
        }
    }

    @Override
    public String getHyde(String query) {
        try {
            return bucket(HYDE_PREFIX + query).get();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void setHyde(String query, String document) {
        try {
            bucket(HYDE_PREFIX + query).set(document, HYDE_TTL);
        } catch (RuntimeException ignored) {
            // HyDE caching is optional during a Redis outage.
        }
    }

    @Override
    public ParseJobStatus getJob(String docId) {
        String value = bucket(JOB_PREFIX + docId).get();
        try {
            return value == null ? null : json.readValue(value, ParseJobStatus.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not decode ingest job status");
        }
    }

    @Override
    public void setJob(ParseJobStatus status) {
        try {
            bucket(JOB_PREFIX + status.docId()).set(json.writeValueAsString(status));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not encode ingest job status");
        }
    }

    @Override
    public void deleteJob(String docId) {
        bucket(JOB_PREFIX + docId).delete();
    }

    private RBucket<String> bucket(String key) {
        return client.getBucket(key, StringCodec.INSTANCE);
    }

    @Override
    public boolean health() {
        try {
            return client.getNodesGroup().pingAll(2, TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
