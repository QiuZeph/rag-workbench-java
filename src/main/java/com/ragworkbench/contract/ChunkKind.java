package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum ChunkKind implements WireValue {
    TEXT("text"),
    TABLE("table"),
    EQUATION("equation"),
    IMAGE("image");

    private final String value;

    ChunkKind(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static ChunkKind fromValue(String value) {
        return WireValue.parse(ChunkKind.class, value);
    }
}
