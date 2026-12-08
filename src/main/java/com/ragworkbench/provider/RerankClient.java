package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.shared.TextUtils;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class RerankClient {
    private final RagProperties properties;
    private final ProviderHttp.Transport transport;
    private final MeterRegistry meters;

    public RerankClient(RagProperties properties, ProviderHttp.Transport transport, MeterRegistry meters) {
        this.properties = properties;
        this.transport = transport;
        this.meters = meters;
    }

    public static double termCoverage(String query, String document) {
        var terms = new HashSet<>(TextUtils.tokenize(query));
        if (terms.isEmpty()) return 0;
        var body = new HashSet<>(TextUtils.tokenize(document));
        return (double) terms.stream().filter(body::contains).count() / terms.size();
    }

    public List<Double> rerank(String query, List<String> documents, EvalBudget budget, CancellationToken cancel) {
        cancel.throwIfCancelled();
        if (documents.isEmpty()) return List.of();
        var config = properties.rerank();
        boolean mock = properties.mode() == RagMode.MOCK;
        if (!mock) ProviderHttp.requireKey(config.key(), "RERANK_KEY_MISSING", "未配置 Rerank API Key。");
        try (var registration = cancel.interruptCurrentThread()) {
            return ProviderHttp.retry(() -> {
                cancel.throwIfCancelled();
                if (budget != null) budget.useRerank();
                long begin = System.nanoTime();
                try {
                    List<Double> result = mock ? documents.stream().map(document -> {
                        cancel.throwIfCancelled();
                        return termCoverage(query, document);
                    }).toList() : live(query, documents, config);
                    cancel.throwIfCancelled();
                    count(config.model(), "success");
                    return result;
                } catch (RuntimeException error) {
                    count(config.model(), "error");
                    cancel.throwIfCancelled();
                    throw error;
                } finally {
                    meters.timer("rag_model_latency_seconds", "tier", "rerank", "model", config.model())
                            .record(System.nanoTime() - begin, TimeUnit.NANOSECONDS);
                }
            });
        } catch (RuntimeException error) {
            cancel.throwIfCancelled();
            throw error;
        }
    }

    private List<Double> live(String query, List<String> documents, RagProperties.Rerank config) {
        var request = ProviderHttp.post(config.url(), config.key(), Map.of("query", query, "documents", documents,
                "model", config.model(), "top_n", documents.size()), 30);
        var response = ProviderHttp.json(transport, request);
        var results = response == null ? null : response.path("results");
        if (results == null || !results.isArray()) {
            throw ProviderHttp.error("RERANK_INVALID_RESPONSE", "重排模型响应格式无效。", HttpStatus.BAD_GATEWAY, true);
        }
        double[] scores = new double[documents.size()];
        for (var result : results) {
            var index = result.path("index");
            var score = result.path("relevance_score");
            if (index.isIntegralNumber() && index.canConvertToInt() && index.intValue() >= 0
                    && index.intValue() < scores.length && score.isNumber() && Double.isFinite(score.doubleValue())) {
                scores[index.intValue()] = Math.clamp(score.doubleValue(), 0.0, 1.0);
            }
        }
        return Arrays.stream(scores).boxed().toList();
    }

    private void count(String model, String outcome) {
        meters.counter("rag_model_calls_total", "tier", "rerank", "model", model, "outcome", outcome).increment();
    }
}
