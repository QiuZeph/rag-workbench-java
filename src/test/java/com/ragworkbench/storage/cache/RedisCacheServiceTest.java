package com.ragworkbench.storage.cache;

import com.ragworkbench.contract.ParseJobStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisConnectionException;
import org.redisson.client.codec.StringCodec;

import java.time.Duration;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisCacheServiceTest {
    private final RedissonClient client = mock(RedissonClient.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RedisCacheService cache = new RedisCacheService(client, JSON, meters);

    @Test
    void usesStringCodecAndSeparateNamespacesWithExactTtls() {
        var query = stubBucket("rag:qcache:abc");
        var hyde = stubBucket("rag:hyde:question");
        cache.setQueryCache("abc", "{}");
        cache.setHyde("question", "example");
        verify(query).set("{}", Duration.ofSeconds(1800));
        verify(hyde).set("example", Duration.ofSeconds(3600));
        when(query.get()).thenReturn("{}").thenReturn(null);
        when(hyde.get()).thenReturn("example");
        assertThat(cache.getQueryCache("abc")).isEqualTo("{}");
        assertThat(cache.getQueryCache("abc")).isNull();
        assertThat(cache.getHyde("question")).isEqualTo("example");
        assertThat(counter("hit")).isEqualTo(1);
        assertThat(counter("miss")).isEqualTo(1);
    }

    @Test
    void failsOpenForQueryAndHydeWhileStatusFailuresStayVisibleToTheQueue() {
        when(client.getBucket(anyString(), same(StringCodec.INSTANCE))).thenThrow(new RedisConnectionException("offline"));
        cache.setQueryCache("abc", "{}");
        cache.setHyde("question", "example");
        assertThat(cache.getQueryCache("abc")).isNull();
        assertThat(cache.getHyde("question")).isNull();
        assertThat(counter("error")).isEqualTo(2);
        assertThatThrownBy(() -> cache.getJob("d")).isInstanceOf(RedisConnectionException.class);
    }

    @Test
    void persistsWireStatusUnderTheExistingRedisJobKeyWithoutExpiry() throws Exception {
        var status = fixture(ParseJobStatus.class);
        var bucket = stubBucket("rag:job:" + status.docId());
        cache.setJob(status);
        var encoded = JSON.writeValueAsString(status);
        verify(bucket).set(encoded);
        when(bucket.get()).thenReturn(encoded);
        assertThat(cache.getJob(status.docId())).isEqualTo(status);
        cache.deleteJob(status.docId());
        verify(bucket).delete();
    }

    @SuppressWarnings("unchecked")
    private RBucket<String> stubBucket(String key) {
        RBucket<String> bucket = mock(RBucket.class);
        when(client.<String>getBucket(key, StringCodec.INSTANCE)).thenReturn(bucket);
        return bucket;
    }

    private double counter(String tag) {
        return meters.get("rag_query_cache_total").tag("result", tag).counter().count();
    }
}
