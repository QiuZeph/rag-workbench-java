package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum JobType implements WireValue {
    PARSE("parse"),
    INDEX("index");

    private final String value;

    JobType(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static JobType fromValue(String value) {
        return WireValue.parse(JobType.class, value);
    }
}
