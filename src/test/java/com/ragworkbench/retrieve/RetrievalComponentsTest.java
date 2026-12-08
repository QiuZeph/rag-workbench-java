package com.ragworkbench.retrieve;

import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.provider.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ragworkbench.Phase3Fixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.api.Assertions.within;

class RetrievalComponentsTest {
    @Test
    void ruleRoutingOrdersGreetingFactAndConceptSignals() {
        assertThat(QueryRouter.ruleRoute("Hello!").intent()).isEqualTo(RouteIntent.CHITCHAT);
        for (String query : List.of("VX-204B", "访问 https://test", "端口 8080", "2026年12月", "7.5 kW", "127.0.0.1")) {
            assertThat(QueryRouter.hasFactSignal(query)).as(query).isTrue();
            assertThat(QueryRouter.ruleRoute(query).reason()).isEqualTo("事实或编号信号");
        }
        assertThat(QueryRouter.ruleRoute("工作原理是什么").complexity()).isEqualTo(ModelComplexity.PREMIUM);
        assertThat(QueryRouter.ruleRoute("维护事项")).isNull();
    }

    @Test
    void checksClassifierShapeDeadlineAndBudget() {
        var config = properties(RagMode.LIVE);
        var called = new AtomicInteger();
        var gateway = new ModelGateway(config, ignored -> {}, new SimpleMeterRegistry(), (request, sink, cancel) -> {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            called.incrementAndGet();
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancel.throwIfCancelled();
            }
            return new ModelBackend.Result("""
                    {"intent":"FACT_LOOKUP","complexity":"fast","needsHyde":true,"reason":"分类"}
                    """, 1, 1);
        });
        var token = new CancellationToken();
        var route = QueryRouter.routeQuery("维护事项", gateway, null, token, config.routeTimeoutMs());
        assertThat(route).isEqualTo(new RouteDecision(RouteIntent.FACT_LOOKUP, false, ModelComplexity.FAST, "分类"));
        assertThat(QueryRouter.routeQuery("维护事项", gateway, null, token, 100).reason()).isEqualTo("未命中强规则");
        assertThatThrownBy(() -> QueryRouter.routeQuery("维护事项", gateway, new EvalBudget(0, 0), token, 1500))
                .isInstanceOfSatisfying(RagException.class, ex -> assertThat(ex.detail().code()).isEqualTo("EVAL_BUDGET_EXCEEDED"));
        assertThat(called).hasValue(2);
        var invalid = new ModelGateway(config, ignored -> {}, new SimpleMeterRegistry(),
                (request, sink, cancel) -> new ModelBackend.Result("{\"intent\":\"CONCEPT\",\"complexity\":\"fast\",\"needsHyde\":\"yes\"}", 0, 0));
        assertThat(QueryRouter.routeQuery("维护事项", invalid, null, token, 1500).reason()).isEqualTo("未命中强规则");
    }

    @Test
    void longestMatchBoundariesAndStopWordsAreAppliedBeforeExpansion() {
        var vfd = term("变频器", List.of("VFD"), "设备", List.of("风扇"), List.of("旧型号"));
        var longVfd = term("变频控制柜", List.of("VFD-Box"), "设备", List.of(), null);
        var result = GlossaryRewriter.rewrite("xVFD VFD-BOX + vfd, VFD_2", List.of(vfd, longVfd), null, null, new CancellationToken());
        assertThat(result.rewrittenQuery()).isEqualTo("xVFD 变频控制柜 + 变频器, VFD_2");
        assertThat(result.expansionTerms()).containsExactly("变频控制柜", "变频器");
        assertThat(result.termHits()).extracting(TermHit::surface).containsExactly("VFD-BOX", "vfd");
        assertThat(GlossaryRewriter.rewrite("旧型号 VFD", List.of(vfd), null, null, new CancellationToken()).termHits()).isEmpty();
    }

    @Test
    void resolvesAmbiguityWithCosineThenDomainAndRequiresPointSix() {
        var first = term("设备控制", List.of("DC"), "工厂", List.of("风扇"), null);
        var second = term("数据中心", List.of("DC"), "计算", List.of("风扇"), null);
        var terms = List.of(first, second);
        var token = new CancellationToken();
        var resolved = GlossaryRewriter.rewrite("风扇 DC", terms, texts -> List.of(
                new float[]{1, 0}, new float[]{.8f, .6f}, new float[]{0, 1}), null, token);
        assertThat(resolved.ambiguous()).isTrue();
        assertThat(resolved.rewrittenQuery()).isEqualTo("风扇 设备控制");
        assertThat(resolved.termHits().getFirst().score()).isCloseTo(.8, within(1e-6));
        assertThat(GlossaryRewriter.rewrite("风扇 DC", terms, null, "计算", token).rewrittenQuery()).isEqualTo("风扇 数据中心");
        assertThat(GlossaryRewriter.rewrite("风扇 DC", terms, null, null, token).termHits()).isEmpty();
        assertThat(GlossaryRewriter.rewrite("风扇 DC", terms, texts -> List.of(
                new float[]{1, 0}, new float[]{.5f, 1}, new float[]{0, 1}), "工厂", token).termHits()).isEmpty();
    }

    @Test
    void hydeRequiresConceptEligibilityAndRollsBackOnlyBelowThirtyPercent() {
        var route = QueryRouter.ruleRoute("变频器是什么");
        var defaults = new HydeGenerator.Options(false, null, false, null);
        assertThat(HydeGenerator.shouldHyde("变频器是什么", route, defaults)).isTrue();
        assertThat(HydeGenerator.shouldHyde("变频器3是什么", route, defaults)).isFalse();
        assertThat(HydeGenerator.shouldHyde("变频器是什么", route, new HydeGenerator.Options(true, 800, false, null))).isFalse();
        assertThat(HydeGenerator.shouldHyde("变频器是什么", route, new HydeGenerator.Options(false, 799, false, null))).isFalse();
        assertThat(HydeGenerator.shouldHyde("变频器是什么", route, new HydeGenerator.Options(false, 800, true, null))).isFalse();
        assertThat(HydeGenerator.shouldHyde("What is VFD", route, new HydeGenerator.Options(false, null, false, List.of("vfd")))).isFalse();
        assertThat(HydeGenerator.shouldHyde("hello", QueryRouter.ruleRoute("hello"), defaults)).isFalse();
        assertThat(HydeGenerator.shouldHyde("many ".repeat(21), route, defaults)).isFalse();
        assertThat(HydeGenerator.shouldRollback(10, 3)).isFalse();
        assertThat(HydeGenerator.shouldRollback(10, 2)).isTrue();
        assertThat(HydeGenerator.shouldRollback(0, 0)).isFalse();
    }

    @Test
    void rrfDeduplicatesPerRankerUsesActualRanksAndSortsTies() {
        var a = search("a", "doc", 7, "A");
        var b = search("b", "doc", .6, "B");
        var c = search("c", "doc", .5, "C");
        var tied = RrfFusion.fuse(List.of(b), List.of(a), RrfFusion.queryWeights(false), 60, List.of());
        assertThat(tied).extracting(entry -> entry.value().id()).containsExactly("a", "b");
        assertThat(RrfFusion.queryWeights(true)).isEqualTo(new RrfFusion.Weights(.65, .35));
        var fused = RrfFusion.fuse(List.of(a, search("a", "doc", 1, "duplicate"), b), List.of(b, a),
                new RrfFusion.Weights(.45, .35, .2), 60, List.of(c, b));
        assertThat(fused).extracting(entry -> entry.value().id()).containsExactly("b", "a", "c");
        assertThat(fused.getFirst().score()).isCloseTo(.45 / 63 + .35 / 61 + .2 / 62, within(1e-12));
        assertThat(fused.get(1).bm25()).isEqualTo(7);
    }

    private static GlossaryTerm term(String term, List<String> synonyms, String domain, List<String> tags, List<String> stop) {
        return new GlossaryTerm(term, term, synonyms, term + "定义", tags, domain, null, stop);
    }
}
