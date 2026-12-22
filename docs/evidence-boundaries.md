# 证据核验、表格范围边界与离线复现说明

本文档简明记录 `rag-workbench-java` 证据核验能力（数值算式核验、局部表格片段护栏、Java-to-Python 双方来源审计贯通）的离线复现步骤、启发式范围与适用条件以及已知限制。所有验证均可在离线环境运行，不调用外部 API、不读取真实业务数据集或历史运行产物。

---

## 1. 离线复现步骤

在仓库根目录 `rag-workbench-java` 执行：

### 1.1 Java 离线专项与全量回归测试

> 建议先运行专项测试，再在最后执行全量 `mvn -o test`，避免专项运行覆盖 `target/surefire-reports` 的全量计数。

```bash
# 证据核验与表格边界专项
mvn -o test "-Dtest=NumericEvidenceVerifierTest,TableEvidenceGuardTest,AgenticEvidenceBoundaryTest,ClaimCitationBinderTest,AgenticSemanticGateTest,GenerationAndVerifyTest"

# 全量离线单测与集成测试（放在最后）
mvn -o test
```

### 1.2 Python 纯合成专项测试（零数据集读取）

```bash
# 独立纯合成单测（不依赖 target/ 或历史运行文件）
python -m unittest evaluation/tests/test_source_audit.py evaluation/tests/test_java_to_python_source_audit.py
```

### 1.3 真实 Java 输出 -> Python 双方来源诊断离线贯通（显式两步）

普通 Maven/Python 测试彼此独立且不依赖历史产物；如需执行真实 Java 流程输出到 Python `runner.py` + `source_audit.py` 的只读贯通验证，显式执行以下两步（所有生成物仅落在 `target/rag-evidence/`）：

```powershell
# 步骤 1：运行真实 Java ChatService/AgenticRagService（离线模型/检索桩），导出合成轨迹到 target/
mvn -o test "-Dtest=AgenticEvidenceBoundaryTest#exportsRealJavaOutputsForDualSourceAudit" "-Drag.evidence.exportPath=target/rag-evidence/java-dual-source-bundle.json"

# 步骤 2：只读消费 Java 导出轨迹，经 runner.py(mode=offline) 生成标准记录并由 source_audit.py 输出诊断报告
$env:RAG_JAVA_SYNTH_BUNDLE = "target/rag-evidence/java-dual-source-bundle.json"
$env:RAG_JAVA_AUDIT_OUT_DIR = "target/rag-evidence"
python -m unittest evaluation/tests/test_java_to_python_source_audit.py
```

输出证据位于 `target/rag-evidence/java-dual-source-bundle.json`、`target/rag-evidence/source-audit-report.json` 与 `target/rag-evidence/source-audit-report.md`，覆盖：
- 授权双边通过（`synth-dual-authorized` -> `passed`）
- 权限受限无泄露（`synth-dual-acl-restricted` -> `passed`，受限方 `restricted_not_leaked`）
- 凑数误引反例（`synth-dual-miscited-filler-c` -> `failed`，尽管 `distinct_doc_count == 2`）
- 无权限泄露反例（`synth-dual-acl-leak-counterexample` -> `failed`，`unauthorized_leak_detected == true` 且报告不回显受限原文/ID/标题）

---

## 2. 校验范围、启发式边界与适用条件

### 2.1 数值与算式核验（`NumericEvidenceVerifier` + Draft 约束）
- **有向算式 vs 自然语言差价**：显式减法算式（如 `40-60=20`、`40元减去60元等于20元`）按有向减法 `a - b` 验算，不再按绝对值放行；自然语言差价/价差/差额（如“日常价 129 元，618 价 109 元，价差 20 元”）仍允许操作数顺序无关。
- **可解析显式错误等式确定性拦截**：对支持范围内的显式四则与百分比等式（`=`、`等于`、`计算为`、`折合`、`得出`、`得到` 等），即使错误结果恰好出现在证据原文中（如 `40×4=120`、`40×4等于120`、`80元按5%计算为5元`），只要算术不成立即硬拒绝（`invalid_equation`）。未写出等式的隐式心算或超出支持语法的复杂代数式不在此确定性检查范围内。
- **抗误解析隔离**：在算式提取前屏蔽 ISO 日期/年月（`2026-06-01`、`2026-06`）、实体编号、数字范围（如 `第1-3天=100元`、`1-3天=100元`、`3-5天为100元`、`1-3天等于24-72小时`、`范围10-20=15`）及合法一元负号（如 `-40+60=20`、`40-60=-20`、`调整 -20 元等于 80 元`），减少将日期/区间误解析为减法算式。
- **保留原有隔离与 SCA 分工**：继续执行单位一致、实体/行隔离、用户场景参数与断言区分及 STRICT/LEAN 语义确认分工；涉及乘法与上下界计算时，通过草稿阶段简短通用约束引导写出操作数与算式、区分中间值与受上下限约束后的实际结果，缺关键条件时走澄清而非猜测。

