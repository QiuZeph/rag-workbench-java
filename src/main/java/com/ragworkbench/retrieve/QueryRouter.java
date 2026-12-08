package com.ragworkbench.retrieve;

import com.ragworkbench.contract.ModelComplexity;
import com.ragworkbench.contract.RouteDecision;
import com.ragworkbench.contract.RouteIntent;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.provider.EvalBudget;
import com.ragworkbench.provider.GatewayRequest;
import com.ragworkbench.provider.ModelGateway;
import com.ragworkbench.provider.ProviderHttp;
import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

public final class QueryRouter {
    private static final Pattern FACT = Pattern.compile(
            "https?://|\\b[A-Z]{2,}-\\d{3,}\\b|\\b[A-Za-z]+[-_]?[0-9]+[A-Za-z0-9-]*\\b|"
            + "\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b|\\d{4}[年/-]\\d{1,2}|"
            + "\\d+(?:\\.\\d+)?\\s*(?:元|%|℃|[mkwva]?[WVA]|ms|MPa|端口)|端口\\s*\\d+|^[\\d\\s:：-]+$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CHITCHAT = Pattern.compile("^(?:你好|您好|嗨|谢谢|再见|hi|hello|thanks)[！!。\\s]*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FACT_QUESTION = Pattern.compile("多少|几号|哪一款|型号|参数|编号");
    private static final Pattern CONCEPT = Pattern.compile("为什么|原理|区别|对比|如何排查|机制|是什么");
    private static final RouteDecision FALLBACK = new RouteDecision(RouteIntent.CONCEPT, false,
            ModelComplexity.BALANCED, "未命中强规则");

    private QueryRouter() {}

    public static boolean hasFactSignal(String query) {
        return FACT.matcher(query).find();
    }

    public static RouteDecision ruleRoute(String query) {
        if (CHITCHAT.matcher(query).find()) return new RouteDecision(RouteIntent.CHITCHAT, false, ModelComplexity.FAST, "短寒暄");
        if (hasFactSignal(query) || FACT_QUESTION.matcher(query).find()) {
            return new RouteDecision(RouteIntent.FACT_LOOKUP, false, ModelComplexity.FAST, "事实或编号信号");
        }
        if (CONCEPT.matcher(query).find()) return new RouteDecision(RouteIntent.CONCEPT, true, ModelComplexity.PREMIUM, "概念或诊断问句");
        return null;
    }

    public static RouteDecision routeQuery(String query, ModelGateway gateway, EvalBudget budget,
                                           CancellationToken cancel, int timeoutMs) {
        return routeQuery(query, gateway, budget, cancel, timeoutMs, false);
    }

    static RouteDecision routeQuery(String query, ModelGateway gateway, EvalBudget budget,
                                    CancellationToken cancel, int timeoutMs, boolean rateLimited) {
        cancel.throwIfCancelled();
        RouteDecision rule = ruleRoute(query);
        if (rule != null) return rule;
        if (gateway == null) return FALLBACK;
        var routeCancel = new CancellationToken();
        int attemptTimeout = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, timeoutMs) + 1_000L);
        var request = new GatewayRequest(Tier.FAST, List.of(
                new Message("system", "分类问题。仅返回 JSON {intent: CONCEPT|FACT_LOOKUP|CHITCHAT, complexity: fast|balanced|premium, needsHyde: boolean, reason: string}。"),
                new Message("user", query)), true, 100, ProviderHttp.json(FALLBACK), budget, rateLimited, attemptTimeout);
        try (var registration = cancel.onCancel(routeCancel::cancel)) {
            var data = ProviderHttp.read(routeCancel.within(timeoutMs, () -> gateway.complete(request, routeCancel)));
            if (data == null || !data.path("needsHyde").isBoolean() || !data.path("reason").isTextual()) return FALLBACK;
            var intent = RouteIntent.fromValue(data.path("intent").asText(""));
            var complexity = ModelComplexity.fromValue(data.path("complexity").asText(""));
            return new RouteDecision(intent, intent == RouteIntent.CONCEPT && data.path("needsHyde").booleanValue(),
                    complexity, data.path("reason").textValue());
        } catch (IOException | TimeoutException ignored) {
            routeCancel.cancel();
            cancel.throwIfCancelled();
        } catch (RuntimeException error) {
            ModelGateway.rethrowControlFailure(error, cancel);
        } finally {
            routeCancel.cancel();
        }
        return FALLBACK;
    }
}
