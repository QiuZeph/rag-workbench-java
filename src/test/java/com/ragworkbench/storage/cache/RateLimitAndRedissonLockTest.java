package com.ragworkbench.storage.cache;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.error.RagException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisConnectionException;

import java.time.Clock;
import java.time.Duration;

import static com.ragworkbench.storage.cache.RateLimiterService.Bucket.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RateLimitAndRedissonLockTest {
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final RagProperties.RateWindow one = new RagProperties.RateWindow(1, 60);
    private final RagProperties.RateLimit config = new RagProperties.RateLimit(true, true, true, one, one, one);

    @Test
    void mockRejectsWithinABucketAndRecordsThe429Metric() {
        var limiter = new MockRateLimiterService(config, metrics, Clock.systemUTC());
        limiter.acquire(INGEST_EMBEDDING);
        limiter.acquire(INGEST_MINERU);
        limiter.acquire(CHAT_LLM);
        assertThatThrownBy(() -> limiter.acquire(INGEST_EMBEDDING)).isInstanceOfSatisfying(RagException.class, e -> {
            assertThat(e.status().value()).isEqualTo(429);
            assertThat(e.detail().code()).isEqualTo("RATE_LIMIT_EXCEEDED");
            assertThat(e.detail().retryable()).isTrue();
            assertThat(e.detail().details()).containsEntry("bucket", "ingest_embedding");
        });
        assertThat(metrics.get("rag_rate_limit_rejected_total").tag("bucket", "ingest_embedding").counter().count())
                .isEqualTo(1);
    }

    @Test
    void redissonUsesAClusterWideBucketAndOpensOnRedisFailure() {
        var client = mock(RedissonClient.class);
        var bucket = mock(RRateLimiter.class);
        when(client.getRateLimiter("rag:rate:chat_llm")).thenReturn(bucket);
        when(bucket.trySetRate(RateType.OVERALL, 1, Duration.ofSeconds(60))).thenReturn(true);
        when(bucket.tryAcquire()).thenReturn(true, false).thenThrow(new RedisConnectionException("offline"));
        var limiter = new RedissonRateLimiterService(client, config, metrics);
        limiter.acquire(CHAT_LLM);
        assertThatThrownBy(() -> limiter.acquire(CHAT_LLM)).isInstanceOfSatisfying(RagException.class,
                e -> assertThat(e.detail().code()).isEqualTo("RATE_LIMIT_EXCEEDED"));
        assertThatCode(() -> limiter.acquire(CHAT_LLM)).doesNotThrowAnyException();
        verify(bucket).trySetRate(RateType.OVERALL, 1, Duration.ofSeconds(60));
        assertThat(metrics.get("rag_rate_limit_rejected_total").tag("bucket", "chat_llm").counter().count()).isEqualTo(1);
    }

    @Test
    void disabledRateLimitsDoNotContactRedis() {
        var client = mock(RedissonClient.class);
        var limiter = new RedissonRateLimiterService(client, new RagProperties.RateLimit(true, true, false), metrics);
        limiter.acquire(CHAT_LLM);
        verifyNoInteractions(client);
    }

    @Test
    void redissonReleasesAfterAnExceptionOnlyWhenThreadStillOwnsLock() {
        var client = mock(RedissonClient.class);
        var lock = mock(RLock.class);
        when(client.getLock("rag:lock:d")).thenReturn(lock);
        when(lock.isHeldByCurrentThread()).thenReturn(true, false);
        var service = new RedissonDistributedLock(client);
        assertThatThrownBy(() -> service.runWithLock("d", () -> { throw new IllegalArgumentException("work failed"); }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.runWithLock("d", () -> 42)).isEqualTo(42);
        var calls = inOrder(lock);
        calls.verify(lock).lock();
        calls.verify(lock).isHeldByCurrentThread();
        calls.verify(lock).unlock();
        calls.verify(lock).lock();
        calls.verify(lock).isHeldByCurrentThread();
        calls.verifyNoMoreInteractions();
        verify(lock, times(1)).unlock();
    }
}
