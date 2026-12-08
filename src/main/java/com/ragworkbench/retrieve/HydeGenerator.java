package com.ragworkbench.retrieve;

import com.ragworkbench.contract.RouteDecision;
import com.ragworkbench.contract.RouteIntent;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.provider.EvalBudget;
import com.ragworkbench.provider.GatewayRequest;
import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.provider.ModelGateway;
import com.ragworkbench.shared.TextUtils;
import com.ragworkbench.storage.cache.CacheService;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class HydeGenerator {
    private static final Pattern DIGIT = Pattern.compile("[0-9]");
    public record Options(boolean fastMode, Integer slaMs, boolean ambiguous, List<String> noHydeTerms) {}

    private HydeGenerator() {}

    public static boolean shouldHyde(String query, RouteDecision route, Options options) {
        String lower = query.toLowerCase(Locale.ROOT);
        return route.intent() == RouteIntent.CONCEPT && route.needsHyde() && !QueryRouter.hasFactSignal(query)
                && !DIGIT.matcher(query).find()
                && (query.codePointCount(0, query.length()) <= 30 || TextUtils.tokenize(query).size() <= 20)
                && !options.ambiguous() && !options.fastMode() && (options.slaMs() == null || options.slaMs() >= 800)
                && (options.noHydeTerms() == null || options.noHydeTerms().stream()
                .noneMatch(term -> !term.isEmpty() && lower.contains(term.toLowerCase(Locale.ROOT))));
    }

    public static boolean shouldRollback(int baselineCount, int hydeCount) {
        return baselineCount > 0 && (double) hydeCount / baselineCount < .3;
    }

    public static String hypothetical(String query, ModelGateway gateway, CacheService cache, EvalBudget budget,
                                      CancellationToken cancel) {
        return hypothetical(query, gateway, cache, budget, cancel, false, null);
    }

    static String hypothetical(String query, ModelGateway gateway, CacheService cache, EvalBudget budget,
                               CancellationToken cancel, boolean rateLimited, Integer timeoutMs) {
        cancel.throwIfCancelled();
        if (cache != null) {
            try {
                String hit = cache.getHyde(query);
                cancel.throwIfCancelled();
                if (hit != null && !hit.isEmpty()) return hit;
            } catch (RuntimeException error) {
                ModelGateway.rethrowControlFailure(error, cancel);
            }
        }
        String doc = gateway.complete(new GatewayRequest(Tier.FAST, List.of(
                new Message("system", "为检索写一段假设性说明，涵盖用户问题的关键词和专业术语。它不是真实证据。"),
                new Message("user", query)), false, 180, query, budget, rateLimited, timeoutMs), cancel);
        if (cache != null && !doc.isBlank()) {
            try {
                cancel.throwIfCancelled();
                cache.setHyde(query, doc);
            } catch (RuntimeException error) {
                ModelGateway.rethrowControlFailure(error, cancel);
            }
        }
        return doc;
    }
}
