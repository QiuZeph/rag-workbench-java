package com.ragworkbench.storage.docstore;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;

import java.util.ArrayList;
import java.util.List;

public final class EsQueries {
    private EsQueries() {}

    public static List<Query> filters(SearchOptions options) {
        var acl = options.filters();
        var filters = new ArrayList<Query>();
        filters.add(Query.of(q -> q.term(t -> t.field("searchable").value(true))));
        if (options.docIds() != null) {
            filters.add(options.docIds().isEmpty() ? Query.of(q -> q.matchNone(m -> m)) : terms("docId", options.docIds()));
        }
        if (acl.accessRole() != null) filters.add(terms("accessRoles", List.of("all", acl.accessRole())));
        if (acl.department() != null) filters.add(term("department", acl.department()));
        if (acl.headingPath() != null) {
            for (String part : acl.headingPath()) {
                String value = "*" + HeadingFields.escapeEsWildcard(part) + "*";
                filters.add(Query.of(q -> q.bool(b -> b.minimumShouldMatch("1")
                        .should(Query.of(w -> w.wildcard(v -> v.field("headingPath").value(value))),
                                Query.of(w -> w.wildcard(v -> v.field("headingText.literal").value(value)))))));
            }
        }
        return List.copyOf(filters);
    }

    static SearchRequest bm25(List<Query> filters, List<String> tokens, SearchOptions options) {
        var matches = tokens.stream().map(token -> term("terms", token)).toList();
        String minimum = Integer.toString(Math.max(1, (int) Math.ceil(tokens.size() * options.thresholdOr(.3))));
        return base(options).query(q -> q.bool(b -> b.filter(filters).should(matches)
                .minimumShouldMatch(minimum))).build();
    }

    static SearchRequest vector(List<Query> filters, float[] vector, SearchOptions options) {
        var values = new ArrayList<Float>(vector.length);
        for (float value : vector) values.add(value);
        return base(options).knn(k -> k.field("vector").queryVector(values).k(options.limit())
                .numCandidates(Math.max(50, options.limit() * 3))
                .filter(filters).similarity((float) options.thresholdOr(.1))).build();
    }

    private static SearchRequest.Builder base(SearchOptions options) {
        return new SearchRequest.Builder().index(EsOnlyDocStore.INDEX).size(options.limit())
                .source(s -> s.filter(f -> f.includes("chunk")))
                .sort(SortOptions.of(s -> s.score(o -> o.order(SortOrder.Desc))),
                        SortOptions.of(s -> s.field(f -> f.field("chunkId").order(SortOrder.Asc))));
    }

    static Query term(String field, String value) {
        return Query.of(q -> q.term(t -> t.field(field).value(value)));
    }

    static Query terms(String field, List<String> values) {
        return Query.of(q -> q.terms(t -> t.field(field)
                .terms(v -> v.value(values.stream().map(FieldValue::of).toList()))));
    }
}
