package com.ragworkbench.provider;

import java.util.List;

public record LlmCompletionRequest(Tier tier, List<Message> messages, boolean json, Integer maxTokens, String mockResponse) {
    public enum Tier { FAST, BALANCED, PREMIUM }
    public record Message(String role, String content) {}
}
