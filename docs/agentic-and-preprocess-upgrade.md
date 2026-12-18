# Agentic RAG 深度思考与文档预处理质量检测/审核机制改造总结

> 说明：本文档基于 `rag-workbench-java` 实际落地代码编写。其中三种审核模式（`AUTO` / `ON_RISK` / `MANUAL`）与自动质量检测机制是参考官方 RAGFlow（`ragflow-v0.27.3-ref`）自动入库流水线与源哥教程“自动化做大部分工作，人工处理解析失败的边角 case”理念后，在本项目中自行设计的工程优化；所有测试验证结论均明确区分离线测试替身与未实盘联调项，不编造性能提升比例或审核效率数据。

---

## 一、原始审核流程及存在的问题

在本次改造前，文档入库链路为：

`UPLOADED -> PARSING -> PARSED / REVIEWING ->（强制人工点击审批）-> APPROVED -> INDEXING -> INDEXED`

存在以下核心痛点：
1. **无差别人工拦截**：即使文档解析与切片完全正常，也停留在 `PARSED` 状态等待人工点击审批才能向量化入库，批量导入常规文档时存在大量重复人工操作。
2. **缺少结构化质量门禁**：仅有分散的 `needsReview` 布尔位与局部正则检查，缺乏按严重等级（`ERROR` / `REVIEW` / `WARNING`）区分的统一质量报告，导致严重错误（如整篇乱码）与轻微格式警告无法分流处理，审核台也无法在数百个切片中直接定位少数异常切片。
3. **缺少可复用的中间版面产物**：解析后的块流直接进入切分后即丢弃，调整切分窗口或表格行数上限必须重新解析原始 PDF/OCR。
4. **单轮检索问答在复杂多实体/多文档场景受限**：原有 `/api/chat` 仅支持单轮混合检索（Basic），面对需要拆解子问题、多文档互补或冲突校验的复杂提问时，缺乏受控的多轮查漏补缺与槽位覆盖核查（SCA）机制。

---

## 二、改造后的完整文档预处理与入库流程

```mermaid
flowchart TD
    A["文档上传 (UPLOADED)<br/>应用 rag.review.default-mode 与高风险强制 MANUAL"] --> B["异步解析任务 (PARSING)<br/>ParserRouter (PDFBox / MinerU / VLM / POI)"]
    B --> C["ReadingOrderNormalizer<br/>双栏识别/跨栏页眉整理"]
    C --> D["TableMerger + OcrFixer<br/>跨页表合并 + 业务字段保护纠错"]
    D --> E["LayoutSnapshotStore<br/>落盘标准 Layout JSON (schema 1.0)"]
    E --> F["Chunker<br/>结构化切片 + 大表按行组拆表保留表头"]
    F --> G["DocumentQualityChecker<br/>文本 / OCR / 版面 / 切片 4 维质检"]
    G --> H{"质量分级与审核模式路由"}
    H -->|"存在 ERROR (全模式阻断)"| I["PARSE_FAILED<br/>禁止自动/人工放行"]
    H -->|"MANUAL 或 局部重解析"| J["PARSED / REVIEWING<br/>等待版本绑定人工审核"]
    H -->|"ON_RISK 且含未处理 REVIEW"| J
    H -->|"AUTO (无 ERROR) 或 ON_RISK (无 REVIEW)"| K["DB 提交 APPROVED (source=auto)"]
    J -->|"审核台定位异常 -> 编辑/拆分/合并/重解析/确认无误 -> 重新质检 -> 人工审批"| L["DB 提交 APPROVED (source=manual, expectedVersion)"]
    K -->|"afterCommit 原子交接 (防 busy 冲突)<br/>+ recoverPendingAutoIndexes 兜底"| M["异步索引任务 (INDEXING)<br/>校验 expectedDocVersion"]
    L --> M
    M --> N["Embedding + ES + Milvus 双写"]
    N --> O["再次校验文档存在与版本未漂移 -> INDEXED<br/>自动归档旧版本 + 失效查询缓存"]
```

---

## 三、三种可配置审核模式

配置前缀：`rag.review.*`（类：[PreprocessReviewProperties.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/config/PreprocessReviewProperties.java)，配置：[application.yml](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/resources/application.yml)）。

