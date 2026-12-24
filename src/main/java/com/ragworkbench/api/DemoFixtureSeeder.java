package com.ragworkbench.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.*;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.storage.cache.DistributedLock;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.object.ObjectStore;
import com.ragworkbench.storage.repo.Repository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Component
public class DemoFixtureSeeder {
    private static final long CREATED = 1796342400000L;

    // Default industrial test fixtures (preserved 100% for existing unit/CI regression tests)
    private static final String MAINTENANCE = "demo-maintenance";
    private static final String SPECIFICATION = "demo-specification";
    private static final String SHAFT = "变频器过热时，应先确认风扇运行，再检查进风口和过滤器是否堵塞。过滤器积灰时应断电清理，清洁后恢复供电并观察温升。";
    private static final String SHUTDOWN = "检修前，断开主电源并加锁挂牌。等待直流母线电压降至 25 V 以下，再接触端子。";
    private static final String CHART = """
            | Model | Rated power | Inspection interval |
            | --- | --- | --- |
            | VX-204A | 5.5 kW | 90 days |
            | VX-204B | 7.5 kW | 60 days |
            | VX-204C | 11 kW | 30 days |""";

    // E-commerce showcase fixtures (--rag.demo-profile=ecommerce)
    public static final String ECOM_AFTERSALE = "demo-ecom-aftersale";
    public static final String ECOM_COMMISSION = "demo-ecom-commission";
    public static final String ECOM_SETTLEMENT = "demo-ecom-settlement";
    public static final String ECOM_PROMOTION = "demo-ecom-promotion";
    public static final String ECOM_LOGISTICS = "demo-ecom-logistics";
    public static final String ECOM_AD_REVIEW = "demo-ecom-ad-review";
    public static final String ECOM_COUPON_REVIEW = "demo-ecom-coupon-review";
    public static final String ECOM_SUPPLIER_PARSED = "demo-ecom-supplier-parsed";
    public static final String ECOM_AFTERSALE_V1 = "demo-ecom-aftersale-v1";
    public static final String ECOM_COMMISSION_V1 = "demo-ecom-commission-v1";

    private static final String ECOM_RETURN = "常规实物商品支持七天无理由退货（签收后 7 天内申请），退回商品须保持完好且不影响二次销售。生鲜食品、定制商品及拆封后易影响人身安全或生命健康的商品不适用该规则。";
    private static final String ECOM_FREIGHT = "已投保退货运费险的订单在退货退款完成后，系统将在 72 小时内自动赔付首重运费，单笔最高赔付 12 元。若因商品质量问题或错发漏发导致退货，全部退货运费由商家承担，不占用运费险额度。";
    private static final String ECOM_SLA_NORMAL = "日常期间，商家须在买家提交退货退款申请后 48 小时内完成审核，逾期未处理系统将自动同意退货。商家延迟发货按订单实付金额的 5% 进行赔付，单笔最低 5 元、最高 50 元。";
    private static final String ECOM_SLA_PROMO = "618 及双十一大促期间，退货退款商家审核时效由日常 48 小时临时延长至 72 小时，与日常条款并存时以大促公告为准。大促期间延迟发货赔付比例维持 5% 不变，单笔最高赔付上限提升至 100 元。";
    private static final String ECOM_SETTLE_CYCLE = "普通店铺采用 T+7 滚动结算周期，消费者确认收货满 7 天且无进行中售后维权后货款自动划转至可提现账户。品牌旗舰店可申请 T+3 极速回款，单日提现免手续费额度为 50 万元。";
    private static final String ECOM_SETTLE_RECONCILE = "平台于每月 5 日前出具上月技术服务费结算单与明细账单，商家须在 10 个工作日内完成财务核对并确认开票。对账存在差异时可通过商家后台提交财务复核工单。";
    private static final String ECOM_PROMO_PRICE = "参与 618 及双十一大促的商品须通过近 30 天最低成交价校验，且默认开通 15 天价格保护服务。价保期内如商家主动降价，系统将按订单实付差额自动向消费者退差价。";
    private static final String ECOM_PROMO_STACK = "大促跨店满减默认门槛为每满 300 元减 50 元，可与店铺优惠券、商品直降并行叠加。优惠计算顺序为先扣商品直降，再算跨店满减，最后核销店铺优惠券与红包。";
    private static final String ECOM_LOGISTICS_FAKE = "商家点击发货后超过 24 小时仍无真实物流揽收轨迹或上传空包单号即判定为虚假发货，按订单实付金额的 10% 向买家赔付（单笔最低 10 元、最高 100 元）。";
    private static final String ECOM_LOGISTICS_DAMAGE = "包裹运输途中发生丢件、破损或少件时，客服核实物流凭证后须在 48 小时内启动平台先行赔付。生鲜冷链商品因断链导致变质拒签的，按订单全额退款处理并由承运商追偿。";
    private static final String ECOM_CHART = """
            | Code | 类目 | 技术服务费率 | 发货时效 |
            | --- | --- | --- | --- |
            | EC-3C | 数码家电 | 2.5% | 24 小时 |
            | EC-HOME | 家居百货 | 4.0% | 48 小时 |
            | EC-APPAREL | 服饰鞋包 | 5.0% | 48 小时 |
            | EC-FRESH | 生鲜食品 | 3.0% | 12 小时 |""";
    private static final String ECOM_DEPOSIT_CHART = """
            | Code | 类目 | 类目保证金 | 年费返还达标线 |
            | --- | --- | --- | --- |
            | EC-3C | 数码家电 | 50000 元 | 月销满 50 万元返 50% |
            | EC-HOME | 家居百货 | 30000 元 | 月销满 30 万元返 50% |
            | EC-APPAREL | 服饰鞋包 | 30000 元 | 月销满 30 万元返 50% |
            | EC-FRESH | 生鲜食品 | 50000 元 | 需冷链仓储资质认证 |""";
    private static final String ECOM_COMMISSION_NOTES = "新入驻商家自开店之日起前 90 天内，首月技术服务费享受 50% 减免扶持。大促预售商品须在消费者支付尾款后 72 小时内完成发货，不适用日常 24 小时或 48 小时延迟发货赔付考核。";

