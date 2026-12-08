package com.ragworkbench.provider;

import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;

import java.util.List;
import java.util.Objects;

public record GatewayRequest(Tier tier, List<Message> messages, boolean json, Integer maxTokens,
                             String mockResponse, EvalBudget budget, boolean rateLimited, Integer timeoutMs) {
    public GatewayRequest {
        Objects.requireNonNull(tier);
        messages = List.copyOf(messages);
        if (timeoutMs != null && timeoutMs < 1) throw new IllegalArgumentException("Timeout must be positive");
    }
}
