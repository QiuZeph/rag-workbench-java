package com.ragworkbench.storage.object;

import com.ragworkbench.error.RagException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.regex.Pattern;

public interface ObjectStore {
    Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]*");

    /** The caller owns the supplied input stream. Use -1 when its length is unknown. */
    StoredObjectMeta putStream(String key, InputStream input, long contentLength, String mime) throws IOException;
    StoredObjectMeta stat(String key) throws IOException;
    StoredObjectStream openStream(String key) throws IOException;
    void deleteDocument(String docId) throws IOException;
    boolean health();

    default StoredObjectMeta putBytes(String key, byte[] data, String mime) throws IOException {
        return putStream(key, new ByteArrayInputStream(data), data.length, mime);
    }

    default byte[] getBytes(String key) throws IOException {
        try (var object = openStream(key)) {
            return object.input().readAllBytes();
        }
    }

    static String safeKey(String key) {
        if (key != null) {
            boolean valid = java.util.Arrays.stream(key.split("/", -1))
                    .allMatch(part -> SEGMENT.matcher(part).matches() && !part.endsWith("."));
            if (valid) return key;
        }
        throw new RagException("INVALID_ASSET_PATH", "文件资源路径无效。");
    }

    static String mimeFor(String filename) {
        String extension = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return switch (extension) {
            case "pdf" -> "application/pdf";
            case "md" -> "text/markdown";
            case "txt" -> "text/plain";
            case "csv" -> "text/csv";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt" -> "application/vnd.ms-powerpoint";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "json" -> "application/json";
            default -> "application/octet-stream";
        };
    }
}