| 模式 | 枚举值 | 行为 | 适用场景 |
| :--- | :---: | :--- | :--- |
| 自动入库 | `auto` | 解析切片完成且**无 `ERROR` 级严重错误**时，自动提交 `APPROVED (approvalSource=auto)` 并无缝派发索引任务 | 普通文档、低风险知识库 |
| 异常审核（默认） | `on_risk` | 无 `ERROR` 且无未处理 `REVIEW`（允许 `WARNING` 留痕抽检）则自动放行入库；含 `REVIEW` 进入 `REVIEWING` 人工审核；含 `ERROR` 直接 `PARSE_FAILED` | 绝大多数企业知识库默认策略 |
| 强制审核 | `manual` | 所有文档首次发布前必须人工审核放行（含高风险策略强制锁定） | 合同、财务制度、审批规范等高风险文档 |

### 配置与防绕过机制
1. **系统级默认**：`rag.review.default-mode`（默认 `on_risk`，可用环境变量 `RAG_REVIEW_DEFAULT_MODE` 覆盖）。
2. **文档级选择**：上传 `POST /api/docs/upload`（表单字段 `reviewMode`）与修改元数据 `PATCH /api/docs/{id}`（JSON 字段 `reviewMode`）支持指定模式。
3. **高风险强制锁定（防参数绕过）**：
   - `rag.review.forced-manual-departments`（默认 `finance, legal`）
   - `rag.review.forced-manual-keywords`（默认 `合同, 财务制度, 审批规范`）
   - 命中强制策略的文档，上传时无论请求参数传 `auto` 还是 `on_risk` 都会被服务端强制提升为 `manual`；调用 `PATCH /api/docs/{id}` 企图降级为 `auto` 或 `on_risk` 时直接拒绝返回 `403 FORBIDDEN (FORCED_MANUAL_POLICY)`。
   - **安全边界声明**：当前 `rag-workbench-java` 尚未接入企业级 IdP/SSO/JWT 身份认证，请求中的 `operator`、`accessRole`、`department` 仍由调用方透传。服务端已确保高风险策略基于服务端已落库的文档元数据生效且禁止通过 `reindex` 绕过未审批状态，但真正的多租户操作人身份可信鉴权需在接入 SSO/网关鉴权后补齐。

---

## 四、自动质量检测规则与阈值清单

实现类：[DocumentQualityChecker.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/quality/DocumentQualityChecker.java)  
报告模型：[DocumentQualityReport.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/contract/DocumentQualityReport.java)、[QualityIssue.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/contract/QualityIssue.java)

### 分级定义
- `ERROR`：严重错误，全模式（含 `AUTO`）阻止自动入库与人工放行，文档置为 `PARSE_FAILED`。
- `REVIEW`：待人工复核，`ON_RISK` 模式进入 `REVIEWING`，需人工修正重检或逐项“确认无误”后才可放行整份文档。
- `WARNING`：一般警告，允许正常入库，保留问题记录供审核台抽检。

### 规则与默认阈值明细

