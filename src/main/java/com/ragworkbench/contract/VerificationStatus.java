package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum VerificationStatus implements WireValue {
    VERIFIED("verified"),
    REFERENCE("reference"),
    UNVERIFIED("unverified");

    private final String value;

    VerificationStatus(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static VerificationStatus fromValue(String value) {
        return WireValue.parse(VerificationStatus.class, value);
    }
}
