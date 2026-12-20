# 检索可靠性降级与 MCP 固定身份说明

本文档说明 `rag-workbench-java` 中两项可选的实用可靠性能力：

1. **Embedding 临时不可用时 BM25 降级**（`HybridRetrievalService`）
2. **MCP 服务端固定身份模式**（`RagMcpToolset`）

两者默认均保持原有行为与本地演示兼容性，按需显式开启。

---

## 1. Embedding 临时不可用时 BM25 降级

### 1.1 配置与默认值

| 配置项（YAML / Properties） | CLI 参数 | 默认值 | 说明 |
|---|---|---|---|
| `rag.retrieval.embedding-fallback.enabled` | `--rag.retrieval.embedding-fallback.enabled=true` | `false` | 是否允许在 embedding 提供方暂时不可用时自动降级为仅 BM25 召回 |

> 注：`application.yml` 未对该配置声明自定义 `${...}` 环境变量占位符，建议统一使用 YAML 属性或 `--rag.*` CLI 参数配置。

示例（YAML / 命令行）：

```yaml
rag:
  retrieval:
    embedding-fallback:
      enabled: true
```

```bash
--rag.retrieval.embedding-fallback.enabled=true
```

### 1.2 适用边界

**仅在同时满足以下条件时触发降级**：

- `rag.retrieval.embedding-fallback.enabled=true`
- 非 `vectorOnly` 模式（`RetrievalOptions.vectorOnly() == false`）
- 非评测严格模式（`RetrievalOptions.budget() == null`）且未显式开启 `strictEmbedding`
- 请求未被取消，且未超过检索总截止时间（`overallTimeoutMs`）
- 故障严格发生在主查询向量化调用（`EmbeddingClient.embed`）阶段，且属于**可恢复的 embedding 提供方故障**：
  - `PROVIDER_TIMEOUT`（`retryable=true`）
  - `PROVIDER_IO_ERROR`（`retryable=true`）
  - `PROVIDER_HTTP_ERROR`（`retryable=true`，且 `upstreamStatus` 为 `408`、`429` 或 `5xx`）

**明确不会吞掉、必须原样抛出的异常**：

- 权限/ACL 与语料变更：`FORBIDDEN`、`RETRIEVAL_CORPUS_CHANGED`、上游 `401`/`403`、`SecurityException`
- 输入与参数校验：`INVALID_REQUEST`、上游 `400`/`422`、`IllegalArgumentException`
- 配置与契约错误：`EMBED_KEY_MISSING`、`EMBED_INVALID_RESPONSE`（如维度不匹配）、上游 `404`
- 取消、中断、预算与限流：`CancellationException`、`PROVIDER_INTERRUPTED`、`EVAL_BUDGET_EXCEEDED`、`RATE_LIMIT_EXCEEDED`
- 整体检索超时：`RETRIEVAL_TIMEOUT`
- 存储故障：`DocStoreConnection`（如 `ES_ERROR`）或 `Repository` 抛出的任何异常
- 其他未知运行时异常（如 `IllegalStateException`、`NullPointerException` 等）

### 1.3 运行语义与安全不变量

- **正常路径零额外调用**：embedding 正常时按原双路流程执行，不增加额外外部或存储调用。
- **不扩大范围并保留复核**：BM25 仍使用同一组已授权 `docIds`、`accessRole`、`department`、`headingPath`；降级路径同样执行命中过滤与返回前的 `ensureCurrentAccess` 最终访问复核。
- **缓存隔离**：降级结果绝不写入正常查询缓存；已有合法正常缓存仍可正常命中且不会被降级请求覆盖。embedding 恢复后的下一次请求立即恢复混合检索并可正常写入缓存。
- **Relax Pass 与无命中行为**：降级状态下若初筛 BM25 为空，仅执行宽松阈值的 BM25 召回，不调用向量检索；若授权语料中仍无词法命中（例如纯语义改写或库外问题），降级后同样可能返回 0 条命中（`bm25Top=[]`、`finalTop=[]`），由上层按正常证据不足/拒答路径处理，不会编造结果。
- **HyDE / 多向量分支行为**：
  - 主查询 embedding 降级且本次启用了 HyDE：主动中止/抑制 HyDE 分支，输出 `vectorTop=[]`、`hydeTop=[]`、`hydeRollback=true`，RRF 权重收敛为纯 BM25 `(1, 0, 0)`。
  - 主查询 embedding 成功但 HyDE 自身 embedding 临时故障：保留主 BM25 + 主向量双路结果，仅回滚 HyDE（`hydeRollback=true`、`hydeTop=[]`），不写入查询缓存。

### 1.4 脱敏诊断与指标

- **Micrometer 计数器**：`rag_retrieval_embedding_fallback_total`
  - `outcome`：`bm25_fallback`（主向量降级为纯 BM25）或 `hyde_rollback`（仅 HyDE 向量化回滚）
  - `reason`：`provider_timeout` | `provider_io_error` | `provider_http_408` | `provider_http_429` | `provider_http_5xx`
  - `hyde`：`inactive` | `suppressed` | `rollback`
