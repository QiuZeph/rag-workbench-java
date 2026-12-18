package com.ragworkbench.observability;

import com.ragworkbench.config.LangfuseProperties;
import com.ragworkbench.provider.ProviderHttp;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Lightweight, async, bounded Langfuse ingestion tracer (default OFF).
 * Posts standard {@code /api/public/ingestion} batches with HTTP Basic Auth.
 * Never throws or blocks callers on queue overflow or network failure.
 */
@Component
public final class LangfuseTracer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LangfuseTracer.class);
    private static final LangfuseTracer NOOP = new LangfuseTracer(LangfuseProperties.disabled(), false);
    private static final AtomicReference<LangfuseTracer> ACTIVE = new AtomicReference<>(NOOP);
    private static final ThreadLocal<TraceContext> CONTEXT = new ThreadLocal<>();

    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern BEARER = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._\\-]{8,}");
    private static final Pattern API_KEY = Pattern.compile("(?i)\\b(sk|pk|lf-pk|lf-sk|ak)-[A-Za-z0-9_\\-]{8,}\\b");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern CN_PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern CN_ID = Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)");

    public record TraceContext(String traceId, String spanId) {}

    public interface Scope extends AutoCloseable {
        Scope NOOP_SCOPE = () -> {};
        default void setAttribute(String key, Object value) {}
        default void recordError(Throwable error) {}
        default void recordError(String message) {}
        @Override void close();
    }

    private final LangfuseProperties properties;
    private final boolean active;
    private final ArrayBlockingQueue<Map<String, Object>> queue;
    private final HttpClient http;
    private final URI ingestionUri;
    private final String authHeader;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong droppedCount = new AtomicLong();
    private final AtomicLong sentBatches = new AtomicLong();
    private final AtomicLong failedBatches = new AtomicLong();
    private final Thread worker;

    @Autowired
    public LangfuseTracer(LangfuseProperties properties) {
        this(properties, true);
    }

    public LangfuseTracer(LangfuseProperties properties, boolean registerGlobal) {
        this.properties = properties == null ? LangfuseProperties.disabled() : properties;
        this.active = this.properties.isConfigured();
        if (this.active) {
            this.queue = new ArrayBlockingQueue<>(this.properties.maxQueueSize());
            this.http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(this.properties.timeoutMs()))
                    .build();
            String base = this.properties.baseUrl().replaceAll("/+$", "");
            this.ingestionUri = URI.create(base + "/api/public/ingestion");
            String creds = Base64.getEncoder().encodeToString(
                    (this.properties.publicKey() + ":" + this.properties.secretKey()).getBytes(StandardCharsets.UTF_8));
            this.authHeader = "Basic " + creds;
            this.running.set(true);
            this.worker = Thread.ofPlatform().daemon(true).name("langfuse-exporter").start(this::runLoop);
        } else {
            this.queue = null;
            this.http = null;
            this.ingestionUri = null;
            this.authHeader = null;
            this.worker = null;
        }
        if (registerGlobal) {
            ACTIVE.set(this);
        }
    }

    public static LangfuseTracer active() {
        return ACTIVE.get();
    }

    public static AutoCloseable installGlobal(LangfuseTracer tracer) {
        LangfuseTracer previous = ACTIVE.getAndSet(tracer == null ? NOOP : tracer);
        return () -> ACTIVE.set(previous);
    }

    public boolean isEnabled() {
        return active;
    }

    public long droppedCount() {
        return droppedCount.get();
    }

    public long sentBatches() {
        return sentBatches.get();
    }

    public long failedBatches() {
        return failedBatches.get();
    }

    public static TraceContext capture() {
        return CONTEXT.get();
    }

    public static AutoCloseable attach(TraceContext ctx) {
        if (ctx == null) return Scope.NOOP_SCOPE;
        TraceContext prev = CONTEXT.get();
        CONTEXT.set(ctx);
        return () -> {
            if (prev == null) CONTEXT.remove();
            else CONTEXT.set(prev);
        };
    }

    public Scope startSpan(String name, Map<String, Object> metadata) {
        if (!active) return Scope.NOOP_SCOPE;
        TraceContext parent = CONTEXT.get();
        String nowIso = Instant.now().toString();
        String traceId;
        String parentObsId = null;
        boolean createdTrace = false;
        if (parent == null) {
            traceId = UUID.randomUUID().toString();
            createdTrace = true;
            var body = new LinkedHashMap<String, Object>();
            body.put("id", traceId);
            body.put("name", name);
            body.put("timestamp", nowIso);
            body.put("metadata", sanitizeMap(metadata));
            enqueue("trace-create", body, nowIso);
        } else {
            traceId = parent.traceId();
            parentObsId = parent.spanId();
        }
        String spanId = UUID.randomUUID().toString();
        CONTEXT.set(new TraceContext(traceId, spanId));
        var attrs = new LinkedHashMap<String, Object>();
        if (metadata != null) attrs.putAll(metadata);
        final String fParentObsId = parentObsId;
        final boolean fCreatedTrace = createdTrace;
        return new Scope() {
            private final AtomicBoolean closed = new AtomicBoolean(false);
            private volatile String errorMsg;

            @Override
            public void setAttribute(String key, Object value) {
                if (key != null && value != null) attrs.put(key, value);
            }

            @Override
            public void recordError(Throwable error) {
                if (error != null) {
                    this.errorMsg = error.getClass().getSimpleName()
                            + (error.getMessage() == null ? "" : ": " + sanitizeText(error.getMessage(), 200));
                }
            }

            @Override
            public void recordError(String message) {
                if (message != null && !message.isBlank()) {
                    this.errorMsg = sanitizeText(message, 200);
                }
            }

            @Override
            public void close() {
                if (!closed.compareAndSet(false, true)) return;
                try {
                    String endIso = Instant.now().toString();
                    var body = new LinkedHashMap<String, Object>();
                    body.put("id", spanId);
                    body.put("traceId", traceId);
                    if (fParentObsId != null) body.put("parentObservationId", fParentObsId);
                    body.put("name", name);
                    body.put("startTime", nowIso);
                    body.put("endTime", endIso);
                    body.put("metadata", sanitizeMap(attrs));
                    if (errorMsg != null) {
                        body.put("level", "ERROR");
                        body.put("statusMessage", errorMsg);
                    }
                    enqueue("span-create", body, endIso);
                } finally {
                    if (fCreatedTrace || parent == null) CONTEXT.remove();
                    else CONTEXT.set(parent);
                }
            }
        };
    }

    public void recordGeneration(String name, String model, String tier, long promptTokens, long completionTokens,
                                 double durationMs, boolean fallback, String error, String inputPreview, String outputPreview) {
        if (!active) return;
        TraceContext ctx = CONTEXT.get();
        String nowIso = Instant.now().toString();
        String startIso = Instant.now().minusMillis(Math.max(0L, (long) durationMs)).toString();
        String traceId;
        String parentObsId = null;
        if (ctx == null) {
            traceId = UUID.randomUUID().toString();
            enqueue("trace-create", Map.of("id", traceId, "name", name, "timestamp", startIso), startIso);
        } else {
            traceId = ctx.traceId();
            parentObsId = ctx.spanId();
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("id", UUID.randomUUID().toString());
        body.put("traceId", traceId);
        if (parentObsId != null) body.put("parentObservationId", parentObsId);
        body.put("name", name);
        body.put("model", model);
        body.put("startTime", startIso);
        body.put("endTime", nowIso);
        body.put("usage", Map.of(
                "input", Math.max(0L, promptTokens),
                "output", Math.max(0L, completionTokens),
                "total", Math.max(0L, promptTokens) + Math.max(0L, completionTokens)));
        body.put("metadata", Map.of(
                "tier", tier == null ? "" : tier,
                "fallback", fallback,
                "durationMs", Math.round(durationMs * 100.0) / 100.0));
        if (properties.includeRawText()) {
            if (inputPreview != null) body.put("input", sanitizeSecretsOnly(inputPreview, 800));
            if (outputPreview != null) body.put("output", sanitizeSecretsOnly(outputPreview, 800));
        } else {
            body.put("input", Map.of("redacted", true, "chars", inputPreview == null ? 0 : inputPreview.length()));
            body.put("output", Map.of("redacted", true, "chars", outputPreview == null ? 0 : outputPreview.length()));
        }
        if (error != null && !error.isBlank()) {
            body.put("level", "ERROR");
            body.put("statusMessage", sanitizeText(error, 200));
        }
        enqueue("generation-create", body, nowIso);
    }

    private void enqueue(String type, Map<String, Object> body, String timestamp) {
        if (!active || queue == null) return;
        var event = new LinkedHashMap<String, Object>();
        event.put("id", UUID.randomUUID().toString());
        event.put("type", type);
        event.put("timestamp", timestamp);
        event.put("body", body);
        if (!queue.offer(event)) {
            droppedCount.incrementAndGet();
        }
    }

    private void runLoop() {
        while (running.get() || !queue.isEmpty()) {
            try {
                var first = queue.poll(properties.flushIntervalMs(), TimeUnit.MILLISECONDS);
                if (first == null) continue;
                var batch = new ArrayList<Map<String, Object>>(64);
                batch.add(first);
                queue.drainTo(batch, 63);
                sendBatch(batch);
            } catch (InterruptedException e) {
                if (!running.get()) break;
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                LOG.debug("Langfuse exporter loop error: {}", t.getMessage());
            }
        }
    }

    public void flush(long timeoutMs) {
        if (!active || queue == null) return;
        long deadline = System.currentTimeMillis() + Math.max(50L, timeoutMs);
        while (!queue.isEmpty() && System.currentTimeMillis() < deadline) {
            var batch = new ArrayList<Map<String, Object>>(64);
            queue.drainTo(batch, 64);
            if (!batch.isEmpty()) sendBatch(batch);
        }
    }

    private void sendBatch(List<Map<String, Object>> batch) {
        try {
            String payload = ProviderHttp.json(Map.of("batch", batch));
            var request = HttpRequest.newBuilder(ingestionUri)
                    .timeout(Duration.ofMillis(properties.timeoutMs()))
                    .header("Authorization", authHeader)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<Void> resp = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                sentBatches.incrementAndGet();
            } else {
                failedBatches.incrementAndGet();
                LOG.debug("Langfuse ingestion returned HTTP {}", resp.statusCode());
            }
        } catch (Exception e) {
            failedBatches.incrementAndGet();
            LOG.debug("Langfuse ingestion failed: {}", e.getClass().getSimpleName());
        }
    }

    private Map<String, Object> sanitizeMap(Map<String, Object> input) {
        if (input == null || input.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String, Object>();
        for (var e : input.entrySet()) {
            Object v = e.getValue();
            if (v == null) continue;
            if (v instanceof String s) {
                out.put(e.getKey(), properties.includeRawText() ? sanitizeSecretsOnly(s, 400) : sanitizeText(s, 160));
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    public static String sanitizeText(String text, int maxChars) {
        if (text == null) return "";
        String cleaned = THINK_BLOCK.matcher(text).replaceAll("");
        cleaned = sanitizeSecretsOnly(cleaned, maxChars * 2);
        cleaned = EMAIL.matcher(cleaned).replaceAll("[EMAIL]");
        cleaned = CN_PHONE.matcher(cleaned).replaceAll("[PHONE]");
        cleaned = CN_ID.matcher(cleaned).replaceAll("[ID]");
        return cleaned.length() <= maxChars ? cleaned : cleaned.substring(0, maxChars) + "...";
    }

    private static String sanitizeSecretsOnly(String text, int maxChars) {
        if (text == null) return "";
        String cleaned = THINK_BLOCK.matcher(text).replaceAll("");
        cleaned = BEARER.matcher(cleaned).replaceAll("Bearer [REDACTED]");
        cleaned = API_KEY.matcher(cleaned).replaceAll("[KEY_REDACTED]");
        return cleaned.length() <= maxChars ? cleaned : cleaned.substring(0, maxChars) + "...";
    }

    @PreDestroy
    @Override
    public void close() {
        if (!active) return;
        running.set(false);
        if (worker != null) worker.interrupt();
        flush(1_000L);
        ACTIVE.compareAndSet(this, NOOP);
    }
}
