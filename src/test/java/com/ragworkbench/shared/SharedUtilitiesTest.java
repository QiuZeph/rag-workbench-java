package com.ragworkbench.shared;

import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.RetrievalFilters;
import com.ragworkbench.error.RagException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.ragworkbench.Phase1Fixtures.document;
import static org.assertj.core.api.Assertions.*;

class SharedUtilitiesTest {
    @Test
    void appliesDefaultAndBypassLabels() {
        assertThat(AccessPolicy.indexedAccess(new DocumentAccess(null, null)))
                .isEqualTo(new DocumentAccess("general", List.of("all")));
        assertThat(AccessPolicy.effectiveFilters(new RetrievalFilters("admin", "all", List.of())))
                .isEqualTo(new RetrievalFilters(null, null, null));
        assertThatThrownBy(() -> AccessPolicy.effectiveFilters(new RetrievalFilters("reader\n", null, null)))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("INVALID_REQUEST"));
    }

    @Test
    void normalizesFullWidthLatinAndIndexesChineseWords() {
        assertThat(TextUtils.tokenize("ＡＢＣ，中文！")).containsExactly("abc", "中文");
        assertThat(TextUtils.cosine(new float[]{1, 2}, new float[]{2, 4})).isEqualTo(1);
        assertThat(TextUtils.cosine(new double[]{1}, new double[]{1, 2})).isZero();
    }

    @Test
    void preservesArchivalTransitionAndRejectsSkippedStages() {
        var indexed = document(DocumentStatus.INDEXED);
        assertThat(DocumentStateMachine.transition(indexed, DocumentStatus.ARCHIVED).status())
                .isEqualTo(DocumentStatus.ARCHIVED);
        assertThatThrownBy(() -> DocumentStateMachine.transition(document(DocumentStatus.UPLOADED), DocumentStatus.INDEXED))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.status().value()).isEqualTo(409));
    }
}
