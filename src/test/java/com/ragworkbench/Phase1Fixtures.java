package com.ragworkbench;

import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.io.IOException;
import java.io.UncheckedIOException;

public final class Phase1Fixtures {
    public static final ObjectMapper JSON = new ObjectMapper().registerModule(new JsonNullableModule());

    private Phase1Fixtures() {}

    public static <T> T fixture(Class<T> type) {
        try (var stream = Phase1Fixtures.class.getResourceAsStream("/contracts/" + type.getSimpleName() + ".json")) {
            return JSON.readValue(stream, type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static DocumentItem document(DocumentStatus status) {
        var doc = fixture(DocumentItem.class);
        return new DocumentItem(doc.id(), doc.name(), doc.ext(), doc.bytes(), doc.sha256(), doc.version(), status,
                doc.pipelineType(), doc.parser(), doc.chunker(), doc.pageCount(), doc.chunkCount(),
                doc.needsReviewCount(), doc.errorMsg(), doc.department(), doc.accessRoles(), doc.createdAt(), doc.updatedAt());
    }

    public static ChunkItem chunk(String id, int ordinal, String parent, String content) {
        var c = fixture(ChunkItem.class);
        return new ChunkItem(id, fixture(DocumentItem.class).id(), c.docName(), ordinal, c.kind(), content, content,
                parent, c.positions(), c.headingPath(), c.imageUrl(), c.tokens(), c.version(), c.needsReview(), c.meta());
    }
}
