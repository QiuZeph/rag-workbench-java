package com.ragworkbench.storage.cache;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.error.RagException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;

import java.util.Locale;
import java.util.Map;

public interface RateLimiterService {
    enum Bucket {
        INGEST_EMBEDDING, INGEST_MINERU, CHAT_LLM;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    void acquire(Bucket bucket);
}

abstract class ConfiguredRateLimiter implements RateLimiterService {
    private final RagProperties.RateLimit config;
    private final MeterRegistry meters;

    ConfiguredRateLimiter(RagProperties.RateLimit config, MeterRegistry meters) {
        this.config = config;
        this.meters = meters;
    }

    @Override
    public final void acquire(Bucket bucket) {
        if (!config.enabled()) return;
        boolean enabled = bucket == Bucket.CHAT_LLM ? config.chatEnabled() : config.ingestEnabled();
        if (!enabled) return;
        var window = switch (bucket) {
            case INGEST_EMBEDDING -> config.ingestEmbedding();
            case INGEST_MINERU -> config.ingestMineru();
            case CHAT_LLM -> config.chatLlm();
        };
        if (!tryAcquire(bucket, window)) {
            meters.counter("rag_rate_limit_rejected_total", "bucket", bucket.label()).increment();
            throw new RagException("RATE_LIMIT_EXCEEDED", "当前请求过于频繁，请稍后重试。", HttpStatus.TOO_MANY_REQUESTS,
                    true, Map.of("bucket", bucket.label(), "permits", window.permits(), "windowSeconds", window.windowSeconds()));
        }
    }

    protected abstract boolean tryAcquire(Bucket bucket, RagProperties.RateWindow window);
}
