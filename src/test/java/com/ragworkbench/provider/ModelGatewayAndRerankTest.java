package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.error.RagException;
import com.ragworkbench.storage.cache.MockRateLimiterService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.ragworkbench.Phase3Fixtures.*;
import static com.ragworkbench.provider.LlmCompletionRequest.Tier.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;

class ModelGatewayAndRerankTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @Test
    void routesAllTiersAndOnlyOverridesThinkingForBailianFastQwen() {
        var calls = new ConcurrentLinkedQueue<ModelBackend.Invocation>();
        ModelBackend backend = (invocation, sink, cancel) -> {
            calls.add(invocation);
            return new ModelBackend.Result("OK", 4, 2);
        };
        var gateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, backend);
        for (var tier : List.of(FAST, BALANCED, PREMIUM)) gateway.complete(request(tier, null, false, null), new CancellationToken());
        new ModelGateway(properties(RagMode.LIVE, "https://other.example/v1"), ignored -> {}, meters, backend)
                .complete(request(FAST, null, false, null), new CancellationToken());
        var glmFast = properties(RagMode.LIVE);
        when(glmFast.llm()).thenReturn(new RagProperties.Llm("stub-key", BAILIAN, new RagProperties.LlmModels("glm-5.4", "b", "p")));
        new ModelGateway(glmFast, ignored -> {}, meters, backend).complete(request(FAST, null, false, null), new CancellationToken());
        assertThat(calls).extracting(ModelBackend.Invocation::model)
                .containsExactly("qwen-fast", "glm-5.4", "qwen-premium", "qwen-fast", "glm-5.4");
        assertThat(calls).allSatisfy(call -> {
            assertThat(call.temperature()).isZero();
            assertThat(call.maxTokens()).isEqualTo(50);
            assertThat(call.json()).isTrue();
        });
        assertThat(calls).extracting(ModelBackend.Invocation::extraBody)
                .containsExactly(Map.of("enable_thinking", false), Map.of(), Map.of(), Map.of(), Map.of());
    }

    @Test
    void disablesThinkingForConfiguredBailianModelPrefixesWithoutAffectingOtherModelsOrHosts() {
        var calls = new ConcurrentLinkedQueue<ModelBackend.Invocation>();
        ModelBackend backend = (invocation, sink, cancel) -> {
            calls.add(invocation);
            return new ModelBackend.Result("OK", 4, 2, "stop", 0L);
        };

        // 1) Bailian + default prefix ["deepseek"]: disables thinking for deepseek across BALANCED/PREMIUM and both json=true/false
        var bailianDeepseek = properties(RagMode.LIVE);
        when(bailianDeepseek.llm()).thenReturn(new RagProperties.Llm("stub-key", BAILIAN,
                new RagProperties.LlmModels("qwen4-35b-a3b", "deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1214")));
        var gw = new ModelGateway(bailianDeepseek, ignored -> {}, meters, backend);
        gw.complete(new GatewayRequest(BALANCED, List.of(new LlmCompletionRequest.Message("user", "plan")), true, 1200, "", null, false, 5000), new CancellationToken());
        gw.complete(new GatewayRequest(PREMIUM, List.of(new LlmCompletionRequest.Message("user", "answer")), false, 900, "", null, false, 5000), new CancellationToken());

        // 2) Non-Bailian host + deepseek: must NOT inject enable_thinking
        var otherHost = properties(RagMode.LIVE, "https://other.example/v1");
        when(otherHost.llm()).thenReturn(new RagProperties.Llm("stub-key", "https://other.example/v1",
                new RagProperties.LlmModels("qwen4-35b-a3b", "deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1214")));
        new ModelGateway(otherHost, ignored -> {}, meters, backend)
                .complete(request(BALANCED, null, false, null), new CancellationToken());

        // 3) Explicitly empty disableThinkingModelPrefixes on Bailian: must NOT inject enable_thinking for deepseek
        var disabledCfg = properties(RagMode.LIVE);
        when(disabledCfg.llm()).thenReturn(new RagProperties.Llm("stub-key", BAILIAN,
                new RagProperties.LlmModels("qwen4-35b-a3b", "deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1214"),
                List.of()));
        new ModelGateway(disabledCfg, ignored -> {}, meters, backend)
                .complete(request(BALANCED, null, false, null), new CancellationToken());

        assertThat(calls).extracting(ModelBackend.Invocation::extraBody)
                .containsExactly(
                        Map.of("enable_thinking", false),
                        Map.of("enable_thinking", false),
                        Map.of(),
                        Map.of());
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 502, 504})
    void fallsBackBeforeStreamingAndRecordsUsage(int status) {
        var gateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, (call, sink, cancel) -> {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            if (call.tier() == PREMIUM) throw failure(status);
            sink.accept("fallback");
            return new ModelBackend.Result("fallback", 13, 7);
        });
        var budget = new EvalBudget(2, 0);
        var chunks = new ArrayList<String>();
        assertThat(gateway.stream(request(PREMIUM, budget, false, null), chunks::add, new CancellationToken()))
                .isEqualTo("fallback");
        assertThat(chunks).containsExactly("fallback");
        assertThat(budget.llmCalls()).isEqualTo(2);
        assertThat(meters.get("rag_model_fallback_total").tags("from_tier", "premium", "from_model", "qwen-premium",
                "to_model", "glm-5.4").counter().count()).isEqualTo(1);
        assertThat(meters.get("rag_model_calls_total").tags("tier", "premium", "model", "qwen-premium",
                "outcome", "fallback").counter().count()).isEqualTo(1);
        assertThat(meters.get("rag_model_calls_total").tags("model", "glm-5.4", "outcome", "success").counter().count()).isEqualTo(1);
        assertThat(meters.get("rag_model_tokens_total").tags("model", "glm-5.4", "kind", "prompt").counter().count()).isEqualTo(13);
        assertThat(meters.get("rag_model_tokens_total").tags("model", "glm-5.4", "kind", "completion").counter().count()).isEqualTo(7);
        assertThat(meters.get("rag_model_latency_seconds").tag("model", "qwen-premium").timer().count()).isEqualTo(1);
    }

    @Test
    void handlesAnActualDeadlineAndDoesNotFallbackAfterFirstDelta() {
        var parent = new CancellationToken();
        var firstAttempt = new AtomicReference<CancellationToken>();
        var gateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, (call, sink, cancel) -> {
            if (call.tier() == FAST) {
                firstAttempt.set(cancel);
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cancel.throwIfCancelled();
                }
            }
            return new ModelBackend.Result("balanced", 1, 1);
        });
        assertThat(gateway.complete(request(FAST, null, false, 120), parent)).isEqualTo("balanced");
        assertThat(firstAttempt.get().isCancelled()).isTrue();
        assertThat(parent.isCancelled()).isFalse();
        var sent = new ArrayList<String>();
        var singleAttempt = new AtomicInteger();
        var streaming = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, (call, sink, cancel) -> {
            singleAttempt.incrementAndGet();
            sink.accept("first");
            sink.accept("second");
            throw failure(503);
        });
        assertThatThrownBy(() -> streaming.stream(request(FAST, null, false, null), sent::add, new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(sent).containsExactly("first", "second");
                });
        assertThat(singleAttempt).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void consumerFailurePropagatesOnCallerAndUnblocksProducerWithoutFallback(boolean corpusChanged) throws Exception {
        var attempts = new AtomicInteger();
        var queued = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var producerFailure = new AtomicReference<RuntimeException>();
        var consumerThread = new AtomicReference<Thread>();
        var gateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, (call, sink, cancel) -> {
            attempts.incrementAndGet();
            try {
                for (int i = 0; i < 10_000; i++) {
                    sink.accept("delta " + i);
                    if (i == 15) queued.countDown();
                }
                return new ModelBackend.Result("done", 1, 1);
            } catch (RuntimeException error) {
                producerFailure.set(error);
                throw error;
            } finally {
                exited.countDown();
            }
        });
        var parent = new CancellationToken();
        var expected = corpusChanged
                ? new RagException("RETRIEVAL_CORPUS_CHANGED", "stub", HttpStatus.CONFLICT, true, Map.of())
                : new IllegalStateException("consumer failed");
        assertThatThrownBy(() -> gateway.stream(request(PREMIUM, null, false, 2500), delta -> {
            consumerThread.set(Thread.currentThread());
            try {
                assertThat(queued.await(1, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            }
            throw expected;
        }, parent)).isSameAs(expected);
        assertThat(consumerThread.get()).isSameAs(Thread.currentThread());
        assertThat(exited.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(producerFailure.get()).isInstanceOf(CancellationException.class);
        assertThat(attempts).hasValue(1);
        assertThat(parent.isCancelled()).isFalse();
    }

    @Test
    void corpusChangedFromBackendIsNonRetryable() {
        var attempts = new AtomicInteger();
        var expected = new RagException("RETRIEVAL_CORPUS_CHANGED", "stub", HttpStatus.CONFLICT, true, Map.of());
        var gateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, (call, sink, cancel) -> {
            attempts.incrementAndGet();
            throw expected;
        });
        assertThatThrownBy(() -> gateway.stream(request(PREMIUM, null, false, null), ignored -> {}, new CancellationToken()))
                .isSameAs(expected);
        assertThat(attempts).hasValue(1);
    }

    @Test
    void budgetStopsFallbackAndConcurrentAttemptsNeverOverspend() {
        var budget = new EvalBudget(1, 0);
        var calls = new AtomicInteger();
        var gateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, (call, sink, cancel) -> {
            calls.incrementAndGet();
            throw failure(429);
        });
        assertThatThrownBy(() -> gateway.complete(request(PREMIUM, budget, false, null), new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, error -> assertThat(error.detail().code()).isEqualTo("EVAL_BUDGET_EXCEEDED"));
        assertThat(calls).hasValue(1);
        assertThat(meters.find("rag_model_fallback_total").counter()).isNull();

        var shared = new EvalBudget(0, 7);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) executor.submit(() -> {
                try { shared.useRerank(); } catch (RagException ignored) {}
            });
        }
        assertThat(shared.rerankCalls()).isEqualTo(7);
    }

    @Test
    void mockStreamsCodePointsAndHonorsChatRateLimitAndCancellation() {
        var limiterConfig = new RagProperties.RateLimit(true, false, true, null, null, new RagProperties.RateWindow(1, 60));
        var limiter = new MockRateLimiterService(limiterConfig, meters, Clock.systemUTC());
        var gateway = new ModelGateway(properties(RagMode.MOCK), limiter, meters, null);
        var budget = new EvalBudget(3, 0);
        var tokens = new ArrayList<String>();
        var request = request(FAST, budget, true, null);
        gateway.stream(request, tokens::add, new CancellationToken());
        assertThat(tokens).hasSize(3).allSatisfy(token -> assertThat(token.codePointCount(0, token.length())).isBetween(1, 24));
        assertThat(String.join("", tokens)).isEqualTo(request.mockResponse());
        assertThatThrownBy(() -> gateway.complete(request, new CancellationToken())).isInstanceOfSatisfying(RagException.class,
                error -> assertThat(error.detail().code()).isEqualTo("RATE_LIMIT_EXCEEDED"));
        var cancel = new CancellationToken();
        assertThatThrownBy(() -> gateway.stream(request(FAST, budget, false, null), delta -> cancel.cancel(), cancel))
                .isInstanceOf(CancellationException.class);
        assertThat(budget.llmCalls()).isEqualTo(2);
    }

    @Test
    void reranksOneBatchPreservesOrderClampsAndChargesRetries() {
        var calls = new AtomicInteger();
        var config = properties(RagMode.LIVE);
        var client = new RerankClient(config, request -> {
            assertThat(request.uri().toString()).isEqualTo(config.rerank().url());
            assertThat(request.method()).isEqualTo("POST");
            int attempt = calls.incrementAndGet();
            if (attempt == 1) return new ProviderHttp.Response(429, new byte[0]);
            return new ProviderHttp.Response(200, """
                    {"results":[{"index":2,"relevance_score":1.2},{"index":0,"relevance_score":0.7},
                    {"index":1,"relevance_score":-0.2},{"index":8,"relevance_score":0.9}]}
                    """.getBytes(StandardCharsets.UTF_8));
        }, meters);
        var budget = new EvalBudget(0, 2);
        assertThat(client.rerank("fan", List.of("fan", "belt", "heat"), budget, new CancellationToken()))
                .containsExactly(.7, 0.0, 1.0);
        assertThat(calls).hasValue(2);
        assertThat(budget.rerankCalls()).isEqualTo(2);
        assertThatThrownBy(() -> client.rerank("fan", List.of("fan"), budget, new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, error -> assertThat(error.detail().code()).isEqualTo("EVAL_BUDGET_EXCEEDED"));
        assertThat(meters.get("rag_model_calls_total").tags("tier", "rerank", "outcome", "error").counter().count()).isEqualTo(1);
        assertThat(meters.get("rag_model_latency_seconds").tag("tier", "rerank").timer().count()).isEqualTo(2);
        assertThat(RerankClient.termCoverage("VFD fan fan", "vfd panel")).isEqualTo(.5);
        assertThat(new RerankClient(properties(RagMode.MOCK), null, meters)
                .rerank("fan", List.of("fan", "belt"), new EvalBudget(0, 1), new CancellationToken())).containsExactly(1.0, 0.0);
    }

    private static GatewayRequest request(LlmCompletionRequest.Tier tier, EvalBudget budget, boolean online, Integer timeout) {
        return new GatewayRequest(tier, List.of(new LlmCompletionRequest.Message("user", "test")), true, 50,
                "😀".repeat(49), budget, online, timeout);
    }

    private static RagException failure(int status) {
        return new RagException("STUB", "stub", HttpStatus.valueOf(status), true, Map.of());
    }
}
