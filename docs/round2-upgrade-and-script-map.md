# 第二轮改造记录与面试逐字稿对照表（不含评测）

> 基线提交：`fdb8179`（`main`，未 `git push`）。零新增 Maven 依赖（复用已有 `pdfbox:3.0.7`、`icu4j:77.1`、`poi-ooxml:5.5.1`、`tika-core:3.3.3`、JDK `HttpClient`）。

---

## 一、新增与调整的配置开关（均在 `src/main/resources/application.yml`）

| 模块 | 配置前缀 | 关键开关与默认值 | 回滚方式 |
| :--- | :--- | :--- | :--- |
| PDF 区域 OCR | `rag.pdf-routing` | `region-ocr-enabled: true`、`region-min-area-ratio: 0.008`、`region-min-dimension-pt: 28.0`、`region-max-per-page: 4`、`region-max-pixels: 2000000`、`region-ocr-timeout-ms: 15000`、`region-ocr-concurrency: 2`、`region-ocr-dpi: 180` | 设为 `RAG_PDF_REGION_OCR_ENABLED=false` |
| PDF 10 页并行分页 | `rag.pdf-routing` | `pagination-enabled: true`、`page-batch-size: 10`、`page-batch-concurrency: 3`、`page-batch-timeout-ms: 30000`、`page-batch-max-retries: 1` | 设为 `RAG_PDF_PAGINATION_ENABLED=false` |
| 可选元数据降级补录 | `rag.enrichment` | `enabled: false`、`max-summary-chars: 300`、`max-keywords: 8` | 设为 `RAG_ENRICHMENT_ENABLED=false` |
| Langfuse 全链路 Trace | `rag.langfuse` | `enabled: false`、`base-url: ""`、`public-key: ""`、`secret-key: ""`、`max-queue-size: 512`、`flush-interval-ms: 2000`、`timeout-ms: 3000`、`include-raw-text: false` | 设为 `RAG_LANGFUSE_ENABLED=false` |
| PPT / PPTX 转换 | `rag.ppt` | `soffice-path: ""`、`timeout-ms: 30000`、`max-output-bytes: 52428800` | 清空 `RAG_PPT_SOFFICE_PATH` 回退 POI 原生 `.pptx` |
| PDF URL 一层子文档 | `rag.url-subdoc` | `enabled: false`、`allowed-domains: []`、`max-links-per-doc: 5`、`max-bytes: 5242880`、`timeout-ms: 10000`、`allowed-content-types: [text/plain, text/markdown, application/pdf]` | 设为 `RAG_URL_SUBDOC_ENABLED=false` 或请求不传 `enableUrlSubdocs=true` |

> **限流默认状态**：`rag.rate-limit.enabled` 维持 `false` 默认值，3 个独立桶（`INGEST_EMBEDDING` / `INGEST_MINERU` / `CHAT_LLM`）分别已在 `EmbeddingClient`、`MineruClient`、`ModelGateway` 真实调用点挂载。

---

## 二、最短本地复现命令（离线，零付费 API）

```powershell
# 1. PDF 区域 OCR 与 10 页并行分页
mvn -s .mvn/settings-central.xml -o test "-Dtest=PdfRegionAndPaginationTest,PdfPrecheckAndRoutingTest,PdfBoxBboxRegressionTest,TableMergerTest"

# 2. Agentic 检索冲突定向补检与澄清
mvn -s .mvn/settings-central.xml -o test "-Dtest=AgenticConflictResolutionTest,AgenticEvidenceGovernanceTest,AgenticRagOnlineTest"

# 3. 稳定性、元数据降级补录与 Langfuse 可观测（本地 HttpServer）
mvn -s .mvn/settings-central.xml -o test "-Dtest=StabilityAndLangfuseTest,JsonContractTest,RateLimitAndRedissonLockTest,RestAndSseApiTest"

# 4. XLSX FAQ / 行 JSON（ICU4J 拼音）、PPTX 与 PDF URL 一层子文档
mvn -s .mvn/settings-central.xml -o test "-Dtest=Round2ChunkingEntrancesTest,ChunkerTest,UploadMimeValidatorTest"

# 5. 全量离线回归（实测 426/426 PASS，0 failures, 0 errors, 0 skipped）
mvn -s .mvn/settings-central.xml -o test
```

