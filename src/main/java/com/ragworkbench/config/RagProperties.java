package com.ragworkbench.config;

import com.ragworkbench.contract.DocStoreMode;
import com.ragworkbench.contract.RagMode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("rag")
@Validated
public record RagProperties(
        @NotNull RagMode mode,
        @NotNull DocStoreMode docStoreMode,
        @NotNull @Valid DashScope dashscope,
        @NotNull @Valid Llm llm,
        @NotNull @Valid Embed embed,
        @NotNull @Valid Rerank rerank,
        @NotNull @Valid Vlm vlm,
        @NotNull @Valid Mineru mineru,
        @NotNull @Valid Mysql mysql,
        @NotBlank String es,
        @NotBlank String milvus,
        @NotBlank String redis,
        @NotNull @Valid Minio minio,
        @NotNull @Valid Budget budget,
        @Min(1) int routeTimeoutMs,
        @DefaultValue @Valid Evidence evidence,
        boolean semanticVerify,
        @NotNull @Valid Rocketmq rocketmq,
        @NotNull @Valid RateLimit rateLimit
) {
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    @ConstructorBinding
    public RagProperties(String mode, String docStoreMode, DashScope dashscope, Llm llm, Embed embed,
                         Rerank rerank, Vlm vlm, Mineru mineru, Mysql mysql, String es, String milvus,
                         String redis, Minio minio, Budget budget, int routeTimeoutMs,
                         @DefaultValue Evidence evidence, boolean semanticVerify, Rocketmq rocketmq,
                         RateLimit rateLimit) {
        this(RagMode.fromValue(nonBlankOr(mode, "mock")),
                DocStoreMode.fromValue(nonBlankOr(docStoreMode, "hybrid-dual")),
                dashscope, llm, embed, rerank, vlm, mineru, mysql, es, milvus, redis, minio, budget,
                routeTimeoutMs, evidence, semanticVerify, rocketmq, rateLimit);
    }

    public RagProperties {
        if (dashscope != null) {
            llm = llm == null ? null : new Llm(
                    nonBlankOr(llm.key(), dashscope.key()), nonBlankOr(llm.url(), dashscope.compatUrl()),
                    llm.models(), llm.disableThinkingModelPrefixes());
            embed = embed == null ? null : new Embed(
                    nonBlankOr(embed.key(), dashscope.key()), nonBlankOr(embed.url(), dashscope.compatUrl()),
                    embed.model(), embed.dimensions(), embed.batch());
            rerank = rerank == null ? null : new Rerank(
                    nonBlankOr(rerank.key(), dashscope.key()), nonBlankOr(rerank.url(), dashscope.rerankUrl()),
                    rerank.model(), rerank.candidates());
        }

        boolean live = mode == RagMode.LIVE;
        evidence = new Evidence(
                evidence.rerank().withDefaults(live ? 0.60965718 : 0.2, live ? 0.63426673 : 0.35),
                evidence.local().withDefaults(live ? 0.20882448 : 0.2, live ? 0.21013459 : 0.35));
    }

    private static String nonBlankOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    public record DashScope(String key, @NotBlank String compatUrl, @NotBlank String rerankUrl) {
        public DashScope {
            key = key == null ? "" : key.strip();
        }
    }

    public record Llm(
            String key,
            @NotBlank String url,
            @NotNull @Valid LlmModels models,
            @DefaultValue("deepseek") java.util.List<String> disableThinkingModelPrefixes
    ) {
        @ConstructorBinding
        public Llm {
            disableThinkingModelPrefixes = disableThinkingModelPrefixes == null
                    ? java.util.List.of("deepseek")
                    : java.util.List.copyOf(disableThinkingModelPrefixes);
        }

        public Llm(String key, String url, LlmModels models) {
            this(key, url, models, java.util.List.of("deepseek"));
        }
    }

    public record LlmModels(@NotBlank String fast, @NotBlank String balanced, @NotBlank String premium) {}

    public record Embed(
            String key, @NotBlank String url, @NotBlank String model,
            @Min(1) @Max(MAX_SAFE_INTEGER) long dimensions, @Min(1) @Max(16) int batch
    ) {}

    public record Rerank(String key, @NotBlank String url, @NotBlank String model, @Min(1) @Max(100) int candidates) {}

    public record Vlm(String key, @NotBlank String url, @NotBlank String model) {}

    public record Mineru(String key, @NotBlank String url) {}

    public record Mysql(
            @NotBlank String host, @Min(1) @Max(MAX_SAFE_INTEGER) long port,
            @NotBlank String user, String password, @NotBlank String database
    ) {}

    public record Minio(
            @NotBlank String endPoint, @Min(1) @Max(MAX_SAFE_INTEGER) long port, boolean useSsl,
            @NotBlank String accessKey, String secretKey, @NotBlank String bucket
    ) {}

    public record Budget(
            @Min(0) @Max(MAX_SAFE_INTEGER) long rerank, @Min(0) @Max(MAX_SAFE_INTEGER) long llm
    ) {}

    public record Evidence(@DefaultValue @Valid Thresholds rerank, @DefaultValue @Valid Thresholds local) {}

    public record Thresholds(Double refuse, Double weak) {
        Thresholds withDefaults(double defaultRefuse, double defaultWeak) {
            return new Thresholds(refuse == null ? defaultRefuse : refuse, weak == null ? defaultWeak : weak);
        }

        @AssertTrue(message = "thresholds must satisfy 0 <= refuse <= weak <= 1")
        public boolean isOrdered() {
            return refuse != null && weak != null && 0 <= refuse && refuse <= weak && weak <= 1;
        }
    }

    public record Rocketmq(@NotBlank String nameServer, @DefaultValue("3") @Min(0) @Max(16) int maxRetries) {
        @ConstructorBinding
        public Rocketmq {}

        public Rocketmq(String nameServer) {
            this(nameServer, 3);
        }
    }

    public record RateWindow(@Min(1) int permits, @Min(1) int windowSeconds) {}

    public record RateLimit(
            boolean enabled, boolean ingestEnabled, boolean chatEnabled,
            @Valid RateWindow ingestEmbedding, @Valid RateWindow ingestMineru, @Valid RateWindow chatLlm
    ) {
        @ConstructorBinding
        public RateLimit {
            if (ingestEmbedding == null) ingestEmbedding = new RateWindow(120, 60);
            if (ingestMineru == null) ingestMineru = new RateWindow(20, 60);
            if (chatLlm == null) chatLlm = new RateWindow(60, 60);
        }

        public RateLimit(boolean enabled, boolean ingestEnabled, boolean chatEnabled) {
            this(enabled, ingestEnabled, chatEnabled, null, null, null);
        }
    }
}
