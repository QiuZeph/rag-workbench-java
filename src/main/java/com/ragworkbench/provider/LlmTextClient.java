package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import org.springframework.http.HttpStatus;

import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@FunctionalInterface
public interface LlmTextClient {
    String complete(LlmCompletionRequest request);

    static LlmTextClient create(RagProperties properties, ProviderHttp.Transport transport) {
        if (properties.mode() == RagMode.MOCK) return LlmCompletionRequest::mockResponse;
        var config = properties.llm();
        return options -> {
            ProviderHttp.requireKey(config.key(), "LLM_KEY_MISSING", "未配置语言模型 API Key。");
            String model = switch (options.tier()) {
                case FAST -> config.models().fast();
                case BALANCED -> config.models().balanced();
                case PREMIUM -> config.models().premium();
            };
            var body = new HashMap<String, Object>();
            body.put("model", model);
            body.put("messages", options.messages());
            body.put("temperature", 0);
            body.put("max_tokens", options.maxTokens() == null ? 1500 : options.maxTokens());
            if (options.json()) body.put("response_format", Map.of("type", "json_object"));
            String host = URI.create(config.url()).getHost().toLowerCase(Locale.ROOT);
            boolean bailian = host.equals("dashscope.aliyuncs.com") || host.endsWith(".maas.aliyuncs.com")
                    || host.matches("dashscope-[a-z-]+\\.aliyuncs\\.com");
            if (bailian && options.tier() == LlmCompletionRequest.Tier.FAST
                    && model.toLowerCase(Locale.ROOT).startsWith("qwen")) body.put("enable_thinking", false);
            var request = ProviderHttp.post(ProviderHttp.endpoint(config.url(), "/chat/completions"), config.key(), body, 30);
            return ProviderHttp.retry(() -> {
                var response = ProviderHttp.json(transport, request);
                var content = response == null ? null : response.path("choices").path(0).path("message").path("content");
                if (content == null || !content.isTextual()) {
                    throw ProviderHttp.error("LLM_EMPTY_RESPONSE", "语言模型未返回文本。", HttpStatus.BAD_GATEWAY, true);
                }
                return content.textValue();
            });
        };
    }
}
