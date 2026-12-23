# 企业知识问答平台（RAG Workbench）

基于 **Java 21、Spring Boot、Spring AI 与 Vue 3** 构建的企业知识库预处理与多轮检索问答平台，包含文档解析与质检入库流水线、可视化切片审核工作台、混合检索与 Agentic 多轮问答后端、MCP 服务接口以及离线评测工程。

## 为什么这么做

把企业内部的制度手册、合同、财报 PDF 和 Excel 表格直接按字数切块丢进向量库，实际用起来通常会遇到三个问题：
1. **源头切坏了后面全白搭**：PDF 里的双栏排版和有框表格一旦按纯文本硬切，行列关系就乱了；而所有文档都靠人工逐篇检查又太慢。
2. **单次检索顾头不顾尾**：用户随手输的几个字短问题语义太少搜不准，带精确文号/条款号的问题做改写反而容易编出假编号，跨多份文档对比的问题单搜一次又经常漏掉另一半证据。
3. **数字张冠李戴与越权引用**：模型容易把 A 规则的数字套到 B 对象上、拿局部几行表格切片冒充“全表第一”，或者在缓存和多轮检索里漏出无权限查看的文档。

围绕这三件事，项目把重心放在了**入库前的版面质检**和**回答前的证据核验**上。

## 整体链路

```mermaid
flowchart TD
    subgraph 入库与预处理流水线
        D["上传文档 (PDF / DOCX / XLSX / MD)"] --> MQ["RocketMQ 异步解析队列"]
        MQ --> PR["按页分流解析 (PDFBox 原生表格 / MinerU / 局部 VLM)"]
        PR --> LJ["阅读顺序重排 + 跨页表合并 + 落盘 Layout JSON 快照"]
        LJ --> QC["结构化切片 + 四维自动质检 (ERROR / REVIEW / WARNING)"]
        QC -->|"常规无风险自动放行 / 风险或高敏文档进 Vue 3 审核台"| IDX["增量向量化 + ES & Milvus 双写 + 版本原子切换"]
    end

    subgraph 在线检索与多轮问答
        Q["用户提问 (Web 工作台 / MCP)"] --> RT["问题路由 (规则预判 + 轻量模型 + 按需 HyDE)"]
        RT --> HR["ES BM25 + Milvus 向量召回 -> RRF 融合 -> Rerank -> 父块回补"]
        HR -->|"简单单跳问题"| VF["二次权限/版本复核 + 引用与数值算式校验 + 流式输出"]
        HR -->|"复杂多跳/对比问题 (Agentic Deep)"| AG["Java 状态机: 拆子问题槽位 -> 并发检索 -> 缺证定向改写补检 -> 冲突条款并列"]
        AG --> VF
    end

    IDX -.->|"ACL 权限与生效版本隔离"| HR
```

## 主要功能

- **按页分流解析与 PDF 原生有框表格提取**：上传任务经 **RocketMQ** 异步削峰；PDF 先做页面级预检，普通电子版页面直接走 **PDFBox** 提取文本与原生矢量有框表格（支持重建 `rowspan / colspan` 合并单元格，复杂矢量图形页超阈值自动无损回退纯文本，不卡死进程）；扫描页、复杂多栏页或正文内嵌小图按需路由至 **MinerU** 或局部裁剪 **VLM OCR**。跨页表格自动识别续表合并，超长表格切片时自动在每片补齐表头，OCR 纠错对金额、日期、比例等关键字段做篡改保护。
- **Layout JSON 快照与分级审核工作台**：切分前先将标准化版面结构保存为 `Layout JSON`，后续调整切分窗口无需重新跑耗时的 PDF/OCR 解析；内置文本、OCR、版面、切片四维质检，支持 `AUTO`（自动入库）、`ON_RISK`（仅异常拦截审核，默认）、`MANUAL`（强制审核，财务/法务及合同类文档由服务端强制锁定）三种模式。**Vue 3 审核台**支持点击切片直接在原页 PDF 上高亮对应 Bbox 坐标，在线修改、拆分、合并切片或对单页换解析器重跑。
- **问题路由与混合检索精排**：采用“规则预判 + 轻量模型兜底”识别闲聊、精确编号/事实查询与概念问答；精确编号题走术语扩展并跳过 HyDE 防止编造假文号，短问题和语义模糊问题按需触发 **HyDE** 生成假设文档辅助召回。检索层并行查询 **Elasticsearch（BM25）** 与 **Milvus（向量）**，经 **RRF** 融合与 **Rerank** 重排序后，用命中的子块回补父块完整上下文。
- **Java 显式状态机控制的 Agentic 多轮问答**：复杂问题不交给不可控的黑盒 Agent 循环，而是由 Java 状态机显式管理 `子问题与证据槽拆解 -> 有界并发检索 -> 草稿生成 -> 槽位覆盖与冲突核查（SCA） -> 缺证槽位定向改写补检 -> 最终回答`，全程受检索次数、总超时与 Token 预算硬约束：
  - **算式与单位程序核验**：对回答中的数值、单位及显式四则/百分比等式做确定性校验，拦截张冠李戴与算术错误；
  - **局部表格防冒充全表结论**：仅召回表格局部切片时，自动拦截“全表最贵/全局排名第一”等全局极值断言并提示范围边界；
  - **多文档冲突不瞎选边**：不同文件条款适用期重叠或数值冲突时，保留双方证据与角标引用并列展示，缺用户自身前提时主动追问澄清。
