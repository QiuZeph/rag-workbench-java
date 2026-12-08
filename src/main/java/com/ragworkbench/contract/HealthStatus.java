package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum HealthStatus implements WireValue {
    READY("ready"),
    DEGRADED("degraded");

    private final String value;

    HealthStatus(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static HealthStatus fromValue(String value) {
        return WireValue.parse(HealthStatus.class, value);
    }
}
