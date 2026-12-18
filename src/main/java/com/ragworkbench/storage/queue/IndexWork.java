package com.ragworkbench.storage.queue;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ragworkbench.contract.JobType;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record IndexWork(List<String> chunkIds, Boolean incremental, Integer expectedDocVersion) implements IngestWork {
    public IndexWork(List<String> chunkIds, Boolean incremental) {
        this(chunkIds, incremental, null);
    }

    public IndexWork {
        chunkIds = chunkIds == null ? null : List.copyOf(chunkIds);
    }

    @Override
    public JobType type() {
        return JobType.INDEX;
    }
}
