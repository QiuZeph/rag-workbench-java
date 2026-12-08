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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

@Service
public class HealthService {
    private final RagProperties properties;
    private final Repository repository;
    private final CacheService cache;
    private final DocStoreConnection docStore;
    private final ObjectStore objects;
    private final IngestQueue queue;
    private final Executor executor;

    public HealthService(RagProperties properties, Repository repository, CacheService cache, DocStoreConnection docStore,
                         ObjectStore objects, IngestQueue queue, @Qualifier("applicationTaskExecutor") Executor executor) {
        this.properties = properties;
        this.repository = repository;
        this.cache = cache;
        this.docStore = docStore;
        this.objects = objects;
        this.queue = queue;
        this.executor = executor;
    }

    public HealthResponse health() {
        var mysql = probe(repository::health, false);
        var redis = probe(cache::health, false);
        var search = probe(docStore::health, new DocStoreHealth(false, false));
        var minio = probe(objects::health, false);
        var ingest = probe(queue::health, false);
        var count = probe(docStore::count, 0L);
        var docStoreHealth = search.join();
        var services = new HealthResponse.Services(mysql.join(), redis.join(), docStoreHealth.elasticsearch(),
                docStoreHealth.milvus(), minio.join());
        boolean ready = services.mysql() && services.redis() && services.elasticsearch() && services.minio()
                && (properties.docStoreMode() == DocStoreMode.ES_ONLY || services.milvus())
                && ingest.join() && modelsConfigured();

        var llm = properties.llm().models();
        var models = new HealthResponse.Models(llm.fast(), llm.balanced(), llm.premium(),
                properties.embed().model(), properties.rerank().model(), properties.vlm().model());
        return new HealthResponse(ready ? HealthStatus.READY : HealthStatus.DEGRADED, properties.mode(),
                properties.docStoreMode(), services, models, count.join());
    }

    private boolean modelsConfigured() {
        return properties.mode() == RagMode.MOCK || configured(properties.llm().key())
                && configured(properties.embed().key()) && configured(properties.rerank().key())
                && configured(properties.vlm().key());
    }

    private static boolean configured(String key) {
        return key != null && !key.isBlank();
    }

    private <T> CompletableFuture<T> probe(Supplier<T> check, T fallback) {
        return CompletableFuture.supplyAsync(check, executor).exceptionally(failure -> fallback);
    }
}
