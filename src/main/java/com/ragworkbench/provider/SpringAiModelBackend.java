package com.ragworkbench.provider;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.api.DashScopeResponseFormat;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonAppend;
import com.ragworkbench.config.RagProperties;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Consumer;

final class SpringAiModelBackend implements ModelBackend {
    private static final class Clients {
        private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    private final RagProperties.Llm config;

    SpringAiModelBackend(RagProperties.Llm config) {
        this.config = config;
    }

    @Override public Result invoke(Invocation invocation, Consumer<String> onDelta, CancellationToken cancel) {
        ChatModel model = createModel(invocation, onDelta != null);
        var messages = invocation.messages().stream().<Message>map(message -> switch (message.role()) {
            case "system" -> new SystemMessage(message.content());
            case "assistant" -> new AssistantMessage(message.content());
            case "user" -> new UserMessage(message.content());
            default -> throw new IllegalArgumentException("Unsupported chat message role");
        }).toList();
        var prompt = new Prompt(messages);
        cancel.throwIfCancelled();
        var output = new Output();
        if (onDelta == null) {
            output.accept(model.call(prompt), null);
        } else {
            // Consume on the calling virtual thread so timeout and cancellation dispose the subscription.
            try (var responses = model.stream(prompt).toStream(1)) {
                responses.forEach(response -> {
                    cancel.throwIfCancelled();
                    output.accept(response, onDelta);
                });
            }
        }
        return new Result(output.text.toString(), output.promptTokens, output.completionTokens);
    }

    private ChatModel createModel(Invocation invocation, boolean streaming) {
        var retry = RetryTemplate.builder().maxAttempts(1).build();
        String url = config.url().replaceFirst("/+$", "");
        var uri = URI.create(url);
        String path = uri.getPath() == null ? "" : uri.getPath();
        var requests = new JdkClientHttpRequestFactory(Clients.HTTP);
        requests.setReadTimeout(Duration.ofMillis(invocation.timeoutMs()));
        var rest = RestClient.builder().requestFactory(requests);
        var errors = new DefaultResponseErrorHandler();
        if (path.startsWith("/api/v1/services/") || ModelGateway.isBailian(uri.getHost())
                && (path.isEmpty() || path.equals("/api/v1"))) {
            var api = DashScopeApi.builder().apiKey(config.key()).baseUrl(uri.getScheme() + "://" + uri.getAuthority())
                    .restClientBuilder(rest).responseErrorHandler(errors);
            if (path.contains("/services/")) api.completionsPath(path);
            var options = new DashScopeChatOptions();
            options.setModel(invocation.model());
            options.setTemperature(invocation.temperature());
            options.setMaxTokens(invocation.maxTokens());
            options.setInternalToolExecutionEnabled(false);
            if (streaming) options.setIncrementalOutput(true);
            if (invocation.extraBody().containsKey("enable_thinking")) options.setEnableThinking(false);
            if (invocation.json()) {
                options.setResponseFormat(new DashScopeResponseFormat(DashScopeResponseFormat.Type.JSON_OBJECT));
            }
            return DashScopeChatModel.builder().dashScopeApi(api.build()).defaultOptions(options).retryTemplate(retry).build();
        }
        var api = OpenAiApi.builder().apiKey(config.key()).baseUrl(url).completionsPath("/chat/completions")
                .restClientBuilder(rest).responseErrorHandler(errors);
        if (!invocation.extraBody().isEmpty()) {
            // Spring AI 1.0.1 lacks extraBody. Extend only the completion request serializer.
            var mapper = new ObjectMapper().addMixIn(OpenAiApi.ChatCompletionRequest.class, BailianRequest.class);
            mapper.setConfig(mapper.getSerializationConfig().withAttribute("enable_thinking",
                    invocation.extraBody().get("enable_thinking")));
            rest.messageConverters(converters -> converters.stream()
                    .filter(MappingJackson2HttpMessageConverter.class::isInstance)
                    .map(MappingJackson2HttpMessageConverter.class::cast)
                    .forEach(converter -> converter.setObjectMapper(mapper)));
            api.webClientBuilder(WebClient.builder().codecs(codecs ->
                    codecs.defaultCodecs().jackson2JsonEncoder(new Jackson2JsonEncoder(mapper))));
        }
        var options = OpenAiChatOptions.builder().model(invocation.model()).temperature(invocation.temperature())
                .maxTokens(invocation.maxTokens()).internalToolExecutionEnabled(false).streamUsage(streaming);
        if (invocation.json()) options.responseFormat(new ResponseFormat(ResponseFormat.Type.JSON_OBJECT, null));
        return OpenAiChatModel.builder().openAiApi(api.build()).defaultOptions(options.build()).retryTemplate(retry).build();
    }

    @JsonAppend(attrs = @JsonAppend.Attr("enable_thinking"))
    private abstract static class BailianRequest {}

    private static final class Output {
        private final StringBuilder text = new StringBuilder();
        private long promptTokens;
        private long completionTokens;

        void accept(ChatResponse response, Consumer<String> onDelta) {
            if (response.getMetadata() != null && response.getMetadata().getUsage() != null) {
                var usage = response.getMetadata().getUsage();
                if (usage.getPromptTokens() != null) promptTokens = Math.max(promptTokens, usage.getPromptTokens());
                if (usage.getCompletionTokens() != null) completionTokens = Math.max(completionTokens, usage.getCompletionTokens());
            }
            if (response.getResult() != null && response.getResult().getOutput() != null) {
                String delta = response.getResult().getOutput().getText();
                if (delta != null && !delta.isEmpty()) {
                    text.append(delta);
                    if (onDelta != null) onDelta.accept(delta);
                }
            }
        }
    }
}