    private final Repository repository;
    private final DocStoreConnection store;
    private final ObjectStore objects;
    private final EmbeddingClient embed;
    private final ObjectMapper json;
    private final DistributedLock lock;
    private final String demoProfile;

    public DemoFixtureSeeder(Repository repository, DocStoreConnection store, ObjectStore objects,
                             EmbeddingClient embed, ObjectMapper json, DistributedLock lock) {
        this(repository, store, objects, embed, json, lock, "industrial");
    }

    @Autowired
    public DemoFixtureSeeder(Repository repository, DocStoreConnection store, ObjectStore objects,
                             EmbeddingClient embed, ObjectMapper json, DistributedLock lock,
                             @Value("${rag.demo-profile:industrial}") String demoProfile) {
        this.repository = repository;
        this.store = store;
        this.objects = objects;
        this.embed = embed;
        this.json = json;
        this.lock = lock;
        this.demoProfile = demoProfile == null || demoProfile.isBlank() ? "industrial" : demoProfile.strip();
    }

    private boolean isEcommerceProfile() {
        return "ecommerce".equalsIgnoreCase(demoProfile);
    }

    public void seed() {
        lock.runWithLock("seed-demo", () -> {
            try {
                if (isEcommerceProfile()) {
                    seedEcommerceProfile();
                } else {
                    seedIndustrialProfile();
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Unable to seed demo fixtures", e);
            }
        });
    }

    private void seedIndustrialProfile() throws IOException {
        seedDocuments();
        var terms = List.of(new GlossaryTerm("demo-vfd", "变频器", List.of("变频模块", "VFD", "变频驱动"),
                        "通过调节供电频率控制交流电机转速的设备。", List.of("电机", "风扇", "控制柜"),
                        "设备维护", "检查变频器散热风扇。", null),
                new GlossaryTerm("demo-loto", "加锁挂牌", List.of("LOTO", "上锁挂牌"),
                        "隔离能量源后上锁并标识，防止意外送电。", List.of("断电", "检修"), "设备维护", null, null));
        var present = repository.terms().stream().map(GlossaryTerm::id).toList();
        terms.stream().filter(term -> !present.contains(term.id())).forEach(repository::saveTerm);
        if (repository.report("demo-report").isEmpty()) {
            try (var report = new ClassPathResource("demo/report.json").getInputStream()) {
                repository.saveReport(json.readValue(report, EvalReportDetail.class));
            }
        }
    }

    private void seedEcommerceProfile() throws IOException {
        if (needsSeed(ECOM_AFTERSALE)) {
            String docText = "# 平台售后服务与退换货规范\n\n## 七天无理由退货\n" + ECOM_RETURN
                    + "\n\n## 运费险与退货运费\n" + ECOM_FREIGHT
                    + "\n\n## 日常售后审核时效\n" + ECOM_SLA_NORMAL
                    + "\n\n## 大促豁免与冲突条款\n" + ECOM_SLA_PROMO + "\n";
            String name = "平台售后服务与退换货规范.md";
            var type = PipelineType.POLICY_CLAUSE;
            String parentContent = String.join("\n", ECOM_RETURN, ECOM_FREIGHT, ECOM_SLA_NORMAL, ECOM_SLA_PROMO);
            var chunks = List.of(
                    chunk("demo-ecom-aftersale-parent", ECOM_AFTERSALE, name, 1024, parentContent,
                            List.of("平台售后服务与退换货规范"), null, type, "markdown-tree"),
                    chunk("demo-ecom-return", ECOM_AFTERSALE, name, 2048, ECOM_RETURN,
                            List.of("平台售后服务与退换货规范", "七天无理由退货"), "demo-ecom-aftersale-parent", type, "markdown-tree"),
                    chunk("demo-ecom-freight", ECOM_AFTERSALE, name, 3072, ECOM_FREIGHT,
                            List.of("平台售后服务与退换货规范", "运费险与退货运费"), "demo-ecom-aftersale-parent", type, "markdown-tree"),
                    chunk("demo-ecom-sla-normal", ECOM_AFTERSALE, name, 4096, ECOM_SLA_NORMAL,
                            List.of("平台售后服务与退换货规范", "日常售后审核时效"), "demo-ecom-aftersale-parent", type, "markdown-tree"),
                    chunk("demo-ecom-sla-promo", ECOM_AFTERSALE, name, 5120, ECOM_SLA_PROMO,
                            List.of("平台售后服务与退换货规范", "大促豁免与冲突条款"), "demo-ecom-aftersale-parent", type, "markdown-tree"));
            save(ECOM_AFTERSALE, name, "md", docText.getBytes(StandardCharsets.UTF_8), type, "markdown-tree", null, chunks,
                    "general", List.of("all"),
                    "规范平台七天无理由退货、运费险自动理赔、日常 48 小时与大促 72 小时退货审核时效冲突及延迟发货赔付标准。",
                    List.of("七天无理由", "运费险", "审核时效", "延迟发货赔付"));
        }
        if (needsSeed(ECOM_COMMISSION)) {
            String name = "电商类目佣金与履约时效表.pdf";
            var type = PipelineType.TABLE_KV;
            var mainPositions = List.of(
                    new ChunkPosition(1, List.of(44.0, 551.3, 101.9, 215.9), List.of(595.28, 841.89)),
                    new ChunkPosition(2, List.of(44.0, 551.3, 67.9, 181.9), List.of(595.28, 841.89)));
            var depositPositions = List.of(
                    new ChunkPosition(2, List.of(44.0, 551.3, 211.9, 377.9), List.of(595.28, 841.89)));
            var notesPositions = List.of(
                    new ChunkPosition(2, List.of(44.0, 551.3, 409.9, 503.9), List.of(595.28, 841.89)));
            var mainTable = new ChunkItem("demo-ecom-commission-table", ECOM_COMMISSION, name, 1024, ChunkKind.TABLE, ECOM_CHART,
                    "电商类目 佣金 技术服务费率 发货时效 履约时效 EC-3C 数码家电 EC-HOME 家居百货 EC-APPAREL 服饰鞋包 EC-FRESH 生鲜食品\n" + ECOM_CHART,
                    null, mainPositions, List.of("电商类目佣金与履约时效表", "主营类目费率与发货时效"),
                    null, ECOM_CHART.length(), 1, false,
                    new ChunkMeta("pdfjs-native", type, null, 5, List.of(1, 2), true, null, null, null, null));
            var depositTable = new ChunkItem("demo-ecom-commission-deposit", ECOM_COMMISSION, name, 2048, ChunkKind.TABLE, ECOM_DEPOSIT_CHART,
                    "类目保证金 年费返还 店铺押金 EC-3C 数码家电 EC-HOME 家居百货 EC-APPAREL 服饰鞋包 EC-FRESH 生鲜食品\n" + ECOM_DEPOSIT_CHART,
                    null, depositPositions, List.of("电商类目佣金与履约时效表", "类目保证金与年费返还标准"),
                    null, ECOM_DEPOSIT_CHART.length(), 1, false,
                    new ChunkMeta("pdfjs-native", type, null, 5, List.of(2), false, null, null, null, null));
            var notesChunk = new ChunkItem("demo-ecom-commission-notes", ECOM_COMMISSION, name, 3072, ChunkKind.TEXT, ECOM_COMMISSION_NOTES,
                    "新商家入驻 佣金减免 首月减半 预售商品 尾款发货 72小时\n" + ECOM_COMMISSION_NOTES,
                    null, notesPositions, List.of("电商类目佣金与履约时效表", "新商扶持与大促预售补充条款"),
                    null, ECOM_COMMISSION_NOTES.length(), 1, false,
                    new ChunkMeta("pdfjs-native", type, null, null, List.of(2), false, null, null, null, null));
            save(ECOM_COMMISSION, name, "pdf", ecommerceDemoPdf(), type, "pdfjs-native", 2,
                    List.of(mainTable, depositTable, notesChunk),
                    "general", List.of("all"),
                    "汇总数码家电、家居百货、服饰鞋包、生鲜食品四大主营类目的技术服务费率、发货时效、保证金标准与新商减免规则。",
                    List.of("EC-3C", "佣金费率", "保证金", "发货时效"));
        }
        if (needsSeed(ECOM_SETTLEMENT)) {
            String docText = "# 商家结算与财务对账制度\n\n## 结算周期与账期\n" + ECOM_SETTLE_CYCLE
                    + "\n\n## 对账与开票规范\n" + ECOM_SETTLE_RECONCILE + "\n";
            String name = "商家结算与财务对账制度.md";
            var type = PipelineType.POLICY_CLAUSE;
            String parentContent = ECOM_SETTLE_CYCLE + "\n" + ECOM_SETTLE_RECONCILE;
            var chunks = List.of(
                    chunk("demo-ecom-settlement-parent", ECOM_SETTLEMENT, name, 1024, parentContent,
                            List.of("商家结算与财务对账制度"), null, type, "markdown-tree"),
                    chunk("demo-ecom-settle-cycle", ECOM_SETTLEMENT, name, 2048, ECOM_SETTLE_CYCLE,
                            List.of("商家结算与财务对账制度", "结算周期与账期"), "demo-ecom-settlement-parent", type, "markdown-tree"),
                    chunk("demo-ecom-settle-reconcile", ECOM_SETTLEMENT, name, 3072, ECOM_SETTLE_RECONCILE,
                            List.of("商家结算与财务对账制度", "对账与开票规范"), "demo-ecom-settlement-parent", type, "markdown-tree"));
            save(ECOM_SETTLEMENT, name, "md", docText.getBytes(StandardCharsets.UTF_8), type, "markdown-tree", null, chunks,
                    "finance", List.of("finance", "admin"),
                    "明确普通店铺 T+7 与品牌旗舰店 T+3 货款结算周期、免手续费提现额度及月度技术服务费对账开票规范（仅财务与管理员可查）。",
                    List.of("T+7结算", "财务对账", "账期", "权限隔离"));
        }
        if (needsSeed(ECOM_PROMOTION)) {
            String docText = "# 大促活动报名与价格保护规则\n\n## 价格校验与价保服务\n" + ECOM_PROMO_PRICE
                    + "\n\n## 跨店满减与优惠叠加\n" + ECOM_PROMO_STACK + "\n";
            String name = "大促活动报名与价格保护规则.md";
            var type = PipelineType.POLICY_CLAUSE;
            String parentContent = ECOM_PROMO_PRICE + "\n" + ECOM_PROMO_STACK;
            var chunks = List.of(
                    chunk("demo-ecom-promo-parent", ECOM_PROMOTION, name, 1024, parentContent,
                            List.of("大促活动报名与价格保护规则"), null, type, "markdown-tree"),
                    chunk("demo-ecom-promo-price", ECOM_PROMOTION, name, 2048, ECOM_PROMO_PRICE,
                            List.of("大促活动报名与价格保护规则", "价格校验与价保服务"), "demo-ecom-promo-parent", type, "markdown-tree"),
                    chunk("demo-ecom-promo-stack", ECOM_PROMOTION, name, 3072, ECOM_PROMO_STACK,
                            List.of("大促活动报名与价格保护规则", "跨店满减与优惠叠加"), "demo-ecom-promo-parent", type, "markdown-tree"));
            save(ECOM_PROMOTION, name, "md", docText.getBytes(StandardCharsets.UTF_8), type, "markdown-tree", null, chunks,
                    "general", List.of("all"),
                    "规范 618 与双十一大促近 30 天最低价校验、15 天价格保护自动退差及每满 300 减 50 跨店满减优惠叠加顺序。",
                    List.of("价格保护", "跨店满减", "最低价校验", "大促报名"));
        }
        if (needsSeed(ECOM_LOGISTICS)) {
            String docText = "# 仓储揽收与异常物流赔付SOP\n\n## 虚假发货判定与赔付\n" + ECOM_LOGISTICS_FAKE
                    + "\n\n## 丢件破损与冷链先行赔付\n" + ECOM_LOGISTICS_DAMAGE + "\n";
            String name = "仓储揽收与异常物流赔付SOP.md";
            var type = PipelineType.GENERAL_SECTION;
            String parentContent = ECOM_LOGISTICS_FAKE + "\n" + ECOM_LOGISTICS_DAMAGE;
            var chunks = List.of(
                    chunk("demo-ecom-logistics-parent", ECOM_LOGISTICS, name, 1024, parentContent,
                            List.of("仓储揽收与异常物流赔付SOP"), null, type, "markdown-tree"),
                    chunk("demo-ecom-logistics-fake", ECOM_LOGISTICS, name, 2048, ECOM_LOGISTICS_FAKE,
                            List.of("仓储揽收与异常物流赔付SOP", "虚假发货判定与赔付"), "demo-ecom-logistics-parent", type, "markdown-tree"),
                    chunk("demo-ecom-logistics-damage", ECOM_LOGISTICS, name, 3072, ECOM_LOGISTICS_DAMAGE,
                            List.of("仓储揽收与异常物流赔付SOP", "丢件破损与冷链先行赔付"), "demo-ecom-logistics-parent", type, "markdown-tree"));
            save(ECOM_LOGISTICS, name, "md", docText.getBytes(StandardCharsets.UTF_8), type, "markdown-tree", null, chunks,
                    "ops", List.of("ops", "admin"),
                    "定义 24 小时无揽收虚假发货赔付比例、运输丢件破损 48 小时先行赔付流程及生鲜冷链断链拒签退款标准（运维与管理员可查）。",
                    List.of("虚假发货", "先行赔付", "冷链履约", "仓储SOP"));
        }

        // Lifecycle showcase docs (reviewing / parsed / archived) — visible in DocsPage & ReviewPage, not indexed for chat
        if (needsSeed(ECOM_AD_REVIEW)) {
            String name = "直播带货合规与违禁词审核指引.pdf";
            var type = PipelineType.SCAN_OCR;
            var p1 = List.of(new ChunkPosition(1, List.of(44.0, 551.3, 103.9, 177.9), List.of(595.28, 841.89)));
            var p2 = List.of(new ChunkPosition(1, List.of(44.0, 551.3, 203.9, 283.9), List.of(595.28, 841.89)));
            var p3 = List.of(new ChunkPosition(2, List.of(44.0, 551.3, 69.9, 143.9), List.of(595.28, 841.89)));
            var c1 = new ChunkItem("demo-ecom-ad-c1", ECOM_AD_REVIEW, name, 1024, ChunkKind.TEXT,
                    "直播间宣传严禁使用“全网最低价”“第一品牌”“100% 根治”等绝对化违禁词，违者单场扣除违规分 6 分并限流 24 小时。",
                    "直播带货 违禁词 绝对化用语 扣分限流", null, p1, List.of("直播带货合规指引", "绝对化违禁词红线"),
                    null, 62, 1, false, new ChunkMeta("vlm-ocr", type, null, null, List.of(1), false, null, null, null, false));
            var c2 = new ChunkItem("demo-ecom-ad-c2", ECOM_AD_REVIEW, name, 2048, ChunkKind.TEXT,
                    "保健食品及美妆功效宣称须在画面显著位置展示备案编号与检测报告摘要，OCR 识别到小号备案数字置信度偏低，请法务人工核对。",
                    "保健食品 美妆功效 备案编号 人工核对", null, p2, List.of("直播带货合规指引", "资质备案公示"),
                    null, 65, 1, true, new ChunkMeta("vlm-ocr", type, null, null, List.of(1), false, null, null, null, true)
                            .withQuality(List.of("LOW_OCR_CONF"), "review"));
            var c3 = new ChunkItem("demo-ecom-ad-c3", ECOM_AD_REVIEW, name, 3072, ChunkKind.TEXT,
                    "达人带货出现虚假夸大宣传引发群体投诉时，品牌商家与 MCN 机构承担连带退一赔三责任，并须在 12 小时内下架问题切片。",
                    "达人带货 虚假宣传 退一赔三 连带责任", null, p3, List.of("直播带货合规指引", "连带赔付与下架时效"),
                    null, 64, 1, false, new ChunkMeta("vlm-ocr", type, null, null, List.of(2), false, null, null, null, false));
            var issue = new QualityIssue("issue-ecom-ad-1", "LOW_OCR_CONF", QualitySeverity.REVIEW, ECOM_AD_REVIEW, 1,
                    null, "demo-ecom-ad-c2", 1, List.of(44.0, 551.3, 203.9, 283.9),
                    "扫描件第 1 页资质备案条款 OCR 置信度低于阈值（0.74 < 0.85），且法务文档触发强制人工审核。",
                    "0.74", "0.85", "请在左侧原页 PDF 对照核验数字与条款后点击“确认无误”。", QualityIssue.STATUS_OPEN);
            var report = new DocumentQualityReport(ECOM_AD_REVIEW, 1, "vlm-ocr", "pdf",
                    DocumentQualityReport.STATUS_REVIEW_REQUIRED, 0, 1, 0, 1, List.of(issue), CREATED,
                    "检测到 1 项扫描识别置信度待复核项，已拦截等待法务人工确认。");
            saveLifecycleDoc(ECOM_AD_REVIEW, name, "pdf", ecommerceAdReviewPdf(), DocumentStatus.REVIEWING, type, "vlm-ocr", 2,
                    List.of(c1, c2, c3), "legal", List.of("legal", "admin"), ReviewMode.MANUAL, report, 1,
                    "规定直播间违禁词红线、保健美妆资质公示及虚假宣传连带赔付细则（法务强制人工审核，当前 1 处 OCR 待复核）。",
                    List.of("直播合规", "违禁词", "法务审核", "OCR复核"));
        }
        if (needsSeed(ECOM_COUPON_REVIEW)) {
            String name = "2026年Q3跨店满减补贴核算表.pdf";
            var type = PipelineType.TABLE_KV;
            var p1 = List.of(new ChunkPosition(1, List.of(44.0, 551.3, 103.9, 217.9), List.of(595.28, 841.89)));
            var p2 = List.of(new ChunkPosition(1, List.of(44.0, 551.3, 249.9, 323.9), List.of(595.28, 841.89)));
            var p3 = List.of(new ChunkPosition(2, List.of(44.0, 551.3, 69.9, 143.9), List.of(595.28, 841.89)));
            var c1 = new ChunkItem("demo-ecom-coupon-c1", ECOM_COUPON_REVIEW, name, 1024, ChunkKind.TABLE,
                    "| 档位 | 满减门槛 | 平台出资 | 商家出资 |\n| --- | --- | --- | --- |\n| 常规档 | 满 300 减 50 | 40% | 60% |\n| 百亿补贴 | 满 500 减 100 | 55% | 45% |",
                    "跨店满减 平台出资 商家出资 补贴分摊比例", null, p1, List.of("Q3 满减补贴核算表", "分摊比例"),
                    null, 118, 1, true, new ChunkMeta("pdfjs-native", type, null, 4, List.of(1), false, null, null, null, null)
                            .withQuality(List.of("MERGED_CELL_REVIEW"), "review"));
            var c2 = new ChunkItem("demo-ecom-coupon-c2", ECOM_COUPON_REVIEW, name, 2048, ChunkKind.TEXT,
                    "跨店拆单退款时，平台补贴金额按各子订单原价占比等比例回退，优惠券核销后部分退款不退还已使用店铺券。",
                    "拆单退款 补贴回退 优惠券核销", null, p2, List.of("Q3 满减补贴核算表", "退款分摊口径"),
                    null, 54, 1, false, new ChunkMeta("pdfjs-native", type, null, null, List.of(1), false, null, null, null, null));
            var c3 = new ChunkItem("demo-ecom-coupon-c3", ECOM_COUPON_REVIEW, name, 3072, ChunkKind.TEXT,
                    "单月平台补贴结算金额超过 20 万元的重点商户，须经财务二级复核确认后计入次月技术服务费抵扣账单。",
                    "平台补贴 财务复核 抵扣账单", null, p3, List.of("Q3 满减补贴核算表", "大额补贴审批"),
                    null, 52, 1, false, new ChunkMeta("pdfjs-native", type, null, null, List.of(2), false, null, null, null, null));
            var issue = new QualityIssue("issue-ecom-coupon-1", "MERGED_CELL_REVIEW", QualitySeverity.REVIEW, ECOM_COUPON_REVIEW, 1,
                    null, "demo-ecom-coupon-c1", 1, List.of(44.0, 551.3, 103.9, 217.9),
                    "检测到合并单元格自动填充（平台出资 / 商家出资分摊列），涉及金额比例请财务人工确认后再发布入库。",
                    "merged=2", "0", "对照原页表格核对 40%/60% 与 55%/45% 分摊比例无误后点击“确认无误”。", QualityIssue.STATUS_OPEN);
            var report = new DocumentQualityReport(ECOM_COUPON_REVIEW, 1, "pdfjs-native", "pdf",
                    DocumentQualityReport.STATUS_REVIEW_REQUIRED, 0, 1, 0, 1, List.of(issue), CREATED,
                    "检测到 1 处财务分摊表合并单元格待复核，已进入人工审核队列。");
            saveLifecycleDoc(ECOM_COUPON_REVIEW, name, "pdf", ecommerceCouponReviewPdf(), DocumentStatus.REVIEWING, type, "pdfjs-native", 2,
                    List.of(c1, c2, c3), "finance", List.of("finance", "admin"), ReviewMode.ON_RISK, report, 1,
                    "核算 2026 Q3 跨店满减平台与商家出资分摊比例及拆单退款回退口径（含 1 项合并单元格待财务复核）。",
                    List.of("补贴核算", "分摊比例", "财务复核", "表格质检"));
        }
        if (needsSeed(ECOM_SUPPLIER_PARSED)) {
            String name = "供应商入驻资质与质检抽检标准.docx";
            String docText = "# 供应商入驻资质与质检抽检标准\n\n## 准入资质清单\n入驻供应商须提供有效营业执照、品牌授权链路及近一年第三方权威质检报告。\n\n## 飞行抽检与清退机制\n平台每季度对重点类目开展神秘买家盲测抽检，关键指标不合格率超 3% 立即下架整改。\n";
            var type = PipelineType.GENERAL_SECTION;
            var chunks = List.of(
                    chunk("demo-ecom-supplier-parent", ECOM_SUPPLIER_PARSED, name, 1024, docText,
                            List.of("供应商入驻资质与质检抽检标准"), null, type, "docx-poi"),
                    chunk("demo-ecom-supplier-c1", ECOM_SUPPLIER_PARSED, name, 2048,
                            "入驻供应商须提供有效营业执照、完整品牌授权链路及近一年 CMA/CNAS 第三方质检报告。",
                            List.of("供应商入驻资质与质检抽检标准", "准入资质清单"), "demo-ecom-supplier-parent", type, "docx-poi"),
                    chunk("demo-ecom-supplier-c2", ECOM_SUPPLIER_PARSED, name, 3072,
                            "平台每季度对重点类目开展神秘买家盲测抽检，批次不合格率超过 3% 触发商品下架与保证金扣罚。",
                            List.of("供应商入驻资质与质检抽检标准", "飞行抽检与清退机制"), "demo-ecom-supplier-parent", type, "docx-poi"));
            saveLifecycleDoc(ECOM_SUPPLIER_PARSED, name, "docx", docText.getBytes(StandardCharsets.UTF_8), DocumentStatus.PARSED,
                    type, "docx-poi", null, chunks, "ops", List.of("ops", "admin"), ReviewMode.ON_RISK, null, 1,
                    "规范供应商营业执照、品牌授权链路与季度盲测抽检清退机制（已完成版面切分，等待审核入库）。",
                    List.of("供应商准入", "质检抽检", "清退机制"));
        }
        if (needsSeed(ECOM_AFTERSALE_V1)) {
            String name = "平台售后服务与退换货规范（2025旧版）.md";
            String oldText = "# 平台售后服务与退换货规范（2025旧版）\n\n旧版延迟发货最高赔付上限为 30 元，已由 2026 新版条款替代并归档。\n";
            var type = PipelineType.POLICY_CLAUSE;
            var chunks = List.of(
                    chunk("demo-ecom-aftersale-v1-c1", ECOM_AFTERSALE_V1, name, 1024,
                            "2025 旧版规定延迟发货单笔最高赔付 30 元，大促审核时效未单列豁免条款。",
                            List.of("平台售后服务与退换货规范（2025旧版）", "历史版本存档"), null, type, "markdown-tree"),
                    chunk("demo-ecom-aftersale-v1-c2", ECOM_AFTERSALE_V1, name, 2048,
                            "该历史版本已于 2026 新版发布后原子归档，仅保留审计追溯，不参与在线知识问答检索。",
                            List.of("平台售后服务与退换货规范（2025旧版）", "归档说明"), null, type, "markdown-tree"));
            saveLifecycleDoc(ECOM_AFTERSALE_V1, name, "md", oldText.getBytes(StandardCharsets.UTF_8), DocumentStatus.ARCHIVED,
                    type, "markdown-tree", null, chunks, "general", List.of("all"), ReviewMode.ON_RISK, null, 1,
                    "2025 年度历史售后规范归档版本，新版本生效后已原子下线检索，防止旧条款污染回答。",
                    List.of("历史归档", "版本隔离", "售后旧版"));
        }
        if (needsSeed(ECOM_COMMISSION_V1)) {
            String name = "2025电商类目费率与保证金表（旧版）.pdf";
            var type = PipelineType.TABLE_KV;
            var chunks = List.of(
                    new ChunkItem("demo-ecom-commission-v1-c1", ECOM_COMMISSION_V1, name, 1024, ChunkKind.TABLE,
                            "| Code | 类目 | 2025旧费率 | 发货时效 |\n| --- | --- | --- | --- |\n| EC-3C | 数码家电 | 3.0% | 48 小时 |",
                            "2025 旧版电商类目费率归档", null,
                            List.of(new ChunkPosition(1, List.of(44.0, 551.3, 101.9, 215.9), List.of(595.28, 841.89))),
                            List.of("2025 电商类目费率表（旧版）", "历史费率"), null, 88, 1, false,
                            new ChunkMeta("pdfjs-native", type, null, 2, List.of(1), false, null, null, null, null)),
                    new ChunkItem("demo-ecom-commission-v1-c2", ECOM_COMMISSION_V1, name, 2048, ChunkKind.TEXT,
                            "2025 年度旧版费率表已随 2026 新版表生效而自动归档，历史数字不再参与当前检索问答。",
                            "2025 旧版费率归档说明", null, List.of(),
                            List.of("2025 电商类目费率表（旧版）", "归档说明"), null, 45, 1, false,
                            new ChunkMeta("pdfjs-native", type, null, null, List.of(1), false, null, null, null, null)));
            saveLifecycleDoc(ECOM_COMMISSION_V1, name, "pdf", ecommerceDemoPdf(), DocumentStatus.ARCHIVED,
                    type, "pdfjs-native", 2, chunks, "general", List.of("all"), ReviewMode.ON_RISK, null, 1,
                    "2025 年度历史类目佣金表归档副本，仅用于版本比对与审计留痕。",
                    List.of("历史费率", "已归档", "版本追溯"));
        }

        var terms = List.of(
                new GlossaryTerm("demo-ecom-term-commission", "技术服务费", List.of("类目佣金", "平台扣点", "佣金费率", "抽佣"),
                        "平台按商品所属主营类目与成交额向商家收取的平台服务费比例。", List.of("EC-3C", "费率", "类目"),
                        "电商运营", "查询数码家电类目的技术服务费率。", null),
                new GlossaryTerm("demo-ecom-term-freight", "运费险", List.of("退货运费险", "运费保障"),
                        "为退货退款订单提供首重运费赔付保障的增值服务，单笔上限 12 元。", List.of("退货", "理赔", "首重"),
                        "售后服务", "退货退款完成后运费险多久赔付？", null),
                new GlossaryTerm("demo-ecom-term-sla", "发货时效", List.of("履约时效", "揽收考核", "延迟发货"),
                        "消费者付款后商家需完成打包发货并产生有效物流揽收记录的最长时限。", List.of("24小时", "48小时", "赔付"),
                        "物流履约", "生鲜食品的发货时效要求是多少？", null),
                new GlossaryTerm("demo-ecom-term-settle", "T+7 结算", List.of("滚动账期", "货款结算", "回款周期"),
                        "买家确认收货满 7 天且无售后维权后，货款自动转入商家可提现账户的账期规则。", List.of("结算", "对账", "提现"),
                        "财务结算", "普通店铺的 T+7 结算规则是什么？", null),
                new GlossaryTerm("demo-ecom-term-price-protect", "价格保护", List.of("价保", "退差价", "买贵必赔"),
                        "大促活动商品签收或下单后 15 天内如发生降价，由系统自动向消费者退还实付差额的服务。", List.of("618", "双十一", "差价"),
                        "大促营销", "大促商品的价格保护周期是几天？", null),
                new GlossaryTerm("demo-ecom-term-cross-shop", "跨店满减", List.of("满减津贴", "平台满减", "大促叠加"),
                        "消费者跨不同店铺凑单达到门槛（如每满 300 减 50）即可享用的平台级满减优惠。", List.of("叠加顺序", "店铺券", "门槛"),
                        "大促营销", "跨店满减和店铺优惠券怎么叠加计算？", null),
                new GlossaryTerm("demo-ecom-term-fake-ship", "虚假发货", List.of("空包发货", "24小时无揽收", "异常单号"),
                        "商家上传物流单号超过 24 小时仍无真实揽收记录或使用虚假单号的违规履约行为。", List.of("赔付10%", "揽收轨迹", "违规"),
                        "物流履约", "虚假发货如何判定和赔付？", null),
                new GlossaryTerm("demo-ecom-term-advance-pay", "先行赔付", List.of("极速退款", "平台垫付", "破损直赔"),
                        "包裹丢件、破损或冷链断链时由平台在 48 小时内优先向买家赔付后再向责任方追偿的机制。", List.of("丢件", "冷链", "48小时"),
                        "售后服务", "运输途中丢件破损怎么申请先行赔付？", null),
                new GlossaryTerm("demo-ecom-term-deposit", "类目保证金", List.of("店铺押金", "消保保证金", "履约保证金"),
                        "商家入驻对应主营类目时按规定缴存、用于保障消费者权益与违约赔付的专项资金。", List.of("50000元", "30000元", "年费返还"),
                        "招商入驻", "数码家电和家居百货的类目保证金分别是多少？", null),
                new GlossaryTerm("demo-ecom-term-reconcile", "对账开票", List.of("结算单核对", "服务费发票", "差异复核"),
                        "平台每月 5 日前出具上月技术服务费明细账单，商家在 10 个工作日内核对并申请开票的流程。", List.of("每月5日", "复核工单", "财务"),
                        "财务结算", "商家技术服务费结算单每月什么时候出？", null));
        var present = repository.terms().stream().map(GlossaryTerm::id).toList();
        terms.stream().filter(term -> !present.contains(term.id())).forEach(repository::saveTerm);

        if (repository.report("live-benchmark-48q").isEmpty()) {
            try (var report = new ClassPathResource("demo/eval-live-48q-report.json").getInputStream()) {
                repository.saveReport(json.readValue(report, EvalReportDetail.class));
            }
        }
    }

    private void seedDocuments() throws IOException {
        if (needsSeed(MAINTENANCE)) {
            String manual = "# 变频器维护手册\n\n## 故障排查\n" + SHAFT + "\n\n## 安全检修\n" + SHUTDOWN + "\n";
            String name = "变频器维护手册.md";
            var type = PipelineType.GENERAL_SECTION;
            var chunks = List.of(
                    chunk("demo-maintenance-parent", MAINTENANCE, name, 1024, SHAFT + "\n" + SHUTDOWN,
                            List.of("变频器维护手册"), null, type, "markdown-tree"),
                    chunk("demo-thermal", MAINTENANCE, name, 2048, SHAFT,
                            List.of("变频器维护手册", "故障排查"), "demo-maintenance-parent", type, "markdown-tree"),
                    chunk("demo-isolation", MAINTENANCE, name, 3072, SHUTDOWN,
                            List.of("变频器维护手册", "安全检修"), "demo-maintenance-parent", type, "markdown-tree"));
            save(MAINTENANCE, name, "md", manual.getBytes(StandardCharsets.UTF_8), type, "markdown-tree", null, chunks,
                    null, null, null, null);
        }
        if (needsSeed(SPECIFICATION)) {
            String name = "VX-204 Drive Specifications.pdf";
            var type = PipelineType.TABLE_KV;
            var positions = List.of(new ChunkPosition(1, List.of(48.5, 299.25, 721.0, 753.75), List.of(595.28, 841.89)),
                    new ChunkPosition(2, List.of(52.25, 316.25, 34.75, 88.0), List.of(841.89, 595.28)));
            var table = new ChunkItem("demo-power-table", SPECIFICATION, name, 1024, ChunkKind.TABLE, CHART,
                    "VX-204 drive 额定功率 检查周期\n" + CHART, null, positions, List.of("VX-204", "Maintenance intervals"),
                    null, CHART.length(), 1, false,
                    new ChunkMeta("pdfjs-native", type, null, 4, List.of(1, 2), true, null, null, null, null));
            objects.putBytes(SPECIFICATION + "/assets/control-panel.png", panel(), "image/png");
            save(SPECIFICATION, name, "pdf", demoPdf(), type, "pdfjs-native", 2, List.of(table),
                    null, null, null, null);
        }
    }

    private boolean needsSeed(String id) {
        return repository.document(id).isEmpty() || repository.chunks(id).isEmpty();
    }

    private void save(String id, String name, String ext, byte[] bytes, PipelineType type, String parser,
                      Integer pageCount, List<ChunkItem> chunks, String department, List<String> accessRoles,
                      String docSummary, List<String> docKeywords) throws IOException {
        var object = objects.putBytes(id + "/original", bytes, ObjectStore.mimeFor(ext));
        var vectors = embed.embed(chunks.stream().map(ChunkItem::contentForEmbed).toList());
        var parentIds = chunks.stream().map(ChunkItem::parentId).filter(java.util.Objects::nonNull).toList();
        var indexed = new ArrayList<IndexedChunk>();
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            indexed.add(new IndexedChunk(chunk, vectors.get(i), department, accessRoles, !parentIds.contains(chunk.id())));
        }
        store.upsertChunks(indexed);
        var doc = new DocumentItem(id, name, ext, bytes.length, object.sha256(), 1, DocumentStatus.INDEXED, type,
                parser, type.value(), pageCount, chunks.size(), 0, null, department, accessRoles, CREATED, CREATED);
        if (docSummary != null) {
            doc = doc.withEnrichment(docSummary, docKeywords, "completed", null);
        }
        if (repository.document(id).isEmpty()) repository.insertDocument(doc);
        repository.saveDocument(doc, chunks, null, null);
    }

