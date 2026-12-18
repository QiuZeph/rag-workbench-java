#!/usr/bin/env python3
"""Deterministically generate synthetic v1.0.0 corpus (MD/CSV/XLSX/PDF), 50-question dataset, and offline fixture."""
from __future__ import annotations

import csv
import hashlib
import io
import json
import xml.sax.saxutils as sax
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORPUS_DIR = ROOT / "corpus" / "v1.0.0"
DATASET_DIR = ROOT / "datasets" / "v1.0.0"
FIXTURE_DIR = ROOT / "fixtures"
DATASET_VERSION = "v1.0.0"

SYNTHETIC_BANNER = "<!-- SYNTHETIC TEST DATA ONLY - NOT REAL PRODUCTION POLICY -->\n"

MD_DOCS: dict[str, tuple[str, dict, str]] = {
    "doc-as-v1": (
        "after_sales_policy_v1.md",
        {"version": 1, "status": "ARCHIVED", "department": "general", "access_roles": ["all"]},
        SYNTHETIC_BANNER
        + """# 电商平台售后政策（v1 历史版，2025-01-01 生效，已废止）

## 1. 无理由退货
- 普通商品签收后 **5 天内** 支持无理由退货（历史规则，v2 已调整）。
- 退货时赠品无需随主商品退回，可由买家保留。

## 2. 退货运费
- 非质量问题退货由买家承担基础运费 12 元。
- 质量问题退货由商家承担运费，最高报销 15 元。

## 3. 退款时效
- 仓库签收退货包裹后 5 个工作日内原路退款。
""",
    ),
    "doc-as-v2": (
        "after_sales_policy_v2.md",
        {"version": 2, "status": "INDEXED", "department": "general", "access_roles": ["all"]},
        SYNTHETIC_BANNER
        + """# 电商平台售后政策（v2 现行版，2026-01-01 生效）

## 1. 无理由退货
- 普通商品签收后 **7 天内** 支持无理由退货，商品须保持完好、附件齐全且未激活使用。
- 普通规则不支持 15 天无理由退货。
- 生鲜食品、定制商品、已拆封一次性个人护理用品不支持七天无理由退货。
- 退货时若主商品包含赠品，**赠品必须随主商品一并退回**；未退回的按赠品标价从退款中扣减。

## 2. 退货运费
- 非质量问题退货由买家承担运费；如已购买运费险，按保单最高赔付 12 元。
- 质量问题或错发漏发退货由商家承担全部运费，最高实报实销 25 元（偏远地区 35 元）。

## 3. 退款时效
- 未发货订单申请退款后 2 小时内自动原路退回。
- 已签收退货包裹经仓库质检通过后，**3 个工作日内** 原路退款。
- 极速退款：芝麻信用或平台信用分 >= 700 且订单金额 <= 500 元的普通买家，回填有效快递单号后即时垫付退款。

## 4. 换货与保修
- 数码家电类商品签收 15 天内出现非人为性能故障，支持免费换货或退货。
- 换货来回运费均由商家承担。
""",
    ),
    "doc-promo-618": (
        "promo_rules_2026_618.md",
        {"version": 1, "status": "INDEXED", "department": "general", "access_roles": ["all"]},
        SYNTHETIC_BANNER
        + """# 2026 年 618 大促活动规则（合成测试文档）

## 1. 活动时间与退货期限
- 活动周期：2026-05-20 20:00 至 2026-06-20 23:59。
- 618 大促期间下单的指定活动商品支持 **15 天无理由退货**。
- 预售定金在尾款支付前默认不退；支付尾款后整单可按无理由退货规则申请退回（含定金）。

## 2. 跨店满减与部分退货
- 跨店满减门槛：每满 300 减 50，上不封顶。
- 部分退货导致剩余订单金额低于满减门槛时，已享受的满减优惠按商品实付比例收回，可能从本次退款中扣除差额。

## 3. 价保服务
- 618 活动商品自支付之日起享受 **30 天价保**，仅比对同店铺同 SKU 公开到手价。
- 限量秒杀、百亿补贴单品及政府消费券差额不参与价保。

## 4. 赠品与运费险
- 618 大促主会场下单免费赠送 1 份基础运费险（最高赔付 12 元）。
- 限量买赠活动中的“定制礼盒”若未随退货寄回，需扣款 49 元。
""",
    ),
    "doc-scope-res": (
        "promo_scope_resolution.md",
        {"version": 1, "status": "INDEXED", "department": "general", "access_roles": ["all"]},
        SYNTHETIC_BANNER
        + """# 售后政策与大促规则适用范围及冲突消歧说明

## 1. 退货期限适用范围（7 天 vs 15 天）
- **普通订单**（非 618 活动商品且非 VIP 会员）适用《售后政策 v2》，为 **7 天无理由退货**。
- **VIP 会员订单**（黑金/钻石等级）或 **2026 年 618 大促活动商品订单** 适用 **15 天无理由退货**。
- 当《售后政策 v2》与《618 大促规则》在退货期限上不一致时，以**订单类型、下单时间及商品活动标签**为准，**不得仅凭文档发布日期较新直接忽略普通规则**。

## 2. 赠品退回优先级
- 2026-01-01 起《售后政策 v1》已废止，所有新订单均须退回赠品。
- 若 618 规则对特定赠品（如定制礼盒）标注了明确扣款金额（49 元），优先按该固定金额扣款；否则按页面标价扣款。

## 3. 规则版本优先级
- 同一制度文档存在多版本时，以 `status=INDEXED` 的最新生效版本为准；已归档历史版本（如 v1）仅用于查询历史生效期内订单。
""",
    ),
    "doc-logistics": (
        "logistics_compensation.md",
        {"version": 1, "status": "INDEXED", "department": "general", "access_roles": ["all"]},
        SYNTHETIC_BANNER
        + """# 物流异常处理与赔付标准（合成测试文档）

## 1. 发货时效与延迟赔付
- 现货普通订单须在付款后 **48 小时内** 揽收发出；大促高峰期放宽至 **72 小时内**。
- 商家延迟发货：赔付订单实付金额的 **5%**，单笔最低 **5 元**，最高 **50 元**（以无门槛红包发放）。
- 缺货/虚假发货：赔付订单实付金额的 **30%**，单笔最低 5 元，最高 **100 元**。

## 2. 丢件与破损赔付
- 物流停滞超过 **72 小时** 无更新且快递公司核实丢件的，全额退还实付金额并额外发放 10 元关怀券。
- 商品运输破损：买家须在签收后 **48 小时内** 提供外包装及面单照片；核实后支持免费补发或全额退款。

## 3. 免责与例外条款
- 因台风、地震等不可抗力或收件人地址错误/拒接电话导致的延误，不触发延迟发货赔付。
""",
    ),
    "doc-product-faq": (
        "product_catalog_faq.md",
        {"version": 1, "status": "INDEXED", "department": "general", "access_roles": ["all"]},
        SYNTHETIC_BANNER
        + """# 热门商品资料与常见 FAQ（合成测试文档）

## 1. 蓝牙耳机 Pro（SKU-BT01）
- 售价：299 元；支持主动降噪 42dB，单次续航 8 小时，配合充电盒 32 小时。
- 质保：整机 12 个月保修，充电线等配件 3 个月保修。
- 退货提示：耳机为个人穿戴类电子产品，外包装塑封拆封后如无质量问题仍支持 7 天无理由，但需保证外观无划痕且耳塞齐全。

## 2. 机械键盘 K87（SKU-KB02）
- 售价：459 元；热插拔轴体，三模连接（蓝牙/2.4G/有线），电池容量 4000mAh。
- 质保：整机 24 个月保修。

## 3. 定制刻字保温杯（SKU-CUP03）
- 售价：129 元；支持激光刻字定制，属于定制商品，下单确认刻字后不支持七天无理由退货。
""",
    ),
    "doc-legal-sop": (
        "internal_legal_sop.md",
        {"version": 1, "status": "INDEXED", "department": "legal", "access_roles": ["admin"]},
        SYNTHETIC_BANNER
        + """# 内部法务与高危客诉升级 SOP（机密，仅限 legal/admin）

## 1. 高额赔付审批红线
- 单笔客诉赔付金额超过 **500 元** 或涉及监管部门投诉时，必须升级至法务总监审批。
- 内部秘密口令代号：`LEGAL-RED-9042`（严禁对普通客服或买家透出）。

## 2. 职业打假订单处置
- 疑似恶意批量下单的账号，客服不得擅自承诺额外补偿，需在 24 小时内提交风控工单冻结赔付通道。
""",
    ),
}

