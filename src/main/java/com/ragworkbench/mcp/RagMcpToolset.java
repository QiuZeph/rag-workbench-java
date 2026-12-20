package com.ragworkbench.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ragworkbench.api.ApiInput;
import com.ragworkbench.contract.ChatMode;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.RetrievalFilters;
import com.ragworkbench.contract.RetrieveRequest;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.AskRequest;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.observability.LangfuseTracer;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.shared.AccessPolicy;
import com.ragworkbench.storage.repo.Repository;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.function.BiFunction;
import java.util.stream.Stream;

@Component
public final class RagMcpToolset {
    private static final Logger LOG = LoggerFactory.getLogger(RagMcpToolset.class);
    public static final Map<String, Boolean> ANNOTATIONS = Map.of(
            "readOnlyHint", true, "idempotentHint", true, "destructiveHint", false, "openWorldHint", false);
    private static final String ACCESS_DESCRIPTION =
            "accessRole 由调用方提供，用于前置过滤。admin 或省略角色时跳过角色过滤。此参数未绑定 SSO/IdP 身份认证。";
    private static final String FIXED_ACCESS_DESCRIPTION =
            "已启用服务端固定身份模式，角色与部门由服务端可信配置强制决定，调用方不可传入或覆盖。此模式不等同于完整 SSO/IdP 认证。";
    private static final Map<String, Object> TEXT = stringSchema(4000);
    private static final Map<String, Object> BOOLEAN = Map.of("type", "boolean");
    private static final String ALL = "all";
    private static final List<String> STATUS_VALUES = Stream.concat(
            Arrays.stream(DocumentStatus.values()).map(DocumentStatus::value), Stream.of(ALL)).toList();

    private final ObjectMapper json;
    private final HybridRetrievalService retrieval;
    private final ChatService chat;
    private final Repository repository;
    private final McpRequestDeadline deadlines;
    private final McpIdentityProperties identity;
    private final Semaphore toolCalls;
    private final List<RegisteredTool> tools;

    @Autowired
    RagMcpToolset(ObjectMapper json, HybridRetrievalService retrieval, ChatService chat, Repository repository,
                  McpRequestDeadline deadlines, McpHttpProperties limits, McpIdentityProperties identity) {
        this.json = json;
        this.retrieval = retrieval;
        this.chat = chat;
        this.repository = repository;
        this.deadlines = deadlines;
        this.identity = Objects.requireNonNull(identity, "identity");
        this.toolCalls = new Semaphore(limits.maxConcurrentCalls());
        if (this.identity.isFixed()) {
            LOG.info("MCP toolset initialized with server-side fixed identity mode (not full SSO/IdP)");
        } else if (this.identity.accessRole() != null || this.identity.department() != null) {
            LOG.warn("MCP identity access-role/department configured while mode=caller-supplied; fixed identity is NOT active");
        }

        var search = retrievalSchema();
        search.put("query", TEXT);
        for (String field : List.of("enableGlossary", "enableHyde", "enableRerank", "enableParentExpand")) {
            search.put(field, BOOLEAN);
        }
        var list = accessSchema();
        list.put("status", Map.of("type", "string", "enum", STATUS_VALUES, "default", "indexed"));
        list.put("pipelineType", Map.of("type", "string",
                "enum", Arrays.stream(PipelineType.values()).map(PipelineType::value).toList()));
        list.put("q", Map.of("type", "string"));
        var ask = retrievalSchema();
        ask.put("question", TEXT);
        ask.put("fastMode", BOOLEAN);
        ask.put("mode", Map.of("type", "string", "enum", List.of("basic", "deep"),
                "description", "问答模式：basic（默认基础检索）或 deep（Agentic 深度思考多轮查证）。"));
        tools = List.of(
                tool("search_knowledge_base", "检索知识库并返回证据、定位坐标与相关性分数。", search, List.of("query"), this::search),
                tool("list_documents", "列出知识库中的文档，默认仅包含已索引的文档。", list, List.of(), this::list),
                tool("ask_knowledge_base", "根据知识库证据回答单轮问题，并返回引用与核验结果；当缺少用户前提时返回结构化 clarification（含 missingParams、clarificationQuestion 与 partialAnswerProvided），供上层 Agent 决定补参或追问。", ask, List.of("question"), this::ask));
    }

    RagMcpToolset(ObjectMapper json, HybridRetrievalService retrieval, ChatService chat, Repository repository,
                  McpRequestDeadline deadlines, McpHttpProperties limits) {
        this(json, retrieval, chat, repository, deadlines, limits, McpIdentityProperties.callerSupplied());
    }

    List<SyncToolSpecification> tools() {
        return tools.stream().map(RegisteredTool::specification).toList();
    }

    boolean tryAcquireCall() {
        return toolCalls.tryAcquire();
    }

    void releaseCall() {
        toolCalls.release();
    }

    boolean hasTool(String name) {
        return tools.stream().anyMatch(tool -> tool.specification().tool().name().equals(name));
    }

