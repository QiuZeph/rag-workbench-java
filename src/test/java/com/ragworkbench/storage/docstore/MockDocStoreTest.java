package com.ragworkbench.storage.docstore;

import com.ragworkbench.shared.DocumentAccess;
import org.junit.jupiter.api.Test;
import java.util.List;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class MockDocStoreTest {
    @Test
    void searchesChildrenWithAclAndKeepsVectorsOnHotUpdate() {
        var store = new MockDocStore(JSON);
        var parent = chunk("parent", 1, null, "some text");
        var child = chunk("child", 2, parent.id(), "some text");
        store.upsertChunks(List.of(
                new IndexedChunk(parent, new float[]{1, 0}, "finance", List.of("reader"), null),
                new IndexedChunk(child, new float[]{1, 0}, "finance", List.of("reader"), null)));
        var allowed = new SearchOptions(5, List.of(child.docId()), null, "reader", "finance", null);
        assertThat(store.searchBm25("some", allowed)).extracting(SearchHit::id).containsExactly("child");
        assertThat(store.searchVector(new float[]{1, 0}, allowed)).extracting(SearchHit::id).containsExactly("child");
        assertThat(store.updateAccess(child.docId(), new DocumentAccess("finance", List.of("owner")), List.of(child.id())))
                .isEqualTo(2);
        assertThat(store.searchVector(new float[]{1, 0}, allowed)).isEmpty();
        assertThat(store.searchVector(new float[]{1, 0}, new SearchOptions(5, null, null, "owner", null, null)))
                .extracting(SearchHit::id).containsExactly("child");
        assertThat(store.versionsByDoc(child.docId())).containsKeys("parent", "child");
        store.deleteChunks(List.of("child"));
        store.deleteByDoc(child.docId());
        assertThat(store.count()).isZero();
    }
}
