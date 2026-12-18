# rag-workbench-java 面试事实清单

> 原则：只陈述本仓库真实落地并经过验证的工程事实；清晰区分“实际实现”“参考理念/源码”与“尚未实现或未实盘联调项”；不编造任何性能提升比例、审核效率百分比或未实测指标。

---

## 1. 项目背景与整体定位

- **实际落地实现**：
  - 将原 TypeScript RAG 工作台迁移为 Java 21 + Spring Boot 3.4 后端（`rag-workbench-java`），保留原有 Next.js 前端界面，零数据迁移直连存量 6 文档 / 458 切块（MySQL / Redis / Elasticsearch / Milvus / MinIO）并引入 RocketMQ 5.x 异步解析与索引队列、Redisson 分布式锁/限流、Micrometer/Prometheus 可观测性、MCP（Streamable HTTP + stdio）双模只读工具。
  - 在此基础上完成了 **在线 Agentic RAG 深度思考八环节** 与 **文档预处理 Layout JSON 标准化 + 智能质检 + 三种可配置审核模式** 升级。
- **代码入口**：
  - 应用入口：[RagWorkbenchApplication.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/RagWorkbenchApplication.java)
  - 核心配置：[application.yml](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/resources/application.yml)、[AgenticProperties.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/config/AgenticProperties.java)、[PreprocessReviewProperties.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/config/PreprocessReviewProperties.java)
