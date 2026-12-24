package com.ragworkbench.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragworkbench.contract.*;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.retrieve.HybridRetrievalService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class KnowledgeController {
    private final HybridRetrievalService retrieval;
    private final ChatService chat;

    public KnowledgeController(HybridRetrievalService retrieval, ChatService chat) {
        this.retrieval = retrieval;
        this.chat = chat;
    }

    @PostMapping("/retrieve/debug")
    RetrieveDebugResult retrieve(@RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        return retrieval.retrieve(new RetrieveRequest(input.requiredText("query"), input.ids("docIds", 0),
                input.integer("topK", 1, 50), input.bool("enableGlossary"), input.bool("enableHyde"),
                input.bool("enableRerank"), input.bool("enableParentExpand"), input.role(),
                input.department(), input.headings(), input.bool("bypassCache")), new CancellationToken());
    }

    @GetMapping("/glossary")
    Map<String, List<GlossaryTerm>> glossary(@RequestParam(required = false) String domain) {
        return Map.of("items", chat.listTerms(domain));
    }

    @PostMapping("/glossary")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, GlossaryTerm> saveTerm(@RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        var term = new GlossaryTerm(input.id("id"), input.requiredText("term"), ApiInput.require(input.texts("synonyms", 100)),
                input.requiredText("definition"), ApiInput.require(input.texts("contextTags", 100)), input.requiredText("domain"),
                input.text("usageExample"), input.texts("stopWords", 100));
        return Map.of("item", chat.saveTerm(term));
    }

    @GetMapping("/sessions")
    Map<String, List<ChatService.SessionSummary>> sessions(@RequestParam(required = false) String accessRole,
                                                           @RequestParam(required = false) String department,
                                                           @RequestHeader(value = ApiInput.CLIENT_ID_HEADER, required = false) String rawClientId) {
        return Map.of("items", chat.listSessions(scope(accessRole, department), ApiInput.clientId(rawClientId)));
    }

    @PostMapping("/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    ChatService.CreatedSession createSession(@RequestBody(required = false) JsonNode body,
                                             @RequestHeader(value = ApiInput.CLIENT_ID_HEADER, required = false) String rawClientId) {
        var input = new ApiInput(body);
        return chat.createSession(input.text("title"), input.ids("docIds", 0),
                scope(input.role(), input.department()), ApiInput.clientId(rawClientId));
    }

    @GetMapping("/sessions/{id}")
    SessionDetail session(@PathVariable String id, @RequestParam(required = false) String accessRole,
                          @RequestParam(required = false) String department,
                          @RequestHeader(value = ApiInput.CLIENT_ID_HEADER, required = false) String rawClientId) {
        var state = chat.requireSession(id, scope(accessRole, department), ApiInput.clientId(rawClientId)).state();
        return new SessionDetail(id, state, state.turns());
    }

    @DeleteMapping("/sessions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteSession(@PathVariable String id, @RequestParam(required = false) String accessRole,
                       @RequestParam(required = false) String department,
                       @RequestHeader(value = ApiInput.CLIENT_ID_HEADER, required = false) String rawClientId) {
        chat.deleteSession(id, scope(accessRole, department), ApiInput.clientId(rawClientId));
    }

    private static String scope(String role, String department) {
        String requestedRole = role == null || role.isEmpty() ? null : role.strip();
        String requestedDepartment = department == null || department.isEmpty() ? null : ApiInput.department(department);
        return requestedRole == null && requestedDepartment == null ? null : ChatService.accessScope(requestedRole, requestedDepartment);
    }

    record SessionDetail(String sessionId, SessionState state, List<SessionTurn> turns) {}
}
