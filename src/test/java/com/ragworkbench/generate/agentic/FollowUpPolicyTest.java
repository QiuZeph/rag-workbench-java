package com.ragworkbench.generate.agentic;

import com.ragworkbench.generate.agentic.AgenticModels.*;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FollowUpPolicyTest {
    @Test
    void onlyResolvableGapsMayGenerateQueries() {
        var state = new AgenticState("q", "q", null, null, null);
        add(state, "approved", SlotStatus.SUPPORTED, GapKind.MISSING, "");
        add(state, "order", SlotStatus.MISSING, GapKind.NEED_CLARIFICATION, "等待用户");
        add(state, "missing", SlotStatus.MISSING, GapKind.MISSING, "");
        add(state, "error", SlotStatus.FAILED, GapKind.FAILED, "");
        add(state, "conflict", SlotStatus.CONFLICT, GapKind.CONFLICT, "版本生效日期");
        add(state, "unresolved", SlotStatus.CONFLICT, GapKind.CONFLICT, "");
        add(state, "same", SlotStatus.CONFLICT, GapKind.CONFLICT, "问题");
        state.gaps().add(new SlotGap("unknown", "", GapKind.MISSING, ""));
        assertThat(FollowUpPolicy.targets(state).keySet()).containsExactly("missing", "error", "conflict");
        state.executedQueries().add("版本生效日期");
        assertThat(FollowUpPolicy.targets(state).keySet()).containsExactly("missing", "error");
    }

    @Test
    void skipRepeatedQueriesButKeepDistinctOnes() {
        var executed = Set.of("abc 123");
        assertThat(FollowUpPolicy.isNewQuery(FollowUpPolicy.normalizeQuery(" ＡＢＣ   123  "), executed)).isFalse();
        assertThat(FollowUpPolicy.isNewQuery("", executed)).isFalse();
        assertThat(FollowUpPolicy.isNewQuery("运费补贴规则", executed)).isTrue();
    }

    @Test
    void prunesStagnantSlotsAndDetectsSubstantiveFactConflictAndClarificationProgress() {
        var state = new AgenticState("q", "q", null, null, null);
        add(state, "s1", SlotStatus.MISSING, GapKind.MISSING, "");
        add(state, "s2", SlotStatus.MISSING, GapKind.MISSING, "");

        // s2 reaches maxNoProgressRounds=2 -> pruned while s1 remains eligible
        state.incrementSlotNoProgressRounds("s2");
        assertThat(FollowUpPolicy.targets(state, 2).keySet()).containsExactly("s1", "s2");
        state.incrementSlotNoProgressRounds("s2");
        assertThat(FollowUpPolicy.targets(state, 2).keySet()).containsExactly("s1");

        // ProgressSnapshot: no change -> no progress
        var base = FollowUpPolicy.ProgressSnapshot.capture(state);
        assertThat(FollowUpPolicy.ProgressSnapshot.capture(state).hasAnyProgressFrom(base)).isFalse();

        // Adding a new verified fact without increasing coveredSlots IS substantive progress
        state.verifiedClaims().add(new VerifiedClaim("c1", "s1", "新核实事实", List.of("doc-a:v1:c1"), true));
        var withFact = FollowUpPolicy.ProgressSnapshot.capture(state);
        assertThat(withFact.hasAnyProgressFrom(base)).isTrue();
        assertThat(withFact.slotProgressedFrom("s1", base)).isTrue();
        assertThat(withFact.slotProgressedFrom("s2", base)).isFalse();

        // Transitioning into CONFLICT with a disambiguation hint IS substantive progress
        state.slots().getFirst().status(SlotStatus.CONFLICT);
        state.gaps().set(0, new SlotGap("s1", "冲突", GapKind.CONFLICT, "生效日期 适用范围"));
        var withConflict = FollowUpPolicy.ProgressSnapshot.capture(state);
        assertThat(withConflict.hasAnyProgressFrom(withFact)).isTrue();

        // Transitioning into NEED_CLARIFICATION IS substantive progress
        state.gaps().set(1, new SlotGap("s2", "缺前提", GapKind.NEED_CLARIFICATION, "", "请问订单是否已发货？", List.of("发货状态")));
        var withClarify = FollowUpPolicy.ProgressSnapshot.capture(state);
        assertThat(withClarify.hasAnyProgressFrom(withConflict)).isTrue();
        assertThat(withClarify.slotProgressedFrom("s2", withConflict)).isTrue();
    }

    private void add(AgenticState state, String id, SlotStatus status, GapKind kind, String hint) {
        Slot slot = new Slot(id, "q", "问题", true, List.of());
        slot.status(status);
        state.slots().add(slot);
        state.gaps().add(new SlotGap(id, "", kind, hint));
    }
}