| 类别 | 问题编码 | 级别 | 默认阈值（配置键） | 初始值依据与格式适配 |
| :--- | :--- | :---: | :--- | :--- |
| 文本质量 | `EMPTY_DOCUMENT_CHUNKS` / `NO_MEANINGFUL_TEXT` | `ERROR` | 切片数为 0 或有效字数为 0 | 空解析或纯无字形图扫描件不可直接入库 |
| 文本质量 | `DOC_GARBLED_SEVERE` | `ERROR` | `> 30%`（`garbled-error-ratio=0.30`） | 整篇超过 30% 乱码/私用区字符说明字体映射损坏 |
| 文本质量 | `UNICODE_REPLACEMENT_CHAR` | `REVIEW` | `>= 1` 个 `U+FFFD`（`replacement-char-review-count=1`） | 单个替换符通常对应明确解码/OCR 失真，应精确定位到具体切片 |
| 文本质量 | `CHUNK_GARBLED_HIGH` | `REVIEW` | `> 8%`（`garbled-review-ratio=0.08`） | 容忍少量特殊符号，超过 8% 判定单块异常 |
| 文本质量 | `ZERO_WIDTH_SEVERE` / `ZERO_WIDTH_WARNING` | `REVIEW` / `WARNING` | `>= 10%` / `>= 2%`（`zero-width-review/warning-ratio`） | 区分偶发 BOM 与大面积隐藏字符污染 |
| 文本质量 | `REPEATED_TEXT_SEVERE` / `WARNING` | `REVIEW` / `WARNING` | 行数 `>= 6` 且重复率 `>= 75%` / `>= 50%` | 捕获页眉页脚粘连或 OCR 重复循环输出 |
| OCR 质量 | `OCR_FIX_FAILED` | `REVIEW` | `ocrFixSkipped == true`（纠错失败率超 30% 回滚） | 复用原有 `OcrFixer` 熔断回滚信号 |
| OCR 质量 | `OCR_CONFIDENCE_CRITICAL` / `LOW` | `ERROR` / `REVIEW` | `< 0.45` / `< 0.75`（`ocr-min-confidence=0.75`） | 仅在解析器实际提供 `ocrConfidence` 时触发，不伪造置信度 |
| OCR 质量 | `OCR_LOW_CONFIDENCE` | `REVIEW` | 复用 `OcrFixer.lowConfidence()` 规则 | 检测异常日期、畸形链接、连续数字字母混淆等 |
| OCR 质量 | `SUSPECTED_MISSED_PAGES` | `REVIEW` | PDF 页数 `>= 3` 且缺文本页占比 `> 25%`（`missing-page-coverage-ratio=0.25`） | 排除 1~2 页短文档与局部重解析，降低封面/封底误报 |
| 版面结构 | `TABLE_COLUMNS_MISMATCH` | `REVIEW` | 表格块内各行列数不一致 | 防止跨列错位污染问答 |
| 版面结构 | `TABLE_STRUCTURE_LOST` / `TABLE_HEADER_MISSING` | `REVIEW` | 缺少 Markdown 管道表结构或首行全空 | 保证表格切片具备表头与列语义 |
| 版面结构 | `TABLE_MERGE_ANOMALY` | `REVIEW` | 复用 `TableMerger` 标记的 `needsReview` | 仅针对表格块，不对干净的 `SCAN_OCR`/`VLM`/`MinerU` 正文一刀切 |
| 版面结构 | `BBOX_MISSING` / `BBOX_OUT_OF_BOUNDS` | `REVIEW` | 仅 `pdf` + `pdfbox/mineru` 检查，越界容差 `5.0 pt`（`bbox-tolerance-pt=5.0`） | **不对 TXT/Markdown/DOCX/XLSX/VLM 强制检查 bbox** |
| 版面结构 | `HEADING_HIERARCHY_GAP` / `READING_ORDER_ANOMALY` | `WARNING` | 空标题层级 / 同列垂直倒置 `>= 2` 次（回跳 `> 30 pt`） | 轻微版面预警，供后续抽检 |
| 切片质量 | `EMPTY_CHUNK` | `REVIEW` | 非图像切片正文为空白 | 防止无效空块入库 |
| 切片质量 | `CHUNK_TOO_SHORT` | `WARNING` | `< 8` 字（`short-chunk-chars=8`）且叶块数 `> 2` | 显式豁免标题、条款编号（如 `第1条`/`1.1`/`表1`）与表格行，防止误报 |
| 切片质量 | `CHUNK_OVERSIZED_REVIEW` / `WARNING` | `REVIEW` / `WARNING` | `> 3500` / `> 1800` 估算单位（`oversized-chunk-units-*`） | 超长块影响召回粒度，超过 3500 需拆分 |
| 切片质量 | `DUPLICATE_CHUNKS_HIGH` / `WARNING` | `REVIEW` / `WARNING` | 叶块 `>= 4` 且重复率 `>= 40%` / `>= 25%` | 排除父块重复计数，防止误伤父子切片结构 |
| 切片质量 | `PROVENANCE_INCOMPLETE` / `PARTIAL_REPARSE_REVIEW` | `WARNING` | 缺少 `docId/docName` 或局部重解析提示 | 局部重解析本身已将文档置为 `REVIEWING`，无真实文本/结构错误时不阻断人工审批 |

