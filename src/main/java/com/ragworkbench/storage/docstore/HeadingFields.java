package com.ragworkbench.storage.docstore;

import com.ragworkbench.contract.ChunkItem;

import java.util.ArrayList;
import java.util.List;

public record HeadingFields(List<String> headingPath, String headingText) {
    private static final int MAX_BYTES = 512;

    public static HeadingFields from(ChunkItem chunk) {
        return from(chunk.headingPath());
    }

    public static HeadingFields from(List<String> path) {
        String full = String.join(" / ", path);
        int end = 0;
        int bytes = 0;
        while (end < full.length()) {
            int cp = full.codePointAt(end);
            bytes += cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (bytes > MAX_BYTES) break;
            end += Character.charCount(cp);
        }
        int remaining = end;
        var segments = new ArrayList<String>();
        for (String part : path) {
            if (remaining <= 0) break;
            segments.add(part.substring(0, Math.min(part.length(), remaining)));
            remaining -= part.length() + 3;
        }
        return new HeadingFields(List.copyOf(segments), full.substring(0, end));
    }

    public static String escapeEsWildcard(String value) {
        return escape(value, "*?");
    }

    public static String escapeMilvusLike(String value) {
        return escape(value, "%_");
    }

    private static String escape(String value, String wildcards) {
        var escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || wildcards.indexOf(c) >= 0) escaped.append('\\');
            escaped.append(c);
        }
        return escaped.toString();
    }
}
