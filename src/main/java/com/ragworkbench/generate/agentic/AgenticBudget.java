package com.ragworkbench.generate.agentic;

import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.provider.LlmCompletionRequest.Message;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class AgenticBudget {
    private final AgenticProperties limits;
    private final CancellationToken cancel;
    private final long startedNanos;
    private final long deadlineNanos;
    private final AtomicInteger retrievalsUsed = new AtomicInteger();
    private final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicLong reservedTokens = new AtomicLong();
    private final AtomicLong estimatedTokens = new AtomicLong();
    private final AtomicLong actualTokens = new AtomicLong();
    private final AtomicLong actualPromptTokens = new AtomicLong();
    private final AtomicLong actualCompletionTokens = new AtomicLong();

    public AgenticBudget(AgenticProperties limits, CancellationToken cancel) {
        this.limits = limits;
        this.cancel = cancel;
        this.startedNanos = System.nanoTime();
        this.deadlineNanos = startedNanos + TimeUnit.MILLISECONDS.toNanos(limits.timeoutMs());
    }

    public long remainingMs() {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remaining <= 0) {
            cancel.expire();
            return 0;
        }
        return remaining;
    }

    public boolean isExhausted() {
        return cancel.isCancelled() || remainingMs() <= 0;
    }

    public boolean tryReserveRetrieval() {
        if (isExhausted()) return false;
        while (true) {
            int current = retrievalsUsed.get();
            if (current >= limits.maxRetrievals()) return false;
            if (retrievalsUsed.compareAndSet(current, current + 1)) return true;
        }
    }

    public boolean tryReserveModel(List<Message> messages, int maxOutputTokens, boolean forFinalAnswer) {
        if (isExhausted()) return false;
        long estimate = estimatePromptTokens(messages) + Math.max(1, maxOutputTokens);
        long cap = forFinalAnswer
                ? limits.maxTotalTokens()
                : Math.max(0L, limits.maxTotalTokens() - limits.reservedAnswerTokens());
        while (true) {
            long current = reservedTokens.get();
            if (current + estimate > cap) return false;
            if (reservedTokens.compareAndSet(current, current + estimate)) {
                modelCalls.incrementAndGet();
                estimatedTokens.addAndGet(estimate);
                return true;
            }
        }
    }

    public long availableTokens(boolean forFinalAnswer) {
        if (isExhausted()) return 0L;
        long cap = forFinalAnswer
                ? limits.maxTotalTokens()
                : Math.max(0L, limits.maxTotalTokens() - limits.reservedAnswerTokens());
        return Math.max(0L, cap - reservedTokens.get());
    }

    /**
     * Computes an adaptive maxOutputTokens for a truncation retry strictly within the remaining token budget
     * (never exceeding maxTotalTokens and never encroaching on reservedAnswerTokens when {@code !forFinalAnswer}).
     * Returns 0 when remaining headroom cannot cover {@code minAcceptableOutputTokens}.
     */
    public int adaptiveMaxOutputTokens(List<Message> messages, int baseMaxOutputTokens,
                                       int targetMaxOutputTokens, int minAcceptableOutputTokens,
                                       boolean forFinalAnswer) {
        long remaining = availableTokens(forFinalAnswer);
        long promptEst = estimatePromptTokens(messages);
        long headroom = remaining - promptEst;
        int minRequired = Math.max(1, minAcceptableOutputTokens);
        if (headroom < minRequired) {
            return 0;
        }
        int upper = Math.max(Math.max(1, baseMaxOutputTokens), targetMaxOutputTokens);
        return (int) Math.min(upper, headroom);
    }

    public void reconcileActual(long estimated, long actual) {
        reconcileActual(estimated, 0L, 0L, actual);
    }

    public void reconcileActual(long estimated, long promptTokens, long completionTokens) {
        long safePrompt = Math.max(0L, promptTokens);
        long safeCompletion = Math.max(0L, completionTokens);
        reconcileActual(estimated, safePrompt, safeCompletion, safePrompt + safeCompletion);
    }

    private void reconcileActual(long estimated, long promptTokens, long completionTokens, long actual) {
        if (actual <= 0) return;
        if (promptTokens > 0) actualPromptTokens.addAndGet(promptTokens);
        if (completionTokens > 0) actualCompletionTokens.addAndGet(completionTokens);
        actualTokens.addAndGet(actual);
        long delta = actual - estimated;
        if (delta != 0) {
            reservedTokens.addAndGet(delta);
        }
    }

    public static long estimatePromptTokens(List<Message> messages) {
        if (messages == null || messages.isEmpty()) return 0;
        long sum = 0;
        for (var message : messages) {
            String text = message.content();
            if (text != null) {
                sum += (text.codePointCount(0, text.length()) + 3L) / 4L + 4L;
            }
        }
        return sum;
    }

    public int boundedTimeoutMs(int preferredMs) {
        long remaining = remainingMs();
        if (remaining <= 0) return 1;
        return (int) Math.max(1L, Math.min(preferredMs, remaining));
    }

    public boolean hasResearchTimeBudget() {
        if (cancel.isCancelled()) return false;
        long reserve = Math.min(limits.answerReserveMs(), Math.max(0L, limits.timeoutMs() / 2L));
        return remainingMs() > reserve;
    }

    public int boundedResearchTimeoutMs(int preferredMs) {
        long remaining = remainingMs();
        if (remaining <= 0) return 1;
        long reserve = Math.min(limits.answerReserveMs(), Math.max(0L, limits.timeoutMs() / 2L));
        long usable = remaining > reserve ? remaining - reserve : remaining;
        return (int) Math.max(1L, Math.min(preferredMs, usable));
    }

    public int retrievalsUsed() { return retrievalsUsed.get(); }
    public int modelCalls() { return modelCalls.get(); }
    public long estimatedTokens() { return estimatedTokens.get(); }
    public long actualTokens() { return actualTokens.get(); }
    public long actualPromptTokens() { return actualPromptTokens.get(); }
    public long actualCompletionTokens() { return actualCompletionTokens.get(); }
    public double elapsedMs() { return (System.nanoTime() - startedNanos) / 1_000_000.0; }
}
