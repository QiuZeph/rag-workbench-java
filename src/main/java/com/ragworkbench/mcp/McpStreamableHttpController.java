package com.ragworkbench.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import org.springframework.ai.mcp.server.autoconfigure.McpServerProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/mcp")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnExpression("${spring.ai.mcp.server.enabled:true} && !${spring.ai.mcp.server.stdio:false}")
final class McpStreamableHttpController {
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String PROTOCOL = "2025-03-26";
    private static final String LEGACY_PROTOCOL = "2024-11-05";
    private static final int MAX_SESSIONS = 1024;
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() {};

    private final ObjectMapper wire;
    private final RagMcpToolset toolset;
    private final McpServerProperties properties;
    private final LinkedHashSet<String> sessions = new LinkedHashSet<>();

    McpStreamableHttpController(McpWireFormat wire, RagMcpToolset toolset, McpServerProperties properties) {
        this.wire = wire.mapper();
        this.toolset = toolset;
        this.properties = properties;
    }

    @PostMapping
    ResponseEntity<String> post(@RequestBody(required = false) byte[] body,
                                @RequestHeader(value = SESSION_HEADER, required = false) String session,
                                @RequestHeader(value = HttpHeaders.ACCEPT, required = false) String accept) throws IOException {
        JsonNode payload;
        try {
            payload = body == null ? null : wire.readTree(body);
        } catch (JsonProcessingException ignored) {
            payload = null;
        }
        if (payload == null || payload.isMissingNode()) {
            return response(HttpStatus.BAD_REQUEST, null, error(NullNode.instance, -32700, "Parse error"), accept);
        }

        boolean batch = payload.isArray();
        if (batch && payload.isEmpty()) {
            return response(HttpStatus.BAD_REQUEST, null, error(NullNode.instance, -32600, "Invalid Request"), accept);
        }

        List<JsonNode> requests = batch ? new ArrayList<>() : List.of(payload);
        if (batch) payload.forEach(requests::add);
        if (session != null && !hasSession(session)
                && requests.stream().anyMatch(request -> valid(request) && !isInitialize(request))) {
            return ResponseEntity.notFound().build();
        }

        String created = null;
        boolean invalid = false;
        var responses = new ArrayList<Object>();
        for (var request : requests) {
            if (!valid(request)) {
                invalid = true;
                responses.add(error(NullNode.instance, -32600, "Invalid Request"));
                continue;
            }
            if (!request.has("id")) continue;

            JsonNode id = request.get("id");
            String method = request.get("method").textValue();
            JsonNode params = request.path("params");
            switch (method) {
                case "initialize" -> {
                    if (created == null) created = allocateSession();
                    String requested = params.path("protocolVersion").asText("");
                    responses.add(success(id, Map.of(
                            "protocolVersion", LEGACY_PROTOCOL.equals(requested) ? LEGACY_PROTOCOL : PROTOCOL,
                            "capabilities", Map.of("tools", Map.of()),
                            "serverInfo", Map.of("name", properties.getName(), "version", properties.getVersion()))));
                }
                case "ping" -> responses.add(success(id, Map.of()));
                case "tools/list" -> responses.add(success(id,
                        Map.of("tools", toolset.tools().stream().map(SyncToolSpecification::tool).toList())));
                case "tools/call" -> responses.add(success(id, call(params)));
                default -> responses.add(error(id, -32601, "Method not found"));
            }
        }
        if (responses.isEmpty()) return ResponseEntity.accepted().build();
        return response(invalid ? HttpStatus.BAD_REQUEST : HttpStatus.OK, created,
                batch ? responses : responses.getFirst(), accept);
    }

    @GetMapping
    ResponseEntity<Void> get() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, "POST, DELETE").build();
    }

    @DeleteMapping
    ResponseEntity<Void> delete(@RequestHeader(value = SESSION_HEADER, required = false) String session) {
        return removeSession(session) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    private Object call(JsonNode params) {
        var name = params.path("name");
        if (!name.isTextual()) return toolset.invalidArguments();
        if (!toolset.hasTool(name.textValue())) return toolset.unknownTool();
        var arguments = params.get("arguments");
        if (arguments != null && !arguments.isObject()) return toolset.invalidArguments();
        return toolset.call(name.textValue(), arguments == null ? null : wire.convertValue(arguments, ARGUMENTS));
    }

    private static boolean isInitialize(JsonNode request) {
        return "initialize".equals(request.path("method").textValue());
    }

    private static boolean valid(JsonNode request) {
        if (!request.isObject() || !"2.0".equals(request.path("jsonrpc").textValue())
                || !request.path("method").isTextual() || request.path("method").textValue().isEmpty()) return false;
        var id = request.get("id");
        var params = request.get("params");
        return (id == null || id.isNull() || id.isTextual() || id.isNumber())
                && (params == null || params.isObject() || params.isArray());
    }

    private static Object success(JsonNode id, Object result) {
        return Map.of("jsonrpc", "2.0", "id", id, "result", result);
    }

    private JsonNode error(JsonNode id, int code, String message) {
        var frame = wire.createObjectNode().put("jsonrpc", "2.0");
        frame.set("id", id);
        frame.putObject("error").put("code", code).put("message", message);
        return frame;
    }

    private ResponseEntity<String> response(HttpStatus status, String session, Object data, String accept)
            throws JsonProcessingException {
        var response = ResponseEntity.status(status);
        if (session != null) response.header(SESSION_HEADER, session);
        String json = wire.writeValueAsString(data);
        if (prefersEvents(accept)) {
            return response.header("X-Accel-Buffering", "no")
                    .contentType(new MediaType(MediaType.TEXT_EVENT_STREAM, StandardCharsets.UTF_8))
                    .body("event: message\ndata: " + json + "\n\n");
        }
        return response.contentType(MediaType.APPLICATION_JSON).body(json);
    }

    private static boolean prefersEvents(String accept) {
        if (accept == null) return false;
        try {
            var types = MediaType.parseMediaTypes(accept).stream().filter(type -> type.getQualityValue() > 0).toList();
            return types.stream().anyMatch(MediaType.TEXT_EVENT_STREAM::equalsTypeAndSubtype)
                    && types.stream().noneMatch(MediaType.APPLICATION_JSON::equalsTypeAndSubtype);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private synchronized String allocateSession() {
        if (sessions.size() == MAX_SESSIONS) sessions.removeFirst();
        String id = UUID.randomUUID().toString();
        sessions.add(id);
        return id;
    }

    private synchronized boolean hasSession(String id) {
        return sessions.contains(id);
    }

    private synchronized boolean removeSession(String id) {
        return sessions.remove(id);
    }
}
