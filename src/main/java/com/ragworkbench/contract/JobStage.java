package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum JobStage implements WireValue {
    UPLOAD_CHECK("upload_check"),
    PARSER_ROUTE("parser_route"),
    TABLE_MERGE("table_merge"),
    OCR_FIX("ocr_fix"),
    CHUNKING("chunking"),
    EMBEDDING("embedding"),
    ES_WRITE("es_write"),
    MILVUS_WRITE("milvus_write"),
    DONE("done"),
    FAILED("failed");

    private final String value;

    JobStage(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static JobStage fromValue(String value) {
        return WireValue.parse(JobStage.class, value);
    }
}
