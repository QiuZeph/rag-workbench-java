# 真实 PDF 表格结构完整率评测报告与原生表格识别说明

> 原则：所有指标均通过项目真实 Java 解析链（`PdfBoxParser -> ReadingOrderNormalizer -> TableMerger`）在外部真实 PDF 文件上离线实测产出；金标由人工对照渲染原页逐格核对，不复用解析器输出作金标；仓库不纳入原始私有 PDF 文件，不访问任何业务独立测试集，不调用在线/付费模型。

---

## 1. 评测设计与可复核要素

### 1.1 真实 PDF 样本集与 SHA-256 核验

样本来自本地教程附件、教程公开公司公告与 `ragflow-v0.27.3-ref` / `ragflow-plus-ref` 基准测试文档，运行时强制校验文件 SHA-256（原始 PDF 留在仓库外部）：

| Doc ID | 来源类别 | 外部文件名 | SHA-256（前 16 位） | 评测页码 | 金标表数 | 用途说明 |
| :--- | :--- | :--- | :--- | :--- | ---: | :--- |
| `url_table_sample` | 本地教程附件 | `table+图片 + url.pdf` | `4c2d118b7b362c25` | `1, 2, 3` | 1 | 第 2 页底部 `4×2` 规则站点 URL 表；第 1/3 页为非表对照 |
| `gree_2025_dividend` | 本地教程公开公告 | `格力电器：2025年年度权益分派实施公告.pdf` | `aa733b7c2964bbca` | `1, 2, 3, 4` | 1 | 第 3 页 `4×3` 规则股东分红表；第 1/2/4 页为非表对照 |
| `gree_2026_h1_summary` | 本地教程公开公告 | `格力电器：2026年半年度报告摘要.pdf` | `fe7baa0daf4d54f1` | `1, 2, 3, 4` | 3 | 第 2 页上表（`7×5` 跨列不规则简介表，12 个合并跨度）、下表（`11×4` 多行折行财报表）；第 3 页（`16×8` 多级合并表头股东表，25 个合并跨度）；第 1/4 页含页眉横线非表对照 |
| `gree_2026_h1_fund_occupation` | 本地教程公开公告 | `格力电器：2026年半年度非经营性资金占用及其他关联资金往来情况.pdf` | `45240e9b621e3125` | `1` | 2 | 横版第 1 页上表（`8×11` 稀疏空单元格财报表）、下表（`7×11` 第 0 列 5 行纵向 `rowspan` 表，1 个合并跨度） |
| `gree_2026_director_resignation` | 本地教程公开公告 | `格力电器：关于董事辞任的公告.pdf` | `3bb9de590ac844a9` | `1` | 0 | 中文公告负样本（零表格） |
| `ragflow_bench_doc1` | `ragflow-v0.27.3-ref` | `Doc1.pdf` | `bf3d4017b88c95ae` | `1` | 0 | 英文纯文本负样本 |
| `ragflow_bench_doc2` | `ragflow-v0.27.3-ref` | `Doc2.pdf` | `a090d583dc6db911` | `1` | 0 | 英文纯文本负样本 |
| `ragflow_bench_doc3` | `ragflow-v0.27.3-ref` | `Doc3.pdf` | `598203b21a58a9f9` | `1` | 0 | 英文纯文本负样本 |
| `ragflow_plus_form_example` | `ragflow-plus-ref` | `test.pdf` (OpenOffice Form) | `129bc2b734e361da` | `1` | 0 | 对抗负样本：含 16 个矢量表单输入框，验证不误检为表格 |

合计：**9 份真实 PDF、17 个实测页（其中 12 个无表对照页）、7 张人工逐格核对金标表（共 392 个网格单元、239 个非空单元格、38 个金标 `merged_spans` 合并跨度）**。

### 1.2 评测指标、独立 HTML 跨度核验与完整性门控

