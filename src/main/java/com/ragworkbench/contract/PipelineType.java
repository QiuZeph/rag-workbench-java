package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum PipelineType implements WireValue {
    GENERAL_SECTION("general_section"),
    POLICY_CLAUSE("policy_clause"),
    TABLE_KV("table_kv"),
    SCAN_OCR("scan_ocr");

    private final String value;

    PipelineType(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static PipelineType fromValue(String value) {
        return WireValue.parse(PipelineType.class, value);
    }
}
