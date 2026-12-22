<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import type {
  EvalGroup,
  EvalGroupMetrics,
  EvalReportDetail,
  EvalReportSummary,
} from '@/shared/contracts';
import { ApiClientError, getEvalReport, listEvalReports, runEval } from '@/lib/api-client';
import {
  formatLatencyMs,
  formatPercent,
  formatSignedDelta,
  formatTimestamp,
  SUBSET_META,
} from '@/lib/format';
import AppIcon from '@vue-app/components/AppIcon.vue';
import ArchivalBadge from '@vue-app/components/ArchivalBadge.vue';

const ALL_GROUPS: EvalGroup[] = ['B0', 'B1', 'B2', 'B3', 'B4', 'B5'];
const SUBSET_ORDER = ['FACT_LOOKUP', 'HYDE_ELIGIBLE', 'GLOSSARY', 'MULTI_CLAUSE'];

type DiffFilter = 'all' | 'improved' | 'regressed' | 'unanswerable' | 'answerable';

const CHART_WIDTH = 680;
const CHART_HEIGHT = 240;
const PAD_LEFT = 42;
const PAD_RIGHT = 18;
const PAD_TOP = 22;
const PAD_BOTTOM = 34;
const PLOT_W = CHART_WIDTH - PAD_LEFT - PAD_RIGHT;
const PLOT_H = CHART_HEIGHT - PAD_TOP - PAD_BOTTOM;

const METRIC_SERIES: Array<{
  key: 'recallAt5' | 'recallAt10' | 'mrr' | 'ndcgAt10';
  label: string;
  color: string;
}> = [
  { key: 'recallAt5', label: 'Recall@5', color: '#94a3b8' },
  { key: 'recallAt10', label: 'Recall@10', color: '#4f46e5' },
  { key: 'mrr', label: 'MRR', color: '#2563eb' },
  { key: 'ndcgAt10', label: 'NDCG@10', color: '#059669' },
];

const JUDGE_DIMS: Array<{
  key: 'judgeFaithfulness' | 'judgeRelevancy' | 'judgeCompleteness';
  label: string;
  color: string;
}> = [
  { key: 'judgeFaithfulness', label: '忠实度', color: '#059669' },
  { key: 'judgeRelevancy', label: '相关性', color: '#2563eb' },
  { key: 'judgeCompleteness', label: '完整性', color: '#6366f1' },
];

const reports = ref<EvalReportSummary[]>([]);
const selectedId = ref('');
const detail = ref<EvalReportDetail | null>(null);
const loadingList = ref(true);
const loadingDetail = ref(false);
const errorMsg = ref<string | null>(null);

// Trigger new eval run state
const runGroups = ref<EvalGroup[]>([...ALL_GROUPS]);
const datasetIdInput = ref('');
const enableJudgeSample = ref(false);
const runningJobId = ref<string | null>(null);
const runNotice = ref<string | null>(null);

// Per-question diff filters
const groupFilter = ref<EvalGroup | 'ALL'>('ALL');
const diffFilter = ref<DiffFilter>('all');
const questionSearch = ref('');

let listController: AbortController | null = null;
let detailController: AbortController | null = null;
let pollTimer: number | null = null;

async function loadReports(preferredId?: string) {
  listController?.abort();
  const controller = new AbortController();
  listController = controller;
  try {
    const { reports: list } = await listEvalReports(controller.signal);
    if (controller.signal.aborted) return;
    reports.value = list;
    if (preferredId && list.some((r) => r.id === preferredId)) {
      selectedId.value = preferredId;
    } else if (!selectedId.value || !list.some((r) => r.id === selectedId.value)) {
      selectedId.value = list[0]?.id ?? '';
    }
    errorMsg.value = null;
  } catch (err) {
    if (controller.signal.aborted) return;
    errorMsg.value = err instanceof Error ? err.message : '加载评测报告列表失败';
  } finally {
    if (!controller.signal.aborted) loadingList.value = false;
  }
}

async function loadDetail(id: string) {
  detailController?.abort();
  if (!id) {
    detail.value = null;
    loadingDetail.value = false;
    return;
  }
  const controller = new AbortController();
  detailController = controller;
  loadingDetail.value = true;
  try {
    const data = await getEvalReport(id, controller.signal);
    if (controller.signal.aborted) return;
    detail.value = data;
    errorMsg.value = null;
  } catch (err) {
    if (controller.signal.aborted) return;
    detail.value = null;
    if (err instanceof ApiClientError) {
      errorMsg.value = `${err.code}: ${err.message}`;
    } else {
      errorMsg.value = err instanceof Error ? err.message : '加载评测详情失败';
    }
  } finally {
    if (!controller.signal.aborted) loadingDetail.value = false;
  }
}

watch(selectedId, (id) => {
  void loadDetail(id);
});

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
}

