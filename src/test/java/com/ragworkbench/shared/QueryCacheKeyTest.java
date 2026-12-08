package com.ragworkbench.shared;

import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.GlossaryTerm;
import com.ragworkbench.contract.RetrieveRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class QueryCacheKeyTest {
    private static final QueryCacheKey.RetrievalOptions NO_LLM =
            new QueryCacheKey.RetrievalOptions(null, null, null, null, null, null, null, false);

    @Test
    void matchesTsHashWithSortedIdsWhitespaceNormalizationAndSelectedHistory() {
        var input = request("\uFEFFcafe\u0301\n\u00a0 search\u3000", List.of("d", "b", "d"), "reader", "ops", false);
        var expected = "037f015bbe45daf217ef9eb4c812679dbb2f0f8de266b98e02ddce4f65b1f336";
        var docs = List.of(document(DocumentStatus.ARCHIVED));
        assertThat(QueryCacheKey.build(input, docs, null, null, NO_LLM)).isEqualTo(expected);
        assertThat(QueryCacheKey.build(request("café search", List.of("b", "d"), "reader", "ops", false),
                docs, List.of("d"), null, NO_LLM)).isEqualTo(expected);
    }

    @Test
    void keepsRoleDepartmentExplicitIdsCorpusVersionGlossaryAndLlmUseIsolated() {
        var docs = List.of(document(DocumentStatus.INDEXED));
        var request = request("search", List.of("d"), "reader", "ops", true);
        var key = QueryCacheKey.build(request, docs, null, List.of(), null);
        assertThat(QueryCacheKey.build(request("search", List.of("d"), "admin", "ops", true), docs, null, List.of(), null))
                .isNotEqualTo(key);
        assertThat(QueryCacheKey.build(request("search", List.of("d"), "reader", "all", true), docs, null, List.of(), null))
                .isNotEqualTo(key);
        assertThat(QueryCacheKey.build(request("search", null, "reader", "ops", true), docs, null, List.of(), null))
                .isNotEqualTo(key);
        assertThat(QueryCacheKey.build(request, List.of(document(DocumentStatus.ARCHIVED)), null, List.of(), null))
                .isNotEqualTo(key);
        assertThat(QueryCacheKey.build(request, docs, List.of(), List.of(), null)).isNotEqualTo(key);
        assertThat(QueryCacheKey.build(request, docs, null, List.of(fixture(GlossaryTerm.class)), null)).isNotEqualTo(key);
        assertThat(QueryCacheKey.build(request, docs, null, List.of(), NO_LLM)).isNotEqualTo(key);
    }

    private static RetrieveRequest request(String query, List<String> ids, String role, String department, boolean glossary) {
        return new RetrieveRequest(query, ids, null, glossary, null, null, null, role, department, List.of("H"), null);
    }
}
