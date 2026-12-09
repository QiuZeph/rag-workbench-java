package com.ragworkbench.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.WebMvcSseServerTransportProvider;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import org.springframework.ai.mcp.server.autoconfigure.McpServerProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.LinkedHashSet;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "enabled", havingValue = "true", matchIfMissing = true)
class McpConfiguration {
    @Bean
    McpWireFormat mcpWireFormat(ObjectMapper mapper) {
        return new McpWireFormat(mapper);
    }

    @Bean
    List<SyncToolSpecification> ragMcpSyncTools(RagMcpToolset toolset) {
        return toolset.tools();
    }

    @Bean
    @ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "stdio", havingValue = "true")
    McpServerTransportProvider mcpStdioServerTransportProvider(McpWireFormat wire, RagMcpToolset tools,
            @Value("${rag.mcp.stdio-ready:false}") boolean ready) {
        if (!ready) return new RagStdioTransportProvider(wire.mapper(), System.in, System.out, tools);
        var input = McpStdioStreams.activeInput();
        if (input == null) throw new IllegalStateException("MCP stdio bootstrap did not prepare the input stream");
        return new RagStdioTransportProvider(wire.mapper(), input, McpStdioStreams.protocolOut(), tools);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnExpression("${spring.ai.mcp.server.enabled:true} && !${spring.ai.mcp.server.stdio:false}")
    static class HttpTransports {
        @Bean
        FilterRegistrationBean<McpHttpSecurityFilter> mcpHttpSecurity(McpServerProperties properties) {
            var paths = new LinkedHashSet<>(List.of("/mcp", "/sse", "/mcp/message",
                    properties.getSseEndpoint(), properties.getSseMessageEndpoint()));
            var registration = new FilterRegistrationBean<>(new McpHttpSecurityFilter());
            registration.setUrlPatterns(paths);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        }

        @Bean
        WebMvcSseServerTransportProvider webMvcSseServerTransportProvider(McpWireFormat wire, McpServerProperties properties) {
            return new WebMvcSseServerTransportProvider(wire.mapper(), properties.getBaseUrl(),
                    properties.getSseMessageEndpoint(), properties.getSseEndpoint());
        }

        @Bean
        RouterFunction<ServerResponse> mvcMcpRouterFunction(WebMvcSseServerTransportProvider transport) {
            return transport.getRouterFunction();
        }
    }
}
