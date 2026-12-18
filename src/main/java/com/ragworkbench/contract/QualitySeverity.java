package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum QualitySeverity {
    ERROR("error"),
    REVIEW("review"),
    WARNING("warning");

    private final String value;

    QualitySeverity(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static QualitySeverity fromValue(String value) {
        for (var item : values()) {
            if (item.value.equals(value)) return item;
        }
        throw new IllegalArgumentException("Unknown QualitySeverity: " + value);
    }
}
