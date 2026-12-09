package com.ragworkbench.mcp;

import com.ragworkbench.provider.CancellationToken;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
final class McpRequestDeadline {
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("rag-mcp-deadline").factory());
    private final long timeoutMs;

    McpRequestDeadline(McpHttpProperties settings) {
        timeoutMs = settings.requestTimeoutMs();
        timers.setRemoveOnCancelPolicy(true);
    }

    CancellationToken.Registration arm(CancellationToken token) {
        var timer = timers.schedule(token::expire, timeoutMs, TimeUnit.MILLISECONDS);
        return () -> timer.cancel(false);
    }

    @PreDestroy
    void shutDown() {
        timers.shutdownNow();
    }
}