---

## 三、核心边界说明

1. **局部 OCR 是否真裁剪**：**是**。`PdfBoxParser.renderRegion` 独立加载 `PDDocument`，按 `CropBox` 与旋转角度渲染后调用 `BufferedImage.getSubimage(...)` 精确裁剪（带 2px 边界保护与 `regionMaxPixels` 上限），仅将裁剪后的小图 PNG 传入 `VlmOcrClient`。
2. **10 页并行分页适用路径**：仅适用于 **PDFBox 本地原生提取**（`ParserRouter.parseNativeWithOptionalPagination`，每批独立 `PDDocument`、虚拟线程 + `Semaphore` 背压、单批独立重试、乱序完成按页码升序稳定合并，并配合 `CrossPageBoundaryMerger` 合并跨页断段与 `TableMerger` 同章节跨页表合并）。**MinerU 云端保持整本单次上传**（参考 RAGFlow `task_service.py` `UNSPLIT_TASK_PARSERS`）。
3. **冲突能否消歧**：当 SCA 给出具体可检索的消歧线索（生效日期/适用范围/活动/会员条件/规则版本）时，触发定向 Rewrite 补检；若拿到明确适用范围证据则标记 `SUPPORTED`（`scopeResolved=true`）并保留双方引用；若缺少用户自身前提则返回 `need_clarification` 追问；若仍无法消歧则诚实并列双方证据与引用，绝不凭“日期更新”或“多数票”选边。
4. **Langfuse 真实性边界**：`LangfuseTracer` 按标准 `/api/public/ingestion` + HTTP Basic Auth 异步批量上报，已在离线测试中通过 **JDK 内置 `com.sun.net.httpserver.HttpServer`** 验真父子 `traceId`/`parentObservationId` 关联、默认脱敏（不含原文/`<think>`/密钥/手机号/邮箱）、队满丢弃与不可达降级；**尚未**连接真实远程或 Docker Langfuse 实例联调。
5. **PPT / YOLO / DeepDoc 边界**：未接入 DeepDoc 或独立 YOLO 服务。`PptConverter` 支持外部 LibreOffice `soffice` 转 PDF 进入统一 PDF 路由（本机未安装 `soffice`，离线通过注入 runner 验真）；无 `soffice` 时 `.pptx` 自动降级为 Apache POI `XMLSlideShow` 原生逐页提取，旧版 `.ppt` 明确返回 `PPT_CONVERTER_UNAVAILABLE`。
6. **固定 5 句压缩归属**：`ContextWindowCompressor` 的关键词命中 + 上下文 5 句窗口压缩属于**本地教程优化策略**，并非 RAGFlow 官方原生实现。

---

## 四、逐字稿 `rag.txt` 逐段对照（跳过第 59–66 行评测）

