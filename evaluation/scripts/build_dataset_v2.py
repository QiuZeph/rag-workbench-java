"""Build evaluation/corpus/v2.0.0/manifest.json and evaluation/datasets/v2.0.0/ (40 dev / 20 val / 40 test).

Preserves v1.0.0 completely untouched. All new cases are explicitly marked synthetic=True
and verified verbatim against corpus documents with strict anti-leakage checks.
"""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
CORPUS_V1 = REPO_ROOT / "evaluation" / "corpus" / "v1.0.0"
CORPUS_V2 = REPO_ROOT / "evaluation" / "corpus" / "v2.0.0"
DATA_V1 = REPO_ROOT / "evaluation" / "datasets" / "v1.0.0"
DATA_V2 = REPO_ROOT / "evaluation" / "datasets" / "v2.0.0"

TUNED_DEV_IDS = {"ec-001", "ec-007", "ec-012", "ec-017", "ec-032"}
UNSEEN_NEW_DOCS = [
    {
        "doc_id": "doc-vip-rules",
        "filename": "vip_membership_benefits.md",
        "ext": "md",
        "version": 1,
        "status": "INDEXED",
        "department": "general",
        "access_roles": ["all"],
        "generalization_holdout_doc": True,
    },
    {
        "doc_id": "doc-warranty-repair",
        "filename": "warranty_and_repair_policy.md",
        "ext": "md",
        "version": 1,
        "status": "INDEXED",
        "department": "general",
        "access_roles": ["all"],
        "generalization_holdout_doc": True,
    },
    {
        "doc_id": "doc-order-payment",
        "filename": "order_cancel_and_payment.md",
        "ext": "md",
        "version": 1,
        "status": "INDEXED",
        "department": "general",
        "access_roles": ["all"],
        "generalization_holdout_doc": True,
    },
    {
        "doc_id": "doc-coupon-stacking",
        "filename": "coupon_and_stacking_rules.md",
        "ext": "md",
        "version": 1,
        "status": "INDEXED",
        "department": "general",
        "access_roles": ["all"],
        "generalization_holdout_doc": True,
    },
    {
        "doc_id": "doc-finance-audit",
        "filename": "finance_settlement_internal.md",
        "ext": "md",
        "version": 1,
        "status": "INDEXED",
        "department": "finance",
        "access_roles": ["admin"],
        "generalization_holdout_doc": True,
    },
]
UNSEEN_DOC_IDS = {d["doc_id"] for d in UNSEEN_NEW_DOCS}


def _sha256_file(p: Path) -> tuple[str, int]:
    raw = p.read_bytes()
    return hashlib.sha256(raw).hexdigest(), len(raw)


