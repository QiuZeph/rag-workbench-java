package com.ragworkbench.storage.repo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ragworkbench.contract.SessionState;

import java.util.List;

public record SessionRecord(String title, long createdAt, long updatedAt, SessionState state,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String accessScope,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Integer scopeTurnCount,
                            @JsonInclude(JsonInclude.Include.NON_NULL) List<SourceDependency> sourceDependencies,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String clientId) {
    public SessionRecord(String title, long createdAt, long updatedAt, SessionState state,
                         String accessScope, Integer scopeTurnCount) {
        this(title, createdAt, updatedAt, state, accessScope, scopeTurnCount, null, null);
    }

    public SessionRecord(String title, long createdAt, long updatedAt, SessionState state,
                         String accessScope, Integer scopeTurnCount, List<SourceDependency> sourceDependencies) {
        this(title, createdAt, updatedAt, state, accessScope, scopeTurnCount, sourceDependencies, null);
    }

    public record SourceDependency(String docId, Integer version) {}
}