watch(runningJobId, (jobId) => {
  stopPolling();
  if (!jobId) return;
  let attempts = 0;

  async function poll() {
    if (!runningJobId.value || runningJobId.value !== jobId) return;
    attempts += 1;
    try {
      const report = await getEvalReport(jobId);
      if (runningJobId.value !== jobId) return;
      detail.value = report;
      selectedId.value = report.id;
      runningJobId.value = null;
      runNotice.value = report.partial
        ? `离线评测部分完成（${report.abortCode ?? 'PARTIAL'}），已加载部分报告 ${report.id}`
        : `离线评测已完成并加载报告 ${report.id}`;
      await loadReports(report.id);
    } catch (err) {
      if (runningJobId.value !== jobId) return;
      const status = err instanceof ApiClientError ? err.status : (err as { status?: number })?.status;
      if (status && status !== 404) {
        errorMsg.value =
          err instanceof ApiClientError
            ? `离线评测失败（${err.code}）：${err.message}`
            : err instanceof Error
              ? err.message
              : '离线评测执行失败';
        runningJobId.value = null;
      } else if (attempts >= 60) {
        runningJobId.value = null;
        runNotice.value = '评测仍在后台执行，稍后可点击刷新读取结果。';
      }
    }
  }

  pollTimer = window.setInterval(() => {
    void poll();
  }, 1200);
});

onMounted(() => {
  void loadReports();
});

onBeforeUnmount(() => {
  listController?.abort();
  detailController?.abort();
  stopPolling();
});

function toggleRunGroup(group: EvalGroup) {
  if (runGroups.value.includes(group)) {
    if (runGroups.value.length > 1) {
      runGroups.value = runGroups.value.filter((g) => g !== group);
    }
    return;
  }
  runGroups.value = ALL_GROUPS.filter((g) => runGroups.value.includes(g) || g === group);
}

async function handleRunEval() {
  if (runningJobId.value || runGroups.value.length === 0) return;
  errorMsg.value = null;
  runNotice.value = null;
  try {
    const trimmedDataset = datasetIdInput.value.trim();
    const { evalJobId } = await runEval({
      datasetId: trimmedDataset || undefined,
      groups: runGroups.value,
      enableJudgeSample: enableJudgeSample.value,
    });
    runningJobId.value = evalJobId;
    runNotice.value = `已触发离线评测任务 ${evalJobId}（${runGroups.value.join(' → ')}），正在串行执行…`;
  } catch (err) {
    errorMsg.value =
      err instanceof ApiClientError
        ? `${err.code}: ${err.message}`
        : err instanceof Error
          ? err.message
          : '启动离线评测失败';
  }
}

const metrics = computed<EvalGroupMetrics[]>(() => detail.value?.metrics ?? []);
const groupSpan = computed(() => (metrics.value.length > 0 ? PLOT_W / metrics.value.length : PLOT_W));
const barWidth = computed(() => Math.min(18, Math.max(8, (groupSpan.value - 20) / 4)));
const maxLatency = computed(() => Math.max(1, ...metrics.value.map((m) => m.p50LatencyMs)));

const hasAnyJudge = computed(() =>
  metrics.value.some(
    (m) =>
      m.judgeFaithfulness !== undefined ||
      m.judgeRelevancy !== undefined ||
      m.judgeCompleteness !== undefined,
  ),
);

const hasCompleteness = computed(() =>
  metrics.value.some((m) => m.judgeCompleteness !== undefined),
);

const subsetNames = computed(() => {
  if (!detail.value?.subsets || detail.value.subsets.length === 0) return [];
  const seen = Array.from(new Set(detail.value.subsets.map((s) => s.subset)));
  return seen.sort((a, b) => {
    const ia = SUBSET_ORDER.indexOf(a);
    const ib = SUBSET_ORDER.indexOf(b);
    if (ia === -1 && ib === -1) return a.localeCompare(b);
    if (ia === -1) return 1;
    if (ib === -1) return -1;
    return ia - ib;
  });
});

function rowsForSubset(subName: string) {
  return detail.value?.subsets?.filter((s) => s.subset === subName) ?? [];
}

const filteredQuestions = computed(() => {
  if (!detail.value) return [];
  const q = questionSearch.value.trim().toLowerCase();
  return detail.value.questions.filter((item) => {
    if (groupFilter.value !== 'ALL' && item.group !== groupFilter.value) return false;
    if (diffFilter.value === 'improved' && item.deltaRecallAt10VsB0 <= 0.0005) return false;
    if (diffFilter.value === 'regressed' && item.deltaRecallAt10VsB0 >= -0.0005) return false;
    if (diffFilter.value === 'unanswerable' && item.goldChunkIds.length > 0) return false;
    if (diffFilter.value === 'answerable' && item.goldChunkIds.length === 0) return false;
    if (
      q &&
      !item.query.toLowerCase().includes(q) &&
      !item.questionId.toLowerCase().includes(q)
    ) {
      return false;
    }
    return true;
  });
});

