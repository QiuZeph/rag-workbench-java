package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum BBoxSpace implements WireValue {
    PDF_POINTS("pdf_points");

    private final String value;

    BBoxSpace(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static BBoxSpace fromValue(String value) {
        return WireValue.parse(BBoxSpace.class, value);
    }
}
