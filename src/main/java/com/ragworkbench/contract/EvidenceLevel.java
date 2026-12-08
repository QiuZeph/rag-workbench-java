package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum EvidenceLevel implements WireValue {
    NORMAL("normal"),
    WEAK("weak"),
    REFUSED("refused");

    private final String value;

    EvidenceLevel(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvidenceLevel fromValue(String value) {
        return WireValue.parse(EvidenceLevel.class, value);
    }
}
