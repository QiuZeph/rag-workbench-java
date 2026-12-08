package com.ragworkbench.storage.queue;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ragworkbench.contract.JobType;
import com.ragworkbench.contract.ParseRequest;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ParseWork(ParseRequest options, String chunkId, Integer dpi) implements IngestWork {
    @Override
    public JobType type() {
        return JobType.PARSE;
    }
}
