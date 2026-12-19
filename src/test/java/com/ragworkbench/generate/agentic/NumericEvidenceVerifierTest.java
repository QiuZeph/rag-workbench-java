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
}
