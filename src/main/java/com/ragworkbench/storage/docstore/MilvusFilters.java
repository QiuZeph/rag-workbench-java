package com.ragworkbench.storage.docstore;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;

public final class MilvusFilters {
    private static final ObjectMapper JSON = new ObjectMapper();

    private MilvusFilters() {}

    public static String search(SearchOptions options) {
        var acl = options.filters();
        var filters = new ArrayList<String>();
        filters.add("searchable == true");
        if (options.docIds() != null) filters.add("docId in " + json(options.docIds()));
        if (acl.accessRole() != null) filters.add("(array_contains(accessRoles, \"all\") or array_contains(accessRoles, "
                + json(acl.accessRole()) + "))");
        if (acl.department() != null) filters.add("department == " + json(acl.department()));
        if (acl.headingPath() != null) {
            for (String part : acl.headingPath()) filters.add("headingText like " + json("%" + HeadingFields.escapeMilvusLike(part) + "%"));
        }
        return String.join(" and ", filters);
    }

    static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not encode Milvus filter", e);
        }
    }
}