const diffCounts = computed(() => {
  if (!detail.value) return { improved: 0, regressed: 0, unanswerable: 0 };
  let improved = 0;
  let regressed = 0;
  let unanswerable = 0;
  for (const q of detail.value.questions) {
    if (groupFilter.value !== 'ALL' && q.group !== groupFilter.value) continue;
    if (q.deltaRecallAt10VsB0 > 0.0005) improved += 1;
    if (q.deltaRecallAt10VsB0 < -0.0005) regressed += 1;
    if (q.goldChunkIds.length === 0) unanswerable += 1;
  }
  return { improved, regressed, unanswerable };
});

function barRect(gi: number, si: number, valRaw: number) {
  const val = Math.max(0, Math.min(1, valRaw));
  const bw = barWidth.value;
  const gs = groupSpan.value;
  const groupStartX = PAD_LEFT + gi * gs + (gs - bw * 4 - 9) / 2;
  const bh = val * PLOT_H;
  return {
    x: groupStartX + si * (bw + 3),
    y: PAD_TOP + PLOT_H - bh,
    w: bw,
    h: Math.max(1, bh),
    pctLabel: Math.round(val * 100),
    tooltip: (val * 100).toFixed(1),
  };
}
</script>

<template>
  <div class="mx-auto flex w-full max-w-[1440px] flex-1 flex-col gap-5 px-4 py-5 lg:px-6">
    <!-- Header & Report Selector -->
    <div class="flex flex-wrap items-center justify-between gap-4 border-b border-[var(--rule-hairline)] pb-4">
      <div>
        <h1 class="font-editorial text-[22px] font-semibold text-[var(--ink-primary)]">
          离线消融评测看板（B0 → B5）
        </h1>
        <p class="mt-1 text-[13px] text-[var(--ink-secondary)]">
          单变量递增验证 BM25、混合检索、术语扩展、HyDE、Rerank 与父块回填的召回增益与延迟变化。
        </p>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <select
          v-model="selectedId"
          aria-label="选择历史评测报告"
          class="font-mono-data max-w-full rounded-xl border border-[var(--rule-strong)] bg-[var(--surface-panel)] px-3 py-1.5 text-[12px] text-[var(--ink-primary)] shadow-2xs focus:border-[var(--accent-primary)] focus:outline-none"
        >
          <option v-if="reports.length === 0" value="">暂无评测报告</option>
          <option v-for="r in reports" :key="r.id" :value="r.id">
            {{ r.id }} ({{ r.datasetId }}) · {{ formatTimestamp(r.createdAt) }}
          </option>
        </select>
        <button
          type="button"
          class="inline-flex items-center gap-1 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] shadow-2xs transition-colors hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]"
          @click="loadReports(selectedId)"
        >
          <AppIcon name="refresh" :size="13" />
          刷新
        </button>
      </div>
    </div>

    <!-- Trigger evaluation control bar -->
    <section class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-4 py-3 text-[12px] shadow-[var(--shadow-card)]">
      <div class="flex flex-wrap items-center gap-3">
        <span class="font-semibold text-[var(--ink-primary)]">运行新评测</span>
        <div class="flex flex-wrap items-center gap-1.5">
          <button
            v-for="g in ALL_GROUPS"
            :key="g"
            type="button"
            :aria-pressed="runGroups.includes(g)"
            :class="[
              'font-mono-data rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors',
              runGroups.includes(g)
                ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] font-semibold text-[var(--accent-primary)]'
                : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-tertiary)] hover:border-[var(--rule-strong)]',
            ]"
            @click="toggleRunGroup(g)"
          >
            {{ g }}
          </button>
        </div>
        <input
          v-model="datasetIdInput"
          type="text"
          placeholder="数据集 ID（留空使用默认）"
          aria-label="评测数据集 ID"
          class="font-mono-data w-44 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[11.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:border-[var(--accent-primary)] focus:bg-[var(--surface-panel)] focus:outline-none"
        />
        <label class="flex cursor-pointer items-center gap-1.5 text-[var(--ink-secondary)]">
          <input
            v-model="enableJudgeSample"
            type="checkbox"
            class="accent-[var(--accent-primary)]"
          />
          启用生成抽检（LLM-as-Judge）
        </label>
      </div>

      <button
        type="button"
        :disabled="Boolean(runningJobId)"
        class="inline-flex items-center gap-1.5 rounded-xl bg-[var(--accent-primary)] px-4 py-1.5 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-50"
        @click="handleRunEval"
      >
        <AppIcon name="chart" :size="14" />
        {{ runningJobId ? '评测串行运行中…' : '触发离线评测' }}
      </button>
    </section>

    <div
      v-if="errorMsg"
      class="flex items-center justify-between gap-2 rounded-xl border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-4 py-2.5 text-[12px] text-[var(--status-danger)]"
    >
      <span class="flex items-center gap-1.5">
        <AppIcon name="alert" :size="14" />
        {{ errorMsg }}
      </span>
      <button type="button" class="underline" @click="errorMsg = null">关闭</button>
    </div>

    <div
      v-if="runNotice"
      class="flex items-center gap-2 rounded-xl border border-[var(--status-verified-border)] bg-[var(--status-verified-bg)] px-4 py-2.5 text-[12px] text-[var(--status-verified)]"
    >
      <AppIcon name="check" :size="14" />
      <span>{{ runNotice }}</span>
    </div>

    <div
      v-if="loadingList || loadingDetail"
      class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-12 text-center text-[13px] text-[var(--ink-secondary)]"
    >
      正在读取评测实验指标…
    </div>

    <div
      v-else-if="!detail"
      class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-12 text-center shadow-[var(--shadow-card)]"
    >
      <span class="mx-auto mb-3 flex h-11 w-11 items-center justify-center rounded-xl bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
        <AppIcon name="chart" :size="20" />
      </span>
      <p class="font-editorial text-[15px] font-semibold">尚无评测报告</p>
      <p class="mt-1 text-[12px] text-[var(--ink-secondary)]">
        点击上方「触发离线评测」生成首份 B0–B5 消融对比报告。
      </p>
    </div>

    <template v-else>
      <!-- Partial / Aborted evaluation warning banner (Java EvalReportDetail contract) -->
      <div
        v-if="detail.partial || detail.abortCode"
        role="alert"
        class="flex flex-wrap items-start gap-2.5 rounded-2xl border border-[var(--status-warn-border)] bg-[var(--status-warn-bg)] px-4 py-3 text-[12.5px] text-[var(--status-warn)]"
      >
        <AppIcon name="alert" :size="16" class="mt-0.5 shrink-0" />
        <div class="space-y-1">
          <p class="font-semibold">
            当前报告为部分评测结果（任务中途终止）
          </p>
          <p class="font-mono-data text-[11.5px]">
            <span v-if="detail.abortCode">abortCode: {{ detail.abortCode }}</span>
            <span v-if="detail.abortedGroup"> · 中断实验组: {{ detail.abortedGroup }}</span>
            <span v-if="detail.abortedQuestionId"> · 中断题号: {{ detail.abortedQuestionId }}</span>
          </p>
        </div>
      </div>

      <!-- Report provenance metadata -->
      <div class="font-mono-data flex flex-wrap items-center gap-x-5 gap-y-1.5 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-4 py-2.5 text-[11px] text-[var(--ink-secondary)] shadow-2xs">
        <span>report: {{ detail.id }}</span>
        <span>dataset: {{ detail.datasetId }}</span>
        <span v-if="detail.datasetVersion">version: {{ detail.datasetVersion }}</span>
        <span>
          embed: {{ detail.models.embedding }} ({{ detail.models.embeddingDimensions }}d)
        </span>
        <span>rerank: {{ detail.models.rerank }}</span>
        <span>llm: {{ detail.models.llm }}</span>
        <span>corpus: {{ detail.corpusVersion.slice(0, 10) }}</span>
        <span>git: {{ detail.gitSha.slice(0, 10) }}</span>
      </div>

      <!-- Visual charts -->
      <div v-if="metrics.length > 0" class="grid grid-cols-1 gap-4 lg:grid-cols-12">
        <!-- Main retrieval quality grouped bar SVG -->
        <div class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-card)] lg:col-span-8">
          <div class="mb-3 flex flex-wrap items-center justify-between gap-2">
            <h2 class="font-editorial text-[15px] font-semibold text-[var(--ink-primary)]">
              B0 → B5 检索核心指标对比
            </h2>
            <div class="flex flex-wrap items-center gap-3 text-[11px] text-[var(--ink-secondary)]">
              <span
                v-for="s in METRIC_SERIES"
                :key="s.key"
                class="inline-flex items-center gap-1.5"
              >
                <span class="h-2.5 w-2.5 rounded-sm" :style="{ backgroundColor: s.color }" />
                <span class="font-mono-data">{{ s.label }}</span>
              </span>
            </div>
          </div>

          <svg
            :viewBox="`0 0 ${CHART_WIDTH} ${CHART_HEIGHT}`"
            class="h-[230px] w-full"
            role="img"
            aria-label="B0 到 B5 检索指标柱状图"
          >
            <g v-for="tick in [0, 0.25, 0.5, 0.75, 1]" :key="tick">
              <line
                :x1="PAD_LEFT"
                :y1="PAD_TOP + PLOT_H * (1 - tick)"
                :x2="CHART_WIDTH - PAD_RIGHT"
                :y2="PAD_TOP + PLOT_H * (1 - tick)"
                stroke="#e4e7f0"
                :stroke-dasharray="tick === 0 ? undefined : '3 3'"
                stroke-width="1"
              />
              <text
                :x="PAD_LEFT - 6"
                :y="PAD_TOP + PLOT_H * (1 - tick) + 3"
                text-anchor="end"
                font-size="10"
                fill="#7b8498"
                class="font-mono-data"
              >
                {{ Math.round(tick * 100) }}%
              </text>
            </g>

            <g v-for="(m, gi) in metrics" :key="m.group">
              <g v-for="(s, si) in METRIC_SERIES" :key="s.key">
                <rect
                  :x="barRect(gi, si, m[s.key]).x"
                  :y="barRect(gi, si, m[s.key]).y"
                  :width="barRect(gi, si, m[s.key]).w"
                  :height="barRect(gi, si, m[s.key]).h"
                  rx="2"
                  :fill="s.color"
                >
                  <title>{{ `${m.group} ${s.label}: ${barRect(gi, si, m[s.key]).tooltip}%` }}</title>
                </rect>
                <text
                  v-if="s.key === 'recallAt10'"
                  :x="barRect(gi, si, m[s.key]).x + barRect(gi, si, m[s.key]).w / 2"
                  :y="Math.max(12, barRect(gi, si, m[s.key]).y - 4)"
                  text-anchor="middle"
                  font-size="9.5"
                  font-weight="600"
                  fill="#4f46e5"
                  class="font-mono-data"
                >
                  {{ barRect(gi, si, m[s.key]).pctLabel }}
                </text>
              </g>
              <text
                :x="PAD_LEFT + gi * groupSpan + groupSpan / 2"
                :y="CHART_HEIGHT - 12"
                text-anchor="middle"
                font-size="11"
                font-weight="600"
                fill="#141824"
                class="font-mono-data"
              >
                {{ m.group }}
              </text>
            </g>
          </svg>
        </div>

        <!-- Companion latency & delta panel -->
        <div class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-card)] lg:col-span-4">
          <h2 class="font-editorial text-[15px] font-semibold text-[var(--ink-primary)]">
            p50 延迟与 ΔRecall@10 增益
          </h2>
          <p class="mt-0.5 text-[11px] text-[var(--ink-tertiary)]">
            相对 B0 基线的召回提升与时延代价对照
          </p>

          <div class="mt-4 space-y-3">
            <div v-for="m in metrics" :key="m.group" class="space-y-1.5">
              <div class="flex items-center justify-between text-[11px]">
                <span class="font-mono-data font-semibold text-[var(--ink-primary)]">
                  {{ m.group }}
                  <span class="ml-1.5 font-sans font-normal text-[var(--ink-secondary)]">
                    {{ m.label }}
                  </span>
                </span>
                <div class="font-mono-data flex items-center gap-2">
                  <span
                    :class="
                      m.deltaRecallAt10VsB0 > 0.0005
                        ? 'font-semibold text-[var(--status-verified)]'
                        : m.deltaRecallAt10VsB0 < -0.0005
                          ? 'font-semibold text-[var(--status-danger)]'
                          : 'text-[var(--ink-tertiary)]'
                    "
                  >
                    {{ formatSignedDelta(m.deltaRecallAt10VsB0) }}
                  </span>
                  <span class="text-[var(--ink-secondary)]">
                    {{ formatLatencyMs(m.p50LatencyMs) }}
                  </span>
                </div>
              </div>
              <div class="h-2 w-full overflow-hidden rounded-full bg-[var(--surface-recessed)]">
                <div
                  class="h-full rounded-full bg-gradient-to-r from-[#4f46e5] to-[#6366f1]"
                  :style="{ width: `${Math.max(6, Math.round((m.p50LatencyMs / maxLatency) * 100))}%` }"
                />
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- LLM-as-Judge section -->
      <section
        v-if="hasAnyJudge"
        class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-card)]"
      >
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 class="font-editorial text-[15px] font-semibold text-[var(--ink-primary)]">
              LLM-as-Judge 生成抽检对比（忠实度 / 相关性 / 完整性）
            </h2>
            <p class="mt-0.5 text-[11px] text-[var(--ink-tertiary)]">
              {{
                hasCompleteness
                  ? '重点衡量 B4/B5 父块上下文展开与多条款检索对回答完整性的增益。'
                  : '当前为旧版归档报告，未包含完整性（judgeCompleteness）字段，以 — 占位兼容。'
              }}
            </p>
          </div>
          <div class="flex flex-wrap items-center gap-3 text-[11px] text-[var(--ink-secondary)]">
            <span v-for="d in JUDGE_DIMS" :key="d.key" class="inline-flex items-center gap-1.5">
              <span class="h-2.5 w-2.5 rounded-sm" :style="{ backgroundColor: d.color }" />
              <span>{{ d.label }}</span>
            </span>
          </div>
        </div>

        <div class="mt-3.5 grid grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6">
          <div
            v-for="row in metrics"
            :key="`judge-${row.group}`"
            class="rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3"
          >
            <div class="mb-2 flex items-center justify-between gap-1.5">
              <ArchivalBadge :tone="row.group === 'B5' ? 'accent' : 'neutral'" mono>
                {{ row.group }}
              </ArchivalBadge>
              <span class="truncate text-[11px] text-[var(--ink-secondary)]">
                {{ row.label }}
              </span>
            </div>
            <div class="space-y-1.5">
              <div v-for="dim in JUDGE_DIMS" :key="dim.key" class="space-y-0.5">
                <div class="flex items-center justify-between text-[10.5px]">
                  <span class="text-[var(--ink-secondary)]">{{ dim.label }}</span>
                  <span
                    :class="[
                      'font-mono-data',
                      row[dim.key] !== undefined
                        ? 'font-semibold text-[var(--ink-primary)]'
                        : 'text-[var(--ink-tertiary)]',
                    ]"
                  >
                    {{ formatPercent(row[dim.key]) }}
                  </span>
                </div>
                <div class="h-1.5 w-full overflow-hidden rounded-full bg-[var(--surface-recessed)]">
                  <div
                    v-if="row[dim.key] !== undefined && Number.isFinite(row[dim.key])"
                    class="h-full rounded-full transition-all"
                    :style="{
                      width: `${Math.max(4, Math.min(100, Math.round((row[dim.key] ?? 0) * 100)))}%`,
                      backgroundColor: dim.color,
                    }"
                  />
                </div>
              </div>
            </div>
          </div>
        </div>

        <details
          v-if="detail.judgeSamples && detail.judgeSamples.length > 0"
          class="mt-3.5 overflow-hidden rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)]"
        >
          <summary class="cursor-pointer px-3.5 py-2 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]">
            展开逐题 Judge 抽检明细（{{ detail.judgeSamples.length }} 条）
          </summary>
          <div class="overflow-x-auto border-t border-[var(--rule-hairline)] bg-[var(--surface-panel)]">
            <table class="w-full border-collapse text-left text-[11.5px]">
              <thead>
                <tr class="border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[10.5px] font-semibold text-[var(--ink-secondary)]">
                  <th class="px-3 py-2">组别</th>
                  <th class="px-3 py-2">题号</th>
                  <th class="px-3 py-2 text-right">忠实度</th>
                  <th class="px-3 py-2 text-right">相关性</th>
                  <th class="px-3 py-2 text-right">完整性</th>
                </tr>
              </thead>
              <tbody class="divide-y divide-[var(--rule-hairline)]">
                <tr
                  v-for="(s, idx) in detail.judgeSamples"
                  :key="`${s.group}-${s.questionId}-${idx}`"
                  class="hover:bg-[var(--surface-hover)]/65"
                >
                  <td class="px-3 py-2">
                    <ArchivalBadge tone="neutral" mono>{{ s.group }}</ArchivalBadge>
                  </td>
                  <td class="font-mono-data px-3 py-2 text-[var(--ink-secondary)]">
                    {{ s.questionId }}
                  </td>
                  <td class="font-mono-data px-3 py-2 text-right">
                    {{ formatPercent(s.faithfulness) }}
                  </td>
                  <td class="font-mono-data px-3 py-2 text-right">
                    {{ formatPercent(s.relevancy) }}
                  </td>
                  <td class="font-mono-data px-3 py-2 text-right">
                    {{ formatPercent(s.completeness) }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </section>

      <!-- B0 -> B5 Incremental Metrics Table -->
      <section class="overflow-hidden rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-[var(--shadow-card)]">
        <div class="border-b border-[var(--rule-hairline)] px-4 py-3">
          <h2 class="font-editorial text-[15px] font-semibold text-[var(--ink-primary)]">
            B0 → B5 单变量递增指标明细
          </h2>
        </div>
        <div class="overflow-x-auto">
          <table class="w-full border-collapse text-left text-[12px]">
            <thead>
              <tr class="border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[11px] font-semibold text-[var(--ink-secondary)]">
                <th class="px-3.5 py-2.5">实验组</th>
                <th class="px-3 py-2.5">策略配置</th>
                <th class="px-3 py-2.5 text-right">题数</th>
                <th class="px-3 py-2.5 text-right">Recall@5</th>
                <th class="px-3 py-2.5 text-right">Recall@10</th>
                <th class="px-3 py-2.5 text-right">ΔRecall@10 vs B0</th>
                <th class="px-3 py-2.5 text-right">Precision@5</th>
                <th class="px-3 py-2.5 text-right">MRR</th>
                <th class="px-3 py-2.5 text-right">NDCG@10</th>
                <th class="px-3 py-2.5 text-right">p50 延迟</th>
                <th class="px-3 py-2.5 text-right">拒答准确率</th>
                <th class="px-3 py-2.5 text-right">抽检忠实度</th>
                <th class="px-3 py-2.5 text-right">抽检相关性</th>
                <th class="px-3 py-2.5 text-right">完整性</th>
              </tr>
            </thead>
            <tbody class="divide-y divide-[var(--rule-hairline)]">
              <tr
                v-for="row in metrics"
                :key="row.group"
                class="transition-colors hover:bg-[var(--surface-hover)]/70"
              >
                <td class="px-3.5 py-2.5">
                  <ArchivalBadge :tone="row.group === 'B5' ? 'accent' : 'neutral'" mono>
                    {{ row.group }}
                  </ArchivalBadge>
                </td>
                <td class="px-3 py-2.5 font-medium text-[var(--ink-primary)]">
                  {{ row.label }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right text-[var(--ink-secondary)]">
                  {{ row.n }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ formatPercent(row.recallAt5) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right font-semibold text-[var(--accent-primary)]">
                  {{ formatPercent(row.recallAt10) }}
                </td>
                <td
                  :class="[
                    'font-mono-data px-3 py-2.5 text-right font-semibold',
                    row.deltaRecallAt10VsB0 > 0.0005
                      ? 'text-[var(--status-verified)]'
                      : row.deltaRecallAt10VsB0 < -0.0005
                        ? 'text-[var(--status-danger)]'
                        : 'text-[var(--ink-tertiary)]',
                  ]"
                >
                  {{ formatSignedDelta(row.deltaRecallAt10VsB0) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ formatPercent(row.precisionAt5) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ formatPercent(row.mrr) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ formatPercent(row.ndcgAt10) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right text-[var(--ink-secondary)]">
                  {{ formatLatencyMs(row.p50LatencyMs) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ formatPercent(row.refusalAccuracy) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ formatPercent(row.judgeFaithfulness) }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ formatPercent(row.judgeRelevancy) }}
                </td>
                <td
                  :class="[
                    'font-mono-data px-3 py-2.5 text-right',
                    row.judgeCompleteness !== undefined
                      ? 'font-semibold text-[var(--ink-primary)]'
                      : 'text-[var(--ink-tertiary)]',
                  ]"
                >
                  {{ formatPercent(row.judgeCompleteness) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <!-- Subsets breakdown -->
      <section
        v-if="subsetNames.length > 0"
        class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-card)]"
      >
        <h2 class="font-editorial text-[15px] font-semibold text-[var(--ink-primary)]">
          分题型子集召回表现（{{ subsetNames.join(' / ') }}）
        </h2>
        <div
          :class="[
            'mt-3 grid grid-cols-1 gap-3 md:grid-cols-2',
            subsetNames.length >= 4
              ? 'xl:grid-cols-4'
              : subsetNames.length === 3
                ? 'lg:grid-cols-3'
                : '',
          ]"
        >
          <div
            v-for="subName in subsetNames"
            :key="subName"
            class="rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3.5"
          >
            <div class="mb-2.5 flex items-start justify-between gap-2">
              <div class="min-w-0">
                <span class="font-mono-data block truncate text-[12px] font-semibold text-[var(--ink-primary)]">
                  {{ subName }}
                </span>
                <span
                  v-if="SUBSET_META[subName]"
                  class="block text-[10.5px] text-[var(--ink-tertiary)]"
                >
                  {{ SUBSET_META[subName].label }}
                </span>
              </div>
              <span class="font-mono-data shrink-0 rounded-full bg-[var(--surface-panel)] px-2 py-0.5 text-[10.5px] text-[var(--ink-tertiary)] ring-1 ring-[var(--rule-hairline)]">
                n={{ rowsForSubset(subName)[0]?.n ?? 0 }}
              </span>
            </div>
            <div class="space-y-1.5">
              <div
                v-for="r in rowsForSubset(subName)"
                :key="`${subName}-${r.group}`"
                class="font-mono-data flex items-center justify-between text-[11px]"
              >
                <span class="font-semibold text-[var(--ink-secondary)]">{{ r.group }}</span>
                <div class="flex items-center gap-2.5">
                  <span>{{ formatPercent(r.recallAt10) }}</span>
                  <span
                    :class="
                      r.deltaRecallAt10VsB0 > 0.0005
                        ? 'text-[var(--status-verified)]'
                        : r.deltaRecallAt10VsB0 < -0.0005
                          ? 'text-[var(--status-danger)]'
                          : 'text-[var(--ink-tertiary)]'
                    "
                  >
                    {{ formatSignedDelta(r.deltaRecallAt10VsB0) }}
                  </span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- Per-question EvalQuestionDiff ledger -->
      <section class="overflow-hidden rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-[var(--shadow-card)]">
        <div class="flex flex-wrap items-center justify-between gap-3 border-b border-[var(--rule-hairline)] px-4 py-3">
          <div class="flex flex-wrap items-center gap-2">
            <h2 class="font-editorial text-[15px] font-semibold text-[var(--ink-primary)]">
              逐题 Diff 追踪
            </h2>
            <ArchivalBadge tone="success" mono>提升 {{ diffCounts.improved }}</ArchivalBadge>
            <ArchivalBadge tone="danger" mono>退化 {{ diffCounts.regressed }}</ArchivalBadge>
            <ArchivalBadge tone="neutral" mono>拒答题 {{ diffCounts.unanswerable }}</ArchivalBadge>
          </div>

          <div class="flex flex-wrap items-center gap-2">
            <div class="relative">
              <AppIcon
                name="search"
                :size="13"
                class="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--ink-tertiary)]"
              />
              <input
                v-model="questionSearch"
                type="search"
                placeholder="搜索题号或问题…"
                class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] py-1 pl-7 pr-2.5 text-[12px] focus:border-[var(--accent-primary)] focus:bg-[var(--surface-panel)] focus:outline-none"
              />
            </div>
            <select
              v-model="groupFilter"
              aria-label="按实验组筛选逐题"
              class="font-mono-data rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[12px] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="ALL">全部实验组</option>
              <option v-for="g in detail.groups" :key="g" :value="g">仅 {{ g }}</option>
            </select>
            <select
              v-model="diffFilter"
              aria-label="按变化类型筛选逐题"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[12px] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="all">全部题型与变化</option>
              <option value="improved">相对 B0 提升（+Δ）</option>
              <option value="regressed">相对 B0 退化（-Δ）</option>
              <option value="answerable">可答检索题</option>
              <option value="unanswerable">不可答拒答题</option>
            </select>
          </div>
        </div>

        <div class="overflow-x-auto">
          <table class="w-full border-collapse text-left text-[12px]">
            <thead>
              <tr class="border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[11px] font-semibold text-[var(--ink-secondary)]">
                <th class="px-3.5 py-2.5">组别</th>
                <th class="px-3 py-2.5">题号</th>
                <th class="px-3 py-2.5">测试问题</th>
                <th class="px-3 py-2.5">题型 / 结果</th>
                <th class="px-3 py-2.5 text-right">Recall@10</th>
                <th class="px-3 py-2.5 text-right">Δ vs B0</th>
                <th class="px-3 py-2.5 text-right">延迟</th>
                <th class="px-3 py-2.5">Gold vs Top 命中</th>
              </tr>
            </thead>
            <tbody class="divide-y divide-[var(--rule-hairline)]">
              <tr v-if="filteredQuestions.length === 0">
                <td colspan="8" class="px-4 py-8 text-center text-[12px] text-[var(--ink-tertiary)]">
                  无匹配的逐题记录。
                </td>
              </tr>
              <tr
                v-for="(item, idx) in filteredQuestions"
                :key="`${item.group}-${item.questionId}-${idx}`"
                class="transition-colors hover:bg-[var(--surface-hover)]/70"
              >
                <td class="px-3.5 py-2.5">
                  <ArchivalBadge tone="neutral" mono>{{ item.group }}</ArchivalBadge>
                </td>
                <td class="font-mono-data px-3 py-2.5 text-[var(--ink-secondary)]">
                  {{ item.questionId }}
                </td>
                <td class="max-w-md px-3 py-2.5 text-[var(--ink-primary)]">
                  {{ item.query }}
                </td>
                <td class="px-3 py-2.5">
                  <ArchivalBadge
                    v-if="item.goldChunkIds.length === 0"
                    :tone="item.refused ? 'success' : 'danger'"
                  >
                    {{ item.refused ? '正确拒答' : '误答未拒' }}
                  </ArchivalBadge>
                  <ArchivalBadge
                    v-else
                    :tone="
                      item.deltaRecallAt10VsB0 > 0.0005
                        ? 'success'
                        : item.deltaRecallAt10VsB0 < -0.0005
                          ? 'danger'
                          : 'neutral'
                    "
                  >
                    {{
                      item.deltaRecallAt10VsB0 > 0.0005
                        ? '召回提升'
                        : item.deltaRecallAt10VsB0 < -0.0005
                          ? '召回退化'
                          : '持平'
                    }}
                  </ArchivalBadge>
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right">
                  {{ item.goldChunkIds.length === 0 ? '—' : formatPercent(item.recallAt10) }}
                </td>
                <td
                  :class="[
                    'font-mono-data px-3 py-2.5 text-right font-semibold',
                    item.deltaRecallAt10VsB0 > 0.0005
                      ? 'text-[var(--status-verified)]'
                      : item.deltaRecallAt10VsB0 < -0.0005
                        ? 'text-[var(--status-danger)]'
                        : 'text-[var(--ink-tertiary)]',
                  ]"
                >
                  {{
                    item.goldChunkIds.length === 0
                      ? '—'
                      : formatSignedDelta(item.deltaRecallAt10VsB0)
                  }}
                </td>
                <td class="font-mono-data px-3 py-2.5 text-right text-[var(--ink-secondary)]">
                  {{ formatLatencyMs(item.latencyMs) }}
                </td>
                <td class="font-mono-data max-w-xs truncate px-3 py-2.5 text-[11px] text-[var(--ink-tertiary)]">
                  gold:[{{ item.goldChunkIds.join(',') || 'none' }}] / hit:[{{
                    item.retrievedIds.slice(0, 3).join(',') || 'none'
                  }}]
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>
  </div>
</template>
