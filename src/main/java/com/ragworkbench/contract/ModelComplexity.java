package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum ModelComplexity implements WireValue {
    FAST("fast"),
    BALANCED("balanced"),
    PREMIUM("premium");

    private final String value;

    ModelComplexity(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static ModelComplexity fromValue(String value) {
        return WireValue.parse(ModelComplexity.class, value);
    }
}
