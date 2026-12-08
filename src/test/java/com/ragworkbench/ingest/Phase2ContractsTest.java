package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.error.RagException;
import com.ragworkbench.provider.EmbeddingClient;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class Phase2ContractsTest {
    @Test
    void mockedEmbeddingUsesSignedUnsignedLittleEndianTokenHashes() {
        assertThat(EmbeddingClient.mockEmbedding("hello", 8)).containsExactly(0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f);
    }

    @Test
    void validationPreservesTheUploadStreamAndRejectsSpoofing() throws Exception {
        byte[] bytes = "设备维护,记录".getBytes(StandardCharsets.UTF_8);
        var validator = new UploadMimeValidator();
        var input = new BufferedInputStream(new ByteArrayInputStream(bytes));
        validator.validate("csv", input);
        assertThat(input.readAllBytes()).containsExactly(bytes);
        assertThatThrownBy(() -> validator.validate("pdf", new BufferedInputStream(new ByteArrayInputStream(bytes))))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("INVALID_FILE_TYPE"));
    }

    @Test
    void positionsAreDeduplicatedAndFiltered() {
        var first = new ChunkPosition(1, List.of(0d, 5d, 0d, 5d), List.of(10d, 10d));
        var second = new ChunkPosition(2, List.of(0d, 5d, 0d, 5d), List.of(10d, 10d));
        var invalid = new ChunkPosition(1, List.of(0d, 20d, 0d, 5d), List.of(10d, 10d));
        assertThat(PositionUtils.mergePositions(List.of(second, first, invalid, first))).containsExactly(first, second);
    }
}
