package com.ragworkbench.storage.queue;

import com.ragworkbench.contract.JobType;

public final class IngestTopics {
    public static final String PARSE = "rag-ingest-parse";
    public static final String INDEX = "rag-ingest-index";
    public static final String PARSE_GROUP = "rag-ingest-parse-consumer";
    public static final String INDEX_GROUP = "rag-ingest-index-consumer";
    public static final String PARSE_DLQ = "%DLQ%" + PARSE_GROUP;
    public static final String INDEX_DLQ = "%DLQ%" + INDEX_GROUP;

    private IngestTopics() {}

    static String topic(JobType type) {
        return type == JobType.PARSE ? PARSE : INDEX;
    }
}
