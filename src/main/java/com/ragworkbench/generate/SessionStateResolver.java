package com.ragworkbench.generate;

import com.ragworkbench.contract.*;
import com.ragworkbench.provider.*;
import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class SessionStateResolver {
    private static final Pattern CLEAR = Pattern.compile("^(?:全部|不限定|换个库)|所有文档|全部文档|取消筛选");
    private static final Pattern REFERENCE = Pattern.compile("第\\s*(\\d+)\\s*条");
    private static final Pattern PRONOUN = Pattern.compile("^(?:这|那|它)|上面|刚才|上述|再说");

    private SessionStateResolver() {}

    public static SessionState newState(String sessionId, List<String> docIds) {
        return new SessionState(sessionId, List.of(), "", Map.of(), new SessionFilters(docIds, null, null), List.of(), null);
    }

    public static SessionState resolveState(SessionState previous, ChatRequest request, ModelGateway gateway,
                                            CancellationToken cancel, EvalBudget budget) {
        return resolveState(previous, request, gateway, cancel, budget, false);
    }

    static SessionState resolveState(SessionState previous, ChatRequest request, ModelGateway gateway,
                                     CancellationToken cancel, EvalBudget budget, boolean rateLimited) {
        return resolveState(previous, request, gateway, cancel, budget, rateLimited, effectiveFilters(previous.filters(), request));
    }

    static SessionFilters effectiveFilters(SessionFilters old, ChatRequest request) {
        boolean clear = request.docIds() == null && CLEAR.matcher(request.question()).find();
        return new SessionFilters(request.docIds() != null ? request.docIds() : clear ? null : old.docIds(),
                request.headingPath() != null ? request.headingPath() : clear ? null : old.headingPath(),
                clear ? null : old.dateRange());
    }

    static SessionState resolveState(SessionState previous, ChatRequest request, ModelGateway gateway,
                                     CancellationToken cancel, EvalBudget budget, boolean rateLimited, SessionFilters filters) {
        cancel.throwIfCancelled();
        String question = request.question();
        var history = tail(previous.turns(), 4);
        var entities = new LinkedHashMap<>(previous.entities());
        String resolved = question;
        var reference = REFERENCE.matcher(question);
        CitationItem citation = null;
        if (reference.find()) {
            try {
                int index = Integer.parseInt(reference.group(1));
                citation = previous.lastCitations().stream().filter(item -> item.index() == index).findFirst().orElse(null);
            } catch (NumberFormatException ignored) {
                // The reference is outside the possible citation range.
            }
        }
        if (citation != null) {
            resolved = question + "（引用 " + citation.docName() + "：" + clip(citation.snippet(), 200) + "）";
        } else if (!history.isEmpty() && (PRONOUN.matcher(question).find() || question.codePointCount(0, question.length()) <= 6)) {
            var users = history.stream().filter(turn -> turn.role() == SessionRole.USER).toList();
            String prior = users.isEmpty() ? previous.resolvedQuery() : users.getLast().text();
            String fallback = (prior + " " + question).strip();
            resolved = fallback;
            var turns = history.stream().map(turn -> Map.of("role", turn.role().value(), "text", clip(turn.text(), 400))).toList();
            var messages = List.of(new Message("system", "结合最近两轮对话消解指代。输出 JSON {resolvedQuery:string,carriedEntities:Record<string,string>}。"),
                    new Message("user", ProviderHttp.json(Map.of("question", question, "history", turns, "entities", entities))));
            try {
                String raw = gateway.complete(new GatewayRequest(Tier.FAST, messages, true, 140,
                        ProviderHttp.json(Map.of("resolvedQuery", DemoEvidence.followUp(previous.resolvedQuery(), question, fallback), "carriedEntities", Map.of())), budget, rateLimited, null), cancel);
                var result = ProviderHttp.read(raw);
                var query = result.path("resolvedQuery");
                if (query.isTextual() && !query.textValue().isBlank()) resolved = query.textValue();
                var carried = result.path("carriedEntities");
                carried.properties().forEach(entry -> {
                    if (entry.getValue().isTextual()) entities.put(entry.getKey(), entry.getValue().textValue());
                });
            } catch (IOException ignored) {
                cancel.throwIfCancelled();
            } catch (RuntimeException error) {
                ModelGateway.rethrowControlFailure(error, cancel);
            }
        }
        return new SessionState(previous.sessionId(), previous.turns(), resolved, Map.copyOf(entities), filters,
                previous.lastCitations(), previous.hydeCache());
    }

    public static String previousSummary(SessionState state) {
        return tail(state.turns(), 2).stream().map(turn -> clip(turn.text(), 200)).collect(Collectors.joining("\n"));
    }

    static <T> List<T> tail(List<T> list, int size) {
        return list.subList(Math.max(0, list.size() - size), list.size());
    }

    private static String clip(String text, int length) {
        return text.substring(0, Math.min(text.length(), length));
    }
}
