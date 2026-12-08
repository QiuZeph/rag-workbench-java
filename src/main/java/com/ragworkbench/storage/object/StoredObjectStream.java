package com.ragworkbench.storage.object;

import java.io.IOException;
import java.io.InputStream;

public record StoredObjectStream(String mime, long contentLength, InputStream input) implements AutoCloseable {
    @Override
    public void close() throws IOException {
        input.close();
    }
}
