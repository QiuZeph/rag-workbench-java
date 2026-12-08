package com.ragworkbench.storage.queue;

import com.ragworkbench.contract.ParseJobStatus;

public interface IngestQueue {
    void start(IngestJobHandler handler);
    void enqueue(IngestJob job);
    void update(ParseJobStatus status);
    ParseJobStatus latest(String docId);
    boolean health();
}
