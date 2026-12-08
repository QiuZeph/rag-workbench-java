package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.storage.cache.RateLimiterService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class Phase2ProviderConfiguration {
    @Bean ProviderHttp.Transport providerTransport() { return ProviderHttp.transport(); }

    @Bean EmbeddingClient embeddingClient(RagProperties properties, RateLimiterService limiter, ProviderHttp.Transport transport) {
        return EmbeddingClient.create(properties, limiter, transport);
    }

    @Bean LlmTextClient llmTextClient(RagProperties properties, ProviderHttp.Transport transport) {
        return LlmTextClient.create(properties, transport);
    }

    @Bean MineruClient mineruClient(RagProperties properties, RateLimiterService limiter, ProviderHttp.Transport transport) {
        return new MineruClient(properties, limiter, transport);
    }

    @Bean VlmOcrClient vlmOcrClient(RagProperties properties, ProviderHttp.Transport transport) {
        return VlmOcrClient.create(properties, transport);
    }
}
