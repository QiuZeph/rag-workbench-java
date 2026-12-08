package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum SessionRole implements WireValue {
    USER("user"),
    ASSISTANT("assistant");

    private final String value;

    SessionRole(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static SessionRole fromValue(String value) {
        return WireValue.parse(SessionRole.class, value);
    }
}