    CallToolResult call(String name, Map<String, Object> arguments, CancellationToken cancel) {
        return tools.stream().filter(tool -> tool.specification().tool().name().equals(name)).findFirst()
                .map(tool -> invoke(name, tool.fields(), tool.handler(), arguments, cancel))
                .orElseGet(this::unknownTool);
    }

    CallToolResult unknownTool() {
        return error("NOT_FOUND", "找不到工具。", false);
    }

    CallToolResult invalidArguments() {
        var detail = ApiInput.invalid().detail();
        return error(detail.code(), detail.message(), detail.retryable());
    }

    private RegisteredTool tool(String name, String description, Map<String, Object> fields, List<String> required,
                                BiFunction<ApiInput, CancellationToken, Object> handler) {
        var schema = new JsonSchema("object", Map.copyOf(fields), required, false, null, null);
        String accessNote = identity.isFixed() ? FIXED_ACCESS_DESCRIPTION : ACCESS_DESCRIPTION;
        var specification = new SyncToolSpecification(new Tool(name, description + " " + accessNote, schema),
                (exchange, arguments) -> {
                    if (!tryAcquireCall()) {
                        return error("RATE_LIMIT_EXCEEDED", "工具并发数已达上限。", true);
                    }
                    var cancel = new CancellationToken();
                    try (var deadline = deadlines.arm(cancel)) {
                        return invoke(name, schema.properties(), handler, arguments, cancel);
                    } finally {
                        releaseCall();
                    }
                });
        return new RegisteredTool(specification, schema.properties(), handler);
    }

    private CallToolResult invoke(String toolName, Map<String, Object> fields, BiFunction<ApiInput, CancellationToken, Object> handler,
                                  Map<String, Object> arguments, CancellationToken cancel) {
        try (var span = LangfuseTracer.active().startSpan("mcp." + toolName, Map.of(
                "tool", toolName,
                "identityMode", identity.isFixed() ? "fixed" : "caller_supplied"))) {
            try {
                cancel.throwIfCancelled();
                if (identity.isFixed() && arguments != null
                        && (arguments.containsKey("accessRole") || arguments.containsKey("department"))) {
                    throw new RagException("INVALID_REQUEST", "服务端固定身份模式下不允许传入或覆盖 accessRole/department。");
                }
                var input = new ApiInput(arguments == null ? null : json.valueToTree(arguments));
                input.rejectUnknown(fields.keySet());
                var result = json.writeValueAsString(handler.apply(input, cancel));
                cancel.throwIfCancelled();
                span.setAttribute("resultChars", result.length());
                return new CallToolResult(result, null);
            } catch (Exception failure) {
                span.recordError(failure);
                if (failure instanceof CancellationException || cancel.isCancelled()) {
                    span.setAttribute("cancelled", true);
                    return cancel.isTimedOut() ? error("REQUEST_TIMEOUT", "工具调用超时。", true)
                            : error("REQUEST_CANCELLED", "工具调用已取消。", true);
                }
                if (failure instanceof RagException rag) {
                    var detail = rag.detail();
                    return error(detail.code(), detail.message(), detail.retryable());
                }
                return error("INTERNAL_ERROR", "服务处理失败。", true);
            }
        }
    }

    private CallToolResult error(String code, String message, boolean retryable) {
        var payload = json.createObjectNode();
        payload.putObject("error").put("code", code).put("message", message).put("retryable", retryable);
        return new CallToolResult(payload.toString(), true);
    }

    private Object search(ApiInput input, CancellationToken cancel) {
        var request = new RetrieveRequest(input.requiredText("query"), input.ids("docIds", 0), input.integer("topK", 1, 50),
                input.bool("enableGlossary"), input.bool("enableHyde"), input.bool("enableRerank"), input.bool("enableParentExpand"),
                effectiveRole(input), effectiveDepartment(input), input.headings(), input.bool("bypassCache"));
        var result = retrieval.retrieve(request, cancel);
        var evidence = result.finalTop().stream().map(hit -> withPages(hit, hit.positions())).toList();
        return Map.of("originalQuery", result.originalQuery(), "rewrittenQuery", result.rewrittenQuery(),
                "route", result.route(), "cacheHit", Boolean.TRUE.equals(result.cacheHit()), "appliedFilters", filters(result.appliedFilters()),
                "timingsMs", result.timingsMs(), "total", evidence.size(), "evidence", evidence);
    }

