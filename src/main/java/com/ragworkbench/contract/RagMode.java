package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum RagMode implements WireValue {
    MOCK("mock"),
    LIVE("live");

    private final String value;

    RagMode(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static RagMode fromValue(String value) {
        return WireValue.parse(RagMode.class, value);
    }
}