### 2.2 局部表格片段护栏（`TableEvidenceGuard`）
- **结构信号优先（零额外模型调用）**：仅在命中 `RetrieveHit.kind == ChunkKind.TABLE` 且存在实际表格引用/支撑时生效，不靠自由文本猜测文档是否为表格；识别 Markdown 表格表头中的含极值修饰列名（如 `单笔最高赔付`、`最大承重`），在非全表断言场景下按结构字段处理，不维护持续扩张的业务字段白名单。
- **统一范围优先级与启发式适用条件**：
  - query 与 assertion 使用统一的范围判断逻辑：**明确全表/全量范围 > 明确局部片段或封闭对象比较 > 排序/极值语义**。
  - 明确限定在当前检索片段或封闭枚举对象的排名/比较（如“只对当前检索到的这两行排名”“在当前检索到的两行中，甲排名第一”“对比 A 和 B，哪款最贵”）予以放行，仅追加检索片段范围说明；裸“以上/以下”（如“价格100元以上的商品中哪款最贵”）与开放对象“相比/对比”（如“与其他商品相比，哪款最贵”）不视为局部范围，仍阻止冒充全表结论。
  - **混合问题保留与引用一致性**：对同时包含行级查询与全表极值的混合问题（如“甲的单价是多少，另外全表最贵的是谁？”），按子句/分句分离处理，保留已核实的行级回答与正确重排后的可见引用（保持正文 `[n]`、`citations` 与 `finalGenerationEvidence` 一致），拦截全表极值断言并追加“需基于授权全量表格统计确认”说明（`DegradeLevel.PARTIAL_UNVERIFIED`）。
  - **basic / DEEP（含 SSE）一致覆盖**：basic SSE 命中 `TABLE` 时缓冲至核验完成后输出，DEEP 在最终核验完成后输出，避免先流式泄露误导性全表断言；DEEP 中若全表子问题在 SCA 阶段已被剔除，最终回答仍保留需全量统计说明，且仅依据当前未解决槽位与最新轮失败状态判断，避免被无关历史轮失败覆盖正常回答或澄清。
- **适用边界与已知局限**：该护栏属于轻量化确定性启发式，适用于包含明确范围、排名、筛选或谓语性极值表述且以 Markdown 表格切片形式召回的场景；对于高度隐晦、完全不含范围/排序/极值信号的全表断言，或非 Markdown 结构导致表头无法识别的特殊表格排版，不能保证全部识别或完全避免边界误判。

### 2.3 双方来源独立审计（`source_audit.py`）
- 只读消费 `runner.py` 当前字段（`citations`、`generation_evidence_ids`、`generation_sources`、`generation_context_source`、`round_traces`），不修改原记录与旧指标。
- 要求显式标注与完整映射；缺失/未映射/结构非法标记 `unknown`，不豁免为 `restricted`。
- 越权检测覆盖 `citations`、`generation_sources`、`verifiedClaims`、`generation_contexts` 与 `answer`，默认报告脱敏，不回显受限原文、ID 或标题。

---

## 3. 未支持项与已知限制

1. **全表聚合/统计执行引擎**：当前仅通过检索切片护栏阻止局部表格冒充全局结论，尚未内置授权全量表格的 SQL/DataFrame 统计工具（全表极值、全局排名、全量计数/求和/均值需接入专门的全量统计查询能力）。
2. **复杂代数与隐式换算**：`NumericEvidenceVerifier` 仅确定性验算显式线性四则与百分比算式；嵌套多级括号、非线性公式、跨币种/自定义换算规则或完全省略算式的多步心算不在确定性算式覆盖范围内。
3. **启发式表格范围护栏边界**：`TableEvidenceGuard` 依赖结构类型（`ChunkKind.TABLE`）、Markdown 表头与范围/排序/极值启发式，不增加模型调用；对于极度隐式的全局推论或非标准表格格式，仍存在漏拦或误判可能。
4. **缺失用户条件的自动识别**：判断用户问题是否缺少关键前提（例如租用天数、订单状态）仍依赖 LLM Planner/Draft/SCA 按草稿约束触发 `need_clarification`，而非针对特定业务字段硬编码规则。
5. **任意语义改写的确定性对齐**：`source_audit.py` 采用边界敏感的确定性标注匹配以保证审计可复现与结果稳定，不保证识别完全脱离标注词/句的任意自由改写。
