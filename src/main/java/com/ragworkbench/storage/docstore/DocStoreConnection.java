package com.ragworkbench.storage.docstore;

import com.ragworkbench.shared.DocumentAccess;

import java.util.List;
import java.util.Map;

public interface DocStoreConnection {
    void createIndex();

    default void upsertChunks(List<IndexedChunk> chunks) {
        upsertChunks(chunks, () -> {});
    }

    void upsertChunks(List<IndexedChunk> chunks, Runnable onMilvus);
    long updateAccess(String docId, DocumentAccess access, List<String> chunkIds);
    void deleteByDoc(String docId);
    void deleteChunks(List<String> ids);
    List<SearchHit> searchBm25(String query, SearchOptions options);
    List<SearchHit> searchVector(float[] vector, SearchOptions options);
    long count();
    Map<String, Integer> versionsByDoc(String docId);
    DocStoreHealth health();
}
