package com.ragworkbench.config;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatAutoConfiguration;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeEmbeddingAutoConfiguration;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.embedding.DashScopeEmbeddingModel;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class AiStarterCompatibilityTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SpringAiRetryAutoConfiguration.class,
                    ToolCallingAutoConfiguration.class, DashScopeChatAutoConfiguration.class,
                    DashScopeEmbeddingAutoConfiguration.class, OpenAiChatAutoConfiguration.class,
                    OpenAiEmbeddingAutoConfiguration.class))
            .withPropertyValues(
                    "spring.ai.dashscope.api-key=test-placeholder",
                    "spring.ai.dashscope.base-url=http://127.0.0.1:1",
                    "spring.ai.openai.api-key=test-placeholder",
                    "spring.ai.openai.base-url=http://127.0.0.1:1");

    @Test
    void dashScopeChatAndOpenAiEmbeddingCreateBeansTogether() {
        context.withPropertyValues("spring.ai.model.chat=dashscope", "spring.ai.model.embedding=openai")
                .run(app -> {
                    assertThat(app).hasSingleBean(ChatModel.class).hasSingleBean(EmbeddingModel.class);
                    assertThat(app.getBean(ChatModel.class)).isInstanceOf(DashScopeChatModel.class);
                    assertThat(app.getBean(EmbeddingModel.class)).isInstanceOf(OpenAiEmbeddingModel.class);
                });
    }

    @Test
    void openAiChatAndDashScopeEmbeddingCreateBeansTogether() {
        context.withPropertyValues("spring.ai.model.chat=openai", "spring.ai.model.embedding=dashscope")
                .run(app -> {
                    assertThat(app).hasSingleBean(ChatModel.class).hasSingleBean(EmbeddingModel.class);
                    assertThat(app.getBean(ChatModel.class)).isInstanceOf(OpenAiChatModel.class);
                    assertThat(app.getBean(EmbeddingModel.class)).isInstanceOf(DashScopeEmbeddingModel.class);
                });
    }
}
