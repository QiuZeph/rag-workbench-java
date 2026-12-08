package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum ParserMode implements WireValue {
    AUTO("auto"),
    PDFJS("pdfjs"),
    VLM_OCR("vlm_ocr"),
    MINERU("mineru");

    private final String value;

    ParserMode(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static ParserMode fromValue(String value) {
        return WireValue.parse(ParserMode.class, value);
    }
}
