package com.ragworkbench.health;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.DocStoreMode;
import com.ragworkbench.contract.HealthResponse;
import com.ragworkbench.contract.HealthStatus;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.storage.cache.CacheService;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.DocStoreHealth;
import com.ragworkbench.storage.object.ObjectStore;
import com.ragworkbench.storage.queue.IngestQueue;
import com.ragworkbench.storage.repo.Repository;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class HealthServiceTest {
    private final RagProperties props = mock(RagProperties.class);
    private final Repository repository = mock(Repository.class);
    private final CacheService cache = mock(CacheService.class);
    private final DocStoreConnection store = mock(DocStoreConnection.class);
    private final ObjectStore objects = mock(ObjectStore.class);
    private final IngestQueue queue = mock(IngestQueue.class);
    private final HealthService service = new HealthService(props, repository, cache, store, objects, queue, Runnable::run);

    HealthServiceTest() {
        when(props.mode()).thenReturn(RagMode.LIVE);
        when(props.docStoreMode()).thenReturn(DocStoreMode.ES_ONLY);
        when(props.llm()).thenReturn(new RagProperties.Llm("test", "http://localhost", new RagProperties.LlmModels("a", "b", "c")));
        when(props.embed()).thenReturn(new RagProperties.Embed("test", "http://localhost", "embed", 1024, 16));
        when(props.rerank()).thenReturn(new RagProperties.Rerank("test", "http://localhost", "rerank", 20));
        when(props.vlm()).thenReturn(new RagProperties.Vlm("test", "http://localhost", "vision"));
        when(repository.health()).thenReturn(true);
        when(cache.health()).thenReturn(true);
        when(store.health()).thenReturn(new DocStoreHealth(true, false));
        when(store.count()).thenReturn(458L);
        when(objects.health()).thenReturn(true);
        when(queue.health()).thenReturn(true);
    }

    @Test
    void esOnlyDoesNotRequireMilvusAndUsesIndexedChunkCount() {
        var result = service.health();
        assertThat(result.status()).isEqualTo(HealthStatus.READY);
        assertThat(result.services()).isEqualTo(new HealthResponse.Services(true, true, true, false, true));
        assertThat(result.indexedChunks()).isEqualTo(458);
    }

    @Test
    void brokerFailureDegradesReadinessWhilePreservingTheFiveHealthFields() {
        when(queue.health()).thenThrow(new IllegalStateException("offline"));
        var result = service.health();
        assertThat(result.status()).isEqualTo(HealthStatus.DEGRADED);
        assertThat(result.services()).isEqualTo(new HealthResponse.Services(true, true, true, false, true));
    }

    @Test
    void failedDocStoreProbesFallBackToFalseAndZero() {
        when(store.health()).thenThrow(new IllegalStateException("offline"));
        when(store.count()).thenThrow(new IllegalStateException("offline"));
        var result = service.health();
        assertThat(result.status()).isEqualTo(HealthStatus.DEGRADED);
        assertThat(result.services()).isEqualTo(new HealthResponse.Services(true, true, false, false, true));
        assertThat(result.indexedChunks()).isZero();
    }
}
