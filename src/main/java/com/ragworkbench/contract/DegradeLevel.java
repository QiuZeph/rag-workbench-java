package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum DegradeLevel implements WireValue {
    NORMAL("normal"),
    WEAK_EVIDENCE("weak_evidence"),
    PARTIAL_UNVERIFIED("partial_unverified"),
    REFUSED("refused");

    private final String value;

    DegradeLevel(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static DegradeLevel fromValue(String value) {
        return WireValue.parse(DegradeLevel.class, value);
    }
}
