package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum GateResult implements WireValue {
    PASS("pass"),
    FAIL("fail"),
    SKIPPED("skipped");

    private final String value;

    GateResult(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static GateResult fromValue(String value) {
        return WireValue.parse(GateResult.class, value);
    }
}