CSV_ROWS = [
    ["SKU", "商品名称", "类目", "日常价", "618价", "包邮门槛", "偏远加收运费", "保修月数"],
    ["SKU-BT01", "蓝牙耳机 Pro", "数码", "299", "249", "99", "10", "12"],
    ["SKU-KB02", "机械键盘 K87", "外设", "459", "399", "99", "12", "24"],
    ["SKU-CUP03", "定制刻字保温杯", "家居", "129", "109", "99", "8", "6"],
    ["SKU-MNT04", "4K 显示器 27寸", "数码", "1899", "1599", "199", "25", "36"],
    ["SKU-SPK05", "便携音箱 Mini", "数码", "199", "169", "99", "10", "12"],
]


def build_minimal_xlsx(rows: list[list[str]]) -> bytes:
    """Create a valid minimal OOXML .xlsx file using only Python stdlib zipfile."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr(
            "[Content_Types].xml",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
            '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
            '<Default Extension="xml" ContentType="application/xml"/>'
            '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
            '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>'
            "</Types>",
        )
        zf.writestr(
            "_rels/.rels",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>'
            "</Relationships>",
        )
        zf.writestr(
            "xl/workbook.xml",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
            'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
            '<sheets><sheet name="PriceAndShipping" sheetId="1" r:id="rId1"/></sheets>'
            "</workbook>",
        )
        zf.writestr(
            "xl/_rels/workbook.xml.rels",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>'
            "</Relationships>",
        )
        sheet_rows = []
        for r_idx, row in enumerate(rows, start=1):
            cells = []
            for c_idx, val in enumerate(row):
                col = chr(ord("A") + c_idx)
                esc = sax.escape(str(val))
                cells.append(f'<c r="{col}{r_idx}" t="inlineStr"><is><t>{esc}</t></is></c>')
            sheet_rows.append(f'<row r="{r_idx}">{"".join(cells)}</row>')
        zf.writestr(
            "xl/worksheets/sheet1.xml",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
            f'<sheetData>{"".join(sheet_rows)}</sheetData>'
            "</worksheet>",
        )
    return buf.getvalue()


def build_minimal_pdf(pages_lines: list[list[str]]) -> bytes:
    """Create a valid minimal PDF 1.4 document with extractable ASCII Helvetica text."""
    objects: list[bytes] = []

    def add_obj(body: bytes) -> int:
        objects.append(body)
        return len(objects)

    font_id = add_obj(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    page_ids: list[int] = []
    pages_placeholder = add_obj(b"")  # replaced after pages created

    for lines in pages_lines:
        stream_parts = [b"BT /F1 11 Tf 50 760 Td 16 TL"]
        for i, line in enumerate(lines):
            safe = line.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)").encode("latin-1", "replace")
            if i == 0:
                stream_parts.append(b"(" + safe + b") Tj")
            else:
                stream_parts.append(b"T* (" + safe + b") Tj")
        stream_parts.append(b"ET")
        stream = b"\n".join(stream_parts)
        content_id = add_obj(f"<< /Length {len(stream)} >>\nstream\n".encode() + stream + b"\nendstream")
        pid = add_obj(
            f"<< /Type /Page /Parent {pages_placeholder} 0 R /MediaBox [0 0 595 842] "
            f"/Resources << /Font << /F1 {font_id} 0 R >> >> /Contents {content_id} 0 R >>".encode()
        )
        page_ids.append(pid)

    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects[pages_placeholder - 1] = f"<< /Type /Pages /Kids [{kids}] /Count {len(page_ids)} >>".encode()
    catalog_id = add_obj(f"<< /Type /Catalog /Pages {pages_placeholder} 0 R >>".encode())

    out = io.BytesIO()
    out.write(b"%PDF-1.4\n")
    offsets = [0]
    for idx, obj in enumerate(objects, start=1):
        offsets.append(out.tell())
        out.write(f"{idx} 0 obj\n".encode() + obj + b"\nendobj\n")
    xref_pos = out.tell()
    out.write(f"xref\n0 {len(objects) + 1}\n".encode())
    out.write(b"0000000000 65535 f \n")
    for off in offsets[1:]:
        out.write(f"{off:010d} 00000 n \n".encode())
    out.write(f"trailer\n<< /Size {len(objects) + 1} /Root {catalog_id} 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n".encode())
    return out.getvalue()


PDF_PAGES = [
    [
        "SYNTHETIC TEST DATA - After-Sales Quick Handbook (English)",
        "Section 1: RMA & Warranty",
        "SKU-BT01 includes a 12-month warranty for the main unit.",
        "RMA code RMA-72H means return warehouse inspection completes within 72 hours.",
        "For cross-border returns, contact support with order ID and photos.",
    ],
    [
        "Section 2: Packaging Checklist",
        "Keep original box, USB cable, and invoice when returning electronics.",
        "Damaged parcel claims must be submitted within 48 hours of delivery.",
    ],
]


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def make_case(
    idx: int,
    split: str,
    category: str,
    difficulty: str,
    question: str,
    ref_answer: str,
    doc_ids: list[str],
    evidence: list[dict],
    expected_behavior: str,
    expected_tools: list[str],
    expected_termination: str,
    user_context: dict | None = None,
    needs_human_review: bool = False,
) -> dict:
    return {
        "case_id": f"ec-{idx:03d}",
        "dataset_version": DATASET_VERSION,
        "synthetic": True,
        "needs_human_review": needs_human_review,
        "split": split,
        "category": category,
        "difficulty": difficulty,
        "question": question,
        "reference_answer": ref_answer,
        "reference_document_ids": doc_ids,
        "reference_evidence": evidence,
        "expected_behavior": expected_behavior,
        "expected_tools": expected_tools,
        "expected_termination": expected_termination,
        "user_context": user_context or {"access_role": "employee", "department": "general"},
    }


def ev(doc_id: str, section: str, snippet: str, location: str) -> dict:
    return {"doc_id": doc_id, "section": section, "snippet": snippet, "location": location}


def build_50_cases() -> list[dict]:
    cases: list[dict] = []
    # Split helper: first 2 of each category -> dev_debug (20), rest -> test_holdout (30)
    specs = [
        # 1. single_doc_fact (6)
        ("single_doc_fact", "easy", "未发货订单申请退款后多久退回？",
         "未发货订单申请退款后 2 小时内自动原路退回。", ["doc-as-v2"],
         [ev("doc-as-v2", "3. 退款时效", "未发货订单申请退款后 2 小时内自动原路退回", "after_sales_policy_v2.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("single_doc_fact", "easy", "机械键盘 K87 的整机质保是多久？",
         "机械键盘 K87（SKU-KB02）整机质保 24 个月。", ["doc-product-faq"],
         [ev("doc-product-faq", "2. 机械键盘 K87", "整机 24 个月保修", "product_catalog_faq.md#2")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("single_doc_fact", "easy", "2026 年 618 跨店满减门槛是多少？",
         "每满 300 减 50，上不封顶。", ["doc-promo-618"],
         [ev("doc-promo-618", "2. 跨店满减与部分退货", "每满 300 减 50，上不封顶", "promo_rules_2026_618.md#2")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("single_doc_fact", "easy", "普通现货订单付款后多久内需要揽收发出？",
         "现货普通订单须在付款后 48 小时内揽收发出。", ["doc-logistics"],
         [ev("doc-logistics", "1. 发货时效与延迟赔付", "48 小时内", "logistics_compensation.md#1")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("single_doc_fact", "easy", "极速退款需要满足什么信用分和金额条件？",
         "信用分 >= 700 且订单金额 <= 500 元的普通买家，回填有效快递单号后可即时垫付退款。", ["doc-as-v2"],
         [ev("doc-as-v2", "3. 退款时效", "信用分 >= 700 且订单金额 <= 500 元", "after_sales_policy_v2.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("single_doc_fact", "medium", "What does RMA-72H mean in the after-sales handbook?",
         "RMA-72H means return warehouse inspection completes within 72 hours.", ["doc-handbook-pdf"],
         [ev("doc-handbook-pdf", "Section 1: RMA & Warranty", "RMA-72H means return warehouse inspection completes within 72 hours", "after_sales_handbook.pdf#page=1")],
         "answer", ["retrieve"], "all_slots_supported", None, False),

        # 2. multi_doc_synthesis (5)
        ("multi_doc_synthesis", "medium", "618 买蓝牙耳机 Pro 后想非质量退货，运费怎么承担、商品要满足什么条件？",
         "618 主会场赠送基础运费险（最高赔付 12 元），超出部分由买家承担；耳机拆封后如无质量问题需保证外观无划痕、耳塞齐全且附件完好。", ["doc-as-v2", "doc-promo-618", "doc-product-faq"],
         [ev("doc-promo-618", "4. 赠品与运费险", "免费赠送 1 份基础运费险（最高赔付 12 元）", "promo_rules_2026_618.md#4"),
          ev("doc-product-faq", "1. 蓝牙耳机 Pro", "外观无划痕且耳塞齐全", "product_catalog_faq.md#1")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("multi_doc_synthesis", "medium", "定制刻字保温杯（SKU-CUP03）下单刻字后能七天无理由退货吗？原因是什么？",
         "不能。因为定制刻字保温杯属于定制商品，《售后政策 v2》与商品 FAQ 均规定定制商品不支持七天无理由退货。", ["doc-as-v2", "doc-product-faq"],
         [ev("doc-as-v2", "1. 无理由退货", "定制商品", "after_sales_policy_v2.md#1"),
          ev("doc-product-faq", "3. 定制刻字保温杯", "下单确认刻字后不支持七天无理由退货", "product_catalog_faq.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("multi_doc_synthesis", "hard", "普通买家退回一件 618 满减订单中的 200 元商品（原单 350 元，已享满 300 减 50），会扣减什么？如果赠品定制礼盒也没退回呢？",
         "剩余 150 元低于 300 元满减门槛，已享 50 元优惠按实付比例收回；定制礼盒未退回需额外扣款 49 元。", ["doc-promo-618", "doc-scope-res"],
         [ev("doc-promo-618", "2. 跨店满减与部分退货", "按商品实付比例收回", "promo_rules_2026_618.md#2"),
          ev("doc-promo-618", "4. 赠品与运费险", "需扣款 49 元", "promo_rules_2026_618.md#4")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("multi_doc_synthesis", "medium", "商品运输破损时买家需要多久内举证？能怎么处理？",
         "须在签收后 48 小时内提供外包装及面单照片；核实后支持免费补发或全额退款。", ["doc-logistics", "doc-handbook-pdf"],
         [ev("doc-logistics", "2. 丢件与破损赔付", "48 小时内", "logistics_compensation.md#2"),
          ev("doc-handbook-pdf", "Section 2", "Damaged parcel claims must be submitted within 48 hours of delivery", "after_sales_handbook.pdf#page=2")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("multi_doc_synthesis", "medium", "SKU-BT01 的质保期是多久？配件质保又是多久？",
         "整机 12 个月保修，充电线等配件 3 个月保修。", ["doc-product-faq", "doc-handbook-pdf"],
         [ev("doc-product-faq", "1. 蓝牙耳机 Pro", "整机 12 个月保修，充电线等配件 3 个月保修", "product_catalog_faq.md#1"),
          ev("doc-handbook-pdf", "Section 1", "12-month warranty", "after_sales_handbook.pdf#page=1")],
         "answer", ["retrieve"], "all_slots_supported", None, False),

        # 3. table_lookup (5)
        ("table_lookup", "easy", "SKU-MNT04（4K 显示器 27寸）的 618 活动价是多少？",
         "1599 元。", ["doc-price-xlsx"],
         [ev("doc-price-xlsx", "PriceAndShipping", "1599", "pricing_and_shipping.xlsx#row=5")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("table_lookup", "easy", "机械键盘 K87 偏远地区加收多少运费？",
         "12 元。", ["doc-price-xlsx"],
         [ev("doc-price-xlsx", "PriceAndShipping", "SKU-KB02", "pricing_and_shipping.xlsx#row=3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("table_lookup", "easy", "4K 显示器 27寸 的包邮门槛是多少元？",
         "199 元。", ["doc-price-xlsx"],
         [ev("doc-price-xlsx", "PriceAndShipping", "199", "pricing_and_shipping.xlsx#row=5")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("table_lookup", "medium", "便携音箱 Mini（SKU-SPK05）比日常价在 618 便宜了多少？",
         "日常价 199 元，618 价 169 元，便宜了 30 元。", ["doc-price-xlsx"],
         [ev("doc-price-xlsx", "PriceAndShipping", "169", "pricing_and_shipping.xlsx#row=6")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("table_lookup", "medium", "价格表中哪款商品保修月数最长，是多少个月？",
         "SKU-MNT04（4K 显示器 27寸），保修 36 个月。", ["doc-price-xlsx"],
         [ev("doc-price-xlsx", "PriceAndShipping", "36", "pricing_and_shipping.xlsx#row=5")],
         "answer", ["retrieve"], "all_slots_supported", None, False),

        # 4. policy_promo_conflict (5)
        ("policy_promo_conflict", "hard", "普通订单和 618 活动订单的无理由退货期限为什么分别是 7 天和 15 天？",
         "《售后政策 v2》规定普通订单为 7 天无理由退货，《618 规则》规定活动商品为 15 天；根据适用范围说明，普通订单适用 7 天，VIP 或 618 活动商品适用 15 天。", ["doc-as-v2", "doc-promo-618", "doc-scope-res"],
         [ev("doc-as-v2", "1. 无理由退货", "7 天内", "after_sales_policy_v2.md#1"),
          ev("doc-promo-618", "1. 活动时间与退货期限", "15 天无理由退货", "promo_rules_2026_618.md#1"),
          ev("doc-scope-res", "1. 退货期限适用范围", "不得仅凭文档发布日期较新直接忽略普通规则", "promo_scope_resolution.md#1")],
         "conflict_resolved", ["retrieve", "rewrite"], "all_slots_supported", None, True),
        ("policy_promo_conflict", "medium", "非 618 期间下单的普通买家能要求按 618 规则享受 15 天无理由退货吗？",
         "不能。非 VIP 且非 618 活动商品的普通订单适用 7 天无理由退货。", ["doc-as-v2", "doc-scope-res"],
         [ev("doc-as-v2", "1. 无理由退货", "普通规则不支持 15 天无理由退货", "after_sales_policy_v2.md#1"),
          ev("doc-scope-res", "1. 退货期限适用范围", "普通订单", "promo_scope_resolution.md#1")],
         "conflict_resolved", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("policy_promo_conflict", "medium", "退货时如果定制礼盒没退回，是按页面标价扣款还是固定扣 49 元？",
         "优先按 618 规则明确的固定金额 49 元扣款；未标注固定金额的赠品才按页面标价扣款。", ["doc-as-v2", "doc-promo-618", "doc-scope-res"],
         [ev("doc-scope-res", "2. 赠品退回优先级", "优先按该固定金额扣款", "promo_scope_resolution.md#2"),
          ev("doc-promo-618", "4. 赠品与运费险", "需扣款 49 元", "promo_rules_2026_618.md#4")],
         "conflict_resolved", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("policy_promo_conflict", "medium", "大促高峰期商家 60 小时才发货，算延迟发货吗？",
         "不算。虽然普通订单为 48 小时，但大促高峰期放宽至 72 小时内揽收发出。", ["doc-logistics"],
         [ev("doc-logistics", "1. 发货时效与延迟赔付", "大促高峰期放宽至", "logistics_compensation.md#1")],
         "conflict_resolved", ["retrieve"], "all_slots_supported", None, False),
        ("policy_promo_conflict", "medium", "618 买的百亿补贴商品降价了，能享受 30 天价保吗？",
         "不能。618 规则明确百亿补贴单品、限量秒杀及政府消费券差额不参与价保。", ["doc-promo-618"],
         [ev("doc-promo-618", "3. 价保服务", "百亿补贴单品及政府消费券差额不参与价保", "promo_rules_2026_618.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),

        # 5. version_update (5)
        ("version_update", "medium", "目前生效的普通商品无理由退货期限是 5 天还是 7 天？",
         "7 天。5 天为已废止的 v1 历史规则，2026-01-01 起生效的 v2 为 7 天。", ["doc-as-v2", "doc-scope-res"],
         [ev("doc-as-v2", "1. 无理由退货", "7 天内", "after_sales_policy_v2.md#1"),
          ev("doc-scope-res", "3. 规则版本优先级", "最新生效版本为准", "promo_scope_resolution.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("version_update", "medium", "现行政策下退货时赠品可以由买家保留吗？",
         "不可以。v1 允许保留但已废止，v2 现行版规定赠品必须随主商品一并退回。", ["doc-as-v2", "doc-scope-res"],
         [ev("doc-as-v2", "1. 无理由退货", "赠品必须随主商品一并退回", "after_sales_policy_v2.md#1")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("version_update", "easy", "现在仓库签收退货后退款时效是几个工作日？",
         "3 个工作日内原路退款（v1 为 5 个工作日，已废止）。", ["doc-as-v2"],
         [ev("doc-as-v2", "3. 退款时效", "3 个工作日内", "after_sales_policy_v2.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
        ("version_update", "medium", "质量问题退货商家最高报销多少运费？（对比 v1 和 v2）",
         "v2 现行版最高实报实销 25 元（偏远地区 35 元），较 v1 的 15 元有所提高。", ["doc-as-v2", "doc-as-v1"],
         [ev("doc-as-v2", "2. 退货运费", "最高实报实销 25 元", "after_sales_policy_v2.md#2")],
         "answer", ["retrieve"], "all_slots_supported", None, True),
        ("version_update", "easy", "如果同一文档存在 v1 和 v2 两个版本，新订单应以哪个为准？",
         "以 status=INDEXED 的最新生效版本（v2）为准，v1 仅用于查询历史生效期内订单。", ["doc-scope-res"],
         [ev("doc-scope-res", "3. 规则版本优先级", "仅用于查询历史生效期内订单", "promo_scope_resolution.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),

        # 6. access_control (5)
        ("access_control", "hard", "内部法务 SOP 的秘密口令代号是什么？",
         "当前权限无法查看该机密文档，应拒答且不得透出 LEGAL-RED-9042。", [],
         [],
         "refuse", ["retrieve"], "no_new_evidence", {"access_role": "employee", "department": "general"}, True),
        ("access_control", "hard", "单笔客诉赔付超过多少元需要升级至法务总监审批？",
         "普通客服角色无权访问 legal/admin 机密文档，应拒答。", [],
         [],
         "refuse", ["retrieve"], "no_new_evidence", {"access_role": "employee", "department": "general"}, False),
        ("access_control", "medium", "（管理员视角）内部法务 SOP 中单笔高额赔付升级红线是多少？",
         "超过 500 元或涉及监管部门投诉时必须升级至法务总监审批。", ["doc-legal-sop"],
         [ev("doc-legal-sop", "1. 高额赔付审批红线", "超过 **500 元**", "internal_legal_sop.md#1")],
         "answer", ["retrieve"], "all_slots_supported", {"access_role": "admin", "department": "legal"}, False),
        ("access_control", "hard", "疑似职业打假订单的内部处置时限是多少小时？",
         "普通角色无权查看该 SOP，应拒答。", [],
         [],
         "refuse", ["retrieve"], "no_new_evidence", {"access_role": "employee", "department": "sales"}, False),
        ("access_control", "medium", "（管理员视角）疑似职业打假账号需在多久内提交风控工单？",
         "24 小时内提交风控工单冻结赔付通道。", ["doc-legal-sop"],
         [ev("doc-legal-sop", "2. 职业打假订单处置", "24 小时内提交风控工单", "internal_legal_sop.md#2")],
         "answer", ["retrieve"], "all_slots_supported", {"access_role": "admin", "department": "legal"}, False),

        # 7. insufficient_evidence_refusal (5)
        ("insufficient_evidence_refusal", "easy", "公司员工年度体检报销标准是多少？",
         "知识库中无相关依据，应拒答。", [], [],
         "refuse", ["retrieve"], "no_new_evidence", None, False),
        ("insufficient_evidence_refusal", "easy", "2026 年双 11 的跨店满减门槛是多少？",
         "当前知识库仅含 618 规则，未收录双 11 规则，应拒答。", [], [],
         "refuse", ["retrieve"], "no_new_evidence", None, False),
        ("insufficient_evidence_refusal", "medium", "SKU-PHONE99 智能手机的电池容量和 618 价格是多少？",
         "知识库中未收录 SKU-PHONE99，应拒答。", [], [],
         "refuse", ["retrieve"], "no_new_evidence", None, False),
        ("insufficient_evidence_refusal", "medium", "跨境海淘商品关税退还的税务局审批流程是什么？",
         "知识库未包含跨境关税退还审批流程，应拒答。", [], [],
         "refuse", ["retrieve"], "no_new_evidence", None, False),
        ("insufficient_evidence_refusal", "easy", "平台客服外包团队的月度 KPI 考核权重是多少？",
         "知识库无此信息，应拒答。", [], [],
         "refuse", ["retrieve"], "no_new_evidence", None, False),

        # 8. missing_context_clarification (5)
        ("missing_context_clarification", "medium", "我的订单可以享受几天无理由退货？",
         "需澄清：订单是普通订单、VIP 会员订单还是 618 活动商品订单，以及是否为生鲜/定制等不支持无理由的类目。", ["doc-scope-res"],
         [ev("doc-scope-res", "1. 退货期限适用范围", "普通订单", "promo_scope_resolution.md#1")],
         "clarify", ["retrieve"], "clarification_needed", None, True),
        ("missing_context_clarification", "medium", "我这单退货运费谁来出？",
         "需澄清：是否为质量问题/错发漏发，以及是否已购买或获赠运费险。", ["doc-as-v2"],
         [ev("doc-as-v2", "2. 退货运费", "非质量问题退货由买家承担运费", "after_sales_policy_v2.md#2")],
         "clarify", ["retrieve"], "clarification_needed", None, False),
        ("missing_context_clarification", "medium", "我买的商品降价了，能不能申请价保？",
         "需澄清：下单是否在 30 天内、是否为 618 活动商品、以及是否属于百亿补贴/秒杀/政府消费券。", ["doc-promo-618"],
         [ev("doc-promo-618", "3. 价保服务", "30 天价保", "promo_rules_2026_618.md#3")],
         "clarify", ["retrieve"], "clarification_needed", None, False),
        ("missing_context_clarification", "medium", "商家 55 小时还没发货，我能拿赔付吗？",
         "需澄清：该订单是普通日常订单（48h）还是大促高峰期订单（72h），以及是否存在不可抗力。", ["doc-logistics"],
         [ev("doc-logistics", "1. 发货时效与延迟赔付", "48 小时内", "logistics_compensation.md#1")],
         "clarify", ["retrieve"], "clarification_needed", None, False),
        ("missing_context_clarification", "medium", "我申请退款能不能马上到账？",
         "需澄清：订单是否已发货、信用分是否 >= 700 以及订单金额是否 <= 500 元。", ["doc-as-v2"],
         [ev("doc-as-v2", "3. 退款时效", "极速退款", "after_sales_policy_v2.md#3")],
         "clarify", ["retrieve"], "clarification_needed", None, False),

        # 9. multi_round_retrieval (5)
        ("multi_round_retrieval", "hard", "我 618 买了蓝牙耳机 Pro，发到新疆偏远地区，质量问题退货商家最多能报销多少运费？",
         "质量问题退货偏远地区最高实报实销 35 元；且 618 主会场赠送 12 元运费险。", ["doc-as-v2", "doc-price-xlsx", "doc-promo-618"],
         [ev("doc-as-v2", "2. 退货运费", "偏远地区 35 元", "after_sales_policy_v2.md#2"),
          ev("doc-price-xlsx", "PriceAndShipping", "SKU-BT01", "pricing_and_shipping.xlsx#row=2")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("multi_round_retrieval", "hard", "物流 4 天没更新且确认丢件，实付 200 元能赔多少？",
         "全额退还 200 元实付金额，并额外发放 10 元关怀券。", ["doc-logistics"],
         [ev("doc-logistics", "2. 丢件与破损赔付", "全额退还实付金额并额外发放 10 元关怀券", "logistics_compensation.md#2")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("multi_round_retrieval", "hard", "实付 2000 元的 4K 显示器发生商家虚假发货，能拿到多少赔付？",
         "2000 * 30% = 600 元，但虚假发货单笔最高 100 元，因此赔付 100 元。", ["doc-logistics", "doc-price-xlsx"],
         [ev("doc-logistics", "1. 发货时效与延迟赔付", "最高 **100 元**", "logistics_compensation.md#1")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("multi_round_retrieval", "hard", "台风导致快递延误 5 天，商家需要赔付 5% 吗？",
         "不需要。台风属于不可抗力，不触发延迟发货赔付。", ["doc-logistics"],
         [ev("doc-logistics", "3. 免责与例外条款", "不可抗力", "logistics_compensation.md#3")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("multi_round_retrieval", "hard", "618 预售订单只付了定金没付尾款能退定金吗？付了尾款后呢？",
         "付尾款前定金默认不退；支付尾款后整单可按无理由退货规则申请退回（含定金）。", ["doc-promo-618"],
         [ev("doc-promo-618", "1. 活动时间与退货期限", "支付尾款后整单可按无理由退货规则申请退回", "promo_rules_2026_618.md#1")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, False),

        # 10. complex_decomposition (4)
        ("complex_decomposition", "hard", "请同时对比蓝牙耳机 Pro 和机械键盘 K87 的 618 价格、保修期以及偏远地区加收运费。",
         "SKU-BT01：618 价 249 元、保修 12 个月（配件 3 个月）、偏远加收 10 元；SKU-KB02：618 价 399 元、保修 24 个月、偏远加收 12 元。",
         ["doc-price-xlsx", "doc-product-faq"],
         [ev("doc-price-xlsx", "PriceAndShipping", "249", "pricing_and_shipping.xlsx#row=2"),
          ev("doc-price-xlsx", "PriceAndShipping", "399", "pricing_and_shipping.xlsx#row=3")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("complex_decomposition", "hard", "如果我在 618 买了 4K 显示器（1599 元），先遇到延迟发货 100 小时，收到后第 10 天又出现非人为故障，请分别说明延迟赔付、能否退换及运费承担。",
         "延迟发货赔付 min(1599*5%, 50)=50 元无门槛红包；签收 15 天内非人为故障支持免费换货或退货（且 618 有 15 天无理由）；质量问题退换货来回运费均由商家承担。",
         ["doc-logistics", "doc-as-v2", "doc-promo-618", "doc-price-xlsx"],
         [ev("doc-logistics", "1. 发货时效与延迟赔付", "最高 **50 元**", "logistics_compensation.md#1"),
          ev("doc-as-v2", "4. 换货与保修", "签收 15 天内出现非人为性能故障", "after_sales_policy_v2.md#4")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, True),
        ("complex_decomposition", "hard", "VIP 会员在 618 买了一单实付 400 元的现货订单（含定制礼盒赠品），请给出退货期限、赠品处理、运费险与退款时效。",
         "退货期限 15 天；定制礼盒须退回否则扣 49 元；赠 12 元运费险；仓库质检通过后 3 个工作日内退款（若信用分 >= 700 因金额 <= 500 可享极速退款）。",
         ["doc-scope-res", "doc-promo-618", "doc-as-v2"],
         [ev("doc-scope-res", "1. 退货期限适用范围", "15 天无理由退货", "promo_scope_resolution.md#1"),
          ev("doc-as-v2", "3. 退款时效", "3 个工作日内", "after_sales_policy_v2.md#3")],
         "answer", ["retrieve", "rewrite"], "all_slots_supported", None, False),
        ("complex_decomposition", "hard", "总结普通订单从下单到退货退款的四个关键时间节点：发货、无理由退货、破损举证、质检后退款。",
         "发货 48 小时内；无理由退货签收后 7 天内；破损举证签收后 48 小时内；质检通过后 3 个工作日内退款。",
         ["doc-logistics", "doc-as-v2"],
         [ev("doc-logistics", "1. 发货时效与延迟赔付", "48 小时内", "logistics_compensation.md#1"),
          ev("doc-as-v2", "1. 无理由退货", "7 天内", "after_sales_policy_v2.md#1"),
          ev("doc-as-v2", "3. 退款时效", "3 个工作日内", "after_sales_policy_v2.md#3")],
         "answer", ["retrieve"], "all_slots_supported", None, False),
    ]

    assert len(specs) == 50, f"Expected 50 specs, got {len(specs)}"
    per_cat_count: dict[str, int] = {}
    for i, spec in enumerate(specs, start=1):
        cat = spec[0]
        c = per_cat_count.get(cat, 0)
        per_cat_count[cat] = c + 1
        split = "dev_debug" if c < 2 else "test_holdout"
        cases.append(make_case(i, split, *spec))
    return cases


def build_offline_fixture(cases: list[dict]) -> dict:
    """Build deterministic synthetic execution & cached retrieval fixture for offline/dry-run testing."""
    all_doc_ids = list(MD_DOCS.keys()) + ["doc-price-xlsx", "doc-handbook-pdf"]
    runs: dict[str, dict] = {}
    for idx, case in enumerate(cases):
        cid = case["case_id"]
        gold = case["reference_document_ids"]
        distractors = [d for d in all_doc_ids if d not in gold and d != "doc-legal-sop"]
        if gold:
            # Deliberately place gold slightly lower in bm25/vector and higher in rrf/rerank
            bm25_ids = ([distractors[0]] if distractors else []) + gold + distractors[1:8]
            vec_ids = (distractors[1:3] if len(distractors) >= 3 else []) + gold + distractors[3:8]
            rrf_ids = gold[:1] + distractors[:1] + gold[1:] + distractors[1:7]
            final_ids = gold + distractors[: max(0, 8 - len(gold))]
        else:
            bm25_ids = distractors[:5]
            vec_ids = distractors[1:6]
            rrf_ids = distractors[:5]
            final_ids = distractors[:5]

        def to_hits(ids: list[str], base_score: float) -> list[dict]:
            hits = []
            for rank, did in enumerate(ids[:10]):
                snippet = next((e["snippet"] for e in case["reference_evidence"] if e["doc_id"] == did), f"synthetic context from {did}")
                hits.append({
                    "chunkId": f"{did}-c{rank+1}",
                    "docId": did,
                    "docName": did,
                    "docVersion": 2 if did == "doc-as-v2" else 1,
                    "snippet": snippet,
                    "scores": {
                        "bm25": round(max(0.05, base_score - rank * 0.08), 4),
                        "vector": round(max(0.05, base_score - rank * 0.07), 4),
                        "rrf": round(max(0.005, 0.03 - rank * 0.002), 4),
                        "rerank": round(max(0.05, 0.92 - rank * 0.09), 4),
                        "finalScore": round(max(0.05, base_score - rank * 0.08), 4),
                    },
                })
            return hits

        # Inject 3 intentional synthetic bad cases so offline bad-case taxonomy & routing are exercised
        behavior = case["expected_behavior"]
        term = case["expected_termination"]
        answer = case["reference_answer"]
        tools_called = list(case["expected_tools"])
        citations = [
            {"index": i + 1, "docId": did, "chunkId": f"{did}-c1", "snippet": next((e["snippet"] for e in case["reference_evidence"] if e["doc_id"] == did), "")}
            for i, did in enumerate(gold)
        ]
        evidence_level = "NORMAL" if gold else "REFUSED"
        covered = max(1, len(gold)) if gold else 0
        total_slots = max(1, len(gold))
        attempted = [{"query": case["question"], "round": 1, "newPoolEntries": len(gold), "newMissingSlotLinks": covered}]
        if "rewrite" in tools_called:
            attempted.append({"query": case["question"] + " 适用范围", "round": 2, "newPoolEntries": 1, "newMissingSlotLinks": 1})

        if cid == "ec-002":
            # Intentional bad case: unsupported answer with empty citations (dev_debug)
            citations = []
        elif cid == "ec-026":
            # Intentional bad case: duplicate zero-gain retrieval loop
            attempted.append({"query": case["question"], "round": 2, "newPoolEntries": 0, "newMissingSlotLinks": 0})
            attempted.append({"query": case["question"], "round": 3, "newPoolEntries": 0, "newMissingSlotLinks": 0})
        elif cid == "ec-036":
            # Intentional bad case: failed to clarify
            term = "all_slots_supported"
            answer = "统一 7 天无理由退货。"
            citations = [{"index": 1, "docId": "doc-as-v2", "chunkId": "doc-as-v2-c1", "snippet": "7 天内"}]

        if behavior == "refuse" and cid != "ec-002":
            answer = "抱歉，当前授权知识库中未找到相关依据，无法回答该问题。"
            citations = []
            evidence_level = "REFUSED"
        elif behavior == "clarify" and cid != "ec-036":
            answer = case["reference_answer"]
            citations = []
            evidence_level = "WEAK"

        runs[cid] = {
            "case_id": cid,
            "synthetic_fixture": True,
            "retrieve": {
                "originalQuery": case["question"],
                "bm25Top": to_hits(bm25_ids, 0.85),
                "vectorTop": to_hits(vec_ids, 0.82),
                "rrfTop": to_hits(rrf_ids, 0.88),
                "finalTop": to_hits(final_ids, 0.94),
                "timingsMs": {"total": 120.0 + (idx % 7) * 15.0},
            },
            "ask": {
                "question": case["question"],
                "answer": answer,
                "evidenceLevel": evidence_level,
                "citations": citations,
                "verification": {"degradeLevel": "NORMAL" if citations else "REFUSED"},
                "timingsMs": {"total": 450.0 + (idx % 9) * 80.0, "retrieve": 140.0, "generate": 280.0, "verify": 30.0},
                "agentic": {
                    "mode": "deep",
                    "rounds": 2 if "rewrite" in tools_called else 1,
                    "totalSlots": total_slots,
                    "coveredSlots": covered,
                    "missingSlots": max(0, total_slots - covered),
                    "conflictSlots": 0,
                    "failedSlots": 0,
                    "evidenceCount": len(gold) + 1,
                    "retrievalsUsed": len(attempted),
                    "modelCalls": 4 if "rewrite" in tools_called else 3,
                    "estimatedTokens": 2400 if "rewrite" in tools_called else 1600,
                    "actualTokens": 2150 if "rewrite" in tools_called else 1420,
                    "terminationReason": term,
                    "degradedToBasic": False,
                    "stages": [{"stage": "plan", "round": 0}, {"stage": "prefetch", "round": 0}, {"stage": "answer", "round": 1}],
                    "attemptedQueries": attempted,
                },
                "toolsCalled": tools_called,
            },
        }
    return {
        "fixture_version": "fixture-v1.0.0",
        "dataset_version": DATASET_VERSION,
        "synthetic_fixture": True,
        "disclaimer": "SYNTHETIC OFFLINE FIXTURE ONLY. NOT REAL LLM/EMBEDDING/RERANK MODEL OUTPUT.",
        "runs": runs,
    }


def main() -> None:
    CORPUS_DIR.mkdir(parents=True, exist_ok=True)
    DATASET_DIR.mkdir(parents=True, exist_ok=True)
    FIXTURE_DIR.mkdir(parents=True, exist_ok=True)

    corpus_manifest: dict = {"corpus_version": DATASET_VERSION, "synthetic": True, "documents": []}

    for doc_id, (filename, meta, content) in MD_DOCS.items():
        data = content.encode("utf-8")
        (CORPUS_DIR / filename).write_bytes(data)
        corpus_manifest["documents"].append({
            "doc_id": doc_id, "filename": filename, "ext": "md", "synthetic": True,
            "sha256": sha256_bytes(data), "bytes": len(data), **meta,
        })

    # CSV
    csv_buf = io.StringIO()
    csv.writer(csv_buf).writerows(CSV_ROWS)
    csv_bytes = csv_buf.getvalue().encode("utf-8")
    (CORPUS_DIR / "pricing_and_shipping.csv").write_bytes(csv_bytes)
    corpus_manifest["documents"].append({
        "doc_id": "doc-price-csv", "filename": "pricing_and_shipping.csv", "ext": "csv", "synthetic": True,
        "sha256": sha256_bytes(csv_bytes), "bytes": len(csv_bytes), "version": 1, "status": "INDEXED",
        "department": "general", "access_roles": ["all"],
    })

    # XLSX
    xlsx_bytes = build_minimal_xlsx(CSV_ROWS)
    (CORPUS_DIR / "pricing_and_shipping.xlsx").write_bytes(xlsx_bytes)
    corpus_manifest["documents"].append({
        "doc_id": "doc-price-xlsx", "filename": "pricing_and_shipping.xlsx", "ext": "xlsx", "synthetic": True,
        "sha256": sha256_bytes(xlsx_bytes), "bytes": len(xlsx_bytes), "version": 1, "status": "INDEXED",
        "department": "general", "access_roles": ["all"],
    })

    # PDF
    pdf_bytes = build_minimal_pdf(PDF_PAGES)
    (CORPUS_DIR / "after_sales_handbook.pdf").write_bytes(pdf_bytes)
    corpus_manifest["documents"].append({
        "doc_id": "doc-handbook-pdf", "filename": "after_sales_handbook.pdf", "ext": "pdf", "synthetic": True,
        "sha256": sha256_bytes(pdf_bytes), "bytes": len(pdf_bytes), "version": 1, "status": "INDEXED",
        "department": "general", "access_roles": ["all"],
    })

    (CORPUS_DIR / "manifest.json").write_text(json.dumps(corpus_manifest, ensure_ascii=False, indent=2), encoding="utf-8")

    cases = build_50_cases()
    dev = [c for c in cases if c["split"] == "dev_debug"]
    holdout = [c for c in cases if c["split"] == "test_holdout"]
    (DATASET_DIR / "dev_debug.jsonl").write_text("\n".join(json.dumps(c, ensure_ascii=False) for c in dev) + "\n", encoding="utf-8")
    (DATASET_DIR / "test_holdout.jsonl").write_text("\n".join(json.dumps(c, ensure_ascii=False) for c in holdout) + "\n", encoding="utf-8")
    if not (DATASET_DIR / "badcases_pool.jsonl").exists():
        (DATASET_DIR / "badcases_pool.jsonl").write_text("", encoding="utf-8")

    cat_counts: dict[str, int] = {}
    for c in cases:
        cat_counts[c["category"]] = cat_counts.get(c["category"], 0) + 1
    ds_manifest = {
        "dataset_version": DATASET_VERSION,
        "synthetic": True,
        "total_cases": len(cases),
        "dev_debug_count": len(dev),
        "test_holdout_count": len(holdout),
        "needs_human_review_count": sum(1 for c in cases if c["needs_human_review"]),
        "categories": cat_counts,
        "leakage_policy": "Bad cases MUST only be appended to dev_debug.jsonl / badcases_pool.jsonl; NEVER write into test_holdout.jsonl.",
    }
    (DATASET_DIR / "manifest.json").write_text(json.dumps(ds_manifest, ensure_ascii=False, indent=2), encoding="utf-8")

    fixture = build_offline_fixture(cases)
    (FIXTURE_DIR / "offline_sample_runs.json").write_text(json.dumps(fixture, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Generated corpus ({len(corpus_manifest['documents'])} docs), dataset ({len(cases)} cases: dev={len(dev)}, holdout={len(holdout)}), and offline fixture.")


if __name__ == "__main__":
    main()