    private void saveLifecycleDoc(String id, String name, String ext, byte[] bytes, DocumentStatus status,
                                  PipelineType type, String parser, Integer pageCount, List<ChunkItem> chunks,
                                  String department, List<String> accessRoles, ReviewMode reviewMode,
                                  DocumentQualityReport qualityReport, int version,
                                  String docSummary, List<String> docKeywords) throws IOException {
        var object = objects.putBytes(id + "/original", bytes, ObjectStore.mimeFor(ext));
        int needsReviewCount = (int) chunks.stream().filter(ChunkItem::needsReview).count();
        String qualityKey = null;
        String qualityStatus = DocumentQualityReport.STATUS_PASSED;
        int issueCount = 0;
        if (qualityReport != null) {
            qualityKey = id + "/quality/v" + version + "-seed.json";
            objects.putBytes(qualityKey, json.writeValueAsBytes(qualityReport), "application/json");
            qualityStatus = qualityReport.overallStatus();
            issueCount = qualityReport.issues().size();
        }
        var doc = new DocumentItem(id, name, ext, bytes.length, object.sha256(), version, status, type,
                parser, type.value(), pageCount, chunks.size(), needsReviewCount, null, department, accessRoles, CREATED, CREATED)
                .withReviewAndArtifacts(reviewMode, qualityStatus, issueCount, null, null, null, null, qualityKey)
                .withEnrichment(docSummary, docKeywords, "completed", null);
        if (repository.document(id).isEmpty()) repository.insertDocument(doc);
        repository.saveDocument(doc, chunks, null, null);
    }

