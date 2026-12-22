# 企业知识问答平台（RAG Workbench）

基于 **Java 21、Spring Boot、Spring AI 与 Vue 3** 构建的企业级知识库预处理与 Agentic RAG 问答平台。仓库采用前后端一体结构，包含核心问答与文档处理后端、Vue 3 可视化审核与问答工作台、MCP 服务接口以及离线评测与质量门禁工程。

## 核心特性

- **多格式分层解析与版面治理**：基于 RocketMQ 异步处理文档入库，支持 Word（DOCX）、Excel（XLSX）、Markdown 结构化解析；PDF 按页面预检采用 PDFBox（含原生矢量有框表格及合并单元格提取）、MinerU 与 VLM 分层解析，结合 Bbox 坐标重排阅读顺序、跨页表格合并及受保护字段 OCR 纠错。
- **预处理质检与可视化审核工作台**：持久化标准 `Layout JSON` 版面快照（支持免重解析重切片），提供文本、OCR、版面与切片四维质检及 `AUTO / ON_RISK / MANUAL` 三种审核模式；Vue 3 工作台支持对照 PDF 原页坐标高亮修订、拆分、合并切片及局部重解析。
- **问题路由与混合检索精排**：采用“规则预判 + 轻量模型兜底”区分闲聊、精确事实与概念问答，按需触发术语扩展与 HyDE 假设文档增强；并行执行 Elasticsearch BM25 与 Milvus 向量检索，经 RRF 融合、重排序（Rerank）及父块上下文回补生成高质量候选集。
- **多轮深度思考与答案溯源权限治理**：全程执行部门、角色与生效文档版本 ACL 过滤；支持基础问答与 Agentic 深度思考模式（子问题与事实槽规划、有界并发检索、证据核验、伪造引用剔除、冲突条款并列展示、缺证定向改写补检及安全拒答）。
- **双服务入口与自动化质量门禁**：同时提供 Web 流式问答工作台与标准 MCP Server（Streamable HTTP `/mcp` 与 stdio）；内置 B0–B5 消融评测、真实 PDF 表格结构严格核验、RAGAS 指标评估及 GitHub Actions 离线回归工作流。

## 目录结构

| 目录 / 文件 | 说明 |
|---|---|
| `src/main/java/com/ragworkbench/` | Java 核心后端源码（`ingest` 解析切分与质检、`retrieve` 路由与混检精排、`generate` 基础与 Agentic 问答、`mcp` 工具服务、`eval` 评测运行器、`storage` 存储与缓存协调） |
| `src/test/java/com/ragworkbench/` | JUnit 5 离线回归测试（解析、表格识别、检索、核验、权限、状态机一致性等） |
| `frontend/` | **Vue 3 + TypeScript + Vite 前端工作台**（首页、流式溯源问答、文档管理、PDF 坐标联动审核台、评测看板及组件单测），详见 [frontend/README.md](frontend/README.md) |
| `evaluation/` | Python 离线评测与审计脚本（RAGAS/DeepEval 评测工程、短问题 HyDE 对照、真实 PDF 表格结构完整率核验），详见 [evaluation/README.md](evaluation/README.md) |
| `deploy/` | 本地基础设施 Docker Compose 配置（MySQL、Redis、Elasticsearch、Milvus、MinIO、RocketMQ） |
| `docs/` | 架构说明、联调指南与离线评测报告 |
| `.github/workflows/rag-quality.yml` | GitHub Actions 离线自动化质量回归门禁 |

## 快速开始

### 1. 启动 Java 后端（默认 Mock 零外部依赖模式）

环境要求：**Java 21**、**Maven 3.9+**。

默认配置下（`RAG_MODE=mock`），应用使用内存基础设施与确定性模拟提供方启动，无需提前拉起外部数据库即可完整体验前后端交互与 MCP 接口：

```powershell
# 运行后端单元测试
mvn -B test

# 打包并启动后端服务（默认监听 http://127.0.0.1:8080，附带演示语料）
mvn -B package -DskipTests
java -jar target/rag-workbench-java-0.1.0-SNAPSHOT.jar --rag.seed-demo=true
```

健康检查与监控端点：
- 业务健康检查：`http://127.0.0.1:8080/api/health`
- Actuator 指标：`http://127.0.0.1:8080/actuator/health`、`/actuator/prometheus`
- MCP Streamable HTTP 端点：`http://127.0.0.1:8080/mcp`

### 2. 启动 Vue 3 前端工作台

环境要求：**Node.js 20+**、**pnpm**。在另一个终端进入 `frontend/` 目录：

```powershell
cd frontend
pnpm install
pnpm dev --host 127.0.0.1 --port 3101
```

浏览器访问 `http://127.0.0.1:3101` 即可打开工作台（Vite 开发服务器会自动将 `/api`、`/actuator`、`/mcp` 及 SSE 流式响应代理至 `http://127.0.0.1:8080`）。

### 3. 切换真实基础设施模式（Live 模式）

连接真实 MySQL、Redis、Elasticsearch、Milvus、MinIO、RocketMQ 与模型服务时：
1. 参考 [.env.example](.env.example) 配置环境变量，或将 [application-local.yml.example](src/main/resources/application-local.yml.example) 复制到仓库根目录命名为 `application-local.yml`（已被 `.gitignore` 忽略，请勿提交真实密钥）；
2. 按需通过 `deploy/` 下的 Compose 文件启动本地中间件；
3. 设置 `RAG_MODE=live`（及 `SPRING_PROFILES_ACTIVE=local`）后启动后端服务。

## 测试与质量回归

```powershell
# 1. Java 检索、事实核验、引用、权限与原生 PDF 表格提取专项回归
mvn -B test "-Dtest=PdfNativeTableExtractorTest,TableMergerTest,AgenticEvidenceBoundaryTest,EvalMetricsAndRunnerTest,TableEvidenceGuardTest,HybridRetrievalServiceTest,HybridRetrievalEmbeddingFallbackTest,AgenticSemanticGateTest"

# 2. Vue 3 前端类型检查、组件测试与生产构建
cd frontend
pnpm typecheck
pnpm test
pnpm build
cd ..

# 3. Python 跨语言溯源、轨迹与评测算术审计
python -B -m unittest evaluation/tests/test_paired_short.py evaluation/tests/test_source_audit.py evaluation/tests/test_trace_audit.py evaluation/tests/test_java_to_python_source_audit.py
```