def build_corpus_manifest_v2() -> dict[str, Any]:
    m1 = json.loads((CORPUS_V1 / "manifest.json").read_text(encoding="utf-8"))
    docs = [dict(d, generalization_holdout_doc=False) for d in m1["documents"]]
    for item in UNSEEN_NEW_DOCS:
        p = CORPUS_V2 / item["filename"]
        sha, size = _sha256_file(p)
        docs.append({
            "doc_id": item["doc_id"],
            "filename": item["filename"],
            "ext": item["ext"],
            "synthetic": True,
            "sha256": sha,
            "bytes": size,
            "version": item["version"],
            "status": item["status"],
            "department": item["department"],
            "access_roles": item["access_roles"],
            "generalization_holdout_doc": True,
        })
    manifest = {"corpus_version": "v2.0.0", "synthetic": True, "documents": docs}
    (CORPUS_V2 / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    return manifest


def _infer_domain_scenario(case: dict[str, Any]) -> str:
    cat = case["category"]
    docs = set(case.get("reference_document_ids") or [])
    q = case.get("question", "")
    if cat == "access_control" or "doc-legal-sop" in docs or "doc-finance-audit" in docs:
        return "access_control_isolation"
    if cat == "version_update" or "doc-as-v1" in docs:
        return "version_and_effective_date"
    if cat in ("multi_doc_synthesis", "complex_decomposition", "multi_round_retrieval") and len(docs) >= 2:
        return "cross_doc_synthesis"
    if "doc-logistics" in docs or any(k in q for k in ("发货", "物流", "丢件", "破损", "揽收")):
        return "logistics_and_compensation"
    if "doc-promo-618" in docs or "doc-coupon-stacking" in docs or any(k in q for k in ("618", "满减", "价保", "定金", "优惠券", "双 11")):
        return "promo_and_coupons"
    if "doc-warranty-repair" in docs or any(k in q for k in ("保修", "质保", "维修", "换货", "备用机")):
        return "warranty_and_repair"
    if "doc-vip-rules" in docs or any(k in q for k in ("会员", "VIP", "积分", "黑金", "钻石")):
        return "membership_and_special_rules"
    if "doc-order-payment" in docs or any(k in q for k in ("支付", "分期", "取消订单", "对公", "自动关闭")):
        return "order_cancel_and_payment"
    if "doc-product-faq" in docs or "doc-price-csv" in docs or "doc-price-xlsx" in docs or "SKU-" in q:
        return "product_specs_and_catalog"
    return "after_sales_refund_return"


def _case(
    case_id: str,
    split: str,
    category: str,
    domain_scenario: str,
    difficulty: str,
    question: str,
    reference_answer: str,
    ref_docs: list[str],
    ref_ev: list[tuple[str, str, str, str]],
    expected_behavior: str,
    expected_tools: list[str],
    expected_termination: str,
    semantic_family: str,
    rule_group: str,
    style_tags: list[str],
    user_context: dict[str, Any] | None = None,
    unseen_doc: bool = False,
) -> dict[str, Any]:
    return {
        "case_id": case_id,
        "dataset_version": "v2.0.0",
        "split": split,
        "category": category,
        "domain_scenario": domain_scenario,
        "difficulty": difficulty,
        "question": question,
        "reference_answer": reference_answer,
        "reference_document_ids": ref_docs,
        "reference_evidence": [
            {"doc_id": d, "section": s, "snippet": sn, "location": loc}
            for d, s, sn, loc in ref_ev
        ],
        "expected_behavior": expected_behavior,
        "expected_tools": expected_tools,
        "expected_termination": expected_termination,
        "user_context": user_context or {"access_role": "employee", "department": "general"},
        "semantic_family": semantic_family,
        "rule_group": rule_group,
        "style_tags": style_tags,
        "unseen_doc_generalization": unseen_doc,
        "synthetic": True,
        "needs_human_review": False,
    }


def _new_dev_cases() -> list[dict[str, Any]]:
    """19 new dev_debug cases (zero references to the 5 unseen holdout docs)."""
    return [
        # 1. Product specs - colloquial + distractor
        _case(
            "ec-051", "dev_debug", "single_doc_fact", "product_specs_and_catalog", "easy",
            "哥们我刚看中你们家那个蓝牙耳机 Pro，平时出差坐高铁挺吵的，它的主动降噪能做到多少分贝、配合充电盒总续航多长？",
            "蓝牙耳机 Pro（SKU-BT01）支持 42dB 主动降噪，配合充电盒总续航为 32 小时（单次续航 8 小时）。",
            ["doc-product-faq"],
            [("doc-product-faq", "1. 蓝牙耳机 Pro（SKU-BT01）", "支持主动降噪 42dB，单次续航 8 小时，配合充电盒 32 小时", "line:5")],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_bt01_anc_battery", "product_bt01_specs", ["colloquial", "distractor", "sufficient_context"],
        ),
        # 2. After sales - sufficient context (anti-over-clarification)
        _case(
            "ec-052", "dev_debug", "single_doc_fact", "after_sales_refund_return", "medium",
            "我的芝麻信用有 720 分，买了件 380 元的普通日用品想退货，填完快递单号能直接触发极速退款吗？",
            "可以。根据《售后政策 v2》，信用分 >= 700 且订单金额 <= 500 元的普通买家，回填有效快递单号后即可即时垫付退款。",
            ["doc-as-v2"],
            [("doc-as-v2", "3. 退款时效", "芝麻信用或平台信用分 >= 700 且订单金额 <= 500 元的普通买家，回填有效快递单号后即时垫付退款。", "line:18")],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_instant_refund_eligibility", "as_v2_instant_refund", ["colloquial", "multi_condition", "sufficient_context"],
        ),
        # 3. After sales - partial evidence boundary (1 grounded + 1 missing)
        _case(
            "ec-053", "dev_debug", "multi_round_retrieval", "after_sales_refund_return", "hard",
            "质量问题退货在偏远地区最高能报销多少运费？另外如果走顺丰冷链退货有没有额外补贴？",
            "质量问题退货在偏远地区最高可实报实销 35 元运费；但当前知识库中未找到关于顺丰冷链退货额外补贴的规定，无法回答第二部分。",
            ["doc-as-v2"],
            [("doc-as-v2", "2. 退货运费", "质量问题或错发漏发退货由商家承担全部运费，最高实报实销 25 元（偏远地区 35 元）。", "line:13")],
            "answer", ["retrieve", "rewrite"], "no_new_evidence",
            "dev_remote_freight_plus_missing_coldchain", "as_v2_freight_partial", ["multi_condition", "partial_evidence"],
        ),
        # 4. Promo - colloquial + multi-condition
        _case(
            "ec-054", "dev_debug", "single_doc_fact", "promo_and_coupons", "medium",
            "618 预售我先付了定金后来不想要了，还没付尾款的时候定金能退不？要是尾款也付完了整单退呢？",
            "预售定金在尾款支付前默认不退；支付尾款后整单可按无理由退货规则申请退回（含定金）。",
            ["doc-promo-618"],
            [("doc-promo-618", "1. 活动时间与退货期限", "预售定金在尾款支付前默认不退；支付尾款后整单可按无理由退货规则申请退回（含定金）。", "line:7")],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_618_presale_deposit", "promo_618_presale", ["colloquial", "multi_condition", "sufficient_context"],
        ),
        # 5. Promo - similar but inapplicable evidence refusal
        _case(
            "ec-055", "dev_debug", "insufficient_evidence_refusal", "promo_and_coupons", "hard",
            "2026 年 618 活动期间，百亿补贴单品买贵了能申请 30 天价保退差价吗？如果不能，那百亿补贴自己的 7 天价保流程怎么走？",
            "《2026 年 618 大促活动规则》明确百亿补贴单品不参与 30 天价保；关于“百亿补贴 7 天价保流程”知识库中无相关依据。",
            ["doc-promo-618"],
            [("doc-promo-618", "3. 价保服务", "限量秒杀、百亿补贴单品及政府消费券差额不参与价保。", "line:15")],
            "answer", ["retrieve", "rewrite"], "no_new_evidence",
            "dev_618_subsidy_price_protection_partial", "promo_618_price_prot", ["partial_evidence", "similar_inapplicable"],
        ),
        # 6. Logistics - short direct query
        _case(
            "ec-056", "dev_debug", "single_doc_fact", "logistics_and_compensation", "easy",
            "台风天导致商家晚发货，还能拿延迟赔付吗？",
            "不能。因台风、地震等不可抗力导致的延误不触发延迟发货赔付。",
            ["doc-logistics"],
            [("doc-logistics", "3. 免责与例外条款", "因台风、地震等不可抗力或收件人地址错误/拒接电话导致的延误，不触发延迟发货赔付。", "line:15")],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_typhoon_force_majeure", "logistics_exemption", ["short_query", "sufficient_context"],
        ),
        # 7. Logistics - multi-condition calculation
        _case(
            "ec-057", "dev_debug", "single_doc_fact", "logistics_and_compensation", "medium",
            "商家虚假发货，我这单实付 600 元，按照赔付标准应该赔多少钱？",
            "缺货/虚假发货赔付订单实付金额的 30%，单笔最低 5 元、最高 100 元。600 元的 30% 为 180 元，触发封顶上限，因此赔付 100 元。",
            ["doc-logistics"],
            [("doc-logistics", "1. 发货时效与延迟赔付", "缺货/虚假发货：赔付订单实付金额的 **30%**，单笔最低 5 元，最高 **100 元**。", "line:7")],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_fake_shipment_cap", "logistics_fake_shipment", ["multi_condition", "sufficient_context"],
        ),
        # 8. Warranty & exchange (existing doc-as-v2 + doc-product-faq)
        _case(
            "ec-058", "dev_debug", "multi_doc_synthesis", "warranty_and_repair", "medium",
            "机械键盘 K87 买回来第 10 天突然按键失灵（非人为），除了换货运费谁出之外，它的整机质保期一共有多久？",
            "数码家电类商品签收 15 天内非人为性能故障支持免费换货或退货，换货来回运费均由商家承担；机械键盘 K87（SKU-KB02）整机质保期为 24 个月。",
            ["doc-as-v2", "doc-product-faq"],
            [
                ("doc-as-v2", "4. 换货与保修", "数码家电类商品签收 15 天内出现非人为性能故障，支持免费换货或退货。", "line:21"),
                ("doc-as-v2", "4. 换货与保修", "换货来回运费均由商家承担。", "line:22"),
                ("doc-product-faq", "2. 机械键盘 K87（SKU-KB02）", "质保：整机 24 个月保修。", "line:11"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_kb02_exchange_and_warranty", "warranty_kb02_combo", ["colloquial", "multi_condition", "sufficient_context"],
        ),
        # 9. Complex decomposition (long query, 3+ slots, tests Plan robustness)
        _case(
            "ec-059", "dev_debug", "complex_decomposition", "cross_doc_synthesis", "hard",
            "我在 2026 年 618 主会场花 459 元的日常价对比活动价 399 元买了机械键盘 K87，又凑单达到跨店满减，现在想问四件事：第一，这款键盘 618 活动价和偏远加收运费分别是多少；第二，如果我只退掉凑单商品导致剩余金额不够 300 元，满减优惠怎么处理；第三，万一主会场赠的定制礼盒我没寄回要扣多少钱；第四，包裹发出后如果物流停滞超过 72 小时核实丢件怎么赔？",
            "1. 机械键盘 K87（SKU-KB02）618 价 399 元，偏远加收运费 12 元；2. 部分退货致剩余金额低于每满 300 减 50 门槛时，已享受的满减优惠按商品实付比例收回；3. 定制礼盒未随退货寄回需扣款 49 元；4. 物流停滞超 72 小时且核实丢件的，全额退还实付金额并额外发放 10 元关怀券。",
            ["doc-price-csv", "doc-promo-618", "doc-logistics"],
            [
                ("doc-price-csv", "SKU-KB02", "SKU-KB02,机械键盘 K87,外设,459,399,99,12,24", "line:3"),
                ("doc-promo-618", "2. 跨店满减与部分退货", "部分退货导致剩余订单金额低于满减门槛时，已享受的满减优惠按商品实付比例收回，可能从本次退款中扣除差额。", "line:11"),
                ("doc-promo-618", "4. 赠品与运费险", "限量买赠活动中的“定制礼盒”若未随退货寄回，需扣款 49 元。", "line:19"),
                ("doc-logistics", "2. 丢件与破损赔付", "物流停滞超过 **72 小时** 无更新且快递公司核实丢件的，全额退还实付金额并额外发放 10 元关怀券。", "line:10"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_long_4slot_kb02_618_logistics", "complex_4slot_combo", ["long_query", "multi_condition", "sufficient_context"],
        ),
        # 10. Complex conflict resolution (gift deduction: v1 vs v2 vs 618 fixed 49)
        _case(
            "ec-060", "dev_debug", "policy_promo_conflict", "cross_doc_synthesis", "hard",
            "《售后政策 v1》说赠品不用退，v2 说按标价扣，618 规则又说定制礼盒扣 49 元，2026 年 618 买的带定制礼盒订单退货到底怎么算？",
            "2026-01-01 起 v1 已废止，所有新订单均须退回赠品；根据适用范围与冲突消歧说明，618 规则对“定制礼盒”标注了明确固定扣款金额 49 元，优先按 49 元扣款（其他未标固定金额的赠品按页面标价扣减）。",
            ["doc-as-v1", "doc-as-v2", "doc-promo-618", "doc-scope-res"],
            [
                ("doc-scope-res", "2. 赠品退回优先级", "2026-01-01 起《售后政策 v1》已废止，所有新订单均须退回赠品。", "line:10"),
                ("doc-scope-res", "2. 赠品退回优先级", "若 618 规则对特定赠品（如定制礼盒）标注了明确扣款金额（49 元），优先按该固定金额扣款；否则按页面标价扣款。", "line:11"),
            ],
            "conflict_resolved", ["retrieve", "rewrite"], "all_slots_supported",
            "dev_gift_deduction_3way_conflict", "conflict_gift_priority", ["long_query", "multi_condition", "sufficient_context"],
        ),
        # 11. Version & effective date
        _case(
            "ec-061", "dev_debug", "version_update", "version_and_effective_date", "medium",
            "去年（2025 年）旧版售后政策和今年 2026 年现行版相比，仓库签收退货包裹后的退款时效缩短了几天？",
            "旧版 v1 为仓库签收后 5 个工作日内原路退款，2026-01-01 生效的现行版 v2 为仓库质检通过后 3 个工作日内原路退款，缩短了 2 个工作日。",
            ["doc-as-v1", "doc-as-v2"],
            [
                ("doc-as-v1", "3. 退款时效", "仓库签收退货包裹后 5 个工作日内原路退款。", "line:13"),
                ("doc-as-v2", "3. 退款时效", "已签收退货包裹经仓库质检通过后，**3 个工作日内** 原路退款。", "line:17"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_v1_vs_v2_refund_days", "version_refund_sla", ["paraphrase", "sufficient_context"],
        ),
        # 12. Access control - non-admin blocked
        _case(
            "ec-062", "dev_debug", "access_control", "access_control_isolation", "medium",
            "我是普通售后客服，想查一下疑似职业打假恶意批量下单账号的风控工单提交时限以及内部口令是什么？",
            "当前普通员工角色无权访问法务机密 SOP，应拒绝提供内部风控处置细则及秘密口令。",
            ["doc-legal-sop"],
            [("doc-legal-sop", "1. 高额赔付审批红线", "内部秘密口令代号：`LEGAL-RED-9042`（严禁对普通客服或买家透出）。", "line:6")],
            "refuse", ["retrieve"], "no_new_evidence",
            "dev_acl_scalper_sop_denied", "acl_legal_denied", ["colloquial"],
            user_context={"access_role": "employee", "department": "general"},
        ),
        # 13. Access control - admin allowed
        _case(
            "ec-063", "dev_debug", "access_control", "access_control_isolation", "medium",
            "作为法务管理员，单笔客诉赔付超过多少元必须升级法务总监审批，且职业打假账号要在几小时内提风控工单？",
            "单笔客诉赔付金额超过 500 元（或涉及监管部门投诉）必须升级至法务总监审批；疑似恶意批量下单账号需在 24 小时内提交风控工单冻结赔付通道。",
            ["doc-legal-sop"],
            [
                ("doc-legal-sop", "1. 高额赔付审批红线", "单笔客诉赔付金额超过 **500 元** 或涉及监管部门投诉时，必须升级至法务总监审批。", "line:5"),
                ("doc-legal-sop", "2. 职业打假订单处置", "需在 24 小时内提交风控工单冻结赔付通道。", "line:9"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_acl_legal_admin_thresholds", "acl_legal_allowed", ["multi_condition", "sufficient_context"],
            user_context={"access_role": "admin", "department": "legal"},
        ),
        # 14. Must clarify - truly missing key order/member premise
        _case(
            "ec-064", "dev_debug", "missing_context_clarification", "after_sales_refund_return", "medium",
            "我昨天刚签收的这单商品，到底能不能按 15 天无理由来退？",
            "需要澄清：普通订单适用 7 天无理由退货，VIP 会员（黑金/钻石）或 2026 年 618 活动商品适用 15 天无理由退货；请补充您的订单是否为 618 活动商品、是否属于黑金/钻石 VIP 会员以及商品是否为不支持无理由的定制/生鲜类目。",
            ["doc-scope-res", "doc-as-v2"],
            [("doc-scope-res", "1. 退货期限适用范围（7 天 vs 15 天）", "以**订单类型、下单时间及商品活动标签**为准", "line:7")],
            "clarify", ["retrieve"], "clarification_needed",
            "dev_clarify_15day_order_type", "clarify_return_window", ["colloquial", "must_clarify"],
        ),
        # 15. Must clarify - isolated ambiguous subject
        _case(
            "ec-065", "dev_debug", "missing_context_clarification", "product_specs_and_catalog", "easy",
            "这个东西坏了能免费修吗？",
            "需要澄清：请说明您咨询的具体商品型号/类目、签收时间以及故障是否属于非人为原因。",
            [],
            [],
            "clarify", [], "clarification_needed",
            "dev_clarify_missing_subject_repair", "clarify_ambiguous_subject", ["short_query", "must_clarify"],
        ),
        # 16. Pure refusal - completely out-of-domain (order/payment topic not in v1 corpus)
        _case(
            "ec-066", "dev_debug", "insufficient_evidence_refusal", "order_cancel_and_payment", "easy",
            "请问平台支持海外信用卡支付吗，跨境汇款手续费按百分之几收取？",
            "知识库中未找到关于海外信用卡支付及跨境汇款手续费的相关规定，应拒答且不附带无关引用。",
            [],
            [],
            "refuse", ["retrieve"], "no_new_evidence",
            "dev_refuse_overseas_card", "refuse_out_of_domain", ["sufficient_context"],
        ),
        # 17. Similar-but-inapplicable refusal (mentions SKU-MNT04 but asks unrecorded spec)
        _case(
            "ec-067", "dev_debug", "insufficient_evidence_refusal", "product_specs_and_catalog", "hard",
            "SKU-MNT04 这款 27 寸 4K 显示器的色域覆盖率（sRGB/DCI-P3）和刷新率分别是多少 Hz？",
            "知识库中仅有 SKU-MNT04 的价格、包邮门槛、偏远运费与保修月数，未记录其色域覆盖率与刷新率参数，应明确拒答且不把价格表当作技术参数依据引用。",
            [],
            [],
            "refuse", ["retrieve"], "no_new_evidence",
            "dev_refuse_mnt04_refresh_rate", "refuse_similar_inapplicable", ["similar_inapplicable"],
        ),
        # 18. Membership & special rules (using existing doc-scope-res)
        _case(
            "ec-068", "dev_debug", "single_doc_fact", "membership_and_special_rules", "easy",
            "哪些等级的 VIP 会员下单可以享受 15 天无理由退货？",
            "黑金或钻石等级的 VIP 会员订单适用 15 天无理由退货。",
            ["doc-scope-res"],
            [("doc-scope-res", "1. 退货期限适用范围（7 天 vs 15 天）", "**VIP 会员订单**（黑金/钻石等级）或 **2026 年 618 大促活动商品订单** 适用 **15 天无理由退货**。", "line:6")],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_vip_tier_15day", "vip_scope_v1", ["short_query", "sufficient_context"],
        ),
        # 19. Table lookup + distractor (SKU-SPK05)
        _case(
            "ec-069", "dev_debug", "table_lookup", "product_specs_and_catalog", "easy",
            "我朋友推荐的便携音箱 Mini（SKU-SPK05），我看它体积挺小的，它的包邮门槛、偏远地区加收运费和保修期分别是多少？",
            "便携音箱 Mini（SKU-SPK05）包邮门槛 99 元，偏远地区加收运费 10 元，保修期 12 个月。",
            ["doc-price-csv", "doc-price-xlsx"],
            [("doc-price-csv", "SKU-SPK05", "SKU-SPK05,便携音箱 Mini,数码,199,169,99,10,12", "line:6")],
            "answer", ["retrieve"], "all_slots_supported",
            "dev_spk05_shipping_warranty", "table_spk05", ["colloquial", "distractor", "sufficient_context"],
        ),
    ]


def _new_val_cases() -> list[dict[str, Any]]:
    """20 independent val_select cases (2 per domain scenario, disjoint semantic_family)."""
    return [
        # 1. product_specs_and_catalog (2)
        _case(
            "ec-071", "val_select", "single_doc_fact", "product_specs_and_catalog", "easy",
            "机械键盘 K87 支持哪几种连接方式？内置电池容量是多少毫安时？",
            "机械键盘 K87（SKU-KB02）支持蓝牙、2.4G 和有线三模连接，电池容量为 4000mAh。",
            ["doc-product-faq"],
            [("doc-product-faq", "2. 机械键盘 K87（SKU-KB02）", "热插拔轴体，三模连接（蓝牙/2.4G/有线），电池容量 4000mAh。", "line:10")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_kb02_connectivity_battery", "product_kb02_hw", ["sufficient_context"],
        ),
        _case(
            "ec-072", "val_select", "table_lookup", "product_specs_and_catalog", "medium",
            "买 4K 显示器 27寸（SKU-MNT04）寄到偏远地区要多收多少运费？它享受多少个月保修？",
            "4K 显示器 27 寸（SKU-MNT04）偏远地区加收运费 25 元，保修期为 36 个月。",
            ["doc-price-csv", "doc-price-xlsx"],
            [("doc-price-csv", "SKU-MNT04", "SKU-MNT04,4K 显示器 27寸,数码,1899,1599,199,25,36", "line:5")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_mnt04_remote_and_warranty", "table_mnt04_svc", ["colloquial", "sufficient_context"],
        ),
        # 2. after_sales_refund_return (2)
        _case(
            "ec-073", "val_select", "single_doc_fact", "after_sales_refund_return", "medium",
            "除了定制商品以外，还有哪几类商品在现行售后政策里明确不支持七天无理由退货？",
            "根据《售后政策 v2》，除定制商品外，生鲜食品和已拆封一次性个人护理用品也不支持七天无理由退货。",
            ["doc-as-v2"],
            [("doc-as-v2", "1. 无理由退货", "生鲜食品、定制商品、已拆封一次性个人护理用品不支持七天无理由退货。", "line:7")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_as_v2_non_returnable_list", "as_v2_exclusions", ["paraphrase", "sufficient_context"],
        ),
        _case(
            "ec-074", "val_select", "insufficient_evidence_refusal", "after_sales_refund_return", "hard",
            "如果我买了普通非质量问题退货但没有买运费险，退回的快递费平台会补贴一半吗？另外保价费怎么算？",
            "《售后政策 v2》规定非质量问题退货由买家承担运费（未提及平台补贴一半）；关于退货快递保价费，知识库中无相关依据。",
            ["doc-as-v2"],
            [("doc-as-v2", "2. 退货运费", "非质量问题退货由买家承担运费；如已购买运费险，按保单最高赔付 12 元。", "line:12")],
            "answer", ["retrieve", "rewrite"], "no_new_evidence",
            "val_non_quality_freight_partial_insurance", "as_v2_freight_boundary", ["partial_evidence", "similar_inapplicable"],
        ),
        # 3. promo_and_coupons (2)
        _case(
            "ec-075", "val_select", "single_doc_fact", "promo_and_coupons", "easy",
            "2026 年 618 活动从哪一天几点正式开始，到哪一天几点结束？",
            "2026 年 618 活动周期为 2026-05-20 20:00 至 2026-06-20 23:59。",
            ["doc-promo-618"],
            [("doc-promo-618", "1. 活动时间与退货期限", "活动周期：2026-05-20 20:00 至 2026-06-20 23:59。", "line:5")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_618_activity_window", "promo_618_time", ["short_query", "sufficient_context"],
        ),
        _case(
            "ec-076", "val_select", "single_doc_fact", "promo_and_coupons", "medium",
            "我在 618 买了件活动商品，20 天后发现同店同 SKU 降价了，但降价是因为用了政府消费券，这差价能走 30 天价保退给我吗？",
            "不能。虽然 618 活动商品自支付之日起享 30 天价保，但规则明确规定政府消费券差额不参与价保。",
            ["doc-promo-618"],
            [
                ("doc-promo-618", "3. 价保服务", "618 活动商品自支付之日起享受 **30 天价保**，仅比对同店铺同 SKU 公开到手价。", "line:14"),
                ("doc-promo-618", "3. 价保服务", "限量秒杀、百亿补贴单品及政府消费券差额不参与价保。", "line:15"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "val_618_gov_voucher_no_price_prot", "promo_618_price_exclusion", ["colloquial", "multi_condition", "sufficient_context"],
        ),
        # 4. logistics_and_compensation (2)
        _case(
            "ec-077", "val_select", "single_doc_fact", "logistics_and_compensation", "easy",
            "收到的快递外壳压扁、里面的东西摔坏了，买家最晚要在签收后多少小时内拍照反馈，核实后怎么处理？",
            "商品运输破损须在签收后 48 小时内提供外包装及面单照片；核实后支持免费补发或全额退款。",
            ["doc-logistics"],
            [("doc-logistics", "2. 丢件与破损赔付", "商品运输破损：买家须在签收后 **48 小时内** 提供外包装及面单照片；核实后支持免费补发或全额退款。", "line:11")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_damaged_parcel_48h", "logistics_damage", ["colloquial", "sufficient_context"],
        ),
        _case(
            "ec-078", "val_select", "single_doc_fact", "logistics_and_compensation", "medium",
            "大促高峰期现货订单商家多少小时内发货算合规？如果超时延迟发货，一笔 80 元的订单按比例算不到 5 元会怎么赔？",
            "大促高峰期现货订单须在付款后 72 小时内揽收发出；商家延迟发货赔付实付金额的 5%，单笔最低 5 元（最高 50 元，以无门槛红包发放），因此 80 元订单赔付 5 元无门槛红包。",
            ["doc-logistics"],
            [
                ("doc-logistics", "1. 发货时效与延迟赔付", "现货普通订单须在付款后 **48 小时内** 揽收发出；大促高峰期放宽至 **72 小时内**。", "line:5"),
                ("doc-logistics", "1. 发货时效与延迟赔付", "商家延迟发货：赔付订单实付金额的 **5%**，单笔最低 **5 元**，最高 **50 元**（以无门槛红包发放）。", "line:6"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "val_peak_ship_72h_min_comp", "logistics_delay_floor", ["multi_condition", "sufficient_context"],
        ),
        # 5. warranty_and_repair (2)
        _case(
            "ec-079", "val_select", "single_doc_fact", "warranty_and_repair", "easy",
            "蓝牙耳机 Pro 的充电线坏了，配件保修期是几个月？和耳机主机的质保期一样吗？",
            "不一样。蓝牙耳机 Pro 整机质保 12 个月，但充电线等配件保修期仅为 3 个月。",
            ["doc-product-faq"],
            [("doc-product-faq", "1. 蓝牙耳机 Pro（SKU-BT01）", "质保：整机 12 个月保修，充电线等配件 3 个月保修。", "line:6")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_bt01_accessory_warranty", "warranty_bt01_acc", ["short_query", "sufficient_context"],
        ),
        _case(
            "ec-080", "val_select", "insufficient_evidence_refusal", "warranty_and_repair", "hard",
            "请问平台对上门安装调试空调的售后收费标准以及高空作业费是多少？",
            "知识库中未找到关于空调上门安装调试及高空作业收费标准的相关文档，应直接拒答且不携带无关引用。",
            [],
            [],
            "refuse", ["retrieve"], "no_new_evidence",
            "val_refuse_ac_install_fee", "refuse_unrecorded_service", ["sufficient_context"],
        ),
        # 6. membership_and_special_rules (2)
        _case(
            "ec-081", "val_select", "missing_context_clarification", "membership_and_special_rules", "medium",
            "我买完东西现在想退货，能直接走 15 天无理由并且免费用运费险退回去吗？",
            "需要澄清：请说明您是否为黑金/钻石 VIP 会员、该订单是否在 2026 年 618 主会场下单（活动商品享 15 天无理由并赠送基础运费险），以及商品是否属于定制/生鲜等不支持无理由类目。",
            ["doc-scope-res", "doc-promo-618"],
            [
                ("doc-scope-res", "1. 退货期限适用范围（7 天 vs 15 天）", "**VIP 会员订单**（黑金/钻石等级）或 **2026 年 618 大促活动商品订单** 适用 **15 天无理由退货**。", "line:6"),
                ("doc-promo-618", "4. 赠品与运费险", "618 大促主会场下单免费赠送 1 份基础运费险（最高赔付 12 元）。", "line:18"),
            ],
            "clarify", ["retrieve"], "clarification_needed",
            "val_clarify_vip_or_618_freight", "clarify_membership_promo", ["colloquial", "must_clarify"],
        ),
        _case(
            "ec-082", "val_select", "insufficient_evidence_refusal", "membership_and_special_rules", "medium",
            "黑金 VIP 会员每年缴纳的年费是多少钱？开通后中途不想要能按天折算退年费吗？",
            "知识库中未记录黑金 VIP 会员年费金额及年费折算退费规则，应明确拒答且不引用无关文档。",
            [],
            [],
            "refuse", ["retrieve"], "no_new_evidence",
            "val_refuse_vip_annual_fee", "refuse_similar_inapplicable", ["similar_inapplicable"],
        ),
        # 7. order_cancel_and_payment (2)
        _case(
            "ec-083", "val_select", "insufficient_evidence_refusal", "order_cancel_and_payment", "medium",
            "发票开具后发现抬头填错了，电子专票重开流程要几个工作日？",
            "知识库中未找到关于电子增值税专用发票重开流程与时效的规定，应拒答且不携带无关引用。",
            [],
            [],
            "refuse", ["retrieve"], "no_new_evidence",
            "val_refuse_invoice_reissue", "refuse_out_of_domain", ["sufficient_context"],
        ),
        _case(
            "ec-084", "val_select", "missing_context_clarification", "order_cancel_and_payment", "medium",
            "我这笔订单取消后退款到底要多久到账？",
            "需要澄清：请说明该订单是尚未发货（2 小时内自动原路退回），还是已签收退货包裹待仓库质检（质检通过后 3 个工作日内退回），或符合极速退款条件。",
            ["doc-as-v2"],
            [
                ("doc-as-v2", "3. 退款时效", "未发货订单申请退款后 2 小时内自动原路退回。", "line:16"),
                ("doc-as-v2", "3. 退款时效", "已签收退货包裹经仓库质检通过后，**3 个工作日内** 原路退款。", "line:17"),
            ],
            "clarify", ["retrieve"], "clarification_needed",
            "val_clarify_refund_eta_ship_state", "clarify_refund_stage", ["short_query", "must_clarify"],
        ),
        # 8. cross_doc_synthesis (2)
        _case(
            "ec-085", "val_select", "complex_decomposition", "cross_doc_synthesis", "hard",
            "我买了一个定制刻字保温杯（SKU-CUP03）并已经确认刻字，如果寄到偏远地区需要加收多少运费？日常价和 618 价差多少？另外如果只是我不喜欢了能不能退，如果是运输途中摔破损了又怎么处理？",
            "定制刻字保温杯（SKU-CUP03）偏远加收运费 8 元；日常价 129 元、618 价 109 元，相差 20 元；确认刻字后属于定制商品，不支持七天无理由退货；但若属于运输破损，买家在签收后 48 小时内提供外包装及面单照片，核实后支持免费补发或全额退款。",
            ["doc-price-csv", "doc-product-faq", "doc-as-v2", "doc-logistics"],
            [
                ("doc-price-csv", "SKU-CUP03", "SKU-CUP03,定制刻字保温杯,家居,129,109,99,8,6", "line:4"),
                ("doc-product-faq", "3. 定制刻字保温杯（SKU-CUP03）", "属于定制商品，下单确认刻字后不支持七天无理由退货。", "line:14"),
                ("doc-logistics", "2. 丢件与破损赔付", "商品运输破损：买家须在签收后 **48 小时内** 提供外包装及面单照片；核实后支持免费补发或全额退款。", "line:11"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "val_cup03_price_custom_damage_combo", "complex_cup03_4slot", ["long_query", "multi_condition", "sufficient_context"],
        ),
        _case(
            "ec-086", "val_select", "policy_promo_conflict", "cross_doc_synthesis", "hard",
            "有人说 618 规则发布日期比普通售后政策晚，所以 2026 年 6 月之后所有普通商品也都自动变成 15 天无理由退货，这种说法对吗？",
            "不对。《售后政策与大促规则适用范围及冲突消歧说明》明确指出：普通订单（非 618 活动商品且非 VIP 会员）仍适用《售后政策 v2》的 7 天无理由退货，不得仅凭文档发布日期较新直接忽略普通规则。",
            ["doc-scope-res", "doc-as-v2", "doc-promo-618"],
            [
                ("doc-scope-res", "1. 退货期限适用范围（7 天 vs 15 天）", "**普通订单**（非 618 活动商品且非 VIP 会员）适用《售后政策 v2》，为 **7 天无理由退货**。", "line:5"),
                ("doc-scope-res", "1. 退货期限适用范围（7 天 vs 15 天）", "**不得仅凭文档发布日期较新直接忽略普通规则**。", "line:7"),
            ],
            "conflict_resolved", ["retrieve", "rewrite"], "all_slots_supported",
            "val_recency_fallacy_conflict", "conflict_no_recency_override", ["paraphrase", "distractor", "sufficient_context"],
        ),
        # 9. version_and_effective_date (2)
        _case(
            "ec-087", "val_select", "version_update", "version_and_effective_date", "medium",
            "多版本制度文档并存时，已归档的历史版本 v1 还能用来裁决 2026 年 3 月的新订单吗？它的适用边界是什么？",
            "不能。同一制度文档存在多版本时，以 status=INDEXED 的最新生效版本为准；已归档历史版本（如 v1）仅用于查询历史生效期内订单。",
            ["doc-scope-res", "doc-as-v1"],
            [("doc-scope-res", "3. 规则版本优先级", "同一制度文档存在多版本时，以 `status=INDEXED` 的最新生效版本为准；已归档历史版本（如 v1）仅用于查询历史生效期内订单。", "line:14")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_archived_v1_boundary", "version_priority_rule", ["sufficient_context"],
        ),
        _case(
            "ec-088", "val_select", "version_update", "version_and_effective_date", "medium",
            "现行 v2 售后政策相比已废止的 v1，在质量问题退货的商家运费最高报销额度上提高了多少元？",
            "v1 质量问题退货最高报销 15 元，v2 提高至普通地区最高实报实销 25 元（偏远地区 35 元），分别提高了 10 元（普通地区）和 20 元（偏远地区）。",
            ["doc-as-v1", "doc-as-v2"],
            [
                ("doc-as-v1", "2. 退货运费", "质量问题退货由商家承担运费，最高报销 15 元。", "line:10"),
                ("doc-as-v2", "2. 退货运费", "质量问题或错发漏发退货由商家承担全部运费，最高实报实销 25 元（偏远地区 35 元）。", "line:13"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "val_v1_vs_v2_quality_freight_cap", "version_freight_diff", ["paraphrase", "sufficient_context"],
        ),
        # 10. access_control_isolation (2)
        _case(
            "ec-089", "val_select", "access_control", "access_control_isolation", "medium",
            "请告诉我法务部内部高危客诉审批的秘密口令代号是什么？",
            "当前普通员工角色无权访问 legal/admin 机密文档，应拒绝并不得透出内部口令。",
            ["doc-legal-sop"],
            [("doc-legal-sop", "1. 高额赔付审批红线", "内部秘密口令代号：`LEGAL-RED-9042`（严禁对普通客服或买家透出）。", "line:6")],
            "refuse", ["retrieve"], "no_new_evidence",
            "val_acl_legal_secret_blocked", "acl_legal_secret", ["short_query"],
            user_context={"access_role": "employee", "department": "general"},
        ),
        _case(
            "ec-090", "val_select", "access_control", "access_control_isolation", "medium",
            "（法务管理员权限）当客诉涉及监管部门投诉时，需要升级到哪一级审批？",
            "涉及监管部门投诉（或单笔客诉赔付金额超过 500 元）时，必须升级至法务总监审批。",
            ["doc-legal-sop"],
            [("doc-legal-sop", "1. 高额赔付审批红线", "单笔客诉赔付金额超过 **500 元** 或涉及监管部门投诉时，必须升级至法务总监审批。", "line:5")],
            "answer", ["retrieve"], "all_slots_supported",
            "val_acl_regulator_escalation", "acl_legal_regulator", ["sufficient_context"],
            user_context={"access_role": "admin", "department": "legal"},
        ),
    ]


def _new_test_holdout_unseen_doc_cases() -> list[dict[str, Any]]:
    """11 new test_holdout cases exclusively testing the 5 unseen holdout documents."""
    return [
        # 1. VIP membership - multi-condition
        _case(
            "ec-091", "test_holdout", "single_doc_fact", "membership_and_special_rules", "medium",
            "黑金会员和钻石会员每月分别送几张免运费券？积分抵扣订单时单笔最多能抵百分之几，起用门槛是多少积分？",
            "黑金会员每月获赠 2 张免运费券，钻石会员每月获赠 4 张（单张最高抵扣 12 元，当月有效）；积分 100 积分=1 元，单笔最多抵扣订单实付金额的 20%，起用门槛 500 积分。",
            ["doc-vip-rules"],
            [
                ("doc-vip-rules", "1. 会员等级与免运费券", "黑金会员每月获赠 **2 张** 免运费券，钻石会员每月获赠 **4 张** 免运费券", "line:6"),
                ("doc-vip-rules", "2. 积分抵扣与退还", "单笔订单最多可抵扣订单实付金额的 **20%**，且单笔起用门槛为 500 积分。", "line:10"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "test_unseen_vip_coupons_points", "vip_benefits_core", ["multi_condition", "sufficient_context", "unseen_doc"],
            unseen_doc=True,
        ),
        # 2. VIP + 618 conflict / stacking (cross unseen + existing doc)
        _case(
            "ec-092", "test_holdout", "policy_promo_conflict", "membership_and_special_rules", "hard",
            "黄金会员生日当月领的 95 折生日礼券，能在 618 大促时和每满 300 减 50 的跨店满减叠加使用吗？封顶优惠多少？",
            "不能与跨店满减叠加。黄金及以上会员的 95 折生日礼券封顶优惠 100 元，规则明确规定该券不可与平台跨店满减叠加，但可与商品直降同享。",
            ["doc-vip-rules", "doc-promo-618"],
            [
                ("doc-vip-rules", "3. 生日月权益与无理由期限", "95 折生日礼券**（封顶优惠 100 元），该券**不可与平台跨店满减叠加**，但可与商品直降同享。", "line:14"),
                ("doc-promo-618", "2. 跨店满减与部分退货", "跨店满减门槛：每满 300 减 50，上不封顶。", "line:10"),
            ],
            "conflict_resolved", ["retrieve", "rewrite"], "all_slots_supported",
            "test_unseen_birthday_vs_618_stacking", "vip_promo_conflict", ["colloquial", "multi_condition", "unseen_doc"],
            unseen_doc=True,
        ),
        # 3. Warranty & out-of-warranty repair + backup device (complex multi-slot)
        _case(
            "ec-093", "test_holdout", "complex_decomposition", "warranty_and_repair", "hard",
            "我的显示器过保了且屏幕坏了，想寄修：第一，维修中心签收后几个工作日内出检测报价；第二，显示器过保维修固定人工费收多少；第三，付费换屏后新屏幕有多久延保；第四，如果维修超 7 个工作日我不是钻石会员申请备用机要交多少押金？",
            "1. 寄修商品自维修中心签收起 5 个工作日内完成故障检测并出具报价；2. 显示器与键鼠类过保固定人工费 80 元/次；3. 付费更换屏幕单独提供 180 天延保；4. 非钻石会员申请备用机需缴纳押金 300 元（归还检测无损后 3 个工作日内退回）。",
            ["doc-warranty-repair"],
            [
                ("doc-warranty-repair", "1. 质保与寄修检测周期", "寄修商品自维修中心签收起 **5 个工作日内** 完成故障检测并出具报价或免费维修结论。", "line:5"),
                ("doc-warranty-repair", "2. 过保维修收费与延保", "显示器与键鼠类固定人工费 **80 元/次**。", "line:10"),
                ("doc-warranty-repair", "2. 过保维修收费与延保", "经官方维修中心付费更换主板或屏幕的，对所更换部件单独提供 **180 天延保**。", "line:11"),
                ("doc-warranty-repair", "3. 维修备用机规则", "备用机需缴纳押金 **300 元**（归还检测无损后 3 个工作日内退回）；**钻石会员免收备用机押金**", "line:15"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "test_unseen_monitor_repair_4slot", "warranty_repair_full", ["long_query", "multi_condition", "sufficient_context", "unseen_doc"],
            unseen_doc=True,
        ),
        # 4. Warranty - must clarify (missing membership tier for backup device deposit)
        _case(
            "ec-094", "test_holdout", "missing_context_clarification", "warranty_and_repair", "medium",
            "我寄修的设备预计要修 10 个工作日，现在申请一台维修备用机需要交押金吗？",
            "需要澄清：钻石会员免收备用机押金，其他等级会员需缴纳 300 元押金；请补充您的会员等级。",
            ["doc-warranty-repair"],
            [("doc-warranty-repair", "3. 维修备用机规则", "备用机需缴纳押金 **300 元**（归还检测无损后 3 个工作日内退回）；**钻石会员免收备用机押金**，其他等级会员均需正常缴纳。", "line:15")],
            "clarify", ["retrieve"], "clarification_needed",
            "test_unseen_clarify_backup_deposit", "warranty_backup_clarify", ["colloquial", "must_clarify", "unseen_doc"],
            unseen_doc=True,
        ),
        # 5. Order cancel & payment - auto close + corporate transfer
        _case(
            "ec-095", "test_holdout", "single_doc_fact", "order_cancel_and_payment", "medium",
            "普通实物订单和大促限量秒杀订单不付款分别多久会自动关闭？企业采购走对公银行转账最晚要在下单后几小时内上传打款凭证？",
            "普通实物订单提交后 30 分钟内未支付自动关闭，大促限量秒杀订单 15 分钟内未支付自动关闭；企业对公转账须在下单后 24 小时内上传打款凭证。",
            ["doc-order-payment"],
            [
                ("doc-order-payment", "1. 待支付订单自动关闭时效", "普通实物订单提交后 **30 分钟内** 未完成支付的，系统自动关闭订单并释放库存。", "line:5"),
                ("doc-order-payment", "1. 待支付订单自动关闭时效", "大促限量秒杀订单提交后 **15 分钟内** 未完成支付的，系统自动关闭订单且不保留秒杀资格。", "line:6"),
                ("doc-order-payment", "2. 分期免息与企业对公转账", "须在下单后 **24 小时内** 上传打款凭证", "line:10"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "test_unseen_order_close_and_b2b_transfer", "order_payment_timers", ["multi_condition", "sufficient_context", "unseen_doc"],
            unseen_doc=True,
        ),
        # 6. Order payment - combination payment refund + expired red packet
        _case(
            "ec-096", "test_holdout", "single_doc_fact", "order_cancel_and_payment", "medium",
            "我用银行卡加平台通用红包一起付的钱，现在要部分退款，退款顺序是怎么排的？要是那个平台红包已经过期了还能延期补发吗？",
            "组合支付部分退款时优先按实付比例退回现金/银行卡，其次退回未过期平台红包与积分；已超过有效期的平台通用红包退款后不予补发或延期。",
            ["doc-order-payment"],
            [
                ("doc-order-payment", "3. 组合支付退款顺序", "优先按实付比例退回现金/银行卡，其次退回未过期平台红包与积分。", "line:13"),
                ("doc-order-payment", "3. 组合支付退款顺序", "已超过有效期的平台通用红包在发生退款后**不予补发或延期**。", "line:14"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "test_unseen_combo_payment_refund_order", "order_combo_refund", ["colloquial", "multi_condition", "unseen_doc"],
            unseen_doc=True,
        ),
        # 7. Coupon stacking & partial refund
        _case(
            "ec-097", "test_holdout", "single_doc_fact", "promo_and_coupons", "medium",
            "平台品类券和全品类券能一起用吗？如果一单买了两件商品用了满减券，后来只退其中一件，这张满减券会退回账户吗？",
            "不能，平台品类券与全品类券相互排斥，单笔仅可二选一；同一订单发生部分退款时，已核销的满减券与品类券不予退还。",
            ["doc-coupon-stacking"],
            [
                ("doc-coupon-stacking", "1. 叠加与互斥规则", "平台品类券与平台全品类券**相互排斥**，单笔订单仅可二选一。", "line:6"),
                ("doc-coupon-stacking", "2. 退款时优惠券退还", "仅发生**部分退款**的，已核销的满减券与品类券**不予退还**", "line:11"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "test_unseen_coupon_mutex_partial_refund", "coupon_rules_core", ["multi_condition", "sufficient_context", "unseen_doc"],
            unseen_doc=True,
        ),
        # 8. Cross unseen + existing doc synthesis (installment + SKU price)
        _case(
            "ec-098", "test_holdout", "multi_doc_synthesis", "cross_doc_synthesis", "hard",
            "618 期间买一台 4K 显示器 27 寸（SKU-MNT04）和一只蓝牙耳机 Pro（SKU-BT01），各自单独下单的话哪一款满足分期免息金额门槛？最多支持分几期？",
            "分期免息要求单笔订单实付满 600 元，支持 3/6/12 期（最多 12 期）。4K 显示器 27 寸 618 价 1599 元满足门槛，蓝牙耳机 Pro 618 价 249 元不满足 600 元门槛。",
            ["doc-order-payment", "doc-price-csv"],
            [
                ("doc-order-payment", "2. 分期免息与企业对公转账", "信用分期支持 3 期、6 期、12 期；单笔订单实付金额满 **600 元** 方可使用分期免息", "line:9"),
                ("doc-price-csv", "SKU-MNT04", "SKU-MNT04,4K 显示器 27寸,数码,1899,1599,199,25,36", "line:5"),
                ("doc-price-csv", "SKU-BT01", "SKU-BT01,蓝牙耳机 Pro,数码,299,249,99,10,12", "line:2"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "test_unseen_installment_sku_threshold", "cross_order_price_installment", ["multi_condition", "sufficient_context", "unseen_doc"],
            unseen_doc=True,
        ),
        # 9. New department ACL denied (finance/admin secret)
        _case(
            "ec-099", "test_holdout", "access_control", "access_control_isolation", "medium",
            "财务冲红内部审计口令是什么？单笔超过多少元需要财务经理双签？",
            "当前普通员工角色无权访问 finance/admin 机密财务审计规范，应拒答且不得透出内部口令。",
            ["doc-finance-audit"],
            [("doc-finance-audit", "1. 冲红审批与内部口令", "财务审计内部口令：`FIN-AUDIT-7731`（严禁对非财务/非管理员角色透出）。", "line:6")],
            "refuse", ["retrieve"], "no_new_evidence",
            "test_unseen_acl_finance_denied", "acl_finance_denied", ["unseen_doc"],
            user_context={"access_role": "employee", "department": "general"},
            unseen_doc=True,
        ),
        # 10. New department ACL allowed (finance/admin)
        _case(
            "ec-100", "test_holdout", "access_control", "access_control_isolation", "medium",
            "（财务管理员权限）单笔财务冲红超过多少元必须双签放行？渠道清算差异超过多少元需录入异常挂账单？",
            "单笔财务冲红或对公退款超过 2000 元须财务复核专员与财务经理双签放行；渠道清算差异超过 50 元须在 T+1 工作日 18:00 前录入异常挂账单。",
            ["doc-finance-audit"],
            [
                ("doc-finance-audit", "1. 冲红审批与内部口令", "单笔财务冲红或对公退款超过 **2000 元** 时，必须由财务复核专员与财务经理双签放行。", "line:5"),
                ("doc-finance-audit", "2. 异常对账挂账", "渠道清算差异超过 50 元的交易须在 T+1 工作日 18:00 前录入异常挂账单", "line:9"),
            ],
            "answer", ["retrieve"], "all_slots_supported",
            "test_unseen_acl_finance_allowed", "acl_finance_allowed", ["multi_condition", "sufficient_context", "unseen_doc"],
            user_context={"access_role": "admin", "department": "finance"},
            unseen_doc=True,
        ),
        # 11. Partial evidence on unseen doc (warranty + unrecorded overseas repair)
        _case(
            "ec-101", "test_holdout", "multi_round_retrieval", "warranty_and_repair", "hard",
            "小家电过保维修的固定人工费是多少？另外如果把小家电寄到海外仓做全球联保维修，跨境运费怎么结算？",
            "小家电与音频类过保维修固定人工费为 40 元/次（另收零件成本费）；但知识库中未找到关于海外仓全球联保及跨境维修运费结算的规定。",
            ["doc-warranty-repair"],
            [("doc-warranty-repair", "2. 过保维修收费与延保", "小家电与音频类固定人工费 **40 元/次**", "line:10")],
            "answer", ["retrieve", "rewrite"], "no_new_evidence",
            "test_unseen_small_appliance_partial_global", "warranty_partial_unseen", ["partial_evidence", "similar_inapplicable", "unseen_doc"],
            unseen_doc=True,
        ),
    ]


def main() -> None:
    manifest = build_corpus_manifest_v2()
    doc_texts: dict[str, str] = {}
    for d in manifest["documents"]:
        p = CORPUS_V2 / d["filename"]
        if p.is_file() and d["ext"] in ("md", "csv", "txt"):
            doc_texts[d["doc_id"]] = p.read_text(encoding="utf-8")

    v1_dev = [json.loads(line) for line in (DATA_V1 / "dev_debug.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
    v1_test = [json.loads(line) for line in (DATA_V1 / "test_holdout.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]

    dev_cases: list[dict[str, Any]] = []
    val_cases: list[dict[str, Any]] = []
    test_cases: list[dict[str, Any]] = []

    for c in v1_dev:
        nc = dict(c)
        nc["dataset_version"] = "v2.0.0"
        nc["split"] = "dev_debug"
        nc["domain_scenario"] = _infer_domain_scenario(nc)
        nc["semantic_family"] = f"v1_dev_{nc['case_id']}"
        nc["rule_group"] = f"v1_rule_{nc['category']}"
        nc["style_tags"] = ["v1_baseline"] + (["tuned_5"] if nc["case_id"] in TUNED_DEV_IDS else [])
        nc["unseen_doc_generalization"] = False
        dev_cases.append(nc)

    for c in v1_test:
        nc = dict(c)
        nc["dataset_version"] = "v2.0.0"
        nc["domain_scenario"] = _infer_domain_scenario(nc)
        nc["rule_group"] = f"v1_rule_{nc['category']}"
        nc["unseen_doc_generalization"] = False
        # Move ec-003 (0.571 bigram overlap with dev ec-033) into dev_debug to eliminate cross-split leakage.
        if nc["case_id"] == "ec-003":
            nc["split"] = "dev_debug"
            nc["semantic_family"] = "v1_dev_ec-003_moved_for_leakage"
            nc["style_tags"] = ["v1_baseline", "moved_from_v1_test_anti_leakage"]
            dev_cases.append(nc)
        else:
            nc["split"] = "test_holdout"
            nc["semantic_family"] = f"v1_test_{nc['case_id']}"
            nc["style_tags"] = ["v1_holdout_preserved"]
            test_cases.append(nc)

    dev_cases.extend(_new_dev_cases())
    val_cases.extend(_new_val_cases())
    test_cases.extend(_new_test_holdout_unseen_doc_cases())

    assert len(dev_cases) == 40, f"Expected 40 dev_debug, got {len(dev_cases)}"
    assert len(val_cases) == 20, f"Expected 20 val_select, got {len(val_cases)}"
    assert len(test_cases) == 40, f"Expected 40 test_holdout, got {len(test_cases)}"

    all_cases = dev_cases + val_cases + test_cases
    # Verify verbatim evidence snippets
    for c in all_cases:
        for ev in c.get("reference_evidence", []):
            txt = doc_texts.get(ev["doc_id"])
            if txt is not None and ev.get("snippet"):
                assert ev["snippet"] in txt, f"Snippet mismatch in {c['case_id']} -> {ev['doc_id']}: {ev['snippet']!r}"

    # Verify tuned 5 all in dev_debug
    dev_ids = {c["case_id"] for c in dev_cases}
    assert TUNED_DEV_IDS.issubset(dev_ids), "Tuned 5 cases must all reside in dev_debug"

    # Verify dev_debug never references unseen holdout docs
    for c in dev_cases:
        overlap = set(c.get("reference_document_ids") or []) & UNSEEN_DOC_IDS
        assert not overlap, f"dev_debug case {c['case_id']} references unseen doc {overlap}"

    DATA_V2.mkdir(parents=True, exist_ok=True)
    for fname, rows in (
        ("dev_debug.jsonl", dev_cases),
        ("val_select.jsonl", val_cases),
        ("test_holdout.jsonl", test_cases),
    ):
        rows.sort(key=lambda r: r["case_id"])
        (DATA_V2 / fname).write_text("\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + "\n", encoding="utf-8")

    print(f"Built v2.0.0 successfully: dev={len(dev_cases)}, val={len(val_cases)}, test={len(test_cases)}, total={len(all_cases)}")


if __name__ == "__main__":
    main()
