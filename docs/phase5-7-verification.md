# Java RAG 第五至七阶段核查记录

2026-12-19，基于本地 630864e 及未提交改动。以下是本地工程证据，暂无新版本的端到端质量分数。

## 第五阶段首次运行

使用原开发集六题 ec-018、ec-047、ec-051、ec-053、ec-057、ec-064，采用 v2.0.0 数据集、v1.0.0 语料，独立运行目录和缓存。先跑 STRICT，再跑 LEAN。回答和路由模型均为 deepseek-v4.1-flash-1214，向量模型 qwen3.7-text-embedding-flash，重排 qwen3-rerank。RAGAS 关闭，DeepEval 只运行本地确定性指标。两组的 Java 启动参数分别取 --rag.agentic.verification-profile=strict 和 lean，同时启用 --rag.agentic.eval-trace-enabled=true。

首次 STRICT 运行通过 live 预检，Java 服务状态 ready，库中共 528 个块，评测请求由语料清单限制范围。第一题检索调试接口返回 502，未产生完成记录，未请求回答接口。独立进程的 Actuator 记录了 1 次 fast 模型调用。检索总计 16.91 秒，路由 1.51 秒，BM25 0.68 秒，vector 只有一次计时，15.35 秒。HybridRetrievalService 分别记录向量化和向量搜索，首次计时后未进入第二段，也未到 RRF、重排。无法从已有数据确认具体上游错误或实际费用。评测端重试次数配置为 0，Java ProviderHttp 内部对可重试异常仍可能尝试至多 3 次。

事后改动只用于后续诊断。Java 将上游 HTTP 状态码放进错误详情，Python 最终失败时提取错误码、状态码，不写入上游正文。历史报错无法由此还原。

离线回放旧记录时，旧 LEAN 组出现 20 次 lean_fallback_to_strict 规则命中。这是命中次数，不是样本数。旧验证集 ec-073 和 ec-085 被标记为需要核对引用。仅凭历史记录无法判定新版本的规则收益，保留现有规则。

## 第六阶段工程核查

| 环节 | 核查结果与边界 | 对应离线测试 |
|---|---|---|
| 异步入库 | IngestExecutionCoordinator 使用执行锁、文档锁和当前任务状态过滤陈旧任务。业务重试由协调器管理，RocketMqIngestQueue 的普通消费者重消费上限为 0，失败消息进入死信处理。不能承诺消息只投递一次。 | IngestExecutionCoordinatorTest 16 项，RocketMqIngestQueueTest 3 项 |
| 增量与一致性 | IngestPipelineService 按指定块或版本差异筛选。恢复写入时重放全量，先写 ES 再写 Milvus，清理已删块，发布前复核文档版本。存在跨库部分写入窗口，未执行真实宕机演练。 | HybridDualDocStoreTest 3 项，双写顺序与恢复路径另经源码核查 |
| 缓存 | QueryCacheKey 包含角色、部门、文档版本、权限快照和检索选项。检索会校验访问状态。查询缓存异常可绕过，任务状态异常需处理。 | QueryCacheKeyTest 2 项，RedisCacheServiceTest 3 项 |
| 混合检索 | 词法和向量分支并发，Parallel 共用截止时间，分支失败或超时会中断未完成任务。向量化失败可以导致整个请求失败，未自动切为纯 BM25。 | HybridRetrievalServiceTest 15 项 |
| 模型网关 | ModelGateway 统计预算并按剩余时间控制回退，已经发送流式内容后不再换模型。三档指向同一模型时无法据此证明跨模型容灾。 | ModelGatewayAndRerankTest 12 项，ProviderHttpTest 2 项，RateLimitAndRedissonLockTest 7 项 |
| SSE | ChatController 将完成、超时、错误和发送失败传给取消令牌。无法保证供应商立即停止已在处理的请求或停止计费。 | RestAndSseApiTest 8 项 |
| MCP | RagMcpToolset 使用调用方传入的角色和部门做过滤。省略角色或传 admin 会跳过角色过滤，未绑定 SSO。接入外部调用方前应由可信服务注入身份。 | McpServerDualModeTest 21 项，McpToolConcurrencyTest 1 项 |

上述数量为对应测试类的用例总数。mvn -o test 通过 478 项，失败、错误、跳过均为 0。Python 选跑 29 项离线测试通过。mvn -o -DskipTests package 打包通过。未进行生产负载测试。

## 第七阶段准备与限制

- 完成六题双跑后先核对实际轨迹、降级、截断、规则回退和调用量，再执行 20 题验证。对同题比较引用、任务完成、工具调用和成本，审计标记仅供复核。
- 选定策略后记录代码、可执行包、评测代码、配置、模型和语料版本。仅记录 Git HEAD 无法覆盖脏工作区。
- 仅在冻结后接入五篇泛化文档，核验索引和清单，使用独立缓存对 test_holdout 运行 40 题。禁止按题目金标收窄检索，禁止回流独立题用于调参。
- 本次尚未冻结，未读取独立题或新增泛化文档，未执行独立评测。

## 第五阶段首题重试记录

2026-12-19 19:17 JST，仅重试 ec-018。本次检索未复现 502。Java 日志在 19:17:08 记录了 draft 第一次尝试 OUTPUT_TRUNCATED，finishReason=length，输出 1200/1200 Token，解析异常 JsonEOFException。AgenticRagService 的草稿阶段允许在预算内尝试第二次，两次均使用 1200 Token 上限。没有完整轨迹可核实最终草稿状态。

该进程的 /api/chat/ask 指标显示 1 次请求，耗时 16.88 秒，状态 200，同时带 IOException 标签。评测操作曾中断，未确认异常具体原因。未找到 checkpoint、执行缓存或评分报告。该题不能计为成功或零分，未进入后续题目。本地复查未新增模型请求。

## 第五阶段评测返工的独立集访问记录

2026-12-19，p5-eval-r1 在运行整个 test_rag_eval.py 时违反了限定的回归范围。通过的 test_v2_dataset_audit_passes_anti_leakage_and_splits 在本机解析了 v2 的 40 条独立样本、语料清单及清单中可用的 Markdown、CSV 和 TXT 正文，用于检查数据划分、近似重复、引文和权限标签。该轮也执行了 v1 全量用例。现有执行记录中未发现 v2 题目正文输出、模型答题或依题调参。此前的“未读取”只适用于更早的阶段。后续披露为“做过本地数据完整性审计，尚未运行独立模型评测”，不能再称为从未访问。历史评分回放限于 dev6-strict-v2 和 bailian20-val-v3，不能作为新模型或新生成链路的实测效果。
