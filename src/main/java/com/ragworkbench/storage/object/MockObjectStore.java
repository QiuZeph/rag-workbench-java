package com.ragworkbench.storage.object;

import com.ragworkbench.error.RagException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "mock", matchIfMissing = true)
public class MockObjectStore implements ObjectStore {
    private record Stored(String mime, byte[] bytes) {}

    private final ConcurrentHashMap<String, Stored> files = new ConcurrentHashMap<>();

    @Override
    public StoredObjectMeta putStream(String key, InputStream input, long contentLength, String mime) throws IOException {
        ObjectStore.safeKey(key);
        var transfer = new UploadDigest(input, contentLength);
        byte[] bytes = transfer.readAllBytes();
        var meta = transfer.metadata(key, mime);
        files.put(key, new Stored(mime, bytes));
        return meta;
    }

    @Override
    public StoredObjectMeta stat(String key) {
        var file = requireFile(key);
        return new StoredObjectMeta(key, file.mime(), file.bytes().length, null);
    }

    @Override
    public StoredObjectStream openStream(String key) {
        var file = requireFile(key);
        return new StoredObjectStream(file.mime(), file.bytes().length, new ByteArrayInputStream(file.bytes()));
    }

    private Stored requireFile(String key) {
        var file = files.get(ObjectStore.safeKey(key));
        if (file == null) throw RagException.notFound("文件");
        return file;
    }

    @Override
    public void deleteDocument(String docId) {
        String prefix = ObjectStore.safeKey(docId) + "/";
        files.keySet().removeIf(key -> key.startsWith(prefix));
    }

    @Override
    public boolean health() {
        return true;
    }
}
