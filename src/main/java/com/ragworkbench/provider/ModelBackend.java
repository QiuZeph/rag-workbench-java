package com.ragworkbench.provider;

import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

@FunctionalInterface
public interface ModelBackend {
    record Invocation(Tier tier, String model, List<Message> messages, double temperature, int maxTokens,
                      boolean json, Map<String, Object> extraBody, int timeoutMs) {}
    record Result(String text, long promptTokens, long completionTokens) {}

    // A null delta consumer requests a non-streaming completion.
    Result invoke(Invocation invocation, Consumer<String> onDelta, CancellationToken cancel);
}
