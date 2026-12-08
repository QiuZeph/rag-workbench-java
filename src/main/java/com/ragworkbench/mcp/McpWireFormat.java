package com.ragworkbench.mcp;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Content;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;

import java.io.IOException;
import java.util.List;

/**
 * MCP SDK 0.10 has no Java fields for these two protocol extensions.
 */
final class McpWireFormat {
    private final ObjectMapper mapper;

    McpWireFormat(ObjectMapper springMapper) {
        var module = new SimpleModule();
        module.addSerializer(Tool.class, new ToolSerializer());
        module.addSerializer(CallToolResult.class, new ResultSerializer(springMapper));
        mapper = springMapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).registerModule(module);
    }

    ObjectMapper mapper() {
        return mapper;
    }

    private static final class ToolSerializer extends StdSerializer<Tool> {
        ToolSerializer() {
            super(Tool.class);
        }

        @Override
        public void serialize(Tool tool, JsonGenerator out, SerializerProvider provider) throws IOException {
            out.writeStartObject();
            out.writeStringField("name", tool.name());
            out.writeStringField("description", tool.description());
            provider.defaultSerializeField("inputSchema", tool.inputSchema(), out);
            provider.defaultSerializeField("annotations", RagMcpToolset.ANNOTATIONS, out);
            out.writeEndObject();
        }
    }

    private static final class ResultSerializer extends StdSerializer<CallToolResult> {
        private final ObjectMapper json;
        private final JavaType contentType;

        ResultSerializer(ObjectMapper json) {
            super(CallToolResult.class);
            this.json = json;
            this.contentType = json.getTypeFactory().constructCollectionType(List.class, Content.class);
        }

        @Override
        public void serialize(CallToolResult result, JsonGenerator out, SerializerProvider provider) throws IOException {
            out.writeStartObject();
            out.writeFieldName("content");
            provider.findTypedValueSerializer(contentType, true, null).serialize(result.content(), out, provider);
            if (result.content().size() == 1 && result.content().getFirst() instanceof TextContent text) {
                provider.defaultSerializeField("structuredContent", json.readTree(text.text()), out);
            }
            if (Boolean.TRUE.equals(result.isError())) out.writeBooleanField("isError", true);
            out.writeEndObject();
        }
    }
}
