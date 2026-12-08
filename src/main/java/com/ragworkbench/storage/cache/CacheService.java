package com.ragworkbench.storage.cache;

import com.ragworkbench.contract.ParseJobStatus;

import java.time.Duration;

public interface CacheService {
    Duration QUERY_TTL = Duration.ofSeconds(1800);
    Duration HYDE_TTL = Duration.ofSeconds(3600);

    String getQueryCache(String key);

    default void setQueryCache(String key, String payload) {
        setQueryCache(key, payload, QUERY_TTL);
    }

    void setQueryCache(String key, String payload, Duration ttl);
    String getHyde(String query);
    void setHyde(String query, String document);

    // Queue callers need to distinguish a backend outage from an absent job.
    ParseJobStatus getJob(String docId);
    void setJob(ParseJobStatus status);
    void deleteJob(String docId);
    boolean health();
}
