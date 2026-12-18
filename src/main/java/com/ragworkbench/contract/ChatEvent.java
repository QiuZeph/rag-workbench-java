package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.openapitools.jackson.nullable.JsonNullable;

import java.util.List;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = ChatEvent.Meta.class, name = "meta"),
        @JsonSubTypes.Type(value = ChatEvent.Stage.class, name = "stage"),
        @JsonSubTypes.Type(value = ChatEvent.Retrieval.class, name = "retrieval"),
        @JsonSubTypes.Type(value = ChatEvent.Token.class, name = "token"),
        @JsonSubTypes.Type(value = ChatEvent.Citations.class, name = "citations"),
        @JsonSubTypes.Type(value = ChatEvent.Verification.class, name = "verification"),
        @JsonSubTypes.Type(value = ChatEvent.Error.class, name = "error"),
        @JsonSubTypes.Type(value = ChatEvent.Done.class, name = "done")
})
public sealed interface ChatEvent permits ChatEvent.Meta, ChatEvent.Stage, ChatEvent.Retrieval, ChatEvent.Token,
        ChatEvent.Citations, ChatEvent.Verification, ChatEvent.Error, ChatEvent.Done {

    @JsonProperty("type")
    default String type() {
        return switch (this) {
            case Meta ignored -> "meta";
            case Stage ignored -> "stage";
            case Retrieval ignored -> "retrieval";
            case Token ignored -> "token";
            case Citations ignored -> "citations";
            case Verification ignored -> "verification";
            case Error ignored -> "error";
            case Done ignored -> "done";
        };
    }

    record Stage(
            String stage,
            int round,
            int totalSlots,
            int coveredSlots,
            int evidenceCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) String message,
            @JsonInclude(JsonInclude.Include.NON_NULL) String terminationReason,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean degraded
    ) implements ChatEvent {}

    record Meta(
            RouteDecision route,
            String resolvedQuery,
            List<TermHit> termHits,
            JsonNullable<String> hydeDoc,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean hydeRollback,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cacheHit,
            @JsonInclude(JsonInclude.Include.NON_NULL) RetrievalFilters appliedFilters
    ) implements ChatEvent {
        public Meta {
            hydeDoc = hydeDoc == null ? JsonNullable.undefined() : hydeDoc;
        }
    }

    record Retrieval(
            EvidenceLevel evidenceLevel,
            boolean relaxPass,
            int bm25Count,
            int vectorCount,
            List<RetrieveHit> topHits,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer hydeCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cacheHit
    ) implements ChatEvent {}

    record Token(String delta) implements ChatEvent {}

    record Citations(List<CitationItem> items) implements ChatEvent {}

    record Verification(
            DegradeLevel degradeLevel,
            com.ragworkbench.contract.Verification.Gates gates,
            @JsonInclude(JsonInclude.Include.ALWAYS) String notice
    ) implements ChatEvent {}

    record Error(String code, String message) implements ChatEvent {}

    record Done(String turnId, TimingsMs timingsMs) implements ChatEvent {}

    record TimingsMs(double retrieve, double generate, double verify, double total) {}
}
