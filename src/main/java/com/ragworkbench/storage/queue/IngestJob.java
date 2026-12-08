package com.ragworkbench.storage.queue;

import com.ragworkbench.contract.ParseJobStatus;

import java.util.Objects;

public record IngestJob(ParseJobStatus status, IngestWork work) {
    public IngestJob {
        Objects.requireNonNull(status.jobId(), "jobId");
        Objects.requireNonNull(status.docId(), "docId");
        if (status.type() != work.type()) {
            throw new IllegalArgumentException("Job and work types must match");
        }
    }
}