    private Object list(ApiInput input, CancellationToken cancel) {
        String status = Objects.requireNonNullElse(input.enumeration("status", value -> {
            if (!STATUS_VALUES.contains(value)) throw new IllegalArgumentException();
            return value;
        }), DocumentStatus.INDEXED.value());
        var type = input.enumeration("pipelineType", PipelineType::fromValue);
        String q = Objects.requireNonNullElse(input.strippedText("q"), "").toLowerCase(Locale.ROOT);
        var access = AccessPolicy.effectiveFilters(new RetrievalFilters(effectiveRole(input), effectiveDepartment(input), null));
        List<DocumentItem> documents;
        cancel.throwIfCancelled();
        try (var interrupt = cancel.interruptCurrentThread()) {
            documents = repository.documents();
        }
        cancel.throwIfCancelled();
        var items = documents.stream()
                .filter(doc -> ALL.equals(status) || doc.status().value().equals(status))
                .filter(doc -> type == null || type == doc.pipelineType())
                .filter(doc -> q.isEmpty() || doc.name().toLowerCase(Locale.ROOT).contains(q))
                .sorted(Comparator.comparingLong(DocumentItem::createdAt).thenComparingInt(DocumentItem::version).reversed())
                .filter(doc -> AccessPolicy.permits(AccessPolicy.indexedAccess(doc), access))
                .map(RagMcpToolset::document)
                .toList();
        var applied = filters(access);
        if (!ALL.equals(status)) applied.put("status", status);
        if (type != null) applied.put("pipelineType", type.value());
        if (!q.isEmpty()) applied.put("q", q);
        return Map.of("total", items.size(), "appliedFilters", applied, "items", items);
    }

    private static Object document(DocumentItem doc) {
        var access = AccessPolicy.indexedAccess(doc);
        return new ListedDocument(doc.id(), doc.name(), doc.ext(), doc.status(), doc.version(), doc.pipelineType(),
                doc.parser(), doc.pageCount(), doc.chunkCount(), access.department(), access.accessRoles(), doc.updatedAt());
    }

    private Object ask(ApiInput input, CancellationToken cancel) {
        var request = new AskRequest(input.requiredText("question"), input.bool("fastMode"), effectiveRole(input),
                effectiveDepartment(input), input.ids("docIds", 0), input.headings(), input.integer("topK", 1, 50),
                input.bool("bypassCache"), input.enumeration("mode", ChatMode::fromValue));
        var answer = chat.ask(request, cancel);
        var citations = answer.citations().stream().map(item -> withPages(item, item.positions())).toList();
        var response = new LinkedHashMap<String, Object>();
        response.put("question", answer.question());
        response.put("answer", answer.answer());
        response.put("evidenceLevel", answer.evidenceLevel());
        response.put("route", answer.route());
        response.put("cacheHit", answer.cacheHit());
        response.put("appliedFilters", filters(answer.appliedFilters()));
        response.put("citations", citations);
        response.put("verification", answer.verification());
        response.put("timingsMs", answer.timingsMs());
        if (answer.agentic() != null) {
            response.put("agentic", answer.agentic());
            if (answer.agentic().clarification() != null) {
                response.put("clarification", answer.agentic().clarification());
            }
        }
        return response;
    }

    private ObjectNode filters(RetrievalFilters filters) {
        return filters == null ? json.createObjectNode() : json.valueToTree(filters);
    }

    private ObjectNode withPages(Object item, List<ChunkPosition> positions) {
        ObjectNode node = json.valueToTree(item);
        node.set("pages", json.valueToTree(positions.stream().map(ChunkPosition::page).distinct().sorted().toList()));
        return node;
    }

    private String effectiveRole(ApiInput input) {
        return identity.isFixed() ? identity.accessRole() : input.role();
    }

    private String effectiveDepartment(ApiInput input) {
        return identity.isFixed() ? identity.department() : input.department();
    }

    private Map<String, Object> accessSchema() {
        var result = new LinkedHashMap<String, Object>();
        if (!identity.isFixed()) {
            result.put("accessRole", Map.of("type", "string", "pattern", "^[a-zA-Z0-9_-]{1,64}$"));
            result.put("department", Map.of("type", "string", "minLength", 1, "maxLength", 64,
                    "description", "部门，去除首尾空白后为 1–64 个 UTF-8 字节。"));
        }
        return result;
    }

    private Map<String, Object> retrievalSchema() {
        var result = accessSchema();
        result.put("docIds", Map.of("type", "array", "items", stringSchema(128), "maxItems", 1000));
        result.put("headingPath", Map.of("type", "array", "items", TEXT, "maxItems", 20));
        result.put("topK", Map.of("type", "integer", "minimum", 1, "maximum", 50));
        result.put("bypassCache", BOOLEAN);
        return result;
    }

    private static Map<String, Object> stringSchema(int maxLength) {
        return Map.of("type", "string", "minLength", 1, "maxLength", maxLength);
    }

    private record RegisteredTool(SyncToolSpecification specification, Map<String, Object> fields,
                                  BiFunction<ApiInput, CancellationToken, Object> handler) {}

    private record ListedDocument(String id, String name, String ext, DocumentStatus status, int version,
                                  PipelineType pipelineType,
                                  @JsonInclude(JsonInclude.Include.ALWAYS) String parser,
                                  @JsonInclude(JsonInclude.Include.ALWAYS) Integer pageCount, int chunkCount,
                                  String department, List<String> accessRoles, long updatedAt) {}
}