---

## 五、状态机、消息队列一致性与版本防穿透机制

核心代码：[IngestPipelineService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/IngestPipelineService.java)、[IngestExecutionCoordinator.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/storage/queue/IngestExecutionCoordinator.java)、[DocumentStateMachine.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/shared/DocumentStateMachine.java)

1. **避免解析中调用 `approve()` 的 busy 冲突**：
   - 解析任务仍在 `PARSE (RUNNING)` 时，绝不反向调用 `approve()`。
   - `executeParse` 在数据库事务内一次性持久化切片、Layout 快照引用、质检报告引用及目标状态 `APPROVED (approvalSource=auto)`。
   - 持久化提交完成后，`IngestExecutionCoordinator.finishCommitted` 在把 `PARSE` 标记为 `DONE` 之前调用 `handler.afterCommit(job)`；`IngestPipelineService.afterCommit` 通过 `submit(doc, new IndexWork(null, true, doc.version()), parseJobId)` 携带原 `parseJobId` 原子交接，将 Redis 活跃任务从 `PARSE` 直接切换为 `INDEX (QUEUED)`，同时避免 `JOB_ALREADY_RUNNING` 与前端轮询空窗。
2. **DB 已提交但消息发送失败的恢复兜底**：
   - 若 `afterCommit` 向 RocketMQ 发送 `INDEX` 消息失败，`finishCommitted` 会容忍该发送异常并将 `PARSE` 标记为 `DONE`，文档保持已持久化的 `APPROVED (approvalSource=auto)` 状态不丢失；
   - 提供幂等补偿入口 `IngestPipelineService.recoverPendingAutoIndexes()`，可由定时任务或运维恢复扫表重新派发滞留的自动索引任务。
3. **幂等、版本绑定与防绕过**：
   - **审批幂等**：对已在 `INDEXING` 或同版本 `INDEXED` 的文档重复调用 `approve()` 直接复用当前任务/返回结果。
   - **版本绑定**：`POST /api/docs/{id}/approve` 支持 `expectedVersion`，版本不一致返回 `409 VERSION_MISMATCH`。
   - **防绕过**：`POST /api/docs/{id}/reindex` 在 `UPLOADED / PARSED / PARSE_FAILED / REVIEWING` 状态均拒绝（`409 DOCUMENT_NOT_APPROVED`）。
   - **消息去重与迟到防护**：`IndexWork` 携带 `expectedDocVersion`；`executeIndex` 开始前与写入 `INDEXED` 前双重校验文档是否存在且版本号未漂移；若文档已被删除或升级，直接跳过或清理残留索引分块，绝不重新发布失效内容。
   - **新版本审核期间旧版本持续可用**：新版本在 `PARSED / REVIEWING` 期间不触发旧版本归档；待新版本索引成功并落盘 `INDEXED` 后，在 `afterCommit` 中原子归档旧版本并失效查询缓存。

---

## 六、Layout JSON 标准化与切片/OCR 优化

1. **标准化 Layout JSON 快照**：
   - [LayoutSnapshot.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/layout/LayoutSnapshot.java) & [LayoutSnapshotStore.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/layout/LayoutSnapshotStore.java)
   - `schemaVersion="1.0"`、`stage="post_ocr_pre_chunk"`，包含 `docId`、`sha256`、`parser`、`parseConfigDigest`、`coordinateSystem`、有序 `LayoutBlock`（`blockId`、`kind`、`text`、`rows`、`headingPath`、`page`、`positions`、`ocrConfidence`、`sourceBlockIds`、`assetRef`、`needsReview`）及 `assets`。
   - 仅持久化纯 JSON 至对象存储 `{docId}/layout/...`，严禁包含原始文件字节、签名 URL 或 Reocr 回调。读取时强制校验 `schemaVersion`、`docId` 与 `sha256`。
   - 支持 **无重解析重新切片**：`POST /api/docs/{id}/rechunk` 直接读取快照重新切分并执行质检；对已发布文档重切片时强制生成待审候选，不直接覆盖现网检索。
   - 局部页重解析（`reparse`）尝试安全拼接更新页块到基线快照；若无法保证安全合并，则置空 `layoutSnapshotKey` 而绝不用局部页覆盖整本快照。
