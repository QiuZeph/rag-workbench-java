package com.ragworkbench.mcp;

import com.ragworkbench.shared.AccessPolicy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

@ConfigurationProperties("rag.mcp.identity")
public record McpIdentityProperties(
        Mode mode,
        String accessRole,
        String department
) {
    public enum Mode {
        CALLER_SUPPLIED,
        FIXED
    }

    @ConstructorBinding
    public McpIdentityProperties(String mode, String accessRole, String department) {
        this(parseMode(mode), accessRole, department);
    }

    public McpIdentityProperties {
        if (mode == null) {
            throw new IllegalArgumentException("rag.mcp.identity.mode must be 'caller-supplied' or 'fixed'");
        }
        String rawRole = accessRole;
        String rawDepartment = department;
        accessRole = normalize(rawRole);
        department = normalize(rawDepartment);
        if (mode == Mode.FIXED) {
            if (containsControl(rawRole) || accessRole == null || !AccessPolicy.ROLE_NAME.matcher(accessRole).matches()) {
                throw new IllegalArgumentException(
                        "rag.mcp.identity.access-role is required and must match ^[A-Za-z0-9_-]{1,64}$ when mode=fixed");
            }
            if (containsControl(rawDepartment) || department == null
                    || department.getBytes(StandardCharsets.UTF_8).length > 64) {
                throw new IllegalArgumentException(
                        "rag.mcp.identity.department is required and must be 1-64 UTF-8 bytes without control characters when mode=fixed");
            }
        }
    }

    private static Mode parseMode(String value) {
        if (value == null || value.isEmpty()) return Mode.CALLER_SUPPLIED;
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "caller-supplied", "caller_supplied" -> Mode.CALLER_SUPPLIED;
            case "fixed" -> Mode.FIXED;
            default -> throw new IllegalArgumentException(
                    "Invalid rag.mcp.identity.mode: expected 'caller-supplied' or 'fixed'");
        };
    }

    public static McpIdentityProperties callerSupplied() {
        return new McpIdentityProperties(Mode.CALLER_SUPPLIED, null, null);
    }

    public static McpIdentityProperties fixed(String accessRole, String department) {
        return new McpIdentityProperties(Mode.FIXED, accessRole, department);
    }

    public boolean isFixed() {
        return mode == Mode.FIXED;
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    private static boolean containsControl(String value) {
        if (value == null) return false;
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            if (Character.isISOControl(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }
}
