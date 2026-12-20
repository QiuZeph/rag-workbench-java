package com.ragworkbench.generate.agentic;

import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.RetrieveHit;
import com.ragworkbench.contract.RetrieveScores;
import com.ragworkbench.generate.agentic.AgenticModels.EvidenceEntry;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.provider.LlmCompletionRequest.Message;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class EvidenceViewAliasesTest {

    private static EvidenceEntry entry(String docId, String chunkId) {
        String eid = AgenticRagService.canonicalEvidenceId(docId, 1, chunkId);
        var hit = new RetrieveHit(chunkId, docId, docId + ".md", 1, ChunkKind.TEXT,
                "content-" + chunkId, null, List.of(), List.of(),
                new RetrieveScores(0.8, 0.8, 0.8, 0.8, 0.8));
        return new EvidenceEntry(eid, hit, "content-" + chunkId, 1);
    }

    @Test
    void mapsViewLocalShortIdsRestoresRealIdsAndRejectsCrossViewInvalidAndMixedRefs() {
        var e1 = entry("doc-a", "c1");
        var e2 = entry("doc-b", "c2");
        var outsideView = entry("doc-c", "c3");

        var aliases = EvidenceViewAliases.of(List.of(e1, e2));
        var authorizedPool = Set.of(e1.evidenceId(), e2.evidenceId(), outsideView.evidenceId());

        assertThat(aliases.shortIdOf(e1.evidenceId())).isEqualTo("E1");
        assertThat(aliases.shortIdOf(e2.evidenceId())).isEqualTo("E2");
        assertThat(aliases.shortIdOf(outsideView.evidenceId())).isNull();
        assertThat(aliases.mapToShortIds(List.of(e2.evidenceId(), outsideView.evidenceId(), e1.evidenceId())))
                .containsExactly("E2", "E1");

        // Valid short IDs (case-insensitive E/e)
        var shortOk = aliases.resolve(List.of("E1", "e2"), authorizedPool);
        assertThat(shortOk.valid()).isTrue();
        assertThat(shortOk.style()).isEqualTo(EvidenceViewAliases.ReferenceStyle.SHORT_ID);
        assertThat(shortOk.realIds()).containsExactly(e1.evidenceId(), e2.evidenceId());

        // Valid in-view full IDs (backward compatibility)
        var fullOk = aliases.resolve(List.of(e1.evidenceId(), e2.evidenceId()), authorizedPool);
        assertThat(fullOk.valid()).isTrue();
        assertThat(fullOk.style()).isEqualTo(EvidenceViewAliases.ReferenceStyle.FULL_ID);
        assertThat(fullOk.realIds()).containsExactly(e1.evidenceId(), e2.evidenceId());

        // Cross-view full ID (in authorized pool, NOT in current view) -> rejected
        var crossView = aliases.resolve(List.of(outsideView.evidenceId()), authorizedPool);
        assertThat(crossView.valid()).isFalse();
        assertThat(crossView.errorCode()).isEqualTo("cross_view_evidence_id");

        // Out-of-view short ID -> rejected (even when paired with a valid short ID!)
        var outOfRange = aliases.resolve(List.of("E1", "E3"), authorizedPool);
        assertThat(outOfRange.valid()).isFalse();
        assertThat(outOfRange.errorCode()).isEqualTo("out_of_view_short_id");

        // Malformed short-like IDs -> rejected
        assertThat(aliases.resolve(List.of("E0"), authorizedPool).valid()).isFalse();
        assertThat(aliases.resolve(List.of("[E1]"), authorizedPool).valid()).isFalse();
        assertThat(aliases.resolve(List.of("E1,E2"), authorizedPool).valid()).isFalse();

        // Mixed short + full ID -> rejected
        var mixed = aliases.resolve(List.of("E1", e2.evidenceId()), authorizedPool);
        assertThat(mixed.valid()).isFalse();
        assertThat(mixed.style()).isEqualTo(EvidenceViewAliases.ReferenceStyle.MIXED);
        assertThat(mixed.errorCode()).isEqualTo("mixed_evidence_id_styles");

        // Revoked / unauthorized ID -> rejected even if previously in view
        var revoked = aliases.resolve(List.of("E1"), Set.of(e2.evidenceId()));
        assertThat(revoked.valid()).isFalse();
        assertThat(revoked.errorCode()).isEqualTo("unauthorized_evidence_id");
    }

    @Test
    void adaptiveMaxOutputTokensExpandsWithinBudgetAndNeverEncroachesOnAnswerReserve() {
        // Total = 6000, reservedAnswerTokens = 3000 -> non-answer cap = 3000
        var props = new AgenticProperties(true, 6, 3, 2, 12, 60_000L, 6000, 3000, 0, 4, 4, 480);
        var budget = new AgenticBudget(props, new CancellationToken());
        var msgs = List.of(new Message("user", "short prompt")); // ~7 est tokens

        // Plenty of non-answer headroom: expands cleanly up to target 1800
        int expanded = budget.adaptiveMaxOutputTokens(msgs, 1200, 1800, 400, false);
        assertThat(expanded).isEqualTo(1800);

        // Consume 1500 non-answer tokens -> remaining non-answer headroom ~1493 (between 1200 and 1800)
        assertThat(budget.tryReserveModel(msgs, 1493, false)).isTrue();
        int clamped = budget.adaptiveMaxOutputTokens(msgs, 1200, 1800, 400, false);
        assertThat(clamped).isBetween(1400, 1500);

        // Consume another 1200 non-answer tokens -> remaining non-answer headroom < 400 -> returns 0 (refuses to eat reserve!)
        assertThat(budget.tryReserveModel(msgs, 1200, false)).isTrue();
        assertThat(budget.adaptiveMaxOutputTokens(msgs, 1200, 1800, 400, false)).isZero();

        // Meanwhile final answer still has its full reservedAnswerTokens available!
        assertThat(budget.availableTokens(true)).isGreaterThanOrEqualTo(3000L);
        assertThat(budget.tryReserveModel(msgs, 900, true)).isTrue();
    }
}
