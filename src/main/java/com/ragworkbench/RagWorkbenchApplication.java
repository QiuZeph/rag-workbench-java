package com.ragworkbench;

import com.ragworkbench.mcp.McpStdioStreams;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Arrays;
import java.util.Map;

@SpringBootApplication
public class RagWorkbenchApplication {
    public static void main(String[] args) throws InterruptedException {
        var early = new StandardEnvironment();
        early.getPropertySources().addFirst(new SimpleCommandLinePropertySource(args));
        String[] profiles = early.getActiveProfiles();
        boolean stdio = "true".equalsIgnoreCase(early.getProperty("spring.ai.mcp.server.stdio"))
                || Arrays.stream(profiles.length == 0 ? early.getDefaultProfiles() : profiles).anyMatch("mcp-stdio"::equals)
                || Arrays.stream(early.getProperty("spring.profiles.include", "").split(","))
                    .map(String::strip).anyMatch("mcp-stdio"::equals);
        boolean eval = "true".equalsIgnoreCase(early.getProperty("rag.eval.run-on-startup"));
        if (stdio || eval || "stderr".equalsIgnoreCase(early.getProperty("rag.log.target"))) {
            System.setProperty("RAG_CONSOLE_TARGET", "System.err");
        }
        if (!stdio && !eval) {
            SpringApplication.run(RagWorkbenchApplication.class, args);
            return;
        }

        var input = stdio ? McpStdioStreams.redirect() : null;
        var application = new SpringApplication(RagWorkbenchApplication.class);
        application.setBannerMode(Banner.Mode.OFF);
        application.setWebApplicationType(WebApplicationType.NONE);
        var forced = stdio
                ? Map.<String, Object>of("spring.ai.mcp.server.stdio", true,
                        "spring.main.web-application-type", "none", "spring.main.banner-mode", "off")
                : Map.<String, Object>of("spring.main.web-application-type", "none", "spring.main.banner-mode", "off");
        application.addListeners((ApplicationListener<ApplicationEnvironmentPreparedEvent>) event ->
                event.getEnvironment().getPropertySources().addFirst(new MapPropertySource("ragCommandMode", forced)));
        try (var context = application.run(args)) {
            if (input != null && context.containsBean("mcpStdioServerTransportProvider")) {
                input.startReading();
                input.await();
            }
        } finally {
            if (input != null) input.stopReading();
        }
    }
}
