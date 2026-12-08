package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum EvalSubset implements WireValue {
    FACT_LOOKUP("FACT_LOOKUP"),
    HYDE_ELIGIBLE("HYDE_ELIGIBLE"),
    GLOSSARY("GLOSSARY"),
    MULTI_CLAUSE("MULTI_CLAUSE");

    private final String value;

    EvalSubset(String value) {
        this.value = value;
    }

    @Override
    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalSubset fromValue(String value) {
        return WireValue.parse(EvalSubset.class, value);
    }
}
