package com.ragworkbench.storage.repo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ragworkbench.contract.SessionState;

public record SessionRecord(String title, long createdAt, long updatedAt, SessionState state,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String accessScope,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Integer scopeTurnCount) {}
