package com.ragworkbench.storage.object;

import com.ragworkbench.error.RagException;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MinioObjectStoreTest {
    private static final int PART_SIZE = 5 * 1024 * 1024;
    private static final int LENGTH = 7 * 1024 * 1024 + 37;

    @ParameterizedTest
    @ValueSource(longs = {-1, LENGTH})
    void streamsSeveralMegabytesAndCountsTheBytesConsumedByMinio(long claimedLength) throws Exception {
        var minio = mock(MinioClient.class);
        var store = new MinioObjectStore(minio, "workbench");
        var input = new GeneratedInput(LENGTH);
        when(minio.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        when(minio.putObject(any(PutObjectArgs.class))).thenAnswer(call -> {
            var request = call.getArgument(0, PutObjectArgs.class);
            assertThat(input.consumed).isZero();
            assertThat(request.objectSize()).isEqualTo(claimedLength);
            if (claimedLength == -1) assertThat(request.partSize()).isEqualTo(PART_SIZE);
            byte[] buffer = new byte[8192];
            while (request.stream().read(buffer) != -1) {
                // Consume the request as the SDK does, without collecting the payload.
            }
            return null;
        });
        var metadata = store.putStream("doc/original", input, claimedLength, "application/pdf");
        assertThat(metadata.contentLength()).isEqualTo(LENGTH);
        assertThat(metadata.sha256()).isEqualTo("914b1eb53aa77dd38d840033553b595723c293b0af75643e15baca70c575314b");
        assertThat(input.closed).isFalse();
    }

    @Test
    void refusesWrongLengthAndRejectsUnsafeKeysBeforeCallingTheSdk() throws Exception {
        var minio = mock(MinioClient.class);
        var store = new MinioObjectStore(minio, "workbench");
        assertThatThrownBy(() -> store.openStream("../outside")).isInstanceOf(RagException.class);
        verifyNoInteractions(minio);
        when(minio.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        when(minio.putObject(any(PutObjectArgs.class))).thenAnswer(call -> {
            call.getArgument(0, PutObjectArgs.class).stream().transferTo(java.io.OutputStream.nullOutputStream());
            return null;
        });
        for (long incorrect : new long[]{2, 4}) {
            assertThatThrownBy(() -> store.putStream("doc/file", new ByteArrayInputStream(new byte[3]), incorrect, "text/plain"))
                    .isInstanceOf(IOException.class).hasMessageContaining("Content-Length");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"NoSuchKey", "NoSuchBucket"})
    void returnsContract404ForMissingObjects(String code) throws Exception {
        var minio = mock(MinioClient.class);
        var error = mock(ErrorResponseException.class);
        var response = mock(ErrorResponse.class);
        when(response.code()).thenReturn(code);
        when(error.errorResponse()).thenReturn(response);
        when(minio.statObject(any(StatObjectArgs.class))).thenThrow(error);
        assertThatThrownBy(() -> new MinioObjectStore(minio, "workbench").openStream("doc/original"))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.status().value()).isEqualTo(404));
        verify(minio, never()).getObject(any(GetObjectArgs.class));
    }

    @Test
    void statReadsOnlyMetadataWithoutOpeningAnObject() throws Exception {
        var minio = mock(MinioClient.class);
        var metadata = mock(StatObjectResponse.class);
        when(metadata.size()).thenReturn(37L);
        when(minio.statObject(any(StatObjectArgs.class))).thenReturn(metadata);
        var store = new MinioObjectStore(minio, "workbench");
        assertThat(store.stat("doc/original")).isEqualTo(new StoredObjectMeta("doc/original", "application/octet-stream", 37, null));
        when(metadata.contentType()).thenReturn("application/pdf");
        assertThat(store.stat("doc/original")).isEqualTo(new StoredObjectMeta("doc/original", "application/pdf", 37, null));
        verify(minio, never()).getObject(any(GetObjectArgs.class));
    }

    private static final class GeneratedInput extends InputStream {
        private final int length;
        private int consumed;
        private boolean closed;

        private GeneratedInput(int length) {
            this.length = length;
        }

        @Override
        public int read() {
            if (consumed == length) return -1;
            consumed++;
            return 'Z';
        }

        @Override
        public int read(byte[] buffer, int offset, int count) {
            if (count == 0) return 0;
            if (consumed == length) return -1;
            int size = Math.min(count, length - consumed);
            Arrays.fill(buffer, offset, offset + size, (byte) 'Z');
            consumed += size;
            return size;
        }

        @Override
        public byte[] readAllBytes() {
            throw new AssertionError("Production code must stream the upload");
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
