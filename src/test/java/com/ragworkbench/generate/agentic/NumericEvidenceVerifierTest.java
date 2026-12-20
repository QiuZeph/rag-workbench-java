package com.ragworkbench.generate.agentic;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.RetrieveHit;
import com.ragworkbench.generate.agentic.AgenticModels.EvidenceEntry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NumericEvidenceVerifierTest {

    private static EvidenceEntry entry(String docName, List<String> headingPath, String content) {
        var hit = new RetrieveHit(
                "c1", "d1", docName, 1, ChunkKind.TEXT, content, null, List.of(), headingPath, null);
        return new EvidenceEntry("d1:v1:c1", hit, content, 1);
    }

    @Test
    void supportsHeadingAndMultilineBulletSpecsForSameEntity() {
        var ev = entry("product_catalog_faq.md", List.of("产品目录"),
                "### 2. 机械键盘 K87\n- 连接方式：蓝牙/2.4G/有线三模\n- 电池容量：4000mAh\n- 售价：399元");
        var r1 = NumericEvidenceVerifier.verify("机械键盘 K87 支持蓝牙、2.4G 无线和有线三模连接。", ev,
                "机械键盘 K87 支持哪些连接方式？", "机械键盘 K87 连接方式");
        var r2 = NumericEvidenceVerifier.verify("机械键盘 K87 的内置电池容量为 4000 毫安时。", ev,
                "机械键盘 K87 电池容量是多少毫安时？", "机械键盘 K87 电池容量");
        assertTrue(r1.supported(), "Heading+bullet 2.4G spec should pass: " + r1.failureReason());
        assertTrue(r2.supported(), "Heading+bullet 4000mAh/毫安时 spec should pass: " + r2.failureReason());
    }

    @Test
    void rejectsWrongNumberAndUnitMismatchAndCrossEntityConfusion() {
        var evSingle = entry("product_catalog_faq.md", List.of("产品目录"),
                "### 2. 机械键盘 K87\n- 电池容量：4000mAh");
        var wrongNum = NumericEvidenceVerifier.verify("机械键盘 K87 电池容量为 5000mAh。", evSingle,
                "K87 电池容量是多少？", "K87 电池容量");
        assertFalse(wrongNum.supported());
        assertTrue(wrongNum.failureReason().startsWith("unsupported_number:5000"));

        var unitMismatch = NumericEvidenceVerifier.verify("机械键盘 K87 电池容量为 4000Wh。", evSingle,
                "K87 电池容量是多少？", "K87 电池容量");
        assertFalse(unitMismatch.supported());
        assertTrue(unitMismatch.failureReason().startsWith("unit_mismatch:4000"));

        var evMulti = entry("product_catalog_faq.md", List.of("对比"),
                "产品A1：电池容量 4000mAh。\n产品B2：电池容量 5000mAh。");
        var crossEntity = NumericEvidenceVerifier.verify("产品A1 的电池容量为 5000mAh。", evMulti,
                "产品A1 电池容量是多少？", "产品A1 电池容量");
        assertFalse(crossEntity.supported());
        assertTrue(crossEntity.failureReason().startsWith("cross_entity_numeric_mismatch:a1->5000"));

        var evTable = entry("pricing.csv", List.of("价格表"),
                "| SKU | 商品名称 | 日常价 | 618价 |\n| --- | --- | --- | --- |\n| SKU-A1 | 商品甲 | 199 | 159 |\n| SKU-B2 | 商品乙 | 299 | 249 |");
        var crossRow = NumericEvidenceVerifier.verify("SKU-A1 的 618 价为 249 元。", evTable,
                "SKU-A1 618价是多少？", "SKU-A1 618价");
        assertFalse(crossRow.supported());
        assertTrue(crossRow.failureReason().startsWith("cross_entity_numeric_mismatch:sku-a1->249"));
    }

    @Test
    void supportsUserInputParametersAndVerifiedDerivedCalculations() {
        var evDelay = entry("logistics_compensation.md", List.of("延迟发货赔付"),
                "超时延迟发货赔付为订单实付金额的 5%，单笔最低 5 元、最高 50 元，以无门槛红包发放。");
        var rCalc = NumericEvidenceVerifier.verify(
                "80 元订单按 5% 计算为 4 元，低于最低赔付标准，应按 5 元赔付。",
                evDelay,
                "订单金额 80 元超时延迟发货应该赔付多少元？",
                "80元订单按5%比例计算的赔付金额");
        assertTrue(rCalc.supported(), "User input 80 + derived 4 (80*5%) should pass: " + rCalc.failureReason());

        var evTable = entry("pricing_and_shipping.csv", List.of("价格表"),
                "| SKU | 商品名称 | 类目 | 日常价 | 618价 | 包邮门槛 | 偏远加收运费 | 保修月数 |\n"
                        + "| --- | --- | --- | --- | --- | --- | --- | --- |\n"
                        + "| SKU-CUP03 | 定制刻字保温杯 | 家居 | 129 | 109 | 99 | 8 | 6 |");
        var rDiff = NumericEvidenceVerifier.verify(
                "SKU-CUP03 日常价为 129 元，618 价为 109 元，价差 20 元，偏远加收运费 8 元。",
                evTable,
                "SKU-CUP03 日常价与 618 价各是多少、价差多少、偏远加收运费多少？",
                "SKU-CUP03 日常价、618价、价差及偏远加收运费");
        assertTrue(rDiff.supported(), "Table row + header 618 + derived diff 20 should pass: " + rDiff.failureReason());
    }

    @Test
    void rejectsArbitraryNumberCombinationsWithoutValidOperationSemantics() {
        var ev = entry("product_catalog_faq.md", List.of("产品目录"),
                "### 2. 机械键盘 K87\n- 电池容量：4000mAh\n- 质保押金：1000元");
        // 4000 + 1000 = 5000, but claim has NO sum cue and does NOT cite both operands!
        var fabricated = NumericEvidenceVerifier.verify("机械键盘 K87 电池容量为 5000mAh。", ev,
                "K87 电池容量是多少？", "K87 电池容量");
        assertFalse(fabricated.supported(), "Arbitrary sum 4000+1000=5000 without formula/cue MUST be rejected");
        assertTrue(fabricated.failureReason().startsWith("unsupported_number:5000"));
    }

    @Test
    void enforcesStrictNumericProvenanceAndRejectsSlotHallucinationOrdinalsAndFalseUserPremise() {
        var ev = entry("policy_2025_v2.md", List.of("产品目录"),
                "### 2. 机械键盘 K87\n- 电池容量：4000mAh");

        // 1) LLM-hallucinated number in slotQuestion must NEVER whitelist an unsupported number
        var slotHallucinated = NumericEvidenceVerifier.verify("机械键盘 K87 电池容量为 8888mAh。", ev,
                "机械键盘 K87 电池容量是多少？", "机械键盘 K87 电池容量是否为 8888mAh");
        assertFalse(slotHallucinated.supported());
        assertTrue(slotHallucinated.failureReason().startsWith("unsupported_number:8888"));

        // 2) Filename digits (2025) and heading ordinal (### 2.) must NOT leak into evidence fact numbers
        var filenameLeak = NumericEvidenceVerifier.verify("机械键盘 K87 于 2025 年发布，电池容量为 4000mAh。", ev,
                "机械键盘 K87 发布年份和电池容量？", "机械键盘 K87 发布年份");
        assertFalse(filenameLeak.supported());
        assertTrue(filenameLeak.failureReason().startsWith("unsupported_number:2025"));

        var ordinalLeak = NumericEvidenceVerifier.verify("机械键盘 K87 质保 2 年，电池容量为 4000mAh。", ev,
                "机械键盘 K87 质保和电池容量？", "机械键盘 K87 质保");
        assertFalse(ordinalLeak.supported());
        assertTrue(ordinalLeak.failureReason().startsWith("unsupported_number:2"));

        // 3) False user premise in same physical unit must be rejected when affirmed, allowed when negated/corrected
        var affirmedFalsePremise = NumericEvidenceVerifier.verify("机械键盘 K87 电池容量为 5000mAh。", ev,
                "机械键盘 K87 的电池容量是 5000mAh 吗？", "机械键盘 K87 电池容量");
        assertFalse(affirmedFalsePremise.supported());
        assertTrue(affirmedFalsePremise.failureReason().startsWith("user_premise_contradicts_evidence:5000"));

        var negatedCorrection = NumericEvidenceVerifier.verify("不是 5000mAh，机械键盘 K87 实际电池容量为 4000mAh。", ev,
                "机械键盘 K87 的电池容量是 5000mAh 吗？", "机械键盘 K87 电池容量");
        assertTrue(negatedCorrection.supported(), "Explicit correction should pass: " + negatedCorrection.failureReason());
    }

    @Test
    void enforcesCrossEntityVerificationForMultiProductComparisonChineseNamesAndMissingEntity() {
        var evTable = entry("pricing_and_shipping.csv", List.of("价格表"),
                "| SKU | 商品名称 | 类目 | 日常价 | 618价 | 包邮门槛 | 偏远加收运费 | 保修月数 |\n"
                        + "| --- | --- | --- | --- | --- | --- | --- | --- |\n"
                        + "| SKU-BT01 | 蓝牙耳机 Pro | 数码 | 299 | 249 | 99 | 10 | 12 |\n"
                        + "| SKU-KB02 | 机械键盘 K87 | 数码 | 499 | 399 | 99 | 12 | 24 |");

        // 1) Valid multi-product comparison claim MUST pass
        var validCompare = NumericEvidenceVerifier.verify(
                "SKU-BT01 618价 249元、保修 12 个月、偏远加收 10 元；SKU-KB02 618价 399元、保修 24 个月、偏远加收 12 元。",
                evTable,
                "对比蓝牙耳机 Pro 和机械键盘 K87 的 618 价、保修期与偏远运费",
                "对比两款商品 618 价、保修期与偏远运费");
        assertTrue(validCompare.supported(), "Valid multi-product comparison should pass: " + validCompare.failureReason());

        // 2) Swapped numbers in multi-product comparison MUST fail
        var swappedCompare = NumericEvidenceVerifier.verify(
                "SKU-BT01 618价 399元；SKU-KB02 618价 249元。",
                evTable,
                "对比两款商品的 618 价",
                "对比两款商品的 618 价");
        assertFalse(swappedCompare.supported());
        assertTrue(swappedCompare.failureReason().startsWith("cross_entity_numeric_mismatch"));

        // 3) Chinese product name without SKU code cross-mixing another product's spec MUST fail
        var evFaq = entry("product_catalog_faq.md", List.of("产品目录"),
                "### 1. 蓝牙耳机 Pro（SKU-BT01）\n- 续航：总续航 32 小时\n### 2. 机械键盘 K87\n- 电池容量：4000mAh");
        var chineseNameMix = NumericEvidenceVerifier.verify(
                "蓝牙耳机 Pro 的电池容量为 4000mAh。",
                evFaq,
                "蓝牙耳机 Pro 电池容量是多少？",
                "蓝牙耳机 Pro 电池容量");
        assertFalse(chineseNameMix.supported());
        assertTrue(chineseNameMix.failureReason().startsWith("cross_entity_numeric_mismatch"));

        // 4) Entity mentioned in claim does NOT exist in cited evidence (evidence belongs to B2) MUST fail
        var evOnlyB2 = entry("b2.md", List.of("产品B2"), "产品B2：电池容量 5000mAh。");
        var missingEntity = NumericEvidenceVerifier.verify(
                "产品A1 的电池容量为 5000mAh。",
                evOnlyB2,
                "产品A1 电池容量是多少？",
                "产品A1 电池容量");
        assertFalse(missingEntity.supported());
        assertTrue(missingEntity.failureReason().startsWith("entity_not_in_evidence:a1"));
    }

    @Test
    void leanProfileSkipsLexicalRejectionWhileKeepingNumericAndCrossEntityHardGates() {
        var ev = entry("policy.md", List.of("制度"), "非质量瑕疵寄回包裹时物流开支须由消费者自行承担，若已投保则按保单限额赔付 12 元。");
        // Paraphrased claim with genuine low literal lexical overlap (same semantics, valid number 12)
        String paraphrase = "个人主观反悔发还货件时来回快递费归购方自理，买过险则最多补 12 块。";
        var strictRes = NumericEvidenceVerifier.verify(paraphrase, ev, "快递费谁付？", "快递费承担方式", true);
        var leanRes = NumericEvidenceVerifier.verify(paraphrase, ev, "快递费谁付？", "快递费承担方式", false);
        assertFalse(strictRes.supported(), "Strict mode should reject low-lexical paraphrase");
        assertTrue(leanRes.supported(), "Lean mode should allow low-lexical paraphrase when numbers/units/entities pass");
        assertNotNull(leanRes.diagnostic());

        // Even in LEAN mode, explicit wrong number MUST still be rejected!
        var leanWrongNum = NumericEvidenceVerifier.verify("个人主观反悔发还货件时来回快递费归购方自理，买过险则最多补 99 块。", ev, "快递费谁付？", "快递费承担方式", false);
        assertFalse(leanWrongNum.supported(), "Lean mode MUST still reject explicit wrong numbers");
        assertTrue(leanWrongNum.failureReason().startsWith("unsupported_number:99"));
    }

    // ---- Typed numeric roles: user scenario parameter / user fact assertion / attribute / rule threshold / derived ----

    private static void assertBoth(boolean expected, String claim, List<EvidenceEntry> entries, String userQ,
                                   String expectedReasonPrefix) {
        for (boolean strict : new boolean[]{true, false}) {
            var r = NumericEvidenceVerifier.verifyAcrossEntries(claim, entries, userQ, "slot", strict);
            String mode = strict ? "STRICT" : "LEAN";
            if (expected) {
                assertTrue(r.supported(), mode + " should pass: " + claim + " -> " + r.failureReason());
            } else {
                assertFalse(r.supported(), mode + " should reject: " + claim);
                if (expectedReasonPrefix != null) {
                    assertTrue(r.failureReason().startsWith(expectedReasonPrefix),
                            mode + " reason for '" + claim + "' was " + r.failureReason());
                }
            }
        }
    }

    @Test
    void userElapsedDaysIsScenarioParameterComparedAgainstRuleThresholdNotAttributeValue() {
        var ev = entry("policy.md", List.of("价保"), "价保规则：签收后30天内商品降价，可申请价保并退还差价。");
        String q = "我购买后20天商品降价了，还能申请价保吗？";
        assertBoth(true, "您购买后20天，仍在30天价保期内，可以申请价保并退还差价。", List.of(ev), q, null);
        assertBoth(false, "价保期为20天，可以申请价保。", List.of(ev), q, "user_parameter_misbound:20");
        assertBoth(false, "签收后20天内商品降价可申请价保。", List.of(ev), q, "user_parameter_misbound:20");
    }

    @Test
    void scenarioDaysAndHoursAgainstReturnWindowAndShippingDeadline() {
        var evReturn = entry("return.md", List.of("退货"), "本店支持7天无理由退货，自签收之日起计算。");
        String q1 = "我签收5天了，还能无理由退货吗？";
        assertBoth(true, "您签收5天，在7天无理由退货期内，可以申请退货。", List.of(evReturn), q1, null);
        assertBoth(false, "本店支持5天无理由退货。", List.of(evReturn), q1, "user_parameter_misbound:5");

        var evShip = entry("logistics.md", List.of("发货"), "付款后超过72小时未发货，可申请延迟发货赔付。");
        String q2 = "我付款已经80小时了还没发货，能申请赔付吗？";
        assertBoth(true, "您付款已80小时未发货，超过72小时的发货时限，可申请延迟发货赔付。", List.of(evShip), q2, null);
        assertBoth(false, "付款后超过80小时未发货，可申请延迟发货赔付。", List.of(evShip), q2, "user_parameter_misbound:80");
        // Same number restated in another dimension than the user gave it.
        assertBoth(false, "您付款已80天未发货，超过72小时，可申请延迟发货赔付。", List.of(evShip), q2, "unit_mismatch:80");
    }

    @Test
    void derivesDifferenceFromUserPaidAmountAndEvidencePriceButNotFromContradictedAssertion() {
        var ev = entry("price_protect.md", List.of("商品甲"),
                "### 商品甲\n- 当前售价：179元\n- 价保规则：签收后30天内降价，退还实付金额与当前售价的差额。");
        String q = "我实付199元，签收10天，能退多少差价？";
        assertBoth(true, "您实付199元，当前售价179元，可退还差额20元。", List.of(ev), q, null);
        assertBoth(false, "您实付199元，当前售价179元，可退还差额30元。", List.of(ev), q, null);

        // The user asserts a wrong current price: the wrong value may neither be affirmed nor feed a calculation.
        String wrongQ = "当前售价是159元吗？我实付199元能退多少？";
        assertBoth(false, "您实付199元，当前售价159元，可退还差额40元。", List.of(ev), wrongQ,
                "user_premise_contradicts_evidence:159");
        assertBoth(false, "199元减159元，差额40元。", List.of(ev), wrongQ, "user_premise_contradicts_evidence:159");
        assertBoth(false, "您实付199元，可退还差额40元。", List.of(ev), wrongQ, "unsupported_number:40");
        assertBoth(true, "当前售价不是159元，而是179元；您实付199元，可退还差额20元。", List.of(ev), wrongQ, null);
    }

    @Test
    void thresholdFieldWithSameNumberNeverVouchesForWrongPriceEvenWithUnrelatedNegation() {
        String body = "### 商品乙\n- 售价：299元\n- 运费：订单满199元免运费\n- 定制款不支持退货";
        var ev = entry("catalog.md", List.of("商品乙"), body);
        String q = "商品乙售价是199元吗？";
        assertBoth(false, "是的，商品乙售价为199元。", List.of(ev), q, "user_premise_contradicts_evidence:199");
        assertBoth(false, "商品乙售价为199元，定制款不支持退货。", List.of(ev), q, "user_premise_contradicts_evidence:199");
        assertBoth(false, "商品乙售价199元，满199元免运费。", List.of(ev), q, "user_premise_contradicts_evidence:199");
        assertBoth(true, "商品乙售价不是199元，实际为299元，订单满199元免运费。", List.of(ev), q, null);
        assertBoth(true, "不是199元实际299元，订单满199元免运费。", List.of(ev), q, null);
        // No user premise at all: wrong attribute value still rejected although 199 exists in another field.
        assertBoth(false, "商品乙售价为199元。", List.of(ev), "商品乙售价多少？", "attribute_value_mismatch:199");

        // Joint path (facts split across two evidences) behaves identically.
        var evPrice = entry("catalog.md", List.of("商品乙"), "### 商品乙\n- 售价：299元");
        var evShip = entry("shipping.md", List.of("运费"), "运费规则：订单满199元免运费，定制款不支持退货。");
        assertBoth(false, "商品乙售价为199元，定制款不支持退货。", List.of(evPrice, evShip), q,
                "user_premise_contradicts_evidence:199");
        assertBoth(true, "商品乙售价不是199元，实际为299元，订单满199元免运费。", List.of(evPrice, evShip), q, null);
    }

    @Test
    void rejectsWrongCapacityAndWrongPercentAssertionsAndTheirDerivations() {
        var ev = entry("catalog.md", List.of("产品目录"), "### 机械键盘 K87\n- 电池容量：4000mAh");
        assertBoth(false, "机械键盘 K87 电池容量是 5000mAh。", List.of(ev), "K87 电池容量是5000毫安时吗？",
                "user_premise_contradicts_evidence:5000");

        var evPct = entry("compensation.md", List.of("赔付"), "超时延迟发货赔付为订单实付金额的5%，单笔最低5元。");
        String q = "赔付比例是10%吗？我订单实付200元。";
        assertBoth(false, "按10%赔付，200元订单赔付20元。", List.of(evPct), q, "user_premise_contradicts_evidence:10");
        assertBoth(false, "200元订单赔付20元。", List.of(evPct), q, "unsupported_number:20");
        assertBoth(true, "赔付比例不是10%，而是5%，200元订单按5%计算为10元。", List.of(evPct), q, null);
        assertBoth(false, "赔付为订单实付金额的8%。", List.of(evPct), "赔付比例多少？", "unsupported_number:8");
    }

    @Test
    void crossEntityAndUnitIsolationHoldForTypedMentions() {
        var evFaq = entry("catalog.md", List.of("产品目录"),
                "### 蓝牙耳机 Pro（SKU-BT01）\n- 价保期：15天\n### 机械键盘 K87\n- 价保期：30天");
        assertBoth(true, "机械键盘 K87 价保期为30天。", List.of(evFaq), "K87 价保期多久？", null);
        assertBoth(false, "蓝牙耳机 Pro 价保期为30天。", List.of(evFaq), "蓝牙耳机 Pro 价保期多久？",
                "cross_entity_numeric_mismatch");
        assertBoth(false, "机械键盘 K87 价保期为30个月。", List.of(evFaq), "K87 价保期多久？", "unit_mismatch:30");
        // A user number in a scenario must not leak into another entity's attribute.
        assertBoth(false, "蓝牙耳机 Pro 价保期为20天。", List.of(evFaq), "我买蓝牙耳机 Pro 已经20天了，价保期多久？",
                "user_parameter_misbound:20");
    }
    @Test
    void unrelatedNegationAndUnverifiedUserAssertionsNeverGroundAttributes() {
        var price = entry("catalog.md", List.of(), "商品售价为299元，满199元免运费。");
        assertBoth(false, "不是会员也可享受商品售价199元。", List.of(price), "售价是199元吗？", null);
        var policy = entry("returns.md", List.of(), "商品支持退换货。");
        assertBoth(false, "商品电池容量为5000mAh。", List.of(policy), "电池容量是5000mAh吗？", "unsupported_number:5000");
    }
    @Test
    void declaredPaymentCanSupplyOperandButUnverifiedPriceCannot() {
        var ev = entry("offer.md", List.of(), "现价为179元。");
        String claim = "实付199元，现价179元，差价20元。";
        assertBoth(true, claim, List.of(ev), "我实付金额为199元，能退多少差价？", null);
        assertBoth(false, claim, List.of(ev), "商品原售价为199元吗？", null);
    }

    // ---- Calendar year & full ISO/Chinese date vs. duration / unitless numbers across domains ----

    @Test
    void calendarYearWithIsoDateRangeIsNotMisboundToNearbyUnitlessNumberAcrossDomains() {
        // 1) Retail / promotion: unitless event number "618" near ISO datetime range
        var evPromo = entry("promo_rules.md", List.of("活动规则"),
                "### 618年中大促\n- 活动时间：2026-06-01 00:00 至 2026-06-20 23:59\n- 补贴名额：限前 500 名");
        // Without year in userQuestion (previously triggered attribute_value_mismatch:2026(年))
        assertBoth(true,
                "2026年年中大促，活动时间为 2026-06-01 00:00 至 2026-06-20 23:59。",
                List.of(evPromo), "年中大促什么时候开始和结束？", null);
        // With year in userQuestion (previously triggered user_parameter_misbound:2026(年))
        assertBoth(true,
                "2026年年中大促，活动时间为 2026-06-01 00:00 至 2026-06-20 23:59。",
                List.of(evPromo), "2026年年中大促什么时候开始和结束？", null);
        assertBoth(true,
                "2026年年中大促活动时间为 2026年6月1日 至 2026年6月20日。",
                List.of(evPromo), "年中大促活动日期是什么时候？", null);
        assertBoth(true,
                "2026年年中大促活动时间为 6月1日 至 6月20日。",
                List.of(evPromo), "年中大促活动日期是什么时候？", null);

        // 2) IT / DevOps maintenance window: unitless batch "3" and duration "2年" alongside ISO datetime range
        var evOps = entry("ops_window.md", List.of("维护公告"),
                "### 节点 S1 维护公告\n- 批次：第 3 批集群升级\n- 维护窗口：2026-08-01 02:00 至 2026-08-03 06:00\n- 服务承诺期：2年");
        assertBoth(true,
                "节点 S1 2026年集群升级，维护窗口为 2026-08-01 02:00 至 2026-08-03 06:00。",
                List.of(evOps), "节点 S1 集群升级维护窗口是什么时候？", null);
        assertBoth(true,
                "节点 S1 2026年集群升级于 2026年8月1日 至 2026年8月3日 进行。",
                List.of(evOps), "节点 S1 集群升级日期是哪几天？", null);
        assertBoth(true,
                "节点 S1 2026年服务承诺期为 2 年，维护窗口为 2026-08-01 至 2026-08-03。",
                List.of(evOps), "节点 S1 服务承诺期和维护窗口？", null);
        // Assertively misbinding a calendar year into a duration attribute must still be rejected.
        assertBoth(false,
                "节点 S1 服务承诺期为 2026 年。",
                List.of(evOps), "节点 S1 服务承诺期多久？", "attribute_value_mismatch:2026");

        // 3) Finance / compliance audit: unitless batch "4" alongside ISO datetime range
        var evAudit = entry("compliance_audit.md", List.of("合规审查"),
                "### 季度合规审查（第 4 批）\n- 受理时段：2026-09-01 00:00 至 2026-09-15 23:59\n- 审查周期：5个工作日");
        assertBoth(true,
                "2026年季度合规审查受理时段为 2026-09-01 00:00 至 2026-09-15 23:59。",
                List.of(evAudit), "季度合规审查何时受理？", null);
        assertBoth(true,
                "自2026年起季度合规审查受理时段为 2026-09-01 00:00 至 2026-09-15 23:59。",
                List.of(evAudit), "季度合规审查何时受理？", null);
        assertBoth(false,
                "2025年季度合规审查受理时段为 2026-09-01 00:00 至 2026-09-15 23:59。",
                List.of(evAudit), "季度合规审查何时受理？", "unsupported_number:2025");
        assertBoth(false,
                "2027年季度合规审查受理时段为 2026-09-01 00:00 至 2026-09-15 23:59。",
                List.of(evAudit), "季度合规审查何时受理？", "unsupported_number:2027");
        // Wrong clock time (09:00 stitched from month 09 and minute 00) MUST be rejected
        assertBoth(false,
                "2026年季度合规审查受理时段为 2026-09-01 09:00 至 2026-09-15 23:59。",
                List.of(evAudit), "季度合规审查何时受理？", "unsupported_number:09:00");
    }

    @Test
    void rejectsDateStitchingWrongYearsAndDateAttributeSwaps() {
        var evRelease = entry("release_plan.md", List.of("发布计划"),
                "### 发布计划 R1\n- 报名截止：2025-06-15\n- 公测开启：2026-03-01");
        // Valid exact dates (ISO and Chinese forms)
        assertBoth(true, "发布计划 R1 公测开启时间为 2026-03-01。", List.of(evRelease), "R1 什么时候公测？", null);
        assertBoth(true, "发布计划 R1 于 2026年3月1日 公测开启。", List.of(evRelease), "R1 什么时候公测？", null);
        // Stitched dates combining year from 2026-03-01 and month/day from 2025-06-15 MUST be rejected
        assertBoth(false, "发布计划 R1 公测开启时间为 2026-06-15。", List.of(evRelease), "R1 什么时候公测？",
                "unsupported_number:2026-06-15");
        assertBoth(false, "发布计划 R1 公测开启时间为 2026年6月15日。", List.of(evRelease), "R1 什么时候公测？",
                "unsupported_number:2026-06-15");
        assertBoth(false, "发布计划 R1 2026年公测开启在 6月15日。", List.of(evRelease), "R1 什么时候公测？",
                "unsupported_number:2026-06-15");
        assertBoth(false, "发布计划 R1 报名截止时间为 2025-03-01。", List.of(evRelease), "R1 什么时候报名截止？",
                "unsupported_number:2025-03-01");
        assertBoth(false, "发布计划 R1 公测开启时间为 2026年6月。", List.of(evRelease), "R1 几月公测？",
                "unsupported_number:2026-06");
        // Separate sentences must not bleed year from sentence 1 into month-day of sentence 2
        assertBoth(true, "发布计划 R1 公测开启时间为 2026-03-01。报名截止在 6月15日。",
                List.of(evRelease), "R1 的报名截止和公测时间？", null);
        // Swapping valid dates or years between distinct attributes of the same entity MUST be rejected
        assertBoth(false, "发布计划 R1 报名截止时间为 2026-03-01。", List.of(evRelease), "R1 什么时候报名截止？",
                "attribute_value_mismatch:2026-03-01");
        assertBoth(false, "发布计划 R1 报名截止年份为 2026 年。", List.of(evRelease), "R1 哪年报名截止？",
                "attribute_value_mismatch:2026");

        // Price/count number "2026" must NEVER authorize calendar year "2026年"
        var evSensor = entry("sensor.md", List.of("传感器"),
                "### 工业传感器 X1\n- 售价：2026 元\n- 质保期：2 年");
        assertBoth(false, "工业传感器 X1 于 2026 年发布，售价 2026 元。", List.of(evSensor), "X1 售价多少？",
                "unsupported_number:2026");
    }

    @Test
    void enforcesCrossEntityAndUserPremiseIsolationForDatesAndCalendarYears() {
        var evWarehouse = entry("inventory_schedule.md", List.of("盘点计划"),
                "### 华东仓（W1）\n- 第 3 批盘点窗口：2025-11-01 00:00 至 2025-11-05 23:59\n- 盘点周期：5 天\n"
                        + "### 华南仓（W2）\n- 第 4 批盘点窗口：2026-03-01 00:00 至 2026-03-08 23:59\n- 盘点周期：8 天");
        assertBoth(true,
                "华东仓（W1）2025年盘点窗口为 2025-11-01 00:00 至 2025-11-05 23:59；"
                        + "华南仓（W2）2026年盘点窗口为 2026-03-01 00:00 至 2026-03-08 23:59。",
                List.of(evWarehouse), "对比 W1 和 W2 的盘点窗口", null);
        // Cross-entity year and date leakage MUST fail
        assertBoth(false,
                "W1 2026年盘点窗口为 2025-11-01 00:00 至 2025-11-05 23:59。",
                List.of(evWarehouse), "W1 盘点窗口是什么时候？", "cross_entity_numeric_mismatch:w1->2026");
        assertBoth(false,
                "W1 盘点窗口为 2026-03-01 00:00 至 2026-03-08 23:59。",
                List.of(evWarehouse), "W1 盘点窗口是什么时候？", "cross_entity_numeric_mismatch:w1->2026-03-01");
        assertBoth(false,
                "华东仓（W1）2026年盘点窗口为 2025-11-01 00:00 至 2025-11-05 23:59。",
                List.of(evWarehouse), "W1 盘点窗口是什么时候？", "cross_entity_numeric_mismatch:");
        // Date-only entity scopes must still preserve strict cross-entity isolation
        var evDateOnly = entry("launch.md", List.of("发布时间"),
                "### 产品 A1\n- 发布日期：2025-06-01\n### 产品 B2\n- 发布日期：2026-06-01");
        assertBoth(true, "产品 A1 于 2025 年发布（2025-06-01）。", List.of(evDateOnly), "产品 A1 何时发布？", null);
        assertBoth(false, "产品 A1 于 2026 年发布。", List.of(evDateOnly), "产品 A1 何时发布？",
                "cross_entity_numeric_mismatch:a1->2026");
        assertBoth(false, "产品 A1 发布日期为 2026-06-01。", List.of(evDateOnly), "产品 A1 何时发布？",
                "cross_entity_numeric_mismatch:a1->2026-06-01");
        // Date component digits (e.g. "01" / "1" from 2026-03-01) must NOT leak into ordinary numeric attributes
        assertBoth(false,
                "华南仓（W2）盘点周期为 1 天。",
                List.of(evWarehouse), "W2 盘点周期几天？", "unsupported_number:1");

        // Markdown table with ISO dates, calendar year column, and duration year column
        var evTable = entry("projects.md", List.of("项目表"),
                "| 项目编号 | 项目名称 | 启动日期 | 结束日期 | 质保年限 |\n"
                        + "| --- | --- | --- | --- | --- |\n"
                        + "| PRJ-01 | 3期智慧园区项目 | 2026-04-01 | 2026-10-31 | 5 |");
        assertBoth(true,
                "PRJ-01 2026年智慧园区项目启动日期为 2026-04-01，结束日期为 2026-10-31，质保 5 年。",
                List.of(evTable), "PRJ-01 实施周期和质保多久？", null);
        assertBoth(false,
                "PRJ-01 质保年限为 2026 年。",
                List.of(evTable), "PRJ-01 质保多久？", "attribute_value_mismatch:2026");

        // Heading starting with dotted full date must not be stripped as an ordinal
        var evDotHeading = entry("notice.md", List.of("公告"),
                "### 2026.06.01 版本发布公告\n- 停机时间：2026-06-01 01:00 至 2026-06-01 03:00");
        assertBoth(true,
                "2026年版本发布公告中停机时间为 2026-06-01 01:00 至 2026-06-01 03:00。",
                List.of(evDotHeading), "停机时间是什么时候？", null);

        // User false year premise vs. user scenario date
        var evWindow = entry("promo_window.md", List.of("活动时间"),
                "活动时间：2026-06-01 00:00 至 2026-06-20 23:59。");
        assertBoth(false, "活动为 2025 年举办。", List.of(evWindow), "活动是 2025 年举办吗？",
                "user_premise_contradicts_evidence:2025");
        assertBoth(true, "不是 2025 年，活动时间为 2026-06-01 至 2026-06-20。",
                List.of(evWindow), "活动是 2025 年举办吗？", null);
        assertBoth(true, "您于 2026-06-10 下单，在 2026-06-01 至 2026-06-20 活动期内。",
                List.of(evWindow), "我 2026-06-10 下单，还在活动期内吗？", null);
        assertBoth(false, "活动时间为 2026-06-10。",
                List.of(evWindow), "我 2026-06-10 下单，还在活动期内吗？", "user_parameter_misbound:2026-06-10");
    }

    // ---- Semantic-gate: weak-association ambiguity, full hard-check continuation, and bounded calculations ----

    @Test
    void weakBindingAmbiguityDefersToSemanticInBothProfilesWithoutShortCircuitingHardChecks() {
        // 1) Cross-domain IT Ops SLA: partial bigram collision ("故障", "时长") between distinct fields of same entity
        var evSla = entry("ops_sla.md", List.of("运维SLA"),
                "### 节点 S1\n- 故障响应时长：15 分钟\n- 排障截止：60 分钟\n- 生效日期：2026-01-01\n"
                        + "### 节点 S2\n- 故障响应时长：30 分钟\n- 排障截止：120 分钟");
        for (boolean strict : new boolean[]{true, false}) {
            var weak = NumericEvidenceVerifier.verify(
                    "节点 S1 故障解决时长为 60 分钟。", evSla, "节点 S1 故障解决需要多久？", "节点 S1 故障解决时长", strict);
            assertFalse(weak.supported(), "Weak binding must require semantic confirmation in strict=" + strict);
            assertTrue(weak.needsSemanticConfirmation(), "Weak binding should defer to semantic SCA in strict=" + strict);
            assertEquals(NumericEvidenceVerifier.Status.NEEDS_SEMANTIC_CONFIRMATION, weak.status());
            assertTrue(weak.softReasons().stream().anyMatch(r -> r.startsWith("weak_attribute_binding:60")));

            // Explicit strong attribute misbinding MUST stay hard REJECTED (never deferred!)
            var strongMismatch = NumericEvidenceVerifier.verify(
                    "节点 S1 故障响应时长为 60 分钟。", evSla, "节点 S1 故障响应时长是多少？", "节点 S1 故障响应时长", strict);
            assertFalse(strongMismatch.supported());
            assertFalse(strongMismatch.needsSemanticConfirmation(), "Explicit strong misbinding must NEVER defer");
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, strongMismatch.status());
            assertTrue(strongMismatch.failureReason().startsWith("attribute_value_mismatch:60"));

            // Weak binding followed by a LATER hard error MUST NOT short-circuit before catching the hard error!
            var laterUnsupported = NumericEvidenceVerifier.verify(
                    "节点 S1 故障解决时长为 60 分钟，升级通知时限为 999 分钟。", evSla, "节点 S1 故障解决时长？", "slot", strict);
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, laterUnsupported.status());
            assertTrue(laterUnsupported.failureReason().startsWith("unsupported_number:999"));

            var laterUnitMismatch = NumericEvidenceVerifier.verify(
                    "节点 S1 故障解决时长为 60 分钟，响应时长为 15 小时。", evSla, "节点 S1 故障解决时长？", "slot", strict);
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, laterUnitMismatch.status());
            assertTrue(laterUnitMismatch.failureReason().startsWith("unit_mismatch:15"));

            var laterCrossEntity = NumericEvidenceVerifier.verify(
                    "节点 S1 故障解决时长为 60 分钟，备用时限为 120 分钟。", evSla, "节点 S1 故障解决时长？", "slot", strict);
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, laterCrossEntity.status());
            assertTrue(laterCrossEntity.failureReason().startsWith("cross_entity_numeric_mismatch:s1->120"));

            var laterWrongDate = NumericEvidenceVerifier.verify(
                    "节点 S1 故障解决时长为 60 分钟，生效日期为 2025-01-01。", evSla, "节点 S1 故障解决时长？", "slot", strict);
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, laterWrongDate.status());
            assertTrue(laterWrongDate.failureReason().startsWith("unsupported_number:2025-01-01"));

            // Cross-entity weak binding (S1 claiming S2's 120 min) MUST stay hard REJECTED!
            var crossEntityWeak = NumericEvidenceVerifier.verify(
                    "节点 S1 故障解决时长为 120 分钟。", evSla, "节点 S1 故障解决时长？", "slot", strict);
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, crossEntityWeak.status());
            assertTrue(crossEntityWeak.failureReason().startsWith("cross_entity_numeric_mismatch:s1->120"));
        }

        // 2) Cross-domain Facility parking: inline multi-number sentence with partial overlap ("停车", "车费")
        var evPark = entry("campus_parking.md", List.of("园区停车"),
                "园区 A1 基础停车费每小时 10 元，封顶 50 元。");
        for (boolean strict : new boolean[]{true, false}) {
            var weakPark = NumericEvidenceVerifier.verify(
                    "园区 A1 单日停车费为 50 元。", evPark, "园区 A1 单日停车费上限多少？", "园区 A1 停车费", strict);
            assertFalse(weakPark.supported());
            assertTrue(weakPark.needsSemanticConfirmation());
            assertTrue(weakPark.softReasons().stream().anyMatch(r -> r.startsWith("weak_attribute_binding:50")));
        }

        // 3) Same entity has same numeric value ONLY in an incompatible unit -> MUST stay hard REJECTED!
        var evWrongUnit = entry("sla_unit.md", List.of("运维SLA"),
                "### 节点 S1\n- 故障响应时长：15 分钟\n- 归档周期：60 天");
        for (boolean strict : new boolean[]{true, false}) {
            var incompatible = NumericEvidenceVerifier.verify(
                    "节点 S1 故障解决时长为 60 分钟。", evWrongUnit, "节点 S1 故障解决时长？", "slot", strict);
            assertFalse(incompatible.supported());
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, incompatible.status());
        }

        // 4) Strong attribute mismatch cannot be masked by another field's weak overlap (基础费用 vs 加急费用)
        var evFee = entry("project_fees.md", List.of("收费标准"),
                "### 项目 P1\n- 基础费用：100 元\n- 加急费用：200 元");
        for (boolean strict : new boolean[]{true, false}) {
            var swappedFee = NumericEvidenceVerifier.verify(
                    "项目 P1 的基础费用为 200 元。", evFee, "项目 P1 基础费用多少？", "项目 P1 基础费用", strict);
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, swappedFee.status());
            assertTrue(swappedFee.failureReason().startsWith("attribute_value_mismatch:200"));
        }
    }

    @Test
    void boundedCalculationAvoidsFalseRejectionAndStillRejectsWrongMathAndWrongBounds() {
        // Case A: Single-line colon rule with both lower & upper bounds (Finance / Service fee domain)
        var evSameLine = entry("contract_rules.md", List.of("滞纳条款"),
                "### 合同 C1\n- 滞纳金：按欠款金额的 5% 计算，单笔最低 5 元、最高 50 元。");
        assertBoth(true,
                "合同 C1 欠款 80 元按 5% 计算滞纳金为 4 元，低于单笔最低 5 元，实际滞纳金为 5 元。",
                List.of(evSameLine), "合同 C1 欠款 80 元逾期滞纳金是多少？", null);
        assertBoth(true,
                "合同 C1 欠款 2000 元按 5% 计算滞纳金为 100 元，超过单笔最高 50 元，实际滞纳金为 50 元。",
                List.of(evSameLine), "合同 C1 欠款 2000 元逾期滞纳金是多少？", null);

        // Wrong math or wrong bound MUST remain hard REJECTED
        assertBoth(false,
                "合同 C1 欠款 80 元按 5% 计算滞纳金为 9 元，低于单笔最低 5 元，实际滞纳金为 5 元。",
                List.of(evSameLine), "合同 C1 欠款 80 元逾期滞纳金是多少？", "unsupported_number:9");
        assertBoth(false,
                "合同 C1 欠款 2000 元按 5% 计算滞纳金为 100 元，超过单笔最高 60 元，实际滞纳金为 60 元。",
                List.of(evSameLine), "合同 C1 欠款 2000 元逾期滞纳金是多少？", "unsupported_number:60");
        assertBoth(false,
                "合同 C1 欠款 80 元按 5% 计算为 4 元，单笔最低滞纳金为 4 元。",
                List.of(evSameLine), "合同 C1 欠款 80 元逾期滞纳金是多少？", "unsupported_number:4");

        // Case B: Split-field cap (lower bound under lineKey "滞纳金", upper bound under separate field "单笔封顶")
        var evSplitCap = entry("contract_split.md", List.of("滞纳条款"),
                "### 合同 C1\n- 滞纳金：按欠款金额的 5% 计算，单笔最低 5 元\n- 单笔封顶：50 元");
        for (boolean strict : new boolean[]{true, false}) {
            var upperClamped = NumericEvidenceVerifier.verify(
                    "合同 C1 欠款 2000 元按 5% 计算滞纳金为 100 元，超过封顶限制，最终滞纳金为 50 元。",
                    evSplitCap, "合同 C1 欠款 2000 元逾期滞纳金是多少？", "合同 C1 滞纳金", strict);
            assertFalse(upperClamped.supported());
            assertTrue(upperClamped.needsSemanticConfirmation(),
                    "Clamped 50元 with valid derivation 100元 should defer to SCA in strict=" + strict);
            assertTrue(upperClamped.softReasons().stream().anyMatch(r -> r.startsWith("weak_attribute_binding:50")));

            // Trailing unsupported number after weak-bound 50元 MUST still hard-reject!
            var withTrailingHallucination = NumericEvidenceVerifier.verify(
                    "合同 C1 欠款 2000 元按 5% 计算滞纳金为 100 元，最终滞纳金为 50 元，另收手续费 99 元。",
                    evSplitCap, "合同 C1 欠款 2000 元逾期滞纳金是多少？", "合同 C1 滞纳金", strict);
            assertEquals(NumericEvidenceVerifier.Status.REJECTED, withTrailingHallucination.status());
            assertTrue(withTrailingHallucination.failureReason().startsWith("unsupported_number:99"));
        }
    }

    @Test
    void scenarioAmountsRemainInputsAcrossRepetitionAndFormulaFormatting() {
        var ev = entry("rules.md", List.of(), """
                - 短期项目：收取项目实际投入的 5%，单笔最低 5 元，最高 50 元。
                - 长期项目：收取项目实际投入的 30%，单笔最低 5 元，最高 100 元。
                """);
        String question = "我这次长期项目实际投入600元，应收多少？";
        String text = "实际投入600元的项目按长期项目收费标准计算为600×30%=180元，但受单笔最高100元限制，实际收费为100元。";
        for (boolean strict : List.of(true, false)) {
            for (String formula : List.of("600×30%=180元", "600 元 * 30% = 180 元")) {
                var check = NumericEvidenceVerifier.verify(text.replace("600×30%=180元", formula),
                        ev, question, "长期项目收费", strict);
                assertTrue(check.needsSemanticConfirmation(), check.toString());
            }
            for (String wrong : List.of(text.replace("180元", "50元"), text.replace("180元", "179元"),
                    text.replace("600×", "700×"), text.replace("600元", "600天"),
                    text + "附加收费999元。", "长期项目单笔最高600元。")) {
                var check = NumericEvidenceVerifier.verify(wrong, ev, question, "长期项目收费", strict);
                assertEquals(NumericEvidenceVerifier.Status.REJECTED, check.status(), wrong);
            }
        }
    }

    @Test
    void directedSubtractionRejectsReversedOrderEvenWhenWrongResultAppearsInEvidenceAndHandlesEqualityForms() {
        var evPrices = entry("pricing.md", List.of("收费说明"),
                "基础日费 40 元，加急日费 60 元，满减优惠 20 元，其他附加费 10 元。");
        String qPrices = "基础日费与加急日费相差多少元？";

        // Directed subtraction with reversed operands MUST fail even though 20 exists in evidence (and even with 差价 cue)
        for (String badSub : List.of(
                "基础日费 40 元，加急日费 60 元，40-60=20。",
                "基础日费 40 元，加急日费 60 元，40 - 60 = 20 元。",
                "基础日费 40 元，加急日费 60 元，40元减去60元等于20元。",
                "基础日费 40 元，加急日费 60 元，40减60为20元。",
                "基础日费 40 元，加急日费 60 元，40-60=20，差价 20 元。",
                "基础日费 40 元，加急日费 60 元，40 - 60 = -10 元。")) {
            assertBoth(false, badSub, List.of(evPrices), qPrices, "invalid_equation:");
        }

        // Valid directed subtraction (both positive and signed negative) and natural-language symmetric difference pass
        assertBoth(true, "基础日费 40 元，加急日费 60 元，60 - 40 = 20 元。", List.of(evPrices), qPrices, null);
        assertBoth(true, "基础日费 40 元，加急日费 60 元，60元减去40元等于20元。", List.of(evPrices), qPrices, null);
        assertBoth(true, "基础日费 40 元，加急日费 60 元，40 - 60 = -20 元。", List.of(evPrices), qPrices, null);
        assertBoth(true, "基础日费 40 元，加急日费 60 元，两者差价 20 元。", List.of(evPrices), qPrices, null);

        // Wrong multiplication/percentage results MUST fail even when the wrong result (120 / 5) appears in evidence,
        // across "=", "等于", and "计算为".
        var evRental = entry("rental.md", List.of("设备租赁"),
                "设备租赁日费 40 元，单次封顶 120 元。");
        for (String badMul : List.of(
                "租用设备 4 天，按日费 40 元计算 40×4=120 元。",
                "租用设备 4 天，按日费 40 元计算 40×4等于120元。",
                "租用设备 4 天，40 乘以 4 等于 120 元。",
                "租用设备 4 天，40元×4天=120元。")) {
            assertBoth(false, badMul, List.of(evRental), "租用设备4天需要多少费用？", "invalid_equation:120");
        }

        var evPct = entry("delay.md", List.of("赔付规则"),
                "延迟发货赔付为订单实付金额的 5%，单笔最低 5 元、最高 50 元。");
        for (String badPct : List.of(
                "订单实付 80 元按 5% 计算为 5 元。",
                "订单实付 80 元，80×5%=5元。",
                "订单实付 80 元，80×5%等于5元。")) {
            assertBoth(false, badPct, List.of(evPct), "订单金额80元延迟发货赔付多少？", "invalid_equation:5");
        }
        assertBoth(true, "订单实付 80 元按 5% 计算为 4 元，低于单笔最低 5 元，实际赔付 5 元。",
                List.of(evPct), "订单金额80元延迟发货赔付多少？", null);
    }

    @Test
    void isoDatesRangesAndUnaryNegativeSignsAreNotMisparsedAsInvalidEquations() {
        // 1) ISO dates and year-months next to "=" or "等于" must never be parsed as subtraction
        var evDate = entry("schedule.md", List.of("排期"),
                "项目生效日期：2026-06-01，结算月份：2026-06。");
        assertBoth(true, "项目生效日期 2026-06-01 等于 2026年6月1日。", List.of(evDate), "项目何时生效？", null);
        assertBoth(true, "项目生效日期 2026-06-01 = 6月1日。", List.of(evDate), "项目何时生效？", null);
        assertBoth(true, "结算月份 2026-06 等于 2026年6月。", List.of(evDate), "结算月份是什么？", null);

        // 2) Numeric ranges (1-3天=100元, 第1-3天等于100元, 3-5天为100元, 1-3天等于24-72小时, 范围10-20=15)
        var evRange = entry("tier_fee.md", List.of("阶梯费用"),
                "阶梯标准：第 1-3 天收费 100 元（对应 24-72 小时），第 3-5 天收费 100 元，范围 10-20 档基准 15 元。");
        assertBoth(true, "阶梯标准中第 1-3 天等于 100 元。", List.of(evRange), "1-3天怎么收费？", null);
        assertBoth(true, "阶梯标准中 1-3天=100元。", List.of(evRange), "1-3天怎么收费？", null);
        assertBoth(true, "阶梯标准中 3-5天为100元。", List.of(evRange), "3-5天怎么收费？", null);
        assertBoth(true, "阶梯标准中 1-3天等于24-72小时。", List.of(evRange), "1-3天是多少小时？", null);
        assertBoth(true, "阶梯标准中范围 10-20 = 15 元。", List.of(evRange), "范围10-20基准多少？", null);

        // 3) Unary negative signs (left operand, standalone negative, and negative result without leaking positive sign)
        var evNeg = entry("adjust.md", List.of("调账"),
                "原金额 40 元，参考金额 60 元，账户余额 100 元，调整 -20 元后实收 80 元。");
        assertBoth(true, "按调账规则 -40 + 60 = 20 元。", List.of(evNeg), "计算调账差额", null);
        assertBoth(true, "账户余额 100 元，调整 -20 元等于 80 元。", List.of(evNeg), "调整后实收多少？", null);
        assertBoth(false, "按调账规则 -40 + 60 = 100 元。", List.of(evNeg), "计算调账差额", "invalid_equation:100");

        var evNo20 = entry("only_40_60.md", List.of("对比"), "原值 40 元，新值 60 元。");
        assertBoth(true, "原值 40 元与新值 60 元相减 40 - 60 = -20 元。", List.of(evNo20), "原值减新值多少？", null);
        assertBoth(false, "原值 40 元与新值 60 元相减 40 - 60 = -20 元，另收 20 元。", List.of(evNo20), "原值减新值多少？",
                "unsupported_number:20");
    }
}