2. **结构化切片与阅读顺序增强**：
   - [ReadingOrderNormalizer.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/layout/ReadingOrderNormalizer.java)：对具有可靠页内坐标的 PDF 识别双栏布局与跨栏页眉（先跨栏顶部 -> 左栏 -> 右栏 -> 跨栏底部）；对 Markdown/DOCX/XLSX/MinerU/VLM 保持解析器原生顺序。
   - [Chunker.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/Chunker.java) & [TableMerger.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/TableMerger.java)：传播 `sourceBlockIds`、`rowStart`、`rowEnd`；超大表格（超过 `tableMaxRowsPerChunk=20` 行）按行组切分并在每个分片重复表头与分割线；明确注释 `Chunker.units()` 为启发式单位估算而非模型精确 tokenizer。
   - **大 PDF 分页并行解析评估结论**：`PdfBoxParser` 为本地内存单遍解析，`MineruClient` 为云端整文件上传接口，按批次拆页会触发重复整本 PDF 上传；因此在无本地分页托管能力前，保留整本单次解析路径并明确记录该限制。
3. **LLM 辅助 OCR 纠错关键业务字段保护**：
   - [OcrFixer.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/OcrFixer.java) 强化 `PROTECTED` 保护规则，覆盖金额（`¥/$/￥/元/万元`）、百分比、数量+单位、中文与 ISO 日期、条款编号、商品/设备编号等；LLM 建议若篡改任一受保护关键字段则自动拒绝覆盖、保留原始文本并计入失败熔断回滚（标记 `OCR_FIX_FAILED` 交由人工复核），绝不为了提高通过率而静默丢弃或改写原始证据。

---

## 七、在线 Agentic RAG 深度思考（八环节与稳定性防线）

核心实现：[AgenticRagService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/generate/agentic/AgenticRagService.java)、[AgenticBudget.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/generate/agentic/AgenticBudget.java)、[AgenticProperties.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/config/AgenticProperties.java)

- **接口兼容**：`POST /api/chat` 与 MCP `ask_knowledge_base` 新增可选 `mode: "basic" | "deep"`（默认 `basic`）。`mode=deep` 与 `fastMode=true` 冲突时返回 `400 INVALID_REQUEST`。新增 SSE 事件 `event: stage`，保持 `meta / retrieval / token / citations / verification / done / error` 向后兼容。
- **八环节程序化状态机**：
  1. `Plan`：问题拆解与子问题去重（上限 `maxSubQuestions=6`，JSON 异常支持 1 次修复，失败安全降级回 Basic）
  2. `Slot`：从子问题构建待满足证据槽位（`EvidenceSlot`）
  3. `Prefetch`：首轮混合检索预取并按当前会话 ACL 过滤
  4. `Research`：有界并发（`maxConcurrency=3`）执行子问题混合检索，命中截断阈值（`snippetFullLoadThreshold=480`）自动回表加载完整父/子正文，丢弃未在检索池中的伪造 `chunkId`
  5. `Draft`：基于当前合并证据池生成分槽位草稿与证据映射
  6. `SCA`（Slot Coverage & Conflict Audit）：确定性校验 + 语义审计各槽位是否充分覆盖，显式保留并标出多文档数值/条款冲突
  7. `Rewrite`：仅针对 `MISSING / PARTIAL` 槽位改写定向查询并补充检索（最大轮次 `maxRounds=3`，无新增证据早停）
  8. `Answer`：在最终生成前按当前最新 `Repository` 文档状态、版本号与 ACL **再次重校验并剔除已失效/降权证据**，再生成带引用最终回答并经过 G1/G2 核验。
- **硬预算护栏**：总检索次数（`maxRetrievals=12`）、总超时（`timeoutMs=60000`）、总 Token 预算（`maxTotalTokens=32000`）与最终回答预留 Token（`reservedAnswerTokens=4000`）。

