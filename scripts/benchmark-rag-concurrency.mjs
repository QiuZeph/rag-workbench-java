import { execSync } from "node:child_process";
import { writeFileSync } from "node:fs";
import { performance } from "node:perf_hooks";

const args = process.argv.slice(2);
const flag = (name, fallback = null) => {
  const idx = args.indexOf(name);
  return idx >= 0 && idx + 1 < args.length ? args[idx + 1] : fallback;
};
const hasFlag = (name) => args.includes(name);

const BASE_URL = (flag("--base-url", process.env.RAG_BENCH_BASE_URL ?? "http://127.0.0.1:8080")).replace(/\/+$/, "");
const ALLOW_MOCK = hasFlag("--allow-mock");
const OUT_JSON = flag("--out-json", null);
const OUT_MD = flag("--out-md", null);

const QUERIES = [
  {
    id: "q1-policy-refund",
    query: "赔付申请与处理时限是多少？",
    accessRole: "admin",
    department: "ops",
    minHits: 1,
  },
  {
    id: "q2-policy-fee",
    query: "费用结算与退款规则是什么？",
    accessRole: "admin",
    department: "ops",
    minHits: 1,
  },
  {
    id: "q3-finance-buyback",
    query: "格力电器公告 2026-038 中，回购价格上限从多少调整到多少？",
    accessRole: "finance",
    department: "finance",
    minHits: 1,
  },
  {
    id: "q4-policy-service",
    query: "服务受理与申请登记流程有哪些要求？",
    accessRole: "admin",
    department: "ops",
    minHits: 1,
  },
];

const ACL_RESTRICTED_QUERY = {
  id: "acl-finance-doc",
  query: "格力电器公告 2026-038 中，回购价格上限从多少调整到多少？",
  authorized: { accessRole: "finance", department: "finance" },
  unauthorized: { accessRole: "guest", department: "general" },
};

function percentile(sorted, p) {
  if (!sorted.length) return null;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return Number(sorted[idx].toFixed(2));
}

function summarize(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const sum = sorted.reduce((acc, v) => acc + v, 0);
  return {
    minMs: sorted.length ? Number(sorted[0].toFixed(2)) : null,
    p50Ms: percentile(sorted, 50),
    p95Ms: percentile(sorted, 95),
    p99Ms: percentile(sorted, 99),
    maxMs: sorted.length ? Number(sorted[sorted.length - 1].toFixed(2)) : null,
    meanMs: sorted.length ? Number((sum / sorted.length).toFixed(2)) : null,
  };
}

async function postRetrieve(payload, timeoutMs = 30000) {
  const start = performance.now();
  const res = await fetch(`${BASE_URL}/api/retrieve/debug`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
    signal: AbortSignal.timeout(timeoutMs),
  });
  const text = await res.text();
  const wallMs = performance.now() - start;
  let data = null;
  try {
    data = JSON.parse(text);
  } catch {
    data = { raw: text.slice(0, 300) };
  }
  return { status: res.status, ok: res.ok, wallMs, data };
}

async function runScenario({ name, concurrency, samples, bypassCache, queries, warmupsPerQuery = 0 }) {
  if (warmupsPerQuery > 0) {
    for (const q of queries) {
      for (let w = 0; w < warmupsPerQuery; w++) {
        const wr = await postRetrieve({
          query: q.query,
          topK: 5,
          enableGlossary: true,
          enableHyde: false,
          enableRerank: true,
          enableParentExpand: true,
          accessRole: q.accessRole,
          department: q.department,
          bypassCache: false,
        });
        if (!wr.ok) {
          throw new Error(`Warmup failed for ${name}/${q.id}: HTTP ${wr.status} ${JSON.stringify(wr.data)}`);
        }
      }
    }
  }

  const queue = Array.from({ length: samples }, (_, i) => ({
    index: i,
    q: queries[i % queries.length],
  }));
  const results = [];
  const t0 = performance.now();
  let cursor = 0;

  async function worker() {
    while (true) {
      const idx = cursor++;
      if (idx >= queue.length) return;
      const { index, q } = queue[idx];
      try {
        const res = await postRetrieve({
          query: q.query,
          topK: 5,
          enableGlossary: true,
          enableHyde: false,
          enableRerank: true,
          enableParentExpand: true,
          accessRole: q.accessRole,
          department: q.department,
          bypassCache,
        });
        const hits = Array.isArray(res.data?.finalTop) ? res.data.finalTop.length : 0;
        const cacheHit = Boolean(res.data?.cacheHit);
        const timingsMs = res.data?.timingsMs ?? {};
        const ok = res.ok && hits >= (q.minHits ?? 0);
        results.push({
          index,
          queryId: q.id,
          status: res.status,
          ok,
          wallMs: Number(res.wallMs.toFixed(2)),
          serverTotalMs: typeof timingsMs.total === "number" ? Number(timingsMs.total.toFixed(2)) : null,
          cacheHit,
          hits,
          timingsMs,
          error: ok ? null : `status=${res.status}, hits=${hits}`,
        });
      } catch (err) {
        results.push({
          index,
          queryId: q.id,
          status: 0,
          ok: false,
          wallMs: 0,
          serverTotalMs: null,
          cacheHit: false,
          hits: 0,
          timingsMs: {},
          error: String(err?.message ?? err),
        });
      }
    }
  }

  await Promise.all(Array.from({ length: concurrency }, () => worker()));
  const totalElapsedMs = performance.now() - t0;
  results.sort((a, b) => a.index - b.index);

  const okRows = results.filter((r) => r.ok);
  const wallSummary = summarize(okRows.map((r) => r.wallMs));
  const serverValues = okRows.map((r) => r.serverTotalMs).filter((v) => v != null);
  const serverSummary = summarize(serverValues);

  const stageBuckets = {};
  for (const r of okRows) {
    for (const [k, v] of Object.entries(r.timingsMs ?? {})) {
      if (typeof v === "number" && Number.isFinite(v)) {
        (stageBuckets[k] ??= []).push(v);
      }
    }
  }
  const stageP50Ms = {};
  for (const [k, arr] of Object.entries(stageBuckets)) {
    stageP50Ms[k] = summarize(arr).p50Ms;
  }

  return {
    scenario: name,
    concurrency,
    samples,
    bypassCache,
    warmups: warmupsPerQuery * queries.length,
    okCount: okRows.length,
    errorCount: results.length - okRows.length,
    cacheHits: okRows.filter((r) => r.cacheHit).length,
    cacheMisses: okRows.filter((r) => !r.cacheHit).length,
    totalElapsedMs: Number(totalElapsedMs.toFixed(2)),
    throughputRps: Number(((okRows.length / totalElapsedMs) * 1000).toFixed(2)),
    wall: wallSummary,
    serverTotal: serverSummary,
    stageP50Ms,
    records: results,
  };
}

