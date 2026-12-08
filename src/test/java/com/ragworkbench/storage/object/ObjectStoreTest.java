package com.ragworkbench.storage.object;

import com.ragworkbench.error.RagException;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.*;

class ObjectStoreTest {
    @Test
    void mockReturnsDigestAndRoundTripsStream() throws Exception {
        var store = new MockObjectStore();
        var meta = store.putStream("doc/original", new ByteArrayInputStream(new byte[]{97,98,99}), -1, "text/plain");
        assertThat(meta.contentLength()).isEqualTo(3);
        assertThat(meta.sha256()).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        try (var read = store.openStream("doc/original")) {
            assertThat(read.mime()).isEqualTo("text/plain");
            assertThat(read.input().readAllBytes()).containsExactly(97, 98, 99);
        }
        store.deleteDocument("doc");
        assertThatThrownBy(() -> store.openStream("doc/original")).isInstanceOf(RagException.class);
    }

    @Test
    void rejectsTraversalAndEmptySegments() {
        for (String key : new String[]{"../a", "a//b", "/a", "a/.", "a/b.", "a\\b"}) {
            assertThatThrownBy(() -> ObjectStore.safeKey(key)).isInstanceOfSatisfying(RagException.class,
                    e -> assertThat(e.detail().code()).isEqualTo("INVALID_ASSET_PATH"));
        }
    }
}