### 可复现离线 Deep 模式调用轨迹示例（基于 `AgenticRagOnlineTest` 离线测试替身）
1. **首轮满足轨迹（`firstRoundSatisfiedDeepFlowEmitsOrderedStagesAndGroundedAnswer`）**：
   - 输入：`mode="deep"`，问题“对比 A 设备与 B 设备的维护周期”
   - 阶段序列：`plan (round=1)` -> `slot (2 slots)` -> `prefetch (round=1)` -> `research (round=1, 并发 2 路)` -> `draft (round=1)` -> `sca (round=1, status=SUFFICIENT)` -> `answer (round=1)` -> `citations` -> `verification (grounded=true)` -> `done`
   - 结论：首轮槽位全部满足，未触发 `rewrite`，预算内 1 轮收口。
2. **多轮 Rewrite 补查轨迹（`targetedRewriteFillsOnlyMissingSlotAndDeduplicatesMultiDocEvidence`）**：
   - 输入：`mode="deep"`，`prefetchTopK=1`，问题需要同时回答两个不同文档中的规则
   - 阶段序列：`plan (round=1)` -> `slot (s1, s2)` -> `prefetch` -> `research (round=1)` -> `draft (round=1)` -> `sca (round=1, s1=COVERED, s2=MISSING)` -> `rewrite (round=2, 仅重写 s2)` -> `research (round=2, 命中第 2 篇文档并按 chunkId 去重)` -> `draft (round=2)` -> `sca (round=2, SUFFICIENT)` -> `answer (round=2)` -> `done`
   - 结论：仅针对缺失槽位补查，跨文档证据去重合并并携带双文档引用。

---

## 八、前端工作台改造摘要

前端仅修改 UI 页面、类型契约、格式化工具与 API 客户端（**严格未触碰 `rag-workbench/app/api/**` 与 `rag-workbench/server/**`**）：
- [chat/page.tsx](file:///F:/code/练习/ragflow/rag-workbench/app/(kb)/chat/page.tsx)：新增 `基础检索 / 深度思考` 模式切换（深度思考自动禁用 `fastMode`）、解析并渲染 `stage` 阶段进度时间线。
- [docs/page.tsx](file:///F:/code/练习/ragflow/rag-workbench/app/(kb)/docs/page.tsx)：上传支持选择审核模式；文档列表展示审核模式、质检状态、审批来源（自动/人工）、待审切片数，支持“仅待审核”与审核模式筛选，并支持有 Layout 快照的文档一键触发“重新切片”。
- [docs/[id]/review/page.tsx](file:///F:/code/练习/ragflow/rag-workbench/app/(kb)/docs/[id]/review/page.tsx)：新增文档级质检摘要横幅、`重新质检` 按钮、`仅定位异常切片` / `异常置顶`、按页码与异常类型筛选、单切片内联展示问题编码/实测值/阈值与 `确认无误` 按钮，并在审批时绑定 `expectedVersion`。

---

## 九、尚未实现或未真实联调项、迁移与回滚说明

- **未实盘联调项**：本次新增的 Agentic Deep 模式、Layout JSON 落盘、质检门禁与三种审核模式均通过**离线测试替身**（Java 392/392、前端 86/86、反向代理 9/9）验证，尚未在启动真实 Docker（MySQL 8.4 / Redis / ES / Milvus / MinIO / RocketMQ）及真实百炼付费大模型下进行联调与评测。
- **未实现项**：
  1. 企业级 SSO / JWT / RBAC 认证体系（当前依赖调用方透传角色/部门/操作人）。
  2. 多租户/知识库级独立实体配置表（当前支持系统级默认 + 文档级配置 + 高风险部门/关键词策略）。
  3. `recoverPendingAutoIndexes()` 定时调度开关默认未启用自动轮询，需在生产启用前按需挂接 `@Scheduled`。
  4. 大 PDF 云端 OCR 分页并行拆包（避免重复整本上传，保留整本单次解析）。
- **零 DDL 兼容与回滚**：
  - 所有新增 DTO 字段均标注 `@JsonInclude(JsonInclude.Include.NON_NULL)`，存量 MySQL JSON 记录无需迁移即可读取和审批。
  - 若线上需要回退到改造前行为：配置 `rag.review.default-mode=manual` 与 `rag.agentic.enabled=false` 即可一键恢复为全量人工审核 + 纯 Basic 问答，无数据结构破坏。