| `rag.txt` 行号 | 逐字稿要点 | 对应代码入口 | 测试证据 | 验证边界 | 建议口述口径 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| L1–9 | 电商 Agentic RAG 背景、Layout JSON、预处理台、MCP、基础/深度双模式、增量更新与溯源 | `LayoutSnapshotStore`、`IngestPipelineService`、`RagMcpToolset`、`ChatService`、`AgenticRagService` | 全量离线回归 + Phase 5 实盘 | 完整实现（无评测体） | 如实说明已落地 Web 工作台 + MCP 双模（HTTP/stdio）与基础/深度双模式 |
| L13–15 | 统一 Layout JSON；XLSX/CSV/TXT 原生库解析 | `LayoutSnapshot`、`OfficeAndTextParsers` | `ChunkerTest`、`Round2ChunkingEntrancesTest` | 离线真实解析 | 强调解析与切片通过 Layout JSON 解耦，改切片策略无需重跑解析 |
| L16–18 | PDF 版面分析、DeepDoc 调研、MinerU 接入、VLM 兜底 | `PdfPagePrechecker`、`ParserRouter`、`MineruClient`、`VlmOcrClient` | `PdfPrecheckAndRoutingTest` | **无 YOLO/DeepDoc**；MinerU/VLM 离线桩验真 | **不要说跑了 YOLO**；改为“基于 PDFBox 页面预检测做分流，复杂页走 MinerU，异常页 VLM 兜底” |
| L19–20 | 双栏重排序、跨页表格合并、预处理台人工复核与局部重解析 | `ReadingOrderNormalizer`、`TableMerger`、`DocumentQualityChecker`、`IngestPipelineService.reparse` | `TableMergerTest`、`PdfRegionAndPaginationTest` | 离线真实逻辑 | 强调跨章表格通过 `headingPath` 守卫不误合并 |
| L24–26 | 长度切分 + 结构化切分 | `Chunker.windows`、`sectionSlices`、`clauseSlices` | `ChunkerTest` | 离线真实逻辑 | 可配置 `parentTarget`/`childTarget`/`overlap` |
| L27 | PPT 转 PDF 按页切块 | `PptConverter`、`ParserRouter.parsePpt`、`Chunker.slideSlices` | `Round2ChunkingEntrancesTest` | `soffice` 离线桩 + `.pptx` POI 原生实测 | 说明“支持 LibreOffice 转 PDF 走统一路由；无 `soffice` 时 `.pptx` 降级 POI 原生逐页提取，超长页父子切分，未接 YOLO” |
| L28 | XLSX 行 JSON + 表头转拼音 key + 多行合并 | `OfficeAndTextParsers.parseXlsxRowJsonSheet`、`toPinyinSnakeKey` | `Round2ChunkingEntrancesTest` | 离线真实 ICU4J 解析 | 强调使用 ICU4J `Han-Latin` 全字集转拼音，同音字加 `_2` 后缀，空表头 `col_N`，原表头保存在 `ChunkMeta.headerKeyMap` |
| L29 | XLSX FAQ 问答对完整切分 | `OfficeAndTextParsers.parseXlsxFaqSheet` | `Round2ChunkingEntrancesTest` | 离线真实解析 | 强调一行一 Q&A，空答案标记 `needsReview=true`，支持多 Sheet |
| L30 | 手册/制度按标题层级与条款编号切分 | `Chunker.clauseSlices` | `ChunkerTest` | 离线真实逻辑 | 保留 `clauseNo` 与 `headingPath` |
| L31 | PDF URL 一层子文档切分（不递归） | `SafeUrlFetcher`、`IngestPipelineService.ingestUrlSubdocuments` | `Round2ChunkingEntrancesTest` | 离线桩 DNS/HTTP（默认关闭） | 强调默认关闭、仅 HTTPS + 域名白名单 + 每跳 SSRF 内网/元数据 IP 拦截 + 严格深度 1 + 继承父文档 ACL |
| L32 | 父子切分、目录增强、版本/页码/权限元数据 | `Chunker`、`DocumentItem`、`ChunkMeta` | `ChunkerTest`、`JsonContractTest` | 离线真实逻辑 | 元数据贯穿检索过滤与原文溯源 |
| L36–38 | 基础检索（BM25+向量+RRF+Rerank）与深度思考 8 阶段 | `HybridRetrievalService`、`AgenticRagService` | Phase 5 实盘 + 离线回归 | 完整实现 | 如实区分 `BASIC` 与 `DEEP` 模式 |
| L39 | Plan 拆解 2–6 个子问题与 slot | `AgenticRagService.runPlanAndSlots` | `AgenticRagOnlineTest` | 离线桩 LLM | 简单问题保留 1 槽，复杂问题拆 2–6 槽，不凑数 |
| L40–42 | Prefetch、Research、Evidence Pool 去重、Draft 断言 | `AgenticRagService`、`EvidenceViewSelector` | `AgenticEvidenceGovernanceTest` | 离线桩 LLM | 完整证据池与模型输入视图解耦 |
| L43–45 | SCA 校验、冲突定向 Rewrite、Answer 引用 | `AgenticRagService.runSca`、`runRewrite`、`isActionableConflictGap` | `AgenticConflictResolutionTest` | 离线桩 LLM | 强调仅在有具体消歧线索时改写；缺用户前提返回澄清；无法消歧并列双方引用 |
| L47 | 时间/Token/轮次预算控制 | `AgenticBudget`、`AgenticProperties` | `AgenticConflictResolutionTest`、`AgenticRagOnlineTest` | 离线真实逻辑 | 预算耗尽安全停止并生成已核实回答或拒答 |
| L53 | 有限重试、非核心元数据降级人工补录、JSON 容错重试 | `ModelGateway`、`OptionalMetadataEnricher`、`DocumentsController.enrichment`、`AgenticRagService.runPlanAndSlots` | `StabilityAndLangfuseTest`、`AgenticRagOnlineTest` | 离线真实逻辑 | 强调摘要/关键词失败设 `pending_backfill` 不阻塞入库；人工补录设 `manual`，后续重试绝不覆盖 |
| L54 | 单次任务检索缓存、重复查询检测、无进展提前终止 | `AgenticRagService`（`queryResultCache`、`isDuplicateOrNearDuplicateQuery`、`maxNoProgressRounds`） | `AgenticEvidenceGovernanceTest`、`AgenticConflictResolutionTest` | 离线真实逻辑 | 避免单轮无进展误杀，连续多轮无进展再停 |
| L55 | Langfuse 全链路 Trace | `LangfuseTracer`（`ChatService` / `RagMcpToolset` / `HybridRetrievalService` / `ModelGateway` / `AgenticRagService`） | `StabilityAndLangfuseTest` | 本地 `HttpServer` 验真（默认关闭，**未连真实远端实例**） | 如实说明按 `/api/public/ingestion` 异步有界上报、默认脱敏、虚拟线程透传上下文 |
| L59–66 | 评测集 / RAGAS / DeepEval / CI 评测 | **本轮明确跳过** | — | 未纳入本轮范围 | 待后续单独规划评测轮次 |
| L72–74 | RocketMQ 削峰、Redis 缓存、权限下推、Redisson 限流 | `IngestQueue`、`HybridRetrievalService`、`RedissonRateLimiterService` | Phase 5 实盘 + `StabilityAndLangfuseTest` | 完整实现（限流默认关） | 3 个独立限流桶已挂真实调用点 |
| L76–77 | PDF 预检测 + 区域级 OCR + Logo/水印过滤 | `PdfPagePrechecker`、`PdfBoxParser.renderRegion`、`ParserRouter.enrichSmallRegionsOnPureTextPages`、`DocumentQualityChecker` | `PdfRegionAndPaginationTest`、`PdfPrecheckAndRoutingTest` | 离线真实裁剪 + VLM 桩 | 强调页眉页脚重复 Logo/半透明水印过滤，正文区不透明小图（含跨页重复重要提示）真裁剪 OCR，失败/超限报 `UNPARSED_SMALL_REGION_RISK` |
| L79 | 10 页并行分页 + 跨页段落/表格融合 | `ParserRouter.parseNativeWithOptionalPagination`、`CrossPageBoundaryMerger`、`TableMerger` | `PdfRegionAndPaginationTest` | 离线真实 23 页 PDF | 强调仅 PDFBox 本地分页（MinerU 保持整本单次上传），p10→p11 断段合并 |
| L81 | 局部重解析与增量索引 | `IngestPipelineService.reparse`、`Chunker.chunkDiff` | 既有 `IngestPipelineService` 测试 | 完整实现 | 跨页表格自动扩展关联页 |
| L83–84 | 批量 Embedding 限流 + 5 句窗口有损压缩 | `EmbeddingClient`、`ContextWindowCompressor` | `AgenticEvidenceGovernanceTest` | 离线真实逻辑 | 明确固定 5 句窗口是**教程优化策略**，非 RAGFlow 原生；仅压缩入模视图，不改原文与引用 |
