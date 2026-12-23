# RAG Workbench 多并发检索与 Redis 缓存受控压测报告

- 生成时间：`2026-12-23T06:28:54.891Z`
- 目标接口：`POST http://127.0.0.1:8080/api/retrieve/debug`
- Git HEAD：`d2bc58e`
- 运行模式：`live` / 存储模式：`hybrid-dual` / 索引块数：`564`
- 依赖状态：MySQL=`true`, Redis=`true`, ES=`true`, Milvus=`true`, MinIO=`true`
- 模型配置：embed=`qwen3.7-text-embedding-flash`, rerank=`qwen3-rerank`
- 查询条件：`topK=5, enableGlossary=true, enableRerank=true, enableParentExpand=true, enableHyde=false`（4 道不同业务题轮询）

## 压测汇总（端到端 HTTP 耗时）

| 场景 | 并发 | 样本数 | 成功/错误 | 缓存命中/未命中 | P50 (ms) | P95 (ms) | Mean (ms) | 吞吐 (req/s) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `cold-c1` | 1 | 12 | 12/0 | 0/12 | 640.69 | 1615.83 | 835.45 | 1.2 |
| `cold-c4` | 4 | 12 | 12/0 | 0/12 | 596.7 | 1746.04 | 836.9 | 3.59 |
| `hot-c1` | 1 | 24 | 24/0 | 24/0 | 11.76 | 13.12 | 11.82 | 79.72 |
| `hot-c4` | 4 | 24 | 24/0 | 24/0 | 15.61 | 19.76 | 15.64 | 236.13 |
| `hot-c8` | 8 | 48 | 48/0 | 48/0 | 24.33 | 36.72 | 24.58 | 276.2 |

## 权限缓存隔离并发验证（ACL Isolation）

- 授权角色（`finance`）预热命中块数：`5`
- 未授权角色（`guest`）并发请求数：`8`，越权泄露命中数：`0`，误命中缓存数：`0`，结论：**PASS**
