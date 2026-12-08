package com.ragworkbench.shared;

import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.RetrievalFilters;
import com.ragworkbench.error.RagException;

import java.util.List;
import java.util.regex.Pattern;

public final class AccessPolicy {
    public static final Pattern ROLE_NAME = Pattern.compile("^[A-Za-z0-9_-]{1,64}\\z");

    private AccessPolicy() {}

    public static DocumentAccess indexedAccess(DocumentItem document) {
        return indexedAccess(new DocumentAccess(document.department(), document.accessRoles()));
    }

    public static DocumentAccess indexedAccess(DocumentAccess access) {
        return new DocumentAccess(access.department() == null ? "general" : access.department(),
                access.accessRoles() == null ? List.of("all") : access.accessRoles());
    }

    public static boolean permits(DocumentAccess access, RetrievalFilters filters) {
        return (filters.department() == null || filters.department().equals(access.department()))
                && (filters.accessRole() == null || access.accessRoles().contains("all")
                || access.accessRoles().contains(filters.accessRole()));
    }

    public static RetrievalFilters effectiveFilters(RetrievalFilters filters) {
        String role = filters.accessRole();
        if (role != null && !ROLE_NAME.matcher(role).matches()) {
            throw new RagException("INVALID_REQUEST", "角色名只允许使用字母、数字、下划线和连字符。");
        }
        String department = filters.department();
        var path = filters.headingPath();
        return new RetrievalFilters("admin".equals(role) ? null : role,
                "all".equals(department) || "".equals(department) ? null : department,
                path == null || path.isEmpty() ? null : List.copyOf(path));
    }
}
