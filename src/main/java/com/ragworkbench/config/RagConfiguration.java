package com.ragworkbench.config;

import com.ragworkbench.eval.EvalProperties;
import com.ragworkbench.mcp.McpHttpProperties;
import org.openapitools.jackson.nullable.JsonNullableModule;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({RagProperties.class, EvalProperties.class, McpHttpProperties.class,
        AgenticProperties.class, PreprocessReviewProperties.class, PdfRoutingProperties.class,
        EnrichmentProperties.class, LangfuseProperties.class, PptProperties.class, UrlSubdocProperties.class})
public class RagConfiguration {
    @Bean
    JsonNullableModule jsonNullableModule() {
        return new JsonNullableModule();
    }
}