脚本位于 [eval_pdf_tables.py](file:///F:/code/练习/ragflow/rag-workbench-java/evaluation/pdf-tables/eval_pdf_tables.py)，金标清单位于 [gold_tables.json](file:///F:/code/练习/ragflow/rag-workbench-java/evaluation/pdf-tables/gold_tables.json)，Java 真实解析导出器位于 [PdfTableEvalExporterTest.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/test/java/com/ragworkbench/ingest/PdfTableEvalExporterTest.java)：

- **独立 `table_html` 跨度解析与严格核验**：
  - 使用 Python 标准库 `html.parser.HTMLParser` 从 Java 导出的 `table_html` 独立重建每个 `<td>`/`<th>` 的 `[r0, c0, r1, c1]` 占据矩阵与 `rowspan`/`colspan` 覆盖集合，同时检查 HTML 合法性（无重迭覆盖、无越界 `rowspan`、无网格空洞、HTML 维度与金标维度一致）。
  - 对照金标 `merged_spans` 同时输出：
    - `grid_only_structure_integrity_rate`（仅验证原子网格形状、表头与单元格位置文本）；
    - `span_exact_match_rate` 与 `micro_span_precision / micro_span_recall / micro_span_f1`（HTML 合并跨度精确匹配率与微平均跨度 F1）；
    - `strict_structure_integrity_rate`（严格完整率：要求原子网格 100% 一致 **且** HTML 跨度覆盖集合与金标 `merged_spans` 100% 一致），并输出每张表的 `missing_spans`、`extra_spans`、`misaligned_spans` 与结构化 `span_errors` 明细。
- **显式区分状态与误检**：
  - `UNDETECTED`（未检测）：目标页未产出与金标匹配的 `ChunkKind.TABLE` 分块；额外统计纯文本行里的单元格文本召回率（`plain_text_cell_recovery_rate`），区分“文本可读但结构全失”与“内容漏识别”。
  - `EXACT_MATCH`（严格完全一致）：页码一致、行列维度一致、表头完全一致、全部 `(r, c)` 单元格经 NFKC/空白规范化后 100% 一致，**且** `table_html` 解析出的全部合并跨度与金标 `merged_spans` 完全一致（含规则表零多余跨度校验）。
  - `SPAN_MISMATCH`（纯网格正确但跨度不符）：原子网格文本与维度 100% 匹配，但 `table_html` 缺失、格式错误，或合并跨度存在缺失/多余/错位。
  - `CONTENT_DRIFT_SAME_GRID`（网格一致但个别单元格文本差异）：行列维度一致且 `(r, c)` 单元格位置准确率 `>= 80%`（同时单独报告跨度核验结果）。
  - `MISALIGNED`（结构错位）：虽检测为 `TABLE`，但行列维度错误或 `(r, c)` 单元格位置准确率 `< 80%`。
  - `DOCUMENT_MISSING_OR_ERROR` / `SHA256_MISMATCH`（输入缺失或校验失败）：对应文档的金标表计入分母且得分为 0，不采信任何预测表，报告标记 `evaluation_status = "INTEGRITY_FAILED"`、`integrity_valid = false`、`headline_strict_structure_integrity_rate = null`，**CLI 强制返回非零退出码（`2`）**，防止缺文件或 SHA 错误仍成功报高分。
  - `FALSE_POSITIVE`（误检）：无表页或负样本 PDF 上误产出 `ChunkKind.TABLE`，或同一页多余的未匹配表格块。
- **合并单元格表示约定**：所有表格均映射到矩形原子网格 `R × C`，逻辑合并单元格文本落在左上锚点 `(r0, c0)`、被跨占子格为空字符串 `""`，同时由 `eval_pdf_tables.py` 独立解析 `ChunkMeta.tableHtml` 的 `rowspan`/`colspan` 与金标 `merged_spans` 逐一核对。

---

## 2. 通用原生 PDF 表格识别实现、置信度保护与有界复杂度保护

实现位于 [PdfNativeTableExtractor.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/pdf/PdfNativeTableExtractor.java)，在 [PdfBoxParser.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/PdfBoxParser.java) 的逐页 `GlyphStripper.endPage` 中接入：

1. **通用矢量网格提取**：基于 PDFBox 3 `PDFGraphicsStreamEngine`，与 `PdfBoxParser.Viewport` 共享同一套 `CropBox` + `rotation`（0/90/180/270）左上原点坐标系；提取描边轴对齐线段（`strokePath`/`fillAndStrokePath`）以及 Word/WPS/ReportLab 常见的细长填充边框条（`fillPath` 厚度 `<= 3.5 pt`），显式忽略宽填充背景色块与近纯白线条。
2. **连通分量与逻辑单元重建**：对水平/垂直线段按坐标容差做共线归并，按 `x` 排序二分查找横竖相交区间求连通分量（自然剔除孤立页眉横线、下划线与独立单框）；对每个分量聚类网格线，按行/列预筛线段计算网格墙覆盖率，通过墙界 Flood-Fill 还原规则单元及 `colspan`/`rowspan` 逻辑单元。
3. **单元格内字形归属与折行拼接**：仅消费落入已通过置信度门控表格内的字形，通过网格二分定位（`O(log R + log C)`）归属单元格，按原有基线分栏与字符间距规则重建单元格内多行文本（中文/全角标点折行无多余空格，英文折行补空格）；表外文本行保持原样，与表格块一起按 `(top, left)` 排序。
4. **置信度保护（防误检）**：
   - 最小网格尺寸 `>= 2×2` 且逻辑单元 `>= 4`；
   - 外框墙覆盖率 `>= 70%` 且上下边界均 `>= 50%`（拦截开放坐标轴、括号线、批注折线）；
   - 所有逻辑单元必须为严格矩形（拦截 L 形示意图/框图）；
   - 非空逻辑单元 `>= 4`、非空行 `>= 2`、非空列 `>= 2`、单元格填充率 `>= 20%`、有效字符数 `>= 6`、首行非全空、非 CMap 乱码（拦截空表单输入框如 `test.pdf`、单框提示、乱码扫描页）；
   - 含横向 `colspan` 的复杂合并表主动标记 `needsReview = true`，在 `ON_RISK` 审核模式下进入人工核对，并在 `ChunkMeta.tableHtml` 保留完整 `rowspan`/`colspan` 属性。
5. **单页有界复杂度保护与无损回退（防 CPU/内存失控）**：
   - 通过 `ComplexityLimits.DEFAULT` 对单页处理设置硬上限：路径操作 `<= 65,536`、当前路径点数 `<= 16,384`、单页原始轴对齐线段 `<= 16,000`、归并后线段 `<= 2,000`、横竖相交检测次数 `<= 250,000`、相交边数 `<= 40,000`、连通分量 `<= 64`、单表网格上限 `<= 200 行 / 64 列 / 4,000 单元`、单页累计网格单元 `<= 8,000`。
   - 任意阶段触发上限立即中止该页表格提取并返回 `ExtractionResult.EMPTY`（`consumedGlyphIndices` 为空集），由 `PdfBoxParser` 将该页全部字形无损回退为原生 `ChunkKind.TEXT` 文本行，**不吞字形、不影响同文档其他正常页的表格识别**（已由 `PdfNativeTableExtractorTest` 专项回归锁定）。

---

## 3. 实测指标对比（改造前基线 vs 改造后）

实测 JSON 报告已落盘：
- 改造前基线：[baseline-report.json](file:///F:/code/练习/ragflow/rag-workbench-java/evaluation/pdf-tables/baseline-report.json)
- 改造后实测：[post-fix-report.json](file:///F:/code/练习/ragflow/rag-workbench-java/evaluation/pdf-tables/post-fix-report.json)

### 3.1 总体与分层汇总

| 指标（9 份真实 PDF / 17 页 / 7 张表 / 12 无表对照页） | 改造前基线（纯文本 PDFBox） | 改造后（PDFBox + `PdfNativeTableExtractor`） |
| :--- | ---: | ---: |
| 完整性门控与 SHA-256 全部校验通过（`evaluation_status`） | `9/9 (OK)` | **`9/9 (OK)`** |
| 表格检出率（Detection Recall） | `0.0% (0/7)` | **`100.0% (7/7)`** |
| 未检测表数（`UNDETECTED`） | `7` | **`0`** |
| 错位表数（`MISALIGNED`） / 纯网格对但跨度错（`SPAN_MISMATCH`） | `0` / `0` | **`0` / `0`** |
| 原子网格完整率（`grid_only_structure_integrity_rate`，全表） | `0.0% (0/7)` | **`100.0% (7/7)`** |
| HTML 合并跨度精确匹配率（`span_exact_match_rate`，全表） | `0.0% (0/7)` | **`100.0% (7/7)`** |
| **严格完整率（网格 + HTML 跨度，`strict_structure_integrity_rate`，全表）** | `0.0% (0/7)` | **`100.0% (7/7)`** |
| 规则网格表（4 张）严格完整率（含零多余跨度） | `0.0% (0/4)` | **`100.0% (4/4)`** |
| 合并单元格表（3 张）严格完整率（网格 + 跨度） | `0.0% (0/3)` | **`100.0% (3/3)`** |
| 合并跨度微平均 F1（`micro_span_f1`，独立解析 `table_html`） | `0.0% (0/38)` | **`100.0% (38/38)`** |
| 行列维度完全一致率（Shape Exact） | `0.0% (0/7)` | **`100.0% (7/7)`** |
| 表头完全一致率（Header Exact） | `0.0% (0/7)` | **`100.0% (7/7)`** |
| 单元格坐标位置微平均准确率（含空单元格） | `0.0% (0/392)` | **`100.0% (392/392)`** |
| 非空单元格坐标位置微平均召回率 | `0.0% (0/239)` | **`100.0% (239/239)`** |
| 表格精确率（Table Precision） | `N/A (0/0)` | **`100.0% (7/7)`** |
| 误检表数 / 无表页误检率（含 OpenOffice 表单） | `0` / `0.0% (0/12)` | **`0` / `0.0% (0/12)`** |

### 3.2 逐表实测明细

| Table ID | 所属文档 | 页码 | 版面类型 | 规格 | 基线状态（纯文本单元格恢复率） | 改造后严格状态 | 单元格位置准确率 | HTML 跨度核验（Matched/Gold/Pred） | `needsReview` |
| :--- | :--- | ---: | :--- | :--- | :--- | :--- | ---: | :--- | :--- |
| `url_table_p2_t1` | `table+图片 + url.pdf` | 2 | `regular_grid` | `4×2` | `UNDETECTED` (100.0%) | **`EXACT_MATCH`** | `100.0%` (8/8) | `0/0/0`（合法 HTML，零多余跨度） | `false` |
| `gree_div_p3_t1` | `2025年年度权益分派实施公告` | 3 | `regular_grid` | `4×3` | `UNDETECTED` (100.0%) | **`EXACT_MATCH`** | `100.0%` (12/12) | `0/0/0`（合法 HTML，零多余跨度） | `false` |
| `gree_semi_p2_t1` | `2026年半年度报告摘要` | 2 | `colspan_irregular` | `7×5` | `UNDETECTED` (100.0%) | **`EXACT_MATCH`** | `100.0%` (35/35) | **`12/12/12`**（`colspan` 精确一致） | `true` |
| `gree_semi_p2_t2` | `2026年半年度报告摘要` | 2 | `regular_grid` | `11×4` | `UNDETECTED` (93.2%) | **`EXACT_MATCH`** | `100.0%` (44/44) | `0/0/0`（合法 HTML，零多余跨度） | `false` |
| `gree_semi_p3_t1` | `2026年半年度报告摘要` | 3 | `complex_nested_header` | `16×8` | `UNDETECTED` (79.0%) | **`EXACT_MATCH`** | `100.0%` (128/128) | **`25/25/25`**（`rowspan+colspan` 精确一致） | `true` |
| `gree_fund_p1_t1` | `2026年半年度非经营性资金占用` | 1 | `regular_grid` | `8×11` | `UNDETECTED` (64.7%) | **`EXACT_MATCH`** | `100.0%` (88/88) | `0/0/0`（合法 HTML，零多余跨度） | `false` |
| `gree_fund_p1_t2` | `2026年半年度非经营性资金占用` | 1 | `rowspan_grid` | `7×11` | `UNDETECTED` (82.8%) | **`EXACT_MATCH`** | `100.0%` (77/77) | **`1/1/1`**（5 行 `rowspan` 精确一致） | `false` |

> 说明：基线阶段 `gree_fund_p1_t1` 纯文本单元格恢复率仅 `64.7%`，是因为 11 列宽表的多行表头在纯文本按基线平铺时发生跨列水平交错；原生矢量网格识别按单元格几何边界隔离后，恢复为 `100.0%` 精确对齐，且全部 38 个金标 `merged_spans` 经独立 HTML 解析逐一校验通过。

---

## 4. 已知局限与适用边界（诚实声明）

1. **无框线表与三线表不覆盖**：`PdfNativeTableExtractor` 仅识别具备水平 + 垂直矢量网格线的有框表格；论文常见三线表（仅横线、无竖线）与纯空白对齐的无框表格会刻意保持为 `ChunkKind.TEXT`（已由 `PdfNativeTableExtractorTest#doesNotFabricateTableStructureForThreeLineBorderlessTable` 回归锁定），不会凭空白猜测制造错位假表。此类场景需交由 MinerU 或 VLM OCR 解析。
2. **图片型/扫描表格不覆盖**：栅格扫描图中的表格不含原生 PDF 矢量线与可选字形，由 `PdfPagePrechecker` 路由至 MinerU / VLM / 局部裁剪 VLM OCR 处理，不经过 PDFBox 原生表格识别。
3. **高复杂度矢量页主动有界回退**：为防止 CAD 图纸、密集阴影线或超大矩阵导致单页 CPU/内存失控，超过 `ComplexityLimits.DEFAULT`（如单页 `> 16,000` 原始线段、`> 40,000` 横竖相交边、单表 `> 200` 行 / `> 64` 列 / `> 4,000` 网格单元）的页面会整页无损回退为 `ChunkKind.TEXT`（零字形丢失）；若业务确需抽取此类超密表格，应走 MinerU / VLM OCR 路径。
4. **Markdown 扁平投影与合并单元格表达限制**：标准 Markdown 表格语法不支持 `colspan`/`rowspan`，`ChunkItem.content` 中的多列合并会以原子网格锚点 + 空占位列呈现（例如 `1. 公司简介` 的 5 原子列）；完整合并拓扑保留在 `ChunkMeta.tableHtml`，且横向 `colspan` 表默认打 `needsReview = true` 交审核台确认。
5. **跨页续表在存在页眉页脚文本行时不会自动拼接**：例如 `2026年半年度非经营性资金占用` 第 1 页底表与第 2 页顶表之间夹有“第 1 页”与第 2 页标题文本块，`TableMerger.mergeTables` 仅合并相邻 `TABLE` 块，目前尚未跨过页眉页脚文本自动续表合并。
6. **评测样本规模边界**：当前离线真实 PDF 评测集覆盖 9 份外部真实文档（7 张有框表、38 个合并跨度 + 12 个无表页），尚不包含外部真实无框三线表、倾斜扫描表、超密 CAD 矢量页与百页级复杂多栏研报表格；后续扩充评测集时应按相同人工核对 + SHA-256 规范增量追加，不得将有框表 `100%` 泛化为任意复杂 PDF 的通用结论。

---

## 5. 可复现命令（全离线，零新增依赖）

在 `F:\code\练习\ragflow\rag-workbench-java` 目录执行：

```powershell
# 1. 运行评测脚本自身单测（10/10 PASS，含跨度缺失/错位/纯网格对但跨度错/缺文件/SHA错误 CLI 非零回归）
evaluation\.venv\Scripts\python.exe -m unittest -v evaluation/pdf-tables/test_eval_pdf_tables.py

# 2. 通过项目真实 Java 解析链导出外部真实 PDF 解析结果到 target/
mvn -s .mvn/settings-central.xml -o test "-Dtest=PdfTableEvalExporterTest#exportRealPdfParses" `
  "-Dpdf.eval.manifest=evaluation/pdf-tables/gold_tables.json" `
  "-Dpdf.eval.out=target/pdf-table-eval/post-fix-parsed.json"

# 3. 计算可复核严格结构完整率（网格 + HTML 跨度）并输出报告（缺文件或 SHA 失败时 CLI 退出码为 2）
evaluation\.venv\Scripts\python.exe evaluation/pdf-tables/eval_pdf_tables.py `
  --manifest evaluation/pdf-tables/gold_tables.json `
  --parsed target/pdf-table-eval/post-fix-parsed.json `
  --out-json evaluation/pdf-tables/post-fix-report.json `
  --out-md target/pdf-table-eval/post-fix-report.md

# 4. 运行 PDF 表格识别与解析专项回归（38/38 PASS，含单页复杂度上限无损回退回归）
mvn -s .mvn/settings-central.xml -o test "-Dtest=PdfNativeTableExtractorTest,PdfBoxBboxRegressionTest,TableMergerTest,PdfPrecheckAndRoutingTest,PdfRegionAndPaginationTest,PdfTableEvalExporterTest"
```