    private static ChunkItem chunk(String id, String docId, String name, int ordinal, String content, List<String> path,
                                   String parent, PipelineType type, String parser) {
        var meta = new ChunkMeta(parser, type, null, null, null, null, null, null, null, null);
        return new ChunkItem(id, docId, name, ordinal, ChunkKind.TEXT, content, String.join("\n", path) + "\n" + content,
                parent, List.of(), path, null, content.length(), 1, false, meta);
    }

    public static byte[] demoPdf() {
        var first = """
                (VX-204 drive maintenance)
                Tj
                0 -24 Td
                (Model | Rated power | Inspection interval)
                Tj
                0 -18 Td
                (VX-204A | 5.5 kW | 90 days)
                Tj
                """;
        var second = """
                (Model | Rated power | Inspection interval)
                Tj
                0 -18 Td
                (VX-204B | 7.5 kW | 60 days)
                Tj
                0 -18 Td
                (VX-204C | 11 kW | 30 days)
                Tj
                """;
        return buildTwoPagePdf(first, second);
    }

    public static byte[] ecommerceDemoPdf() {
        return loadDemoResource("demo/ecom-commission.pdf");
    }

    public static byte[] ecommerceAdReviewPdf() {
        return loadDemoResource("demo/ecom-ad-review.pdf");
    }

