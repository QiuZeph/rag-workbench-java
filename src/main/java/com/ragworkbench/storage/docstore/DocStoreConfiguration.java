package com.ragworkbench.storage.docstore;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.RagProperties;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
class DocStoreConfiguration {
    @Bean(destroyMethod = "close")
    RestClientTransport ragElasticsearchTransport(RagProperties properties, ObjectMapper json) {
        var client = RestClient.builder(HttpHost.create(properties.es()))
                .setRequestConfigCallback(r -> r.setConnectTimeout(2500).setSocketTimeout(10000))
                .build();
        return new RestClientTransport(client, new JacksonJsonpMapper(json.copy()));
    }

    @Bean
    ElasticsearchClient ragElasticsearchClient(RestClientTransport transport) {
        return new ElasticsearchClient(transport);
    }

    @Bean
    @ConditionalOnProperty(name = "rag.doc-store-mode", havingValue = "es-only")
    EsOnlyDocStore esOnlyDocStore(ElasticsearchClient client, RagProperties properties) {
        return new EsOnlyDocStore(client, Math.toIntExact(properties.embed().dimensions()));
    }

    @Bean(destroyMethod = "close")
    @Lazy
    @ConditionalOnProperty(name = "rag.doc-store-mode", havingValue = "hybrid-dual", matchIfMissing = true)
    MilvusClientV2 ragMilvusClient(RagProperties properties) {
        String address = properties.milvus();
        String uri = address.contains("://") ? address : "http://" + address;
        return new MilvusClientV2(ConnectConfig.builder().uri(uri).connectTimeoutMs(2500).rpcDeadlineMs(10000).build());
    }

    @Bean
    @ConditionalOnProperty(name = "rag.doc-store-mode", havingValue = "hybrid-dual", matchIfMissing = true)
    HybridDualDocStore hybridDualDocStore(ElasticsearchClient es, ObjectProvider<MilvusClientV2> milvus,
                                         RagProperties properties) {
        return new HybridDualDocStore(es, milvus::getObject, Math.toIntExact(properties.embed().dimensions()));
    }
}
