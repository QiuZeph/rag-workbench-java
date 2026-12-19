package com.ragworkbench.config;

import com.ragworkbench.contract.DocStoreMode;
import com.ragworkbench.contract.RagMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class RagPropertiesTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(RagConfiguration.class);

    @Test
    void mockDefaultsMatchBaseline() {
        context.run(app -> {
            var rag = app.getBean(RagProperties.class);
            assertThat(rag.mode()).isEqualTo(RagMode.MOCK);
            assertThat(rag.docStoreMode()).isEqualTo(DocStoreMode.HYBRID_DUAL);
            assertThat(rag.evidence().rerank()).isEqualTo(new RagProperties.Thresholds(0.2, 0.35));
            assertThat(rag.evidence().local()).isEqualTo(new RagProperties.Thresholds(0.2, 0.35));
            assertThat(rag.llm().url()).isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1");
            assertThat(rag.llm().disableThinkingModelPrefixes()).containsExactly("deepseek");
            assertThat(rag.embed().dimensions()).isEqualTo(1024);
            assertThat(rag.embed().batch()).isEqualTo(16);
            assertThat(rag.rerank().candidates()).isEqualTo(20);
            assertThat(rag.mysql().port()).isEqualTo(33307);
            assertThat(rag.redis()).isEqualTo("redis://127.0.0.1:16390");
            assertThat(rag.rocketmq().nameServer()).isEqualTo("127.0.0.1:19876");
            assertThat(rag.semanticVerify()).isFalse();
        });
    }

    @Test
    void liveUsesCalibratedThresholdsAndProviderFallbacks() {
        context.withPropertyValues("RAG_MODE=live", "DOC_STORE_MODE=es-only",
                        "DASHSCOPE_API_KEY=test-placeholder", "LLM_API_KEY=  ", "EMBED_API_KEY=embedding-placeholder",
                        "RERANK_URL=", "G1_LOCAL_WEAK_THRESHOLD=0.3")
                .run(app -> {
                    var rag = app.getBean(RagProperties.class);
                    assertThat(rag.mode()).isEqualTo(RagMode.LIVE);
                    assertThat(rag.docStoreMode()).isEqualTo(DocStoreMode.ES_ONLY);
                    assertThat(rag.llm().key()).isEqualTo("test-placeholder");
                    assertThat(rag.embed().key()).isEqualTo("embedding-placeholder");
                    assertThat(rag.rerank().url()).isEqualTo("https://dashscope.aliyuncs.com/compatible-api/v1/reranks");
                    assertThat(rag.evidence().rerank()).isEqualTo(new RagProperties.Thresholds(0.60965718, 0.63426673));
                    assertThat(rag.evidence().local()).isEqualTo(new RagProperties.Thresholds(0.20882448, 0.3));
                    assertThat(rag.llm().disableThinkingModelPrefixes()).containsExactly("deepseek");
                });
    }

    @Test
    void customDisableThinkingModelPrefixesBindCorrectly() {
        context.withPropertyValues("rag.llm.disable-thinking-model-prefixes=deepseek,qwq")
                .run(app -> {
                    var rag = app.getBean(RagProperties.class);
                    assertThat(rag.llm().disableThinkingModelPrefixes()).containsExactly("deepseek", "qwq");
                });
        context.withPropertyValues("rag.llm.disable-thinking-model-prefixes=")
                .run(app -> {
                    var rag = app.getBean(RagProperties.class);
                    assertThat(rag.llm().disableThinkingModelPrefixes()).isEmpty();
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"RAG_MODE=invalid", "DOC_STORE_MODE=hybrid_dual", "EMBED_BATCH_SIZE=17",
            "RERANK_TOP_CANDIDATES=0", "MAX_EVAL_LLM_CALLS=-1", "ROUTE_TIMEOUT_MS=0",
            "G1_LOCAL_REFUSE_THRESHOLD=0.5", "G1_RERANK_WEAK_THRESHOLD=NaN"})
    void invalidSettingsFailValidation(String setting) {
        context.withPropertyValues(setting).run(app -> assertThat(app).hasFailed());
    }
}
