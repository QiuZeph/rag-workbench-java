package com.ragworkbench.storage.queue;

@FunctionalInterface
public interface IngestJobHandler {
    void handle(IngestJob job) throws Exception;

    default void afterCommit(IngestJob job) throws Exception {}
}