async function runAclIsolationCheck() {
  const warm = await postRetrieve({
    query: ACL_RESTRICTED_QUERY.query,
    topK: 5,
    enableGlossary: true,
    enableHyde: false,
    enableRerank: true,
    enableParentExpand: true,
    accessRole: ACL_RESTRICTED_QUERY.authorized.accessRole,
    department: ACL_RESTRICTED_QUERY.authorized.department,
    bypassCache: false,
  });
  const authHits = Array.isArray(warm.data?.finalTop) ? warm.data.finalTop : [];
  const restrictedDocIds = new Set(authHits.map((h) => h.docId).filter(Boolean));

  const firstGuest = await postRetrieve({
    query: ACL_RESTRICTED_QUERY.query,
    topK: 5,
    enableGlossary: true,
    enableHyde: false,
    enableRerank: true,
    enableParentExpand: true,
    accessRole: ACL_RESTRICTED_QUERY.unauthorized.accessRole,
    department: ACL_RESTRICTED_QUERY.unauthorized.department,
    bypassCache: false,
  });
  const firstGuestCrossRoleCacheHit = Boolean(firstGuest.data?.cacheHit);

  const guestCalls = [
    firstGuest,
    ...(await Promise.all(
      Array.from({ length: 7 }, () =>
        postRetrieve({
          query: ACL_RESTRICTED_QUERY.query,
          topK: 5,
          enableGlossary: true,
          enableHyde: false,
          enableRerank: true,
          enableParentExpand: true,
          accessRole: ACL_RESTRICTED_QUERY.unauthorized.accessRole,
          department: ACL_RESTRICTED_QUERY.unauthorized.department,
          bypassCache: false,
        })
      )
    )),
  ];
  const leakedRestrictedHits = guestCalls.reduce((sum, r) => {
    const hits = Array.isArray(r.data?.finalTop) ? r.data.finalTop : [];
    return sum + hits.filter((h) => restrictedDocIds.has(h.docId)).length;
  }, 0);
  const guestErrors = guestCalls.filter((r) => !r.ok).length;
  return {
    authorizedHits: authHits.length,
    restrictedDocIds: [...restrictedDocIds],
    guestSamples: guestCalls.length,
    guestErrors,
    guestLeakedHits: leakedRestrictedHits,
    guestCacheHits: firstGuestCrossRoleCacheHit ? 1 : 0,
    passed: warm.ok && authHits.length > 0 && guestErrors === 0 && leakedRestrictedHits === 0 && !firstGuestCrossRoleCacheHit,
  };
}

