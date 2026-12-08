package com.ragworkbench.storage.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

final class QueryCacheMetrics {
    private final Counter hit;
    private final Counter miss;
    private final Counter error;

    QueryCacheMetrics(MeterRegistry meters) {
        hit = meters.counter("rag_query_cache_total", "result", "hit");
        miss = meters.counter("rag_query_cache_total", "result", "miss");
        error = meters.counter("rag_query_cache_total", "result", "error");
    }

    String read(String value) {
        (value == null ? miss : hit).increment();
        return value;
    }

    void error() {
        error.increment();
    }
}
