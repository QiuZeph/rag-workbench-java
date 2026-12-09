package com.ragworkbench.mcp;

import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

public final class McpStdioBootstrap implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {
    private boolean commandMode;

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 5;
    }

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        var environment = event.getEnvironment();
        var binder = Binder.get(environment);
        boolean stdio = binder.bind("spring.ai.mcp.server.stdio", Boolean.class).orElse(false);
        boolean eval = binder.bind("rag.eval.run-on-startup", Boolean.class).orElse(false);
        if (stdio || eval || "stderr".equalsIgnoreCase(environment.getProperty("rag.log.target"))) {
            System.setProperty("RAG_CONSOLE_TARGET", "System.err");
        }
        commandMode = stdio || eval;
        if (!commandMode) return;

        var application = event.getSpringApplication();
        application.setBannerMode(Banner.Mode.OFF);
        application.setWebApplicationType(WebApplicationType.NONE);
        var properties = new LinkedHashMap<String, Object>(Map.of(
                "spring.main.web-application-type", "none",
                "spring.main.banner-mode", "off",
                "spring.ai.mcp.server.stdio", stdio));
        if (stdio) {
            McpStdioStreams.redirectOnce();
            properties.put("rag.mcp.stdio-ready", true);
        } else {
            properties.put("spring.ai.mcp.server.enabled", false);
        }
        environment.getPropertySources().addFirst(new MapPropertySource("ragCommandMode", properties));
    }

    public boolean commandMode() {
        return commandMode;
    }
}
