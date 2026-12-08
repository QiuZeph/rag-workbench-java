package com.ragworkbench.shared;

import java.util.List;

public record DocumentAccess(String department, List<String> accessRoles) {
    public DocumentAccess {
        accessRoles = accessRoles == null ? null : List.copyOf(accessRoles);
    }
}
