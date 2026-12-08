package com.ragworkbench.storage.object;

import com.ragworkbench.config.RagProperties;
import io.minio.MinioClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
class MinioConfiguration {
    @Bean
    MinioObjectStore minioObjectStore(RagProperties properties) {
        var settings = properties.minio();
        var builder = MinioClient.builder().endpoint(settings.endPoint(), Math.toIntExact(settings.port()), settings.useSsl());
        if (settings.secretKey() != null && !settings.secretKey().isBlank()) {
            builder.credentials(settings.accessKey(), settings.secretKey());
        }
        var client = builder.build();
        client.setTimeout(2500, 30000, 30000);
        return new MinioObjectStore(client, settings.bucket());
    }
}
