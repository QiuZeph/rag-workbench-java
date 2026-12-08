package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum DocumentStatus implements WireValue {
    UPLOADED("uploaded"),
    PARSING("parsing"),
    PARSED("parsed"),
    REVIEWING("reviewing"),
    APPROVED("approved"),
    INDEXING("indexing"),
    INDEXED("indexed"),
    ARCHIVED("archived"),
    PARSE_FAILED("parse_failed"),
    INDEX_FAILED("index_failed");

    private final String value;

    DocumentStatus(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static DocumentStatus fromValue(String value) {
        return WireValue.parse(DocumentStatus.class, value);
    }
}
