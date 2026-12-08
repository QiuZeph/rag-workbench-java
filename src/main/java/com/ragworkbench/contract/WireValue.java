package com.ragworkbench.contract;

interface WireValue {
    String value();

    static <E extends Enum<E> & WireValue> E parse(Class<E> type, String value) {
        for (E constant : type.getEnumConstants()) {
            if (constant.value().equals(value)) {
                return constant;
            }
        }
        throw new IllegalArgumentException("Invalid " + type.getSimpleName());
    }
}