    public static byte[] ecommerceCouponReviewPdf() {
        return loadDemoResource("demo/ecom-coupon-review.pdf");
    }

    private static byte[] loadDemoResource(String path) {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Missing demo resource: " + path, e);
        }
    }

    private static byte[] buildTwoPagePdf(String first, String second) {
        var objects = List.of("<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595.28 841.89] /Resources << /Font << /F1 5 0 R >> >> /Contents 6 0 R >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 841.89 595.28] /Resources << /Font << /F1 5 0 R >> >> /Contents 7 0 R >>",
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
                pdfStream(first, "48.5 132.25"), pdfStream(second, "52.25 548.5"));
        var pdf = new StringBuilder("%PDF-1.4\n");
        var offsets = new ArrayList<Integer>();
        for (int i = 0; i < objects.size(); i++) {
            offsets.add(pdf.length());
            pdf.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
        }
        int xref = pdf.length();
        pdf.append("xref\n0 ").append(offsets.size() + 1).append("\n0000000000 65535 f \n");
        offsets.forEach(offset -> pdf.append(String.format(Locale.ROOT, "%010d 00000 n \n", offset)));
        return pdf.append("trailer\n<< /Size ").append(offsets.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n").toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String pdfStream(String content, String position) {
        String body = "BT /F1 12 Tf " + position + " Td\n" + content + "ET\n";
        return "<< /Length " + body.length() + " >>\nstream\n" + body + "endstream";
    }

    private static byte[] panel() throws IOException {
        var image = new BufferedImage(360, 176, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(new Color(0x263237));
            graphics.fillRect(0, 0, 360, 176);
            graphics.setColor(new Color(0x14392f));
            graphics.fillRect(30, 25, 300, 67);
            graphics.setColor(new Color(0xa7f3d0));
            graphics.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 24));
            graphics.drawString("VX-204    50 Hz", 44, 67);
            graphics.setColor(new Color(0xedc948));
            graphics.fillRect(30, 115, 135, 34);
            graphics.setColor(new Color(0xdddddd));
            graphics.fillRect(194, 115, 135, 34);
            graphics.setColor(new Color(0x1d2427));
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 16));
            graphics.drawString("STATUS", 57, 137);
            graphics.drawString("RESET", 233, 137);
        } finally {
            graphics.dispose();
        }
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}

@Configuration(proxyBeanMethods = false)
class DemoFixtureConfiguration {
    @Bean
    @org.springframework.core.annotation.Order(0)
    @ConditionalOnProperty(name = "rag.seed-demo", havingValue = "true")
    ApplicationRunner demoFixtureRunner(DemoFixtureSeeder seeder) {
        return args -> seeder.seed();
    }
}
