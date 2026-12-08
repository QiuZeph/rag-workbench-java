package com.ragworkbench.mcp;

import ch.qos.logback.core.PropertyDefinerBase;

public final class ConsoleTarget extends PropertyDefinerBase {
    @Override
    public String getPropertyValue() {
        String configured = System.getProperty("RAG_CONSOLE_TARGET", System.getenv("RAG_CONSOLE_TARGET"));
        if ("stderr".equalsIgnoreCase(getContext().getProperty("RAG_LOG_TARGET"))
                || "System.err".equalsIgnoreCase(System.getenv("RAG_CONSOLE_TARGET"))
                || "System.err".equalsIgnoreCase(configured)) {
            return "System.err";
        }
        return configured == null || configured.isBlank() ? "System.out" : configured;
    }
}
