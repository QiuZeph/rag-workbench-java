package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.error.RagException;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.storage.cache.RateLimiterService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class ModelGateway implements LlmTextClient {
    private final RagProperties properties;
    private final RateLimiterService limiter;
    private final MeterRegistry meters;
    private final ModelBackend backend;

    public ModelGateway(RagProperties properties, RateLimiterService limiter, MeterRegistry meters, ModelBackend backend) {
        this.properties = properties;
        this.limiter = limiter;
        this.meters = meters;
        this.backend = backend;
    }

    @Override public String complete(LlmCompletionRequest request) {
        return complete(new GatewayRequest(request.tier(), request.messages(), request.json(), request.maxTokens(),
                request.mockResponse(), null, false, null), new CancellationToken());
    }

    public String complete(GatewayRequest request, CancellationToken cancel) {
        return execute(request, null, cancel);
    }

    public String stream(GatewayRequest request, Consumer<String> onDelta, CancellationToken cancel) {
        return execute(request, java.util.Objects.requireNonNull(onDelta), cancel);
    }

    private String execute(GatewayRequest request, Consumer<String> sink, CancellationToken cancel) {
        cancel.throwIfCancelled();
        boolean mock = properties.mode() == RagMode.MOCK;
        if (!mock) ProviderHttp.requireKey(properties.llm().key(), "LLM_KEY_MISSING", "未配置语言模型 API Key。");
        var chain = mock ? List.of(request.tier()) : switch (request.tier()) {
            case FAST -> List.of(Tier.FAST, Tier.BALANCED);
            case BALANCED -> List.of(Tier.BALANCED, Tier.FAST);
            case PREMIUM -> List.of(Tier.PREMIUM, Tier.BALANCED, Tier.FAST);
        };
        var tried = new HashSet<String>();
        RuntimeException failure = null;
        Tier priorTier = null;
        String priorModel = null;
        for (Tier tier : chain) {
            String model = model(tier);
            if (!tried.add(model)) continue;
            try {
                cancel.throwIfCancelled();
                if (request.rateLimited()) limiter.acquire(RateLimiterService.Bucket.CHAT_LLM);
                if (request.budget() != null) request.budget().useLlm();
            } catch (RuntimeException error) {
                if (priorModel != null) count(label(priorTier), priorModel, "error");
                throw error;
            }
            String tierTag = label(tier);
            boolean fallback = priorModel != null;
            if (fallback) {
                count(label(priorTier), priorModel, "fallback");
                meters.counter("rag_model_fallback_total", "from_tier", label(priorTier),
                        "from_model", priorModel, "to_model", model).increment();
            }
            var attempt = new StreamAttempt(sink, cancel);
            long begin = System.nanoTime();
            try {
                ModelBackend.Result result;
                if (mock) {
                    result = mock(request, attempt, cancel);
                } else {
                    var invocation = invocation(request, tier, model);
                    result = cancel.within(invocation.timeoutMs(),
                            () -> backend.invoke(invocation, sink == null ? null : attempt::emit, cancel));
                }
                cancel.throwIfCancelled();
                if (result == null || result.text() == null) {
                    throw ProviderHttp.error("LLM_EMPTY_RESPONSE", "语言模型未返回文本。", HttpStatus.BAD_GATEWAY, true);
                }
                count(tierTag, model, "success");
                tokens(tierTag, model, "prompt", result.promptTokens());
                tokens(tierTag, model, "completion", result.completionTokens());
                return result.text();
            } catch (TimeoutException e) {
                failure = ProviderHttp.error("LLM_TIMEOUT", "语言模型请求超时。", HttpStatus.GATEWAY_TIMEOUT, true);
            } catch (RuntimeException e) {
                cancel.throwIfCancelled();
                if (e instanceof CancellationException) throw e;
                failure = sanitize(e);
            } finally {
                attempt.close();
                meters.timer("rag_model_latency_seconds", "tier", tierTag, "model", model)
                        .record(System.nanoTime() - begin, TimeUnit.NANOSECONDS);
            }
            if (attempt.emitted() || !retryable(failure)) {
                count(tierTag, model, "error");
                throw failure;
            }
            priorTier = tier;
            priorModel = model;
        }
        count(label(priorTier), priorModel, "error");
        throw failure;
    }

    ModelBackend.Invocation invocation(GatewayRequest request, Tier tier, String model) {
        String host = URI.create(properties.llm().url()).getHost();
        boolean disable = isBailian(host) && tier == Tier.FAST && model.toLowerCase(Locale.ROOT).startsWith("qwen");
        return new ModelBackend.Invocation(tier, model, request.messages(), 0.0,
                request.maxTokens() == null ? 1500 : request.maxTokens(), request.json(),
                disable ? Map.of("enable_thinking", false) : Map.of(),
                request.timeoutMs() == null ? 30_000 : request.timeoutMs());
    }

    static boolean isBailian(String host) {
        if (host == null) return false;
        String name = host.toLowerCase(Locale.ROOT);
        return name.equals("dashscope.aliyuncs.com") || name.endsWith(".maas.aliyuncs.com")
                || name.matches("dashscope-[a-z-]+\\.aliyuncs\\.com");
    }

    public static void rethrowControlFailure(RuntimeException failure, CancellationToken cancel) {
        cancel.throwIfCancelled();
        if (failure instanceof CancellationException || failure instanceof RagException rag
                && ("EVAL_BUDGET_EXCEEDED".equals(rag.detail().code()) || "RATE_LIMIT_EXCEEDED".equals(rag.detail().code()))) {
            throw failure;
        }
    }

    private static RuntimeException sanitize(RuntimeException error) {
        if (error instanceof RagException) return error;
        boolean transientFailure = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            int status = switch (cause) {
                case RestClientResponseException rest -> rest.getStatusCode().value();
                case WebClientResponseException web -> web.getStatusCode().value();
                default -> 0;
            };
            if (status != 0) {
                transientFailure = status == 408 || status == 429 || status >= 500;
                break;
            }
            if (cause instanceof IOException || cause instanceof TimeoutException
                    || cause instanceof org.springframework.ai.retry.TransientAiException) transientFailure = true;
        }
        return ProviderHttp.error("LLM_REQUEST_FAILED", "语言模型请求失败。", HttpStatus.BAD_GATEWAY, transientFailure);
    }

    private static boolean retryable(RuntimeException failure) {
        return failure instanceof RagException rag && !List.of("EVAL_BUDGET_EXCEEDED", "RATE_LIMIT_EXCEEDED",
                "LLM_KEY_MISSING").contains(rag.detail().code())
                && (rag.detail().retryable() || rag.status().value() == 429
                || rag.status().is5xxServerError() && !"LLM_REQUEST_FAILED".equals(rag.detail().code()));
    }

    private String model(Tier tier) {
        var models = properties.llm().models();
        return switch (tier) {
            case FAST -> models.fast();
            case BALANCED -> models.balanced();
            case PREMIUM -> models.premium();
        };
    }

    private static ModelBackend.Result mock(GatewayRequest request, StreamAttempt stream, CancellationToken cancel) {
        String response = request.mockResponse();
        if (response == null) return new ModelBackend.Result(null, 0, 0);
        if (stream.sink != null) {
            for (int start = 0; start < response.length(); ) {
                cancel.throwIfCancelled();
                int end = response.offsetByCodePoints(start, Math.min(24, response.codePointCount(start, response.length())));
                stream.emit(response.substring(start, end));
                start = end;
            }
        }
        long prompt = request.messages().stream().mapToLong(message -> estimate(message.content())).sum();
        return new ModelBackend.Result(response, prompt, estimate(response));
    }

    private static long estimate(String text) { return (text.codePointCount(0, text.length()) + 3L) / 4; }
    private static String label(Tier tier) { return tier.name().toLowerCase(Locale.ROOT); }
    private void count(String tier, String model, String outcome) {
        meters.counter("rag_model_calls_total", "tier", tier, "model", model, "outcome", outcome).increment();
    }
    private void tokens(String tier, String model, String kind, long count) {
        meters.counter("rag_model_tokens_total", "tier", tier, "model", model, "kind", kind).increment(Math.max(0, count));
    }

    private static final class StreamAttempt {
        private final Consumer<String> sink;
        private final CancellationToken cancel;
        private boolean closed;
        private boolean emitted;

        private StreamAttempt(Consumer<String> sink, CancellationToken cancel) {
            this.sink = sink;
            this.cancel = cancel;
        }

        private void emit(String delta) {
            if (delta == null || delta.isEmpty()) return;
            synchronized (this) {
                if (closed) throw new CancellationException("Model attempt ended");
                cancel.throwIfCancelled();
                emitted = true;
                sink.accept(delta);
            }
        }

        private synchronized void close() { closed = true; }
        private synchronized boolean emitted() { return emitted; }
    }
}
