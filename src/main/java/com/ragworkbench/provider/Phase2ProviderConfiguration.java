package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.storage.cache.RateLimiterService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class Phase2ProviderConfiguration {
    @Bean ProviderHttp.Transport providerTransport() { return ProviderHttp.transport(); }

    @Bean EmbeddingClient embeddingClient(RagProperties properties, RateLimiterService limiter, ProviderHttp.Transport transport) {
        return EmbeddingClient.create(properties, limiter, transport);
    }

    @Bean ModelGateway modelGateway(RagProperties properties, RateLimiterService limiter, MeterRegistry meters) {
        return new ModelGateway(properties, limiter, meters, new SpringAiModelBackend(properties.llm()));
    }

    @Bean RerankClient rerankClient(RagProperties properties, ProviderHttp.Transport transport, MeterRegistry meters) {
        return new RerankClient(properties, transport, meters);
    }

    @Bean MineruClient mineruClient(RagProperties properties, RateLimiterService limiter, ProviderHttp.Transport transport) {
        return new MineruClient(properties, limiter, transport);
    }

    @Bean VlmOcrClient vlmOcrClient(RagProperties properties, ProviderHttp.Transport transport) {
        return VlmOcrClient.create(properties, transport);
    }
}
