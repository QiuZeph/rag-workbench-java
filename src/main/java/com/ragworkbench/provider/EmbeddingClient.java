package com.ragworkbench.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.shared.TextUtils;
import com.ragworkbench.storage.cache.RateLimiterService;
import org.springframework.http.HttpStatus;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@FunctionalInterface
public interface EmbeddingClient {
    List<float[]> embed(List<String> texts);

    static EmbeddingClient create(RagProperties properties, RateLimiterService limiter, ProviderHttp.Transport transport) {
        var config = properties.embed();
        int dimensions = Math.toIntExact(config.dimensions());
        if (properties.mode() == RagMode.MOCK) {
            return texts -> texts.stream().map(text -> mockEmbedding(text, dimensions)).toList();
        }
        return texts -> {
            if (texts.isEmpty()) return List.of();
            ProviderHttp.requireKey(config.key(), "EMBED_KEY_MISSING", "未配置 Embedding API Key。");
            var output = new ArrayList<float[]>(texts.size());
            for (int offset = 0; offset < texts.size(); offset += config.batch()) {
                var batch = texts.subList(offset, Math.min(texts.size(), offset + config.batch()));
                limiter.acquire(RateLimiterService.Bucket.INGEST_EMBEDDING);
                var request = ProviderHttp.post(ProviderHttp.endpoint(config.url(), "/embeddings"), config.key(),
                        Map.of("input", batch, "model", config.model(), "dimensions", dimensions, "encoding_format", "float"), 30);
                output.addAll(ProviderHttp.retry(() -> vectors(ProviderHttp.json(transport, request), batch.size(), dimensions)));
            }
            return List.copyOf(output);
        };
    }

    static float[] mockEmbedding(String text, int dimensions) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        var sum = new int[dimensions];
        for (String token : TextUtils.tokenize(text)) {
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            int head = ByteBuffer.wrap(hash).order(ByteOrder.LITTLE_ENDIAN).getInt();
            sum[Integer.remainderUnsigned(head, dimensions)] += (hash[4] & 1) != 0 ? 1 : -1;
        }
        double norm = Math.sqrt(Arrays.stream(sum).mapToDouble(x -> (double) x * x).sum());
        var result = new float[dimensions];
        if (norm > 0) {
            for (int i = 0; i < dimensions; i++) result[i] = (float) (sum[i] / norm);
        }
        return result;
    }

    private static List<float[]> vectors(JsonNode response, int count, int dimensions) {
        JsonNode entries = response == null ? null : response.get("data");
        if (entries == null || !entries.isArray() || entries.size() != count) throw invalidResponse();
        var ordered = new float[count][];
        for (var entry : entries) {
            var index = entry.path("index");
            var vector = entry.path("embedding");
            if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0
                    || index.intValue() >= count || ordered[index.intValue()] != null
                    || !vector.isArray() || vector.size() != dimensions) throw invalidResponse();
            var row = new float[dimensions];
            for (int i = 0; i < dimensions; i++) {
                var value = vector.get(i);
                if (!value.isNumber() || !Float.isFinite(value.floatValue())) throw invalidResponse();
                row[i] = value.floatValue();
            }
            ordered[index.intValue()] = row;
        }
        return Arrays.asList(ordered);
    }

    private static RuntimeException invalidResponse() {
        return ProviderHttp.error("EMBED_INVALID_RESPONSE", "向量批次结构或维度不符。", HttpStatus.BAD_GATEWAY, true);
    }
}
