package com.ragworkbench.storage.repo;

import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.GlossaryTerm;
import com.ragworkbench.contract.SessionState;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class MockRepositoryTest {
    @Test
    void retainsPagesAcrossEditsAndReturnsIndependentSortedSnapshots() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.REVIEWING);
        var first = chunk("first", 1, null, "first");
        var second = chunk("second", 2, null, "second");
        var pages = new ArrayList<>(List.of(42));
        repo.insertDocument(doc);
        repo.saveDocument(doc, List.of(second, first), null, Map.of(first.id(), pages));
        pages.clear();
        assertThat(repo.chunks(doc.id())).extracting(c -> c.id()).containsExactly("first", "second");
        repo.saveDocument(doc, List.of(first), null, null);
        assertThat(repo.chunkPages(doc.id()).get(first.id())).containsExactly(42);
        assertThat(repo.chunks(doc.id())).extracting(c -> c.id()).containsExactly("first");
        assertThat(repo.chunk(second.id())).isEmpty();
        repo.deleteDocument(doc.id());
        assertThat(repo.document(doc.id())).isEmpty();
        assertThat(repo.chunkPages(doc.id())).isEmpty();
        assertThat(repo.health()).isTrue();
    }

    @Test
    void savesAndRetrievesExistingGlossarySessionAndReportShapes() {
        var repo = new MockRepository(JSON);
        var term = fixture(GlossaryTerm.class);
        var session = new SessionRecord("History", 10, 20, fixture(SessionState.class), "ops", 2);
        var report = fixture(EvalReportDetail.class);
        repo.saveTerm(term);
        repo.saveSession(session);
        repo.saveReport(report);
        assertThat(repo.terms()).containsExactly(term);
        assertThat(repo.sessions()).containsExactly(session);
        assertThat(repo.session(session.state().sessionId())).contains(session);
        assertThat(repo.reports()).containsExactly(report);
        assertThat(repo.report(report.id())).contains(report);
        repo.deleteSession(session.state().sessionId());
        assertThat(repo.sessions()).isEmpty();
    }

    @Test
    void evictsOldestSessionsBeyondMockCapacityCap() {
        var repo = new MockRepository(JSON);
        var template = fixture(SessionState.class);
        for (int i = 0; i < MockRepository.MAX_SESSIONS + 5; i++) {
            var state = new SessionState("sess-" + i, template.turns(), template.resolvedQuery(),
                    template.entities(), template.filters(), template.lastCitations(), template.hydeCache());
            repo.saveSession(new SessionRecord("s-" + i, i, i, state, null, 0, List.of(), "client-0001"));
        }
        assertThat(repo.sessions()).hasSize(MockRepository.MAX_SESSIONS);
        assertThat(repo.session("sess-0")).isEmpty();
        assertThat(repo.session("sess-4")).isEmpty();
        assertThat(repo.session("sess-5")).isPresent();
        assertThat(repo.session("sess-" + (MockRepository.MAX_SESSIONS + 4))).isPresent();
    }
}
