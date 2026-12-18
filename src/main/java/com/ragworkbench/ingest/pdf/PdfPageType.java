package com.ragworkbench.ingest.pdf;

import com.fasterxml.jackson.annotation.JsonValue;

public enum PdfPageType {
    PURE_TEXT("pure_text"),
    SCANNED("scanned"),
    MIXED_TEXT_IMAGE("mixed_text_image"),
    GARBLED_TEXT("garbled_text"),
    BLANK_OR_LOW_TEXT("blank_or_low_text");

    private final String value;

    PdfPageType(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    public boolean requiresVisualOrLayoutParser() {
        return this == SCANNED || this == MIXED_TEXT_IMAGE || this == GARBLED_TEXT;
    }
}
