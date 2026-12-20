package com.ragworkbench.provider;

import com.ragworkbench.error.RagException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class ProviderHttpTest {
    @Test
    void reportsOnlyUpstreamStatusWithoutResponseBody() {
        var request = HttpRequest.newBuilder(URI.create("http://localhost")).build();
        for (int status : new int[]{401, 429, 503}) {
            var error = assertThrows(RagException.class, () ->
                    ProviderHttp.exchange(ignored -> new ProviderHttp.Response(status, "private".getBytes()),
                            request, InputStream::read));
            assertThat(error.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
            assertThat(error.detail().details()).containsOnlyKeys("upstreamStatus").containsEntry("upstreamStatus", status);
            assertThat(error.detail().retryable()).isEqualTo(status != 401);
            assertThat(error.detail().toString()).doesNotContain("private");
        }
    }

    @Test
    void timesOutAndClosesStalledResponseBody() throws Exception {
        var closed = new CountDownLatch(1);
        var readExited = new CountDownLatch(1);
        var body = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    while (true) {
                        try {
                            closed.await();
                            throw new IOException("Response body closed");
                        } catch (InterruptedException ignored) {
                            // This stream only unblocks when closed.
                        }
                    }
                } finally {
                    readExited.countDown();
                }
            }

            @Override
            public void close() {
                closed.countDown();
            }
        };
        var request = HttpRequest.newBuilder(URI.create("http://localhost"))
                .timeout(Duration.ofMillis(250)).build();
        try {
            var exception = assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                    assertThrows(RagException.class, () ->
                            ProviderHttp.exchange(ignored -> new ProviderHttp.Response(200, body), request,
                                    InputStream::read)));
            assertThat(exception.detail().code()).isEqualTo("PROVIDER_TIMEOUT");
            assertThat(exception.status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
            assertThat(exception.detail().retryable()).isTrue();
            assertThat(closed.getCount()).isZero();
            assertThat(readExited.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            body.close();
        }
    }
}
