package com.ragworkbench.health;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.HealthResponse;
import com.ragworkbench.contract.HealthStatus;
import com.ragworkbench.contract.RagMode;
import org.springframework.stereotype.Service;

@Service
public class HealthService {
    private final RagProperties properties;

    public HealthService(RagProperties properties) {
        this.properties = properties;
    }

    public HealthResponse health() {
        var llm = properties.llm().models();
        var models = new HealthResponse.Models(llm.fast(), llm.balanced(), llm.premium(),
                properties.embed().model(), properties.rerank().model(), properties.vlm().model());
        boolean mock = properties.mode() == RagMode.MOCK;
        var services = new HealthResponse.Services(mock, mock, mock, mock, mock);
        return new HealthResponse(mock ? HealthStatus.READY : HealthStatus.DEGRADED,
                properties.mode(), properties.docStoreMode(), services, models, 0);
    }
}
