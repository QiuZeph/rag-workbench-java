package com.ragworkbench.storage.docstore;

import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.shared.DocumentAccess;

import java.util.List;

public record IndexedChunk(ChunkItem chunk, float[] vector, String department, List<String> accessRoles, Boolean searchable) {
    public IndexedChunk {
        vector = vector.clone();
        accessRoles = accessRoles == null ? null : List.copyOf(accessRoles);
    }

    @Override
    public float[] vector() {
        return vector.clone();
    }

    boolean hasVector() {
        for (float value : vector) if (value != 0) return true;
        return false;
    }

    DocumentAccess access() {
        return new DocumentAccess(department, accessRoles);
    }
}
