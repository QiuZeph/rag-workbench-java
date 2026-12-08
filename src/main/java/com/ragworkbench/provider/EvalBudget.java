package com.ragworkbench.provider;

import com.ragworkbench.error.RagException;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

public final class EvalBudget {
    private final long llmLimit;
    private final long rerankLimit;
    private final AtomicLong llm = new AtomicLong();
    private final AtomicLong rerank = new AtomicLong();

    public EvalBudget(long llmLimit, long rerankLimit) {
        if (llmLimit < 0 || rerankLimit < 0) throw new IllegalArgumentException("Negative budget");
        this.llmLimit = llmLimit;
        this.rerankLimit = rerankLimit;
    }

    public long llmLimit() { return llmLimit; }
    public long rerankLimit() { return rerankLimit; }
    public long llmCalls() { return llm.get(); }
    public long rerankCalls() { return rerank.get(); }

    public void useLlm() { use(llm, llmLimit, "llm"); }
    public void useRerank() { use(rerank, rerankLimit, "rerank"); }

    private static void use(AtomicLong calls, long limit, String kind) {
        calls.getAndUpdate(value -> {
            if (value >= limit) {
                throw new RagException("EVAL_BUDGET_EXCEEDED", "超过 " + kind + " 调用预算。",
                        HttpStatus.TOO_MANY_REQUESTS, false, Map.of());
            }
            return value + 1;
        });
    }
}