- **权限、版本一致性与双入口服务**：检索前下推部门、角色与生效文档版本过滤，最终生成前二次复核文档状态与 ACL，防止在途撤权或缓存越权；新版本审核期间旧版本继续提供服务，索引完成后原子归档旧版本并失效 **Redis** 缓存，且重索引仅对变更切片做增量向量化。对外同时提供 Web 流式问答页与标准 **MCP Server**（Streamable HTTP `/mcp` 与 stdio）。

## 技术栈与目录结构

- **后端核心**：Java 21（虚拟线程）、Spring Boot 3.4、Spring AI 1.0、MyBatis-Plus、Apache PDFBox 3、Apache POI
- **存储与中间件**：MySQL 8.4、Elasticsearch、Milvus、Redis（Redisson 分布式锁与限流）、MinIO、RocketMQ 5
- **前端工作台**：Vue 3、TypeScript、Vite、PDF.js 原页坐标图层、Vitest
- **评测与可观测**：Micrometer / Prometheus、Langfuse 异步脱敏链路追踪、Python 评测套件（RAGAS / DeepEval / 表格结构核验）

| 目录 / 文件 | 说明 |
|---|---|
| `src/main/java/com/ragworkbench/` | Java 后端源码（`ingest` 解析切分与质检、`retrieve` 路由与混检精排、`generate` 基础与 Agentic 多轮问答、`mcp` 工具服务、`eval` 消融评测、`storage` 存储与队列协调） |
| `src/test/java/com/ragworkbench/` | JUnit 5 离线单测与集成回归测试（表格提取、检索、数值与引用核验、权限隔离、状态机一致性等） |
| `frontend/` | **Vue 3 前端工作台**（流式溯源问答、文档管理、PDF 原页坐标联动审核台、评测看板），详见 [前端说明](./frontend/README.md) |
| `eval/` & `evaluation/` | 48 题 B0–B5 检索消融数据集、Python RAGAS/DeepEval 评测脚本、短问题 HyDE 对照及真实 PDF 表格结构严格核验工程，详见 [评测说明](./evaluation/README.md) |
| `deploy/` | 本地中间件 Docker Compose 与反向代理配置 |
| `docs/` | [预处理质检与 Agentic 架构说明](./docs/agentic-and-preprocess-upgrade.md)、[真实 PDF 表格结构评测报告](./docs/pdf-table-structure-eval.md)、[证据核验与表格范围边界](./docs/evidence-boundaries.md)、[多并发检索与缓存压测报告](./docs/rag-concurrency-benchmark.md) |
| `scripts/` | [多并发检索与缓存压测脚本](./scripts/benchmark-rag-concurrency.mjs) |
| `.github/workflows/rag-quality.yml` | GitHub Actions 离线自动化质量回归工作流 |

## 快速开始

### 1. 零外部依赖本地体验（Mock 模式，无需 Docker 与 API Key）

默认配置（`RAG_MODE=mock`）使用内存存储与确定性模拟模型启动，装好 **Java 21 + Maven 3.9+** 和 **Node.js 20+（含 pnpm）** 即可直接跑通前后端全流程：

```powershell
# 终端 1：打包并启动 Java 后端（监听 http://127.0.0.1:8080，自动加载演示文档）
mvn -B package -DskipTests
java -jar target/rag-workbench-java-0.1.0-SNAPSHOT.jar --rag.seed-demo=true
```

```powershell
# 终端 2：启动 Vue 3 前端工作台（监听 http://127.0.0.1:3101，自动代理后端 /api 与 /mcp）
cd frontend
pnpm install
pnpm dev --host 127.0.0.1 --port 3101
```

启动后浏览器访问 `http://127.0.0.1:3101` 即可体验文档上传质检、PDF 坐标联动审核与基础/深度问答；MCP Streamable HTTP 端点位于 `http://127.0.0.1:8080/mcp`，健康检查位于 `http://127.0.0.1:8080/api/health`。

### 2. 连接真实中间件与大模型（Live 模式）

1. 参考 [.env.example](./.env.example) 配置环境变量，或将 [application-local.yml.example](./src/main/resources/application-local.yml.example) 复制到仓库根目录命名为 `application-local.yml`（已在 `.gitignore` 中忽略，切勿提交真实密钥），填入百炼 / OpenAI 兼容接口密钥与 MinerU Token；
2. 启动本地 MySQL、Redis、Elasticsearch、Milvus、MinIO 与 RocketMQ（可参考 `deploy/` 下配置）；
3. 设置 `RAG_MODE=live`（及 `SPRING_PROFILES_ACTIVE=local`）启动后端服务。

## 测试与离线回归

```powershell
# 1. Java 后端离线回归（PDF 原生表格提取、混合检索、数值/表格证据核验、权限与评测运行器）
mvn -B test "-Dtest=PdfNativeTableExtractorTest,TableMergerTest,AgenticEvidenceBoundaryTest,EvalMetricsAndRunnerTest,TableEvidenceGuardTest,HybridRetrievalServiceTest,HybridRetrievalEmbeddingFallbackTest,AgenticSemanticGateTest"

# 2. Vue 3 前端类型检查、组件单测与生产构建
cd frontend
pnpm typecheck
pnpm test
pnpm build
cd ..

# 3. Python 跨语言双方来源审计、轨迹核验与 PDF 表格严格完整率单测
python -B -m unittest evaluation/tests/test_paired_short.py evaluation/tests/test_source_audit.py evaluation/tests/test_trace_audit.py evaluation/tests/test_java_to_python_source_audit.py evaluation/pdf-tables/test_eval_pdf_tables.py
```
