package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.error.RagException;
import com.ragworkbench.observability.LangfuseTracer;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.storage.cache.RateLimiterService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

public final class ModelGateway implements LlmTextClient {
    private static final Logger LOG = LoggerFactory.getLogger(ModelGateway.class);
    private static final ThreadLocal<ModelBackend.Result> LAST_RESULT = new ThreadLocal<>();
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
        return execute(request, null, cancel).text();
    }

    public static ModelBackend.Result takeLastResult() {
        var result = LAST_RESULT.get();
        LAST_RESULT.remove();
        return result;
    }

    public ModelBackend.Result completeDetailed(GatewayRequest request, CancellationToken cancel) {
        return execute(request, null, cancel);
    }

    public String stream(GatewayRequest request, Consumer<String> onDelta, CancellationToken cancel) {
        return execute(request, java.util.Objects.requireNonNull(onDelta), cancel).text();
    }

    private ModelBackend.Result execute(GatewayRequest request, Consumer<String> sink, CancellationToken cancel) {
        LAST_RESULT.remove();
        cancel.throwIfCancelled();
        boolean mock = properties.mode() == RagMode.MOCK;
        if (!mock) ProviderHttp.requireKey(properties.llm().key(), "LLM_KEY_MISSING", "未配置语言模型 API Key。");
        var chain = mock ? List.of(request.tier()) : switch (request.tier()) {
            case FAST -> List.of(Tier.FAST, Tier.BALANCED);
            case BALANCED -> List.of(Tier.BALANCED, Tier.FAST);
            case PREMIUM -> List.of(Tier.PREMIUM, Tier.BALANCED, Tier.FAST);
        };
        record Attempt(Tier tier, String model) {}
        var attempts = new java.util.ArrayList<Attempt>(chain.size());
        var tried = new HashSet<String>();
        for (Tier tier : chain) {
            String model = model(tier);
            if (tried.add(model)) attempts.add(new Attempt(tier, model));
        }
        long overallTimeoutMs = request.timeoutMs() == null ? 60_000L : Math.max(1L, request.timeoutMs());
        long overallDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(overallTimeoutMs);
        RuntimeException failure = null;
        Tier priorTier = null;
        String priorModel = null;
        for (int idx = 0; idx < attempts.size(); idx++) {
            var attempt = attempts.get(idx);
            Tier tier = attempt.tier();
            String model = attempt.model();
            long remainingMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(overallDeadlineNanos - System.nanoTime()));
            if (!mock && remainingMs <= 0L) {
                LOG.warn("Model fallback skipped because overall call timeout was exhausted tier={} model={} overallTimeoutMs={}",
                        label(tier), model, overallTimeoutMs);
                if (failure == null) {
                    failure = ProviderHttp.error("LLM_TIMEOUT", "语言模型请求超时。", HttpStatus.GATEWAY_TIMEOUT, true);
                }
                break;
            }
            int remainingAttempts = attempts.size() - idx;
            long attemptTimeoutMs = computeAttemptTimeoutMs(remainingMs, remainingAttempts);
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
            var delivery = sink == null ? null : new StreamDelivery(sink);
            long begin = System.nanoTime();
            try {
                ModelBackend.Result result;
                if (mock) {
                    result = mock(request, delivery, cancel);
                } else {
                    var invocation = invocation(request, tier, model, attemptTimeoutMs);
                    result = delivery == null ? completeLive(invocation, cancel) : streamLive(invocation, delivery, cancel);
                }
                cancel.throwIfCancelled();
                if (result == null || result.text() == null) {
                    throw ProviderHttp.error("LLM_EMPTY_RESPONSE", "语言模型未返回文本。", HttpStatus.BAD_GATEWAY, true);
                }
                count(tierTag, model, "success");
                tokens(tierTag, model, "prompt", result.promptTokens());
                tokens(tierTag, model, "completion", result.completionTokens());
                double genMs = (System.nanoTime() - begin) / 1_000_000.0;
                String inputPreview = request.messages().isEmpty() ? "" : request.messages().getLast().content();
                LangfuseTracer.active().recordGeneration("llm." + tierTag, model, tierTag,
                        result.promptTokens(), result.completionTokens(), genMs, fallback, null, inputPreview, result.text());
                LAST_RESULT.set(result);
                return result;
            } catch (TimeoutException e) {
                LOG.warn("Model invocation timed out tier={} model={} attemptTimeoutMs={} overallTimeoutMs={}",
                        tierTag, model, attemptTimeoutMs, overallTimeoutMs);
                failure = ProviderHttp.error("LLM_TIMEOUT", "语言模型请求超时。", HttpStatus.GATEWAY_TIMEOUT, true);
                LangfuseTracer.active().recordGeneration("llm." + tierTag, model, tierTag,
                        0, 0, (System.nanoTime() - begin) / 1_000_000.0, fallback, "LLM_TIMEOUT", "", "");
            } catch (SinkFailure e) {
                count(tierTag, model, "error");
                throw e.error;
            } catch (RuntimeException e) {
                cancel.throwIfCancelled();
                if (e instanceof CancellationException) throw e;
                LOG.warn("Model invocation failed tier={} model={}: {}", tierTag, model, describeFailure(e));
                failure = sanitize(e);
                LangfuseTracer.active().recordGeneration("llm." + tierTag, model, tierTag,
                        0, 0, (System.nanoTime() - begin) / 1_000_000.0, fallback, failure.getMessage(), "", "");
            } finally {
                meters.timer("rag_model_latency_seconds", "tier", tierTag, "model", model)
                        .record(System.nanoTime() - begin, TimeUnit.NANOSECONDS);
            }
            if ((delivery != null && delivery.emitted) || !retryable(failure)) {
                count(tierTag, model, "error");
                throw failure;
            }
            priorTier = tier;
            priorModel = model;
        }
        if (priorModel != null) count(label(priorTier), priorModel, "error");
        throw failure;
    }

    private ModelBackend.Result completeLive(ModelBackend.Invocation invocation, CancellationToken cancel)
            throws TimeoutException {
        var attemptCancel = new CancellationToken();
        try (var registration = cancel.onCancel(attemptCancel::cancel)) {
            return cancel.within(invocation.timeoutMs(), () -> backend.invoke(invocation, null, attemptCancel));
        } finally {
            attemptCancel.cancel();
        }
    }

    private ModelBackend.Result streamLive(ModelBackend.Invocation invocation, StreamDelivery delivery, CancellationToken cancel)
            throws TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(invocation.timeoutMs());
        var attemptCancel = new CancellationToken();
        var channel = new StreamChannel(attemptCancel);
        var producer = Thread.ofVirtual().unstarted(() -> produce(invocation, channel, attemptCancel));
        Runnable stop = () -> {
            channel.close();
            attemptCancel.cancel();
            producer.interrupt();
        };
        try (var registration = cancel.onCancel(stop)) {
            cancel.throwIfCancelled();
            producer.start();
            for (;;) {
                switch (channel.poll(deadline)) {
                    case Delta(var text) -> {
                        cancel.throwIfCancelled();
                        if (deadline - System.nanoTime() <= 0) throw new TimeoutException();
                        delivery.accept(text);
                    }
                    case Complete(var result) -> {
                        return result;
                    }
                    case Failure(var error) -> {
                        if (error instanceof Error fatal) throw fatal;
                        throw (RuntimeException) error;
                    }
                }
            }
        } finally {
            stop.run();
        }
    }

    private void produce(ModelBackend.Invocation invocation, StreamChannel channel, CancellationToken cancel) {
        StreamItem terminal;
        try {
            cancel.throwIfCancelled();
            terminal = new Complete(backend.invoke(invocation, channel::emit, cancel));
        } catch (RuntimeException | Error error) {
            terminal = new Failure(error);
        }
        channel.finish(terminal);
    }

    static long computeAttemptTimeoutMs(long remainingMs, int remainingAttempts) {
        if (remainingMs <= 0L) return 1L;
        if (remainingAttempts <= 1) return remainingMs;
        long fallbackReserve = Math.min(8_000L, Math.max(1L, remainingMs / 4L));
        return Math.max(1L, remainingMs - fallbackReserve);
    }

    ModelBackend.Invocation invocation(GatewayRequest request, Tier tier, String model) {
        return invocation(request, tier, model, request.timeoutMs() == null ? 60_000L : request.timeoutMs());
    }

    ModelBackend.Invocation invocation(GatewayRequest request, Tier tier, String model, long timeoutMs) {
        String host = URI.create(properties.llm().url()).getHost();
        String lowerModel = model == null ? "" : model.toLowerCase(Locale.ROOT);
        boolean disableFastQwen = isBailian(host) && tier == Tier.FAST && lowerModel.startsWith("qwen");
        boolean disableConfiguredModel = isBailian(host)
                && properties.llm().disableThinkingModelPrefixes() != null
                && properties.llm().disableThinkingModelPrefixes().stream()
                .filter(p -> p != null && !p.isBlank())
                .map(p -> p.strip().toLowerCase(Locale.ROOT))
                .anyMatch(lowerModel::startsWith);
        boolean disable = disableFastQwen || disableConfiguredModel;
        return new ModelBackend.Invocation(tier, model, request.messages(), 0.0,
                request.maxTokens() == null ? 1500 : request.maxTokens(), request.json(),
                disable ? Map.of("enable_thinking", false) : Map.of(),
                (int) Math.min(Integer.MAX_VALUE, Math.max(1L, timeoutMs)));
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

    private static String describeFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RestClientResponseException rest) return "HTTP " + rest.getStatusCode().value();
            if (cause instanceof WebClientResponseException web) return "HTTP " + web.getStatusCode().value();
            if (cause instanceof RagException rag) return rag.detail().code();
        }
        return error.getClass().getSimpleName();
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
                "LLM_KEY_MISSING", "RETRIEVAL_CORPUS_CHANGED").contains(rag.detail().code())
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

    private static ModelBackend.Result mock(GatewayRequest request, StreamDelivery delivery, CancellationToken cancel) {
        String response = request.mockResponse();
        if (response == null) return new ModelBackend.Result(null, 0, 0);
        if (delivery != null) {
            for (int start = 0; start < response.length(); ) {
                cancel.throwIfCancelled();
                int end = response.offsetByCodePoints(start, Math.min(24, response.codePointCount(start, response.length())));
                delivery.accept(response.substring(start, end));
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

    private static final class StreamDelivery {
        private final Consumer<String> sink;
        private boolean emitted;

        private StreamDelivery(Consumer<String> sink) {
            this.sink = sink;
        }

        private void accept(String delta) {
            emitted = true;
            try {
                sink.accept(delta);
            } catch (RuntimeException error) {
                throw new SinkFailure(error);
            }
        }
    }

    private static final class SinkFailure extends RuntimeException {
        private final RuntimeException error;

        private SinkFailure(RuntimeException error) {
            super(error);
            this.error = error;
        }
    }

    private sealed interface StreamItem permits Delta, Complete, Failure {}
    private record Delta(String text) implements StreamItem {}
    private record Complete(ModelBackend.Result result) implements StreamItem {}
    private record Failure(Throwable error) implements StreamItem {}

    private static final class StreamChannel {
        private static final int CAPACITY = 64;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition notFull = lock.newCondition();
        private final Condition notEmpty = lock.newCondition();
        private final ArrayDeque<String> deltas = new ArrayDeque<>(CAPACITY);
        private final CancellationToken cancel;
        private StreamItem terminal;
        private boolean closed;

        private StreamChannel(CancellationToken cancel) {
            this.cancel = cancel;
        }

        private void emit(String delta) {
            if (delta == null || delta.isEmpty()) return;
            lock.lock();
            try {
                while (!closed && terminal == null && deltas.size() == CAPACITY) {
                    cancel.throwIfCancelled();
                    notFull.await();
                }
                if (closed || terminal != null) throw new CancellationException("Model attempt ended");
                cancel.throwIfCancelled();
                deltas.addLast(delta);
                notEmpty.signal();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Model producer interrupted");
            } finally {
                lock.unlock();
            }
        }

        private void finish(StreamItem item) {
            lock.lock();
            try {
                if (closed) return;
                // Publish completion even when the delta queue is full or the producer was interrupted.
                terminal = item;
                notEmpty.signal();
            } finally {
                lock.unlock();
            }
        }

        private StreamItem poll(long deadline) throws TimeoutException {
            lock.lock();
            try {
                for (;;) {
                    if (closed) throw new CancellationException("Model attempt ended");
                    cancel.throwIfCancelled();
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new TimeoutException();
                    if (!deltas.isEmpty()) {
                        notFull.signal();
                        return new Delta(deltas.removeFirst());
                    }
                    if (terminal != null) return terminal;
                    notEmpty.awaitNanos(remaining);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Model consumer interrupted");
            } finally {
                lock.unlock();
            }
        }

        private void close() {
            lock.lock();
            try {
                closed = true;
                deltas.clear();
                terminal = null;
                notFull.signalAll();
                notEmpty.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }
}
