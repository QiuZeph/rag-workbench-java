package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum ReviewMode {
    AUTO("auto"),
    ON_RISK("on_risk"),
    MANUAL("manual");

    private final String value;

    ReviewMode(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static ReviewMode fromValue(String value) {
        for (var item : values()) {
            if (item.value.equals(value)) return item;
        }
        throw new IllegalArgumentException("Unknown ReviewMode: " + value);
    }
}
