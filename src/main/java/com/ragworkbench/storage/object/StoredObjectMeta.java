package com.ragworkbench.storage.object;

public record StoredObjectMeta(String key, String mime, long contentLength, String sha256) {}
