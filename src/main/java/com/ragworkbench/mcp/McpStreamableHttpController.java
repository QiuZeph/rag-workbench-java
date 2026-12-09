package com.ragworkbench.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.ragworkbench.provider.CancellationToken;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;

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
    private final McpHttpProperties limits;
    private final McpRequestDeadline deadlines;
    private final Semaphore toolCalls;
    private final LinkedHashMap<String, Session> sessions = new LinkedHashMap<>();

    McpStreamableHttpController(McpWireFormat wire, RagMcpToolset toolset, McpServerProperties properties,
                                McpHttpProperties limits, McpRequestDeadline deadlines) {
        this.wire = wire.mapper();
        this.toolset = toolset;
        this.properties = properties;
        this.limits = limits;
        this.deadlines = deadlines;
        this.toolCalls = new Semaphore(limits.maxConcurrentCalls());
    }

    @PostMapping
    ResponseEntity<String> post(HttpServletRequest servletRequest,
                                @RequestHeader(value = SESSION_HEADER, required = false) String sessionId,
                                @RequestHeader(value = HttpHeaders.ACCEPT, required = false) String accept) throws IOException {
        var cancel = new CancellationToken();
        try (var deadline = deadlines.arm(cancel)) {
            byte[] body = readBody(servletRequest, cancel);
            if (body == null) return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
            if (cancel.isCancelled()) return ResponseEntity.status(HttpStatus.REQUEST_TIMEOUT).build();
            return dispatch(body, sessionId, accept, cancel);
        } catch (IOException failure) {
            cancel.cancel();
            throw failure;
        }
    }

    private byte[] readBody(HttpServletRequest request, CancellationToken cancel) throws IOException {
        int limit = limits.maxBodyBytes();
        if (request.getContentLengthLong() > limit) return null;
        var input = request.getInputStream();
        var buffer = new byte[(int) Math.min(8192, (long) limit + 1)];
        var body = new ByteArrayOutputStream();
        while (!cancel.isCancelled()) {
            int size = input.read(buffer, 0, (int) Math.min(buffer.length, (long) limit - body.size() + 1));
            if (size == -1) break;
            if (size > limit - body.size()) return null;
            body.write(buffer, 0, size);
        }
        return body.toByteArray();
    }

    private ResponseEntity<String> dispatch(byte[] body, String sessionId, String accept, CancellationToken cancel)
            throws IOException {
        JsonNode payload;
        try {
            payload = wire.readTree(body);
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
        if (batch && payload.size() > limits.maxBatchSize()) {
            return response(HttpStatus.BAD_REQUEST, null, error(NullNode.instance, -32600, "Batch size limit exceeded"), accept);
        }

        List<JsonNode> requests = batch ? new ArrayList<>() : List.of(payload);
        if (batch) payload.forEach(requests::add);
        boolean initialization = !batch && valid(payload) && isInitialize(payload) && payload.has("id");
        var session = findSession(sessionId);
        if (sessionId != null && session == null) {
            return ResponseEntity.notFound().build();
        }
        if (sessionId == null && !initialization && requests.stream().anyMatch(McpStreamableHttpController::valid)) {
            return ResponseEntity.badRequest().build();
        }
        if (sessionId != null && requests.stream().anyMatch(McpStreamableHttpController::isInitialize)) {
            return ResponseEntity.badRequest().build();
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
            JsonNode id = request.get("id");
            String method = request.get("method").textValue();
            JsonNode params = request.path("params");
            if (id == null) {
                if ("notifications/initialized".equals(method)) session.initialized = true;
                if ("notifications/cancelled".equals(method)) session.cancel(params.get("requestId"));
                continue;
            }
            if (("tools/list".equals(method) || "tools/call".equals(method)) && !session.initialized) {
                invalid = true;
                responses.add(error(id, -32600, "Session not initialized"));
                continue;
            }
            switch (method) {
                case "initialize" -> {
                    created = allocateSession();
                    String requested = params.path("protocolVersion").asText("");
                    responses.add(success(id, Map.of(
                            "protocolVersion", LEGACY_PROTOCOL.equals(requested) ? LEGACY_PROTOCOL : PROTOCOL,
                            "capabilities", Map.of("tools", Map.of()),
                            "serverInfo", Map.of("name", properties.getName(), "version", properties.getVersion()))));
                }
                case "ping" -> responses.add(success(id, Map.of()));
                case "tools/list" -> responses.add(success(id,
                        Map.of("tools", toolset.tools().stream().map(SyncToolSpecification::tool).toList())));
                case "tools/call" -> {
                    if (!toolCalls.tryAcquire()) {
                        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "1").build();
                    }
                    try {
                        var registration = session.register(id, cancel);
                        if (registration == Registration.CLOSED) return ResponseEntity.notFound().build();
                        if (registration == Registration.DUPLICATE) {
                            invalid = true;
                            responses.add(error(id, -32600, "Request ID is already in flight"));
                            continue;
                        }
                        try {
                            responses.add(success(id, call(params, cancel)));
                        } finally {
                            session.finish(id);
                        }
                    } finally {
                        toolCalls.release();
                    }
                }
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
    ResponseEntity<Void> delete(@RequestHeader(value = SESSION_HEADER, required = false) String sessionId) {
        var session = removeSession(sessionId);
        if (session == null) return ResponseEntity.notFound().build();
        session.close();
        return ResponseEntity.noContent().build();
    }

    private Object call(JsonNode params, CancellationToken cancel) {
        var name = params.path("name");
        if (!name.isTextual()) return toolset.invalidArguments();
        if (!toolset.hasTool(name.textValue())) return toolset.unknownTool();
        var arguments = params.get("arguments");
        if (arguments != null && !arguments.isObject()) return toolset.invalidArguments();
        return toolset.call(name.textValue(), arguments == null ? null : wire.convertValue(arguments, ARGUMENTS), cancel);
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

    private String allocateSession() {
        Session evicted = null;
        String id = UUID.randomUUID().toString();
        synchronized (this) {
            if (sessions.size() == MAX_SESSIONS) evicted = sessions.pollFirstEntry().getValue();
            sessions.put(id, new Session());
        }
        if (evicted != null) evicted.close();
        return id;
    }

    private synchronized Session findSession(String id) {
        return sessions.get(id);
    }

    private synchronized Session removeSession(String id) {
        return sessions.remove(id);
    }

    private enum Registration { REGISTERED, DUPLICATE, CLOSED }

    private static final class Session {
        private final Map<JsonNode, CancellationToken> inFlight = new HashMap<>();
        private volatile boolean initialized;
        private boolean closed;

        synchronized Registration register(JsonNode id, CancellationToken cancel) {
            if (closed) return Registration.CLOSED;
            return inFlight.putIfAbsent(id, cancel) == null ? Registration.REGISTERED : Registration.DUPLICATE;
        }

        synchronized void finish(JsonNode id) {
            inFlight.remove(id);
        }

        void cancel(JsonNode id) {
            CancellationToken token;
            synchronized (this) {
                token = inFlight.get(id);
            }
            if (token != null) token.cancel();
        }

        void close() {
            List<CancellationToken> pending;
            synchronized (this) {
                closed = true;
                pending = List.copyOf(inFlight.values());
                inFlight.clear();
            }
            pending.forEach(CancellationToken::cancel);
        }
    }
}