- **脱敏日志**：`HybridRetrievalService` 输出 `WARN` 日志，仅包含 `outcome`、`reason`、`errorCode`、`upstreamStatus`、`hydeBranch`、`queryChars`、`docScopeSize`，不记录查询原文、文档内容、角色/部门或原始异常体。
- **Langfuse Span 属性**：`retrieve.hybrid` span 记录 `embeddingDegraded`、`degradeMode`、`degradeReason`、`hydeBranch`。
- **结果观测**：降级返回时 `RetrieveDebugResult` 中 `vectorTop` 为空、`bm25Top` 为纯词法召回结果（当授权语料无词法命中时，即使经过宽松阈值 Relax Pass，`bm25Top` 与 `finalTop` 仍可能为空）、`cacheHit=false`（启用 HyDE 时 `hydeRollback=true`）。

---

## 2. MCP 服务端固定身份模式

### 2.1 配置与默认值

| 配置项（YAML / Properties） | CLI 参数 | 默认值 | 说明 |
|---|---|---|---|
| `rag.mcp.identity.mode` | `--rag.mcp.identity.mode=fixed` | `caller-supplied` | `caller-supplied`（兼容本地旧演示）或 `fixed`（服务端固定身份） |
| `rag.mcp.identity.access-role` | `--rag.mcp.identity.access-role=<role>` | 空 | `mode=fixed` 时必填，须匹配 `^[A-Za-z0-9_-]{1,64}$` |
| `rag.mcp.identity.department` | `--rag.mcp.identity.department=<dept>` | 空 | `mode=fixed` 时必填，去首尾空白后 1–64 UTF-8 字节且不含控制字符 |

> 注：`application.yml` 未对上述配置声明自定义 `${...}` 环境变量占位符，建议统一使用 YAML 属性或 `--rag.*` CLI 参数配置。

示例（YAML / 命令行）：

```yaml
rag:
  mcp:
    identity:
      mode: fixed
      access-role: finance
      department: finance
```

```bash
--rag.mcp.identity.mode=fixed --rag.mcp.identity.access-role=finance --rag.mcp.identity.department=finance
```

### 2.2 适用边界与安全声明

- **默认兼容**：未配置时默认 `caller-supplied`，与现有本地演示完全兼容。
- **失败显式**：开启 `mode=fixed` 时，若 `access-role` 或 `department` 缺失、为空白、包含控制字符或格式/字节长度非法，或 `mode` 值非法，应用启动（配置绑定）直接失败，不会静默降权或放宽范围。
- **全工具与全传输覆盖**：在 Streamable HTTP（`/mcp`）、SSE（`/sse`）与 STDIO 模式下统一生效，覆盖：
  - `tools/list`：所有工具 `inputSchema` 移除 `accessRole` 与 `department`，描述明确标注服务端固定身份且非完整 SSO。
  - `list_documents`、`search_knowledge_base`、`ask_knowledge_base`（含 `basic` 与 `deep` 模式）：均强制使用服务端配置的 `accessRole` 与 `department`。
- **禁止调用方覆盖或扩大**：在 `fixed` 模式下，调用方在参数中传入 `accessRole` 或 `department`（包括传 `admin`、`all`、同值或 `null`）会被直接拒绝并返回 `INVALID_REQUEST`。
- **不信任客户端头**：HTTP 传输层不读取也不信任任何客户端身份头（如 `X-Access-Role`、`X-Department`、`X-Forwarded-User`、`Authorization` 等）。
- **非完整 SSO/IdP**：该模式仅提供“单实例/单通道绑定一个可信静态角色与部门”的最小权限边界，**不等同于完整 SSO/IdP 或多用户动态认证**。
- **配置注意**：沿用 `AccessPolicy` 语义，若服务端显式配置 `access-role=admin` 会跳过角色过滤、`department=all` 会跳过部门过滤；建议按最小权限配置具体角色与具体部门。

### 2.3 诊断

- 启动日志：`RagMcpToolset` 在 `fixed` 模式下输出 `INFO` 日志（仅标明启用固定身份模式，不打印敏感内容）；若在 `caller-supplied` 模式下配置了 `access-role`/`department` 会输出 `WARN` 提示固定模式尚未启用。
- Langfuse Span 属性：`mcp.<toolName>` span 记录 `identityMode`（`fixed` 或 `caller_supplied`）。
- 工具返回值：`appliedFilters` 反映实际生效的服务端过滤条件。

---

## 3. 离线验证步骤

在仓库根目录 `rag-workbench-java` 执行以下离线命令（不访问外部 API、不依赖网络）：

### 3.1 针对性单元测试与集成测试

```bash
mvn -o test "-Dtest=HybridRetrievalServiceTest,HybridRetrievalEmbeddingFallbackTest,RetrievalComponentsTest,McpServerDualModeTest,McpToolConcurrencyTest,McpFixedIdentityTest"
```

覆盖验证：

- Embedding 降级：默认关闭、可恢复故障降级（timeout / IO / HTTP 408/429/5xx）、故障恢复、正常路径零额外调用、非可恢复异常（配置/权限/输入/取消/预算/截止时间/存储/未知异常）不吞掉、`vectorOnly`/评测 `EvalBudget`/`strictEmbedding` 严守原契约、ACL 与最终访问复核、HyDE 抑制与单分支回滚、缓存隔离、并发安全。
- MCP 固定身份：配置绑定与缺失/无效配置启动失败、`tools/list` 隐藏身份字段、`list_documents`/`search_knowledge_base`/`ask_knowledge_base`（basic/deep）强制边界、拒绝参数覆盖、忽略伪造客户端头、STDIO 传输一致性、以及默认 `caller-supplied` 兼容回归。

### 3.2 全量离线回归

```bash
mvn -o test
```

确认全部单元测试与集成测试离线通过，退出码为 `0`。
