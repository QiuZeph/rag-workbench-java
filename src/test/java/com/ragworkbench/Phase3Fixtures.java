package com.ragworkbench;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.storage.docstore.SearchHit;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public final class Phase3Fixtures {
    public static final String BAILIAN = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    private Phase3Fixtures() {}

    public static RagProperties properties(RagMode mode) { return properties(mode, BAILIAN); }

    public static RagProperties properties(RagMode mode, String url) {
        var config = mock(RagProperties.class);
        when(config.mode()).thenReturn(mode);
        when(config.llm()).thenReturn(new RagProperties.Llm("stub-key", url,
                new RagProperties.LlmModels("qwen-fast", "glm-5.4", "qwen-premium")));
        when(config.rerank()).thenReturn(new RagProperties.Rerank("stub-key", "https://rerank.example/compatible-api/v1/reranks",
                "rerank-model", 20));
        when(config.embed()).thenReturn(new RagProperties.Embed("", "https://embed.example/v1", "embed-model", 128, 16));
        when(config.routeTimeoutMs()).thenReturn(1500);
        when(config.evidence()).thenReturn(new RagProperties.Evidence(new RagProperties.Thresholds(.2, .35),
                new RagProperties.Thresholds(.25, .4)));
        return config;
    }

    public static DocumentItem doc(String id, DocumentStatus status, int version, long at, String department, List<String> roles) {
        return new DocumentItem(id, "Manual.pdf", "pdf", 100, "digest-" + id, version, status, PipelineType.GENERAL_SECTION,
                "native", "section", 2, 2, 0, null, department, roles, 1, at);
    }

    public static ChunkItem chunk(String id, String doc, String parent, String snippet, List<String> heading) {
        return new ChunkItem(id, doc, "Manual.pdf", 1024, ChunkKind.TEXT, snippet, snippet, parent,
                List.of(new ChunkPosition(1, List.of(1d, 2d, 3d, 4d), List.of(10d, 20d))), heading, null, 10, 1, false,
                new ChunkMeta("native", PipelineType.GENERAL_SECTION, null, null, null, null, null, null, null, null));
    }

    public static SearchHit search(String id, String doc, double score, String snippet) {
        return new SearchHit(id, score, chunk(id, doc, null, snippet, List.of("Operations", "Rules")));
    }

    public static RetrieveHit hit(String id, Integer version, String snippet, String parent, Double rerank, double score) {
        var chunk = chunk(id, "doc", null, snippet, List.of("Operations"));
        return new RetrieveHit(id, chunk.docId(), chunk.docName(), version, chunk.kind(), snippet, parent,
                chunk.positions(), chunk.headingPath(), new RetrieveScores(null, null, null, rerank, score));
    }
}
