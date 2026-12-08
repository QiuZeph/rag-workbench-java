package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum RouteIntent implements WireValue {
    CONCEPT("CONCEPT"),
    FACT_LOOKUP("FACT_LOOKUP"),
    CHITCHAT("CHITCHAT");

    private final String value;

    RouteIntent(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static RouteIntent fromValue(String value) {
        return WireValue.parse(RouteIntent.class, value);
    }
}
