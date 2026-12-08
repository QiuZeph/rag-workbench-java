package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum DocStoreMode implements WireValue {
    HYBRID_DUAL("hybrid-dual"),
    ES_ONLY("es-only");

    private final String value;

    DocStoreMode(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static DocStoreMode fromValue(String value) {
        return WireValue.parse(DocStoreMode.class, value);
    }
}
