# `rag-workbench-java` 独立评测工程（RAGAS + DeepEval）

> **重要声明**：
> 1. `offline` 与 `dry-run` 模式**仅使用 Python 标准库**（Python 3.9+ 均可运行），**零外部网络请求、零 API 额度消耗**。
> 2. `live` 模式**默认禁用**，必须同时满足三重门控（配置 `allow_live: true` + 环境变量 `RAG_EVAL_ALLOW_LIVE=true` + CLI 参数 `--allow-live`）才允许运行。
> 3. `corpus/v1.0.0/`、`datasets/v1.0.0/` 与 `fixtures/offline_sample_runs.json` 均为**合成测试数据**（已标记 `synthetic: true`），严禁冒充真实生产指标。

## 一、目录结构

- `configs/default.json`：默认评测配置（检索参数、5 方案、预算上限、版本标识）
- `configs/models.json`：预留模型槽位（`qwen4-35b-a3b` / `glm-5.4` / `deepseek-v4.1-flash-1214`，无密钥，未做兼容性断言）
- `corpus/v1.0.0/`：10 份合成电商测试文档（7 Markdown + 1 CSV + 1 XLSX + 1 PDF + `manifest.json`）
- `datasets/v1.0.0/`：50 道合成题（`dev_debug.jsonl` 20 题 + `test_holdout.jsonl` 30 题 + `badcases_pool.jsonl`）
- `fixtures/offline_sample_runs.json`：50 题离线缓存检索与 Agentic 轨迹样例（含 3 条刻意注入的 Bad Case）
- `scripts/generate_v1_assets.py`：可复现生成上述数据集与文档的脚本
- `src/rag_eval/`：评测核心（检索指标、预算/重试、缓存/断点续跑、Java HTTP 客户端、RAGAS/DeepEval 适配器、Bad Case 分类回流、JSON/CSV/Markdown 报告与 CLI）
- `tests/test_rag_eval.py`：独立单元测试（`unittest`）

## 二、离线运行与单测（无需安装任何第三方包）

在仓库根目录 `rag-workbench-java` 下执行：

```powershell
# 1. 运行 Python 单元测试（日常请按白名单指定用例，避免触碰独立样本）
py -B -m unittest -v evaluation.tests.test_rag_eval.TestRetrievalMetricsAndSchemes evaluation.tests.test_rag_eval.TestBudgetAndSafetyGates evaluation.tests.test_rag_eval.TestCacheIsolationAndCheckpoint

# 2. 5 题 dry-run 预估 Token 与成本（零请求）
$env:PYTHONPATH="evaluation/src"; py -m rag_eval --mode dry-run --split dev_debug --max-samples 5

# 3. 仅开发集 offline 对照评测并生成 JSON/CSV/Markdown 报告
$env:PYTHONPATH="evaluation/src"; py -m rag_eval --mode offline --split dev_debug --run-id demo-dev-v1
```

> **独立测试集（holdout）防误触说明**：
> - `test_v2_dataset_audit_passes_anti_leakage_and_splits` 默认跳过，仅在显式设置环境变量 `RAG_EVAL_RUN_HOLDOUT_AUDIT=true`（精确匹配）时执行，以防全量单测误触 `v2.0.0` 独立集与语料审计。
> - 注意：`v1.0.0` 全量数据集同样包含独立样本（`test_holdout`），全量单测或 `--split all` 离线评测会触及这些样本；日常验证请只运行白名单用例（及 `dev_debug` 子集）。

## 三、可选依赖清单（仅 `live` 模式需要，未自动安装）

见 [requirements-optional.txt](requirements-optional.txt)。需在您明确授权后手动执行（推荐 Python 3.11/3.12）：

```powershell
uv venv --python 3.11 evaluation/.venv
uv pip install --python evaluation/.venv/Scripts/python.exe -r evaluation/requirements-optional.txt
```

## 四、后续真实 `live` 最小运行命令（需先获得授权并启动 Java 后端）

```powershell
# 1. 设置环境变量（切勿硬编码密钥）
$env:RAG_EVAL_ALLOW_LIVE="true"
$env:RAG_EVAL_JUDGE_BASE_URL="https://<your-openai-compatible-endpoint>/v1"
$env:RAG_EVAL_JUDGE_API_KEY="<your-key>"

# 2. 将 configs/default.json 中 allow_live 临时改为 true（或使用副本配置）后，先跑 5 题：
$env:PYTHONPATH="evaluation/src"
evaluation\.venv\Scripts\python.exe -m rag_eval --mode live --allow-live --split dev_debug --max-samples 5 --run-id live-smoke-5 --resume
```