- **验证方式**：
  - Phase 5 已完成实盘 7 容器全链路回归与 D1 48 题评测（[eval-java-report.json](file:///F:/code/练习/ragflow/rag-workbench-java/docs/eval-java-report.json)）。
  - 本轮升级已完成全量离线测试：Java `392/392`、前端 `86/86`、反向代理 `9/9`。
- **尚未实现/未联调**：企业级 SSO/IdP 身份认证尚未接入；本轮新增的 Deep 模式与质检/三审核模式尚未连接真实百炼付费模型与 Docker 实盘联调。
- **仅作参考的设计**：参考了官方 RAGFlow（`ragflow-v0.27.3-ref`）自动入库流水线及源哥教程“自动化做大部分工作，人工处理边角 case”的人机协同思想；三种审核模式（`AUTO` / `ON_RISK` / `MANUAL`）与 `DocumentQualityChecker` 是本项目自行设计的工程方案。

---

## 2. 文档解析与预处理（Layout JSON & 质量门禁）

- **实际落地实现**：
  - 多路解析路由（PDFBox 3 本地提取含左上原点 `pdf_points` 坐标、MinerU 云端解析、VLM OCR、Apache POI DOCX/XLSX、Markdown/TXT）+ 双栏阅读顺序整理（`ReadingOrderNormalizer`）+ 跨页表合并（`TableMerger`）+ 受保护字段 OCR 纠错（`OcrFixer`，覆盖金额/百分比/数量单位/日期/条款号，篡改即拒并触发熔断回滚）。
  - 在 OCR 纠错后、切分前持久化标准 `LayoutSnapshot`（`schemaVersion="1.0"`, `stage="post_ocr_pre_chunk"`），支持 `POST /api/docs/{id}/rechunk` 无重解析重新切片。
  - 实现格式与解析器感知的统一质检器 `DocumentQualityChecker`（文本/OCR/版面结构/切片 4 大维度、`ERROR` / `REVIEW` / `WARNING` 三级），并与三种审核模式联动，高风险部门（`finance`/`legal`）及文件名关键词（`合同`/`财务制度`/`审批规范`）服务端强制锁定 `MANUAL`。
- **代码入口**：
  - 解析与流水线：[IngestPipelineService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/IngestPipelineService.java)、[ParserRouter.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/ParserRouter.java)
  - 版面快照与阅读顺序：[LayoutSnapshotStore.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/layout/LayoutSnapshotStore.java)、[ReadingOrderNormalizer.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/layout/ReadingOrderNormalizer.java)
  - 质量检测与 OCR 保护：[DocumentQualityChecker.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/quality/DocumentQualityChecker.java)、[OcrFixer.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/OcrFixer.java)
- **验证方式**：
  - Phase 5 实盘验证 PDFBox 3 `bbox` 坐标与存量 TS 误差 `<= 0.04 pt`。
  - 本轮离线单测：[LayoutAndChunkingOptimizationTest.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/test/java/com/ragworkbench/ingest/LayoutAndChunkingOptimizationTest.java)（4/4）、[QualityAndReviewModesTest.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/test/java/com/ragworkbench/ingest/QualityAndReviewModesTest.java)（9/9）、[OcrFixerAndProvidersTest.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/test/java/com/ragworkbench/ingest/OcrFixerAndProvidersTest.java)（10/10）。
- **尚未实现/未联调**：大 PDF 按页并发拆包调用云端 MinerU 未做（因会造成整本 PDF 重复上传，明确保留整本路径）；OCR 置信度阈值仅在解析器返回置信度时生效，PDFBox 原生不伪造置信度。
- **仅作参考的设计**：借鉴了预处理平台“异常切片精准定位 + 人工修正重检”的工作台思路，第一版采用文档级发布、切片级异常定位，避免部分切片缺失导致业务规则残缺。

---

## 3. 文档切片与审核工作台

- **实际落地实现**：
  - 支持父子层级切片、条款结构切片、表格 KV/Markdown 切片；本轮新增 `sourceBlockIds` / `rowStart` / `rowEnd` 溯源传播，以及超长表格按 `tableMaxRowsPerChunk=20` 行组拆分并自动在每个切片重复表头与分隔行。
  - 前端审核台支持文档级质检摘要、异常切片置顶、仅看异常切片、按页码与异常编码筛选、PDF 原页 bbox 高亮联动、切片编辑/拆分/合并/单块换档重解析、单问题“确认无误”、重新质检与版本绑定审批。
- **代码入口**：
  - 切片与表格合并：[Chunker.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/Chunker.java)、[TableMerger.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/TableMerger.java)
  - 审核与切片接口：[DocumentsController.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/api/DocumentsController.java)、[ChunksController.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/api/ChunksController.java)、[DocumentWorkbenchService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/DocumentWorkbenchService.java)
  - 前端审核台：[docs/page.tsx](file:///F:/code/练习/ragflow/rag-workbench/app/(kb)/docs/page.tsx)、[review/page.tsx](file:///F:/code/练习/ragflow/rag-workbench/app/(kb)/docs/[id]/review/page.tsx)
- **验证方式**：`ChunkerTest`、`TableMergerTest`、`LayoutAndChunkingOptimizationTest`、`Phase2EndToEndWorkbenchTest`、`RestAndSseApiTest`、前端 `pnpm typecheck` 与 `vitest run`（86/86）。
- **尚未实现/未联调**：`Chunker.units()` 是基于字符类别的启发式单位估算，而非真实模型 tokenizer；切片级局部发布（只放行部分切片）有意不做，保持文档级发布一致性。
- **仅作参考的设计**：参考动态切片与表格表头补全实践，并在现有 `ChunkItem` 契约上以全可选字段向后兼容扩展。

---

## 4. 检索、生成与 Agentic RAG 深度思考

- **实际落地实现**：
  - **基础检索（Basic）**：ES BM25 + Milvus 向量双路召回 + RRF 融合 + 百炼 Rerank + 术语扩展 + 可选 HyDE + 父块上下文回填 + G1 证据门控拒答 + G2 引用核验，全程执行部门/角色/文档版本 ACL 过滤。
  - **深度思考（Deep，新增）**：在 `AgenticRagService` 中以纯 Java 程序化状态机实现 8 个环节（`Plan -> Slot -> Prefetch -> Research -> Draft -> SCA -> Rewrite -> Answer`），支持有界并发检索、截断正文回表补全、伪造 `chunkId` 剔除、多文档冲突保留不抹平、缺失槽位定向重写、回答前二次 ACL/版本重校验，以及 SSE `event: stage` 实时进度推送；同时透出至 MCP `ask_knowledge_base(mode="deep")`。
- **代码入口**：
  - 基础检索与问答：[HybridRetrievalService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/retrieve/HybridRetrievalService.java)、[ChatService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/generate/ChatService.java)
  - Agentic 深度思考：[AgenticRagService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/generate/agentic/AgenticRagService.java)、[AgenticBudget.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/generate/agentic/AgenticBudget.java)
  - 接口与前端：[ChatController.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/api/ChatController.java)、[RagMcpToolset.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/mcp/RagMcpToolset.java)、[chat/page.tsx](file:///F:/code/练习/ragflow/rag-workbench/app/(kb)/chat/page.tsx)
- **验证方式**：[AgenticRagOnlineTest.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/test/java/com/ragworkbench/generate/agentic/AgenticRagOnlineTest.java)（8/8 离线场景，覆盖首轮满足、定向 Rewrite 补查、多文档冲突保留、伪造证据剔除、预算超限早停、Plan 损坏降级、运行中 ACL/版本失效重校验、冲突参数 `deep+fastMode` 拒绝）+ `McpServerDualModeTest`（20/20）+ `frontend-agentic-review.test.ts`。
- **尚未实现/未联调**：Deep 模式尚未在真实百炼 LLM 上做端到端效果评测与延迟基线采集。
- **仅作参考的设计**：采用显式 Java 状态机而非引入 LangChain4j 等黑盒 Agent 框架，换取可控的预算边界、确定的 ACL 约束与清晰的单测可验证性。

---

## 5. 稳定性、一致性与安全防线

- **实际落地实现**：
  - **入库一致性**：`PARSE -> APPROVED (auto)` 先落库再由 `IngestExecutionCoordinator.finishCommitted` 触发 `afterCommit` 原子交接至 `INDEX` 任务，消除 busy 冲突与轮询空窗；`recoverPendingAutoIndexes()` 兜底 DB 已提交但消息发送失败的滞留任务；`IndexWork.expectedDocVersion` 防止迟到消息覆盖已删除/已升级文档；审批绑定 `expectedVersion` 且幂等；未审批文档严禁通过 `/reindex` 绕过。
  - **调用稳定性**：`ProviderHttp.exchange()` 用 `CancellationToken.within()` 覆盖响应体读取并在超时/取消时关闭流解阻塞；MCP 跨 Transport（`/mcp` 与 legacy SSE）共享 `Semaphore` 并发控制；Agentic Deep 模式受总检索次数、总超时、总 Token 与预留回答 Token 四重硬预算约束，异常可安全降级至 Basic。
  - **RocketMQ 死信与分布式限流**：Phase 5 已实盘验证 `%DLQ%` 消费落库 `parse_failed` 与 Redisson `RRateLimiter` 限流。
- **代码入口**：
  - 状态机与协调器：[IngestExecutionCoordinator.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/storage/queue/IngestExecutionCoordinator.java)、[DocumentStateMachine.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/shared/DocumentStateMachine.java)
  - HTTP 超时与并发信号量：[ProviderHttp.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/provider/ProviderHttp.java)、[RagMcpToolset.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/mcp/RagMcpToolset.java)
- **验证方式**：`IngestExecutionCoordinatorTest`（16/16）、`QualityAndReviewModesTest`（9/9，含重复消息、并发冲突、索引失败重试、迟到删除防护、恢复扫表）、`ProviderHttpTest`、`McpToolConcurrencyTest`、`RateLimitAndRedissonLockTest`。
- **尚未实现/未联调**：`recoverPendingAutoIndexes()` 尚未挂接生产定时调度器；HTTP 层尚未接入真实 SSO/JWT 身份认证（请求头/参数中的操作人与角色属于可信内网/网关前置假设）。
- **仅作参考的设计**：分布式事务采用“本地 DB 状态提交 + `afterCommit` 异步派发 + 幂等扫表恢复”的最终一致性模式，未引入 XA/Seata 重型分布式事务。

---

## 6. 评测与回归保障

- **实际落地实现**：
  - 已有 D1 48 题多组消融评测框架（`B0`~`B5`，覆盖 Recall@5/10、Precision@5、MRR、NDCG@10、Hit@10、RefusalAcc、延迟分位数、可选 LLM Judge），在 Phase 5 实盘与原 TS 基线完成 4 位小数级对拍（`B2`~`B4` 指标完全一致），并落盘 [eval-java-report.json](file:///F:/code/练习/ragflow/rag-workbench-java/docs/eval-java-report.json)。
  - 本轮需求遵循“复用现有测试框架与离线替身，不另建额外评测体系”，通过 JUnit 5、Vitest 与 Node 代理测试完成全覆盖离线回归。
- **代码入口**：[EvalReportBuilder.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/eval/EvalReportBuilder.java)、[EvalMetricsAndRunnerTest.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/test/java/com/ragworkbench/eval/EvalMetricsAndRunnerTest.java)
- **验证方式**：Phase 5 实盘 48 题报告（注：实盘二次运行中 `deepseek-v4.1-flash-1017` Judge 配额触发上游 403 被容错跳过，`judgeSamples=0`）；本轮全量离线回归 `392/392`（Java）+ `86/86`（前端）+ `9/9`（代理）。
- **尚未实现/未联调**：尚未对 Agentic Deep 模式与三审核模式建立新的实盘评测集或采集线上效率数据。
- **仅作参考的设计**：无。

---

## 7. 性能优化与成本控制

- **实际落地实现**：
  - **已实盘观测到的优化**：Phase 5 D1 48 题实盘对拍中，Java 后端在 `B0`~`B4` 组 P50 检索延迟为 `409~658ms`（同环境 TS 基线为 `613~943ms`）。
  - **查询缓存与增量索引**：Redis 查询缓存按 `docVersion` 集合与 ACL 维度做键隔离并在文档发布/权限变更后失效；索引阶段通过 `versionsByDoc` 对比仅对变更分块执行增量向量化与写入；`LayoutSnapshot` 支持调整切分策略时跳过高成本 PDF/OCR 重新解析直接重切片。
  - **Deep 模式并发与成本护栏**：子问题检索使用 Java 21 虚拟线程 + `Semaphore(maxConcurrency=3)` 有界并发，叠加 `maxRetrievals=12`、`maxTotalTokens=32000`、`reservedAnswerTokens=4000` 与无新增证据早停，防止 Agent 循环失控产生高额 Token 成本。
- **代码入口**：[RedisCacheService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/storage/cache/RedisCacheService.java)、[IngestPipelineService.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/ingest/IngestPipelineService.java)、[AgenticBudget.java](file:///F:/code/练习/ragflow/rag-workbench-java/src/main/java/com/ragworkbench/generate/agentic/AgenticBudget.java)
- **验证方式**：Phase 5 实盘 D1 报告 + 离线单测（缓存失效、增量索引、预算早停、重切片复用快照）。
- **尚未实现/未联调**：自动入库在真实批量业务语料上的“人工工时节省比例”及 Deep 模式真实线上耗时均未做实盘统计，面试中不编造具体百分比，只阐述机制与边界。
- **仅作参考的设计**：大 PDF 并行分页解析暂未引入，避免对云端整文件 OCR 接口造成重复上传开销。