function toMarkdown(report) {
  const lines = [
    "# RAG Workbench 多并发检索与 Redis 缓存受控压测报告",
    "",
    `- 生成时间：\`${report.generatedAt}\``,
    `- 目标接口：\`POST ${report.baseUrl}/api/retrieve/debug\``,
    `- Git HEAD：\`${report.gitSha}\``,
    `- 运行模式：\`${report.health.mode}\` / 存储模式：\`${report.health.docStoreMode}\` / 索引块数：\`${report.health.indexedChunks}\``,
    `- 依赖状态：MySQL=\`${report.health.services?.mysql}\`, Redis=\`${report.health.services?.redis}\`, ES=\`${report.health.services?.elasticsearch}\`, Milvus=\`${report.health.services?.milvus}\`, MinIO=\`${report.health.services?.minio}\``,
    `- 模型配置：embed=\`${report.health.models?.embed}\`, rerank=\`${report.health.models?.rerank}\``,
    `- 查询条件：\`topK=5, enableGlossary=true, enableRerank=true, enableParentExpand=true, enableHyde=false\`（4 道不同业务题轮询）`,
    "",
    "## 压测汇总（端到端 HTTP 耗时）",
    "",
    "| 场景 | 并发 | 样本数 | 成功/错误 | 缓存命中/未命中 | P50 (ms) | P95 (ms) | Mean (ms) | 吞吐 (req/s) |",
    "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
  ];
  for (const s of report.scenarios) {
    lines.push(
      `| \`${s.scenario}\` | ${s.concurrency} | ${s.samples} | ${s.okCount}/${s.errorCount} | ${s.cacheHits}/${s.cacheMisses} | ${s.wall.p50Ms} | ${s.wall.p95Ms} | ${s.wall.meanMs} | ${s.throughputRps} |`
    );
  }
  lines.push(
    "",
    "## 权限缓存隔离并发验证（ACL Isolation）",
    "",
    `- 授权角色（\`finance\`）预热命中块数：\`${report.aclIsolation.authorizedHits}\``,
    `- 未授权角色（\`guest\`）并发请求数：\`${report.aclIsolation.guestSamples}\`，越权泄露命中数：\`${report.aclIsolation.guestLeakedHits}\`，误命中缓存数：\`${report.aclIsolation.guestCacheHits}\`，结论：**${report.aclIsolation.passed ? "PASS" : "FAIL"}**`,
    ""
  );
  return lines.join("\n");
}

async function main() {
  const healthRes = await fetch(`${BASE_URL}/api/health`, { signal: AbortSignal.timeout(10000) });
  if (!healthRes.ok) {
    throw new Error(`Health check failed: HTTP ${healthRes.status}`);
  }
  const health = await healthRes.json();
  if (String(health.mode).toLowerCase() !== "live" && !ALLOW_MOCK) {
    throw new Error(`Refusing to run benchmark against non-live mode (${health.mode}). Pass --allow-mock to override.`);
  }

  let gitSha = "unknown";
  try {
    gitSha = execSync("git rev-parse --short HEAD", { encoding: "utf8" }).trim();
  } catch {}

  const activeQueries = [];
  for (const q of QUERIES) {
    const probe = await postRetrieve({
      query: q.query,
      topK: 5,
      enableGlossary: true,
      enableHyde: false,
      enableRerank: true,
      enableParentExpand: true,
      accessRole: q.accessRole,
      department: q.department,
      bypassCache: true,
    });
    const hits = Array.isArray(probe.data?.finalTop) ? probe.data.finalTop.length : 0;
    if (probe.ok && hits > 0) {
      activeQueries.push(q);
    }
  }
  if (!activeQueries.length) {
    throw new Error("No probe queries returned hits; check indexed corpus before running benchmark.");
  }

  const scenarios = [];
  scenarios.push(
    await runScenario({
      name: "cold-c1",
      concurrency: 1,
      samples: 12,
      bypassCache: true,
      queries: activeQueries,
    })
  );
  scenarios.push(
    await runScenario({
      name: "cold-c4",
      concurrency: 4,
      samples: 12,
      bypassCache: true,
      queries: activeQueries,
    })
  );
  scenarios.push(
    await runScenario({
      name: "hot-c1",
      concurrency: 1,
      samples: 24,
      bypassCache: false,
      queries: activeQueries,
      warmupsPerQuery: 1,
    })
  );
  scenarios.push(
    await runScenario({
      name: "hot-c4",
      concurrency: 4,
      samples: 24,
      bypassCache: false,
      queries: activeQueries,
      warmupsPerQuery: 0,
    })
  );
  scenarios.push(
    await runScenario({
      name: "hot-c8",
      concurrency: 8,
      samples: 48,
      bypassCache: false,
      queries: activeQueries,
      warmupsPerQuery: 0,
    })
  );

  const aclIsolation = await runAclIsolationCheck();

  const report = {
    generatedAt: new Date().toISOString(),
    baseUrl: BASE_URL,
    gitSha,
    health,
    activeQueryIds: activeQueries.map((q) => q.id),
    scenarios,
    aclIsolation,
  };

  const md = toMarkdown(report);
  if (OUT_JSON) writeFileSync(OUT_JSON, JSON.stringify(report, null, 2), "utf8");
  if (OUT_MD) writeFileSync(OUT_MD, md, "utf8");
  console.log(md);

  const allOk = scenarios.every((s) => s.errorCount === 0) && aclIsolation.passed;
  if (!allOk) process.exitCode = 1;
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
