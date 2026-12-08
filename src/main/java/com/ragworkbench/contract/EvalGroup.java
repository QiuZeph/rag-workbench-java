package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum EvalGroup implements WireValue {
    B0("B0"),
    B1("B1"),
    B2("B2"),
    B3("B3"),
    B4("B4"),
    B5("B5");

    private final String value;

    EvalGroup(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalGroup fromValue(String value) {
        return WireValue.parse(EvalGroup.class, value);
    }
}
