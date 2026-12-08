package com.ragworkbench.storage.repo;

import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.GlossaryTerm;
import com.ragworkbench.contract.SessionState;
import com.ragworkbench.storage.repo.SessionRecord.SourceDependency;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openapitools.jackson.nullable.JsonNullable;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class JacksonPayloadTypeHandlerTest {
    @Test
    void persistsArchivedDocumentAndExtendedSessionPayload() throws Exception {
        var doc = fixture(DocumentItem.class);
        var session = new SessionRecord("history", 12, 21, fixture(SessionState.class), "ops:admin", 2,
                List.of(new SourceDependency("doc-a", 3)));
        assertThat(roundTrip(new JacksonPayloadTypeHandler.Document(), doc).path("status").asText()).isEqualTo("archived");
        var payload = roundTrip(new JacksonPayloadTypeHandler.Session(), session);
        assertThat(payload.path("scopeTurnCount").asInt()).isEqualTo(2);
        assertThat(payload.at("/sourceDependencies/0/docId").asText()).isEqualTo("doc-a");
        assertThat(payload.at("/sourceDependencies/0/version").asInt()).isEqualTo(3);
    }

    @Test
    void distinguishesUnknownLegacyDependenciesFromKnownEmptyDependencies() throws Exception {
        var state = fixture(SessionState.class);
        var handler = new JacksonPayloadTypeHandler.Session();
        var legacy = new SessionRecord("legacy", 12, 21, state, "ops:admin", 2);
        var cleared = new SessionRecord("cleared", 12, 21, state, "ops:admin", 0, List.of());
        assertThat(roundTrip(handler, legacy).has("sourceDependencies")).isFalse();
        assertThat(roundTrip(handler, cleared).path("sourceDependencies").toString()).isEqualTo("[]");
    }

    @Test
    void preservesOptionalNullAndFractionalPdfCoordinates() throws Exception {
        var c = fixture(ChunkItem.class);
        var chunk = new ChunkItem(c.id(), c.docId(), c.docName(), c.ordinal(), c.kind(), c.content(), c.contentForEmbed(),
                c.parentId(), List.of(fixture(ChunkPosition.class)), c.headingPath(), JsonNullable.of(null),
                c.tokens(), c.version(), c.needsReview(), c.meta());
        var json = roundTrip(new JacksonPayloadTypeHandler.Chunk(), chunk);
        assertThat(json.get("imageUrl").isNull()).isTrue();
        assertThat(json.at("/positions/0/rect/1").doubleValue()).isEqualTo(123.56789);
        var missing = JSON.treeToValue(((com.fasterxml.jackson.databind.node.ObjectNode) json).without("imageUrl"), ChunkItem.class);
        assertThat(roundTrip(new JacksonPayloadTypeHandler.Chunk(), missing).has("imageUrl")).isFalse();
        assertThat(roundTrip(new JacksonPayloadTypeHandler.Pages(), List.of(2, 8)).toString()).isEqualTo("[2,8]");
    }

    @Test
    void roundTripsGlossaryReportAndEditWithoutAdditionalColumns() throws Exception {
        roundTrip(new JacksonPayloadTypeHandler.Term(), fixture(GlossaryTerm.class));
        roundTrip(new JacksonPayloadTypeHandler.Report(), fixture(EvalReportDetail.class));
        var edit = new ChunkEdit("e", "c", "content", JSON.readTree("{\"value\":1}"), JSON.readTree("[2,3]"), 123, null);
        assertThat(roundTrip(new JacksonPayloadTypeHandler.Edit(), edit).has("reason")).isFalse();
    }

    private <T> com.fasterxml.jackson.databind.JsonNode roundTrip(BaseTypeHandler<T> handler, T expected) throws Exception {
        var statement = mock(PreparedStatement.class);
        handler.setParameter(statement, 1, expected, JdbcType.VARCHAR);
        var text = ArgumentCaptor.forClass(String.class);
        verify(statement).setString(eq(1), text.capture());
        var result = mock(ResultSet.class);
        when(result.getString("payload")).thenReturn(text.getValue());
        assertThat(handler.getResult(result, "payload")).isEqualTo(expected);
        return JSON.readTree(text.getValue());
    }
}
