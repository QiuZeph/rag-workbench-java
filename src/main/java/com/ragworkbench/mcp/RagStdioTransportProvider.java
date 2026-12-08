package com.ragworkbench.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransport;
import reactor.core.publisher.Mono;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Map;

final class RagStdioTransportProvider extends StdioServerTransportProvider {
    private final RagMcpToolset tools;

    RagStdioTransportProvider(ObjectMapper mapper, InputStream in, OutputStream out, RagMcpToolset tools) {
        super(mapper, in, out);
        this.tools = tools;
    }

    @Override
    public void setSessionFactory(McpServerSession.Factory factory) {
        super.setSessionFactory(transport -> new ToolErrorSession(factory.create(transport), transport));
    }

    // SDK 0.10 turns unregistered tools and unparseable argument objects into JSON-RPC errors.
    // Keep normal dispatch in the SDK, translating only those calls to the RAG tool error contract.
    private final class ToolErrorSession extends McpServerSession {
        private final McpServerSession delegate;
        private final McpServerTransport transport;

        ToolErrorSession(McpServerSession delegate, McpServerTransport transport) {
            super(delegate.getId(), Duration.ZERO, transport, null, null, Map.of(), Map.of());
            this.delegate = delegate;
            this.transport = transport;
        }

        @Override
        public Mono<Void> handle(JSONRPCMessage message) {
            if (message instanceof JSONRPCRequest request && "tools/call".equals(request.method())) {
                CallToolResult error = null;
                if (!(request.params() instanceof Map<?, ?> params) || !(params.get("name") instanceof String name)) {
                    error = tools.invalidArguments();
                } else if (!tools.hasTool(name)) {
                    error = tools.unknownTool();
                } else if (params.containsKey("arguments") && !(params.get("arguments") instanceof Map<?, ?>)) {
                    error = tools.invalidArguments();
                }
                if (error != null) {
                    return transport.sendMessage(new JSONRPCResponse("2.0", request.id(), error, null));
                }
            }
            return delegate.handle(message);
        }

        @Override
        public Mono<Void> sendNotification(String method, Object params) {
            return delegate.sendNotification(method, params);
        }

        @Override
        public Mono<Void> closeGracefully() {
            return delegate.closeGracefully();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
