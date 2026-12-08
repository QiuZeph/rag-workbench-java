package com.ragworkbench.ingest;

import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.config.RagProperties;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class Phase2Fixtures {
    private Phase2Fixtures() {}

    static DocumentItem document(PipelineType pipeline) {
        return new DocumentItem("doc", "demo.pdf", "pdf", 100, "hash", 1,
                DocumentStatus.UPLOADED, pipeline, null, null, null, 0, 0, null, null, null, 0, 0);
    }

    static RagProperties providers(RagMode mode, String mineruKey) {
        var properties = mock(RagProperties.class);
        when(properties.mode()).thenReturn(mode);
        when(properties.mineru()).thenReturn(new RagProperties.Mineru(mineruKey, "https://mineru.example/api/v4"));
        when(properties.vlm()).thenReturn(new RagProperties.Vlm("test-key", "https://vlm.example/v1", "qwen3.8-omni-flash"));
        when(properties.embed()).thenReturn(new RagProperties.Embed("test-key", "https://embed.example/v1", "embed", 2, 2));
        when(properties.llm()).thenReturn(new RagProperties.Llm("test-key", "https://dashscope.aliyuncs.com/compatible-mode/v1",
                new RagProperties.LlmModels("qwen-fast", "balanced", "premium")));
        return properties;
    }
}
