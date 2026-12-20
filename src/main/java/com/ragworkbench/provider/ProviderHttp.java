package com.ragworkbench.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.error.RagException;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

public final class ProviderHttp {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @FunctionalInterface
    public interface Transport {
        Response send(HttpRequest request) throws IOException, InterruptedException;
    }

    public record Response(int status, InputStream body) implements AutoCloseable {
        public Response(int status, byte[] bytes) {
            this(status, new ByteArrayInputStream(bytes));
        }

        @Override public void close() throws IOException { body.close(); }
    }

    private ProviderHttp() {}

    public static Transport transport() {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        return request -> {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            return new Response(response.statusCode(), response.body());
        };
    }

    static String endpoint(String base, String path) {
        return base.replaceFirst("/+$", "") + path;
    }

    public static String encode(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static HttpRequest.Builder request(String url, String key, int seconds) {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(seconds));
        if (key != null && !key.isBlank()) request.header("Authorization", "Bearer " + key);
        return request;
    }

    static HttpRequest post(String url, String key, Object body, int seconds) {
        return request(url, key, seconds).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json(body))).build();
    }

    public static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to serialize request", e);
        }
    }

    public static JsonNode read(String json) throws IOException {
        return JSON.readTree(json);
    }

    static JsonNode json(Transport transport, HttpRequest request) {
        return exchange(transport, request, JSON::readTree);
    }

    @FunctionalInterface
    interface BodyReader<T> {
        T read(InputStream stream) throws IOException;
    }

    static <T> T exchange(Transport transport, HttpRequest request, BodyReader<T> reader) {
        var cancel = new CancellationToken();
        try {
            return cancel.within(request.timeout().orElse(Duration.ofSeconds(30)).toMillis(),
                    () -> exchangeOnce(transport, request, reader, cancel));
        } catch (TimeoutException e) {
            cancel.expire();
            throw error("PROVIDER_TIMEOUT", "模型服务请求超时。", HttpStatus.GATEWAY_TIMEOUT, true);
        } catch (CancellationException e) {
            cancel.cancel();
            throw error("PROVIDER_INTERRUPTED", "模型请求已中断。", HttpStatus.SERVICE_UNAVAILABLE, false);
        } finally {
            cancel.cancel();
        }
    }

    private static <T> T exchangeOnce(Transport transport, HttpRequest request, BodyReader<T> reader,
                                      CancellationToken cancel) {
        try (var response = transport.send(request); var ignored = cancel.onCancel(() -> closeQuietly(response))) {
            int code = response.status();
            if (code < 200 || code >= 300) {
                throw new RagException("PROVIDER_HTTP_ERROR", "模型服务请求失败。", HttpStatus.BAD_GATEWAY,
                        code == 408 || code == 429 || code >= 500, Map.of("upstreamStatus", code));
            }
            return reader.read(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw error("PROVIDER_INTERRUPTED", "模型请求已中断。", HttpStatus.SERVICE_UNAVAILABLE, false);
        } catch (IOException e) {
            throw error("PROVIDER_IO_ERROR", "无法读取模型服务响应。", HttpStatus.BAD_GATEWAY, true);
        }
    }

    private static void closeQuietly(Response response) {
        try {
            response.close();
        } catch (IOException ignored) {
            // The exchange already ended due to cancellation or timeout.
        }
    }

    static <T> T retry(Supplier<T> operation) {
        for (int attempt = 1; ; attempt++) {
            try {
                return operation.get();
            } catch (RagException e) {
                if (attempt == 3 || !e.detail().retryable()) throw e;
                sleep(100L << (attempt - 1));
            }
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw error("PROVIDER_INTERRUPTED", "模型请求已中断。", HttpStatus.SERVICE_UNAVAILABLE, false);
        }
    }

    static RagException error(String code, String message, HttpStatus status, boolean retryable) {
        return new RagException(code, message, status, retryable, Map.of());
    }

    static void requireKey(String key, String code, String message) {
        if (key == null || key.isBlank()) throw error(code, message, HttpStatus.SERVICE_UNAVAILABLE, false);
    }
}
