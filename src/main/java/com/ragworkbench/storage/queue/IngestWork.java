package com.ragworkbench.storage.queue;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.ragworkbench.contract.JobType;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = ParseWork.class, name = "parse"),
        @JsonSubTypes.Type(value = IndexWork.class, name = "index")
})
public sealed interface IngestWork permits ParseWork, IndexWork {
    JobType type();
}
