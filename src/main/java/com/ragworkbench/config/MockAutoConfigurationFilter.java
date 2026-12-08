package com.ragworkbench.config;

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

import java.util.Arrays;
import java.util.Set;

public final class MockAutoConfigurationFilter implements AutoConfigurationImportFilter, EnvironmentAware {
    private static final Set<String> LIVE_INFRASTRUCTURE = Set.of(
            "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
            "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
            "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
            "org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration",
            "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "org.redisson.spring.starter.RedissonAutoConfigurationV2",
            "org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration"
    );

    private boolean live;

    @Override
    public void setEnvironment(Environment environment) {
        live = "live".equals(Binder.get(environment).bind("rag.mode", String.class)
                .map(String::strip).orElse("mock"));
    }

    @Override
    public boolean[] match(String[] candidates, AutoConfigurationMetadata metadata) {
        var matches = new boolean[candidates.length];
        if (live) {
            Arrays.fill(matches, true);
            return matches;
        }
        for (int index = 0; index < candidates.length; index++) {
            var candidate = candidates[index];
            matches[index] = candidate == null || !requiresLive(candidate);
        }
        return matches;
    }

    private static boolean requiresLive(String candidate) {
        return LIVE_INFRASTRUCTURE.contains(candidate)
                || candidate.startsWith("org.springframework.boot.autoconfigure.elasticsearch.")
                || (candidate.startsWith("org.springframework.ai.")
                    && !candidate.startsWith("org.springframework.ai.mcp.server."))
                || candidate.startsWith("com.alibaba.cloud.ai.autoconfigure.dashscope.");
    }
}
