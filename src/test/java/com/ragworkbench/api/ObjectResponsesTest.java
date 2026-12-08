package com.ragworkbench.api;

import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.ingest.DocumentWorkbenchService;
import com.ragworkbench.storage.object.MockObjectStore;
import com.ragworkbench.storage.object.StoredObjectStream;
import com.ragworkbench.storage.repo.MockRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static com.ragworkbench.Phase3Fixtures.doc;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ObjectResponsesTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void downloadNotStartedDoesNotLeakStream(boolean asset) throws Exception {
        var repo = new MockRepository(JSON);
        repo.insertDocument(doc("doc", DocumentStatus.INDEXED, 1, 1, null, null));
        var closed = new AtomicInteger();
        var objects = spy(new MockObjectStore());
        String key = asset ? "doc/assets/figure.png" : "doc/original";
        byte[] content = {1, 2, 3, 4};
        String mime = asset ? "image/png" : "application/pdf";
        objects.putBytes(key, content, mime);
        doAnswer(call -> new StoredObjectStream(mime, 4, new ByteArrayInputStream(content) {
            @Override
            public void close() { closed.incrementAndGet(); }
        })).when(objects).openStream(key);
        var service = new DocumentWorkbenchService(repo, objects, null, null, null, JSON, null);
        var documents = new DocumentsController(repo, service, null, null);
        var assets = new AssetsController(service);
        Function<String, org.springframework.http.ResponseEntity<StreamingResponseBody>> download = range -> {
            try {
                return asset ? assets.asset("doc", "figure.png", range) : documents.file("doc", range);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        var whole = download.apply(null);
        var partial = download.apply("bytes=1-2");
        var invalid = download.apply("bytes=4-");
        assertThat(whole.getStatusCode().value()).isEqualTo(200);
        assertThat(whole.getHeaders().getContentLength()).isEqualTo(4);
        assertThat(whole.getHeaders().getContentType().toString()).isEqualTo(mime);
        assertThat(whole.getHeaders().getFirst("Accept-Ranges")).isEqualTo("bytes");
        assertThat(whole.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(partial.getStatusCode().value()).isEqualTo(206);
        assertThat(partial.getHeaders().getContentLength()).isEqualTo(2);
        assertThat(partial.getHeaders().getFirst("Content-Range")).isEqualTo("bytes 1-2/4");
        assertThat(invalid.getStatusCode().value()).isEqualTo(416);
        assertThat(invalid.getHeaders().getFirst("Content-Range")).isEqualTo("bytes */4");
        assertThat(invalid.getBody()).isNull();
        verify(objects, never()).openStream(anyString());
        var out = new ByteArrayOutputStream();
        partial.getBody().writeTo(out);
        assertThat(out.toByteArray()).containsExactly(2, 3);
        assertThat(closed.get()).isEqualTo(1);
        assertThatThrownBy(() -> whole.getBody().writeTo(new OutputStream() {
            @Override public void write(int value) throws IOException { throw new IOException("disconnected"); }
        })).isInstanceOf(IOException.class).hasMessage("disconnected");
        verify(objects, times(2)).openStream(key);
        assertThat(closed.get()).isEqualTo(2);
    }
}
