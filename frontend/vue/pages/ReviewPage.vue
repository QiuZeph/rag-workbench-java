<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute } from 'vue-router';
import type {
  ChunkItem,
  ChunkKind,
  DocumentItem,
  DocumentQualityReport,
  ParseJobStatus,
  PipelineType,
  QualityIssue,
} from '@/shared/contracts';
import {
  ApiClientError,
  acknowledgeQualityIssue,
  approveDocument,
  getDocument,
  getDocumentJob,
  getDocumentQuality,
  listChunks,
  mergeChunks,
  patchChunk,
  recheckDocumentQuality,
  rechunkDocument,
  reparseChunk,
  splitChunk,
} from '@/lib/api-client';
import {
  CHUNK_KIND_LABEL,
  DOCUMENT_STATUS_META,
  JOB_STAGE_LABEL,
  PARSER_MODE_LABEL,
  PIPELINE_META,
  QUALITY_STATUS_META,
  REVIEW_MODE_META,
  uniqueSortedPages,
} from '@/lib/format';
import AppIcon from '@vue-app/components/AppIcon.vue';
import ArchivalBadge from '@vue-app/components/ArchivalBadge.vue';
import DocumentStatusBadge from '@vue-app/components/DocumentStatusBadge.vue';
import PdfCanvasOverlay from '@vue-app/components/PdfCanvasOverlay.vue';

type LevelFilter = 'all' | 'parent' | 'child';

const PIPELINE_LIST: PipelineType[] = [
  'general_section',
  'policy_clause',
  'table_kv',
  'scan_ocr',
];

const route = useRoute();
const docId = computed(() => {
  const raw = route.params.id;
  return typeof raw === 'string' ? decodeURIComponent(raw) : '';
});

const doc = ref<DocumentItem | null>(null);
const chunks = ref<ChunkItem[]>([]);
const qualityReport = ref<DocumentQualityReport | null>(null);
const loading = ref(true);
const errorMsg = ref<string | null>(null);
const notice = ref<string | null>(null);

// Narrow-screen active pane toggle (lg+ shows both side by side)
const mobilePane = ref<'chunks' | 'pdf'>('chunks');

// Filters
const kindFilter = ref<ChunkKind | ''>('');
const reviewFilter = ref<'all' | 'true' | 'false'>('all');
const levelFilter = ref<LevelFilter>('all');
const pageFilter = ref('');
const issueCodeFilter = ref('');
const riskFirst = ref(true);

// Selection & active PDF focus
const activeChunkId = ref<string | null>(null);
const focusTick = ref(0);
const checkedIds = ref<Set<string>>(new Set());

// Inline edit state
const editingId = ref<string | null>(null);
const editContent = ref('');
const editHeading = ref('');
const editNeedsReview = ref(false);
const editReason = ref('');

// Split state
const splittingId = ref<string | null>(null);
const splitOffset = ref(1);
const splitReason = ref('');

// Reparse state
const reparsingId = ref<string | null>(null);
const reparseMode = ref<'vlm_ocr' | 'mineru' | 'pdfjs'>('vlm_ocr');
const reparseDpi = ref(180);

// Rechunk modal state
const rechunkOpen = ref(false);
const rechunkPipeline = ref<PipelineType>('general_section');
const rechunkForceOverwrite = ref(false);
const rechunkError = ref<string | null>(null);

// Job polling
const activeJob = ref<ParseJobStatus | null>(null);
const mutating = ref(false);

let loadController: AbortController | null = null;
let pollTimer: number | null = null;

async function loadData() {
  const id = docId.value;
  if (!id) return;
  loadController?.abort();
  const controller = new AbortController();
  loadController = controller;
  try {
    const [docRes, chunksRes, qualityRes] = await Promise.all([
      getDocument(id, controller.signal),
      listChunks({ docId: id }, controller.signal),
      getDocumentQuality(id, controller.signal).catch(() => null),
    ]);
    if (controller.signal.aborted) return;
    doc.value = docRes.document;
    chunks.value = chunksRes.items;
    qualityReport.value = qualityRes?.quality ?? null;
    if (!activeChunkId.value || !chunksRes.items.some((c) => c.id === activeChunkId.value)) {
      const firstRisk = chunksRes.items.find((c) => c.needsReview);
      const withPos = chunksRes.items.find((c) => c.positions.length > 0);
      activeChunkId.value = firstRisk?.id ?? withPos?.id ?? chunksRes.items[0]?.id ?? null;
    }
    errorMsg.value = null;
  } catch (err) {
    if (controller.signal.aborted) return;
    errorMsg.value = err instanceof Error ? err.message : '加载审核台数据失败';
  } finally {
    if (!controller.signal.aborted) loading.value = false;
  }
}

watch(
  docId,
  () => {
    loading.value = true;
    activeChunkId.value = null;
    checkedIds.value = new Set();
    editingId.value = null;
    splittingId.value = null;
    reparsingId.value = null;
    void loadData();
  },
  { immediate: true },
);

const shouldPollJob = computed(
  () =>
    doc.value?.status === 'parsing' ||
    doc.value?.status === 'indexing' ||
    activeJob.value?.state === 'queued' ||
    activeJob.value?.state === 'running',
);

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
}

watch(
  shouldPollJob,
  (active) => {
    stopPolling();
    if (!active || !docId.value) return;

    async function poll() {
      const id = docId.value;
      if (!id) return;
      try {
        const { job } = await getDocumentJob(id);
        activeJob.value = job;
        if (!job || job.state === 'done' || job.state === 'failed') {
          await loadData();
        }
      } catch {
        // ignore transient poll error
      }
    }

    void poll();
    pollTimer = window.setInterval(() => {
      void poll();
    }, 900);
  },
  { immediate: true },
);

function handleKeyDown(event: KeyboardEvent) {
  if (event.key === 'Escape' && rechunkOpen.value && !mutating.value) {
    rechunkOpen.value = false;
  }
}

onMounted(() => {
  document.addEventListener('keydown', handleKeyDown);
});

onBeforeUnmount(() => {
  loadController?.abort();
  stopPolling();
  document.removeEventListener('keydown', handleKeyDown);
});

const parentIdSet = computed(() => {
  const s = new Set<string>();
  for (const c of chunks.value) {
    if (c.parentId) s.add(c.parentId);
  }
  return s;
});

const issuesByChunk = computed(() => {
  const map = new Map<string, QualityIssue[]>();
  for (const issue of qualityReport.value?.issues ?? []) {
    if (!issue.chunkId) continue;
    const list = map.get(issue.chunkId) ?? [];
    list.push(issue);
    map.set(issue.chunkId, list);
  }
  return map;
});

const docLevelIssues = computed(() =>
  (qualityReport.value?.issues ?? []).filter((i) => !i.chunkId),
);

const availablePages = computed(() => {
  const set = new Set<number>();
  for (const c of chunks.value) {
    for (const p of c.positions) set.add(p.page);
  }
  return [...set].sort((a, b) => a - b);
});

const availableIssueCodes = computed(() => {
  const set = new Set<string>();
  for (const issue of qualityReport.value?.issues ?? []) set.add(issue.code);
  for (const c of chunks.value) {
    for (const code of c.meta.qualityIssueCodes ?? []) set.add(code);
  }
  return [...set].sort();
});

const filteredChunks = computed(() => {
  const pageNum = pageFilter.value ? Number(pageFilter.value) : null;
  const list = chunks.value.filter((c) => {
    if (kindFilter.value && c.kind !== kindFilter.value) return false;
    if (reviewFilter.value === 'true' && !c.needsReview) return false;
    if (reviewFilter.value === 'false' && c.needsReview) return false;
    if (levelFilter.value === 'parent' && !parentIdSet.value.has(c.id)) return false;
    if (levelFilter.value === 'child' && !c.parentId) return false;
    if (pageNum !== null && !c.positions.some((p) => p.page === pageNum)) return false;
    if (issueCodeFilter.value) {
      const chunkIssues = issuesByChunk.value.get(c.id) ?? [];
      const codes = new Set([
        ...(c.meta.qualityIssueCodes ?? []),
        ...chunkIssues.map((i) => i.code),
      ]);
      if (!codes.has(issueCodeFilter.value)) return false;
    }
    return true;
  });
  if (!riskFirst.value) return list;
  const rank = (c: ChunkItem) => {
    const sev = c.meta.qualitySeverity;
    if (sev === 'error') return 0;
    if (c.needsReview || sev === 'review') return 1;
    if (sev === 'warning') return 2;
    return 3;
  };
  return [...list].sort((a, b) => {
    const diff = rank(a) - rank(b);
    return diff !== 0 ? diff : a.ordinal - b.ordinal;
  });
});

const activeChunk = computed(
  () => chunks.value.find((c) => c.id === activeChunkId.value) ?? null,
);

function selectChunk(chunk: ChunkItem) {
  activeChunkId.value = chunk.id;
  focusTick.value += 1;
}

function toggleChecked(chunkId: string) {
  const next = new Set(checkedIds.value);
  if (next.has(chunkId)) next.delete(chunkId);
  else next.add(chunkId);
  checkedIds.value = next;
}

function startEdit(chunk: ChunkItem) {
  splittingId.value = null;
  reparsingId.value = null;
  editingId.value = chunk.id;
  editContent.value = chunk.content;
  editHeading.value = chunk.headingPath.join(' / ');
  editNeedsReview.value = chunk.needsReview;
  editReason.value = '';
}

async function handleSaveEdit() {
  if (!editingId.value) return;
  mutating.value = true;
  errorMsg.value = null;
  try {
    const headingPath = editHeading.value
      .split('/')
      .map((s) => s.trim())
      .filter(Boolean);
    const res = await patchChunk(editingId.value, {
      content: editContent.value,
      headingPath,
      needsReview: editNeedsReview.value,
      reason: editReason.value.trim() || undefined,
    });
    editingId.value = null;
    notice.value = res.requiresReindex
      ? '已保存修订（内容或标题已变更，请点击右上角「审核通过并索引入库」以更新检索索引）。'
      : '已更新审核标记。';
    await loadData();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '保存修订失败';
  } finally {
    mutating.value = false;
  }
}

async function handleMerge() {
  if (!docId.value || checkedIds.value.size < 2) return;
  mutating.value = true;
  errorMsg.value = null;
  try {
    const orderedIds = chunks.value
      .filter((c) => checkedIds.value.has(c.id))
      .map((c) => c.id);
    const res = await mergeChunks({
      docId: docId.value,
      chunkIds: orderedIds,
      reason: '审核台合并相邻分块',
    });
    checkedIds.value = new Set();
    activeChunkId.value = res.mergedChunk.id;
    focusTick.value += 1;
    notice.value = `已合并 ${orderedIds.length} 个相邻分块并完整保留原坐标。`;
    await loadData();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '合并分块失败';
  } finally {
    mutating.value = false;
  }
}

function startSplit(chunk: ChunkItem) {
  editingId.value = null;
  reparsingId.value = null;
  splittingId.value = chunk.id;
  splitOffset.value = Math.max(1, Math.floor(chunk.content.length / 2));
  splitReason.value = '';
}

async function handleConfirmSplit() {
  if (!splittingId.value) return;
  mutating.value = true;
  errorMsg.value = null;
  try {
    const res = await splitChunk({
      chunkId: splittingId.value,
      splitOffset: splitOffset.value,
      reason: splitReason.value.trim() || undefined,
    });
    splittingId.value = null;
    activeChunkId.value = res.chunks[0].id;
    notice.value = '已按指定字符偏移拆分为 2 个相邻分块。';
    await loadData();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '拆分分块失败';
  } finally {
    mutating.value = false;
  }
}

async function handleConfirmReparse() {
  if (!reparsingId.value) return;
  mutating.value = true;
  errorMsg.value = null;
  try {
    const { jobId } = await reparseChunk(reparsingId.value, {
      parserMode: reparseMode.value,
      dpi: reparseDpi.value,
    });
    reparsingId.value = null;
    activeJob.value = {
      jobId,
      docId: docId.value,
      type: 'parse',
      state: 'queued',
      stage: 'parser_route',
      progress: 10,
      message: `单块换档重解析（${PARSER_MODE_LABEL[reparseMode.value]}）已入队…`,
      retryCount: 0,
      startedAt: Date.now(),
      finishedAt: null,
    };
    notice.value = `已触发单块重解析（${PARSER_MODE_LABEL[reparseMode.value]} · ${reparseDpi.value} DPI）`;
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '单块重解析失败';
  } finally {
    mutating.value = false;
  }
}

function openRechunkModal() {
  if (!doc.value) return;
  rechunkPipeline.value = doc.value.pipelineType;
  rechunkForceOverwrite.value = false;
  rechunkError.value = null;
  rechunkOpen.value = true;
}

async function handleConfirmRechunk() {
  if (!docId.value) return;
  mutating.value = true;
  rechunkError.value = null;
  try {
    const res = await rechunkDocument(docId.value, {
      pipelineType: rechunkPipeline.value,
      forceOverwrite: rechunkForceOverwrite.value,
    });
    rechunkOpen.value = false;
    qualityReport.value = res.quality;
    if (res.jobId) {
      activeJob.value = {
        jobId: res.jobId,
        docId: docId.value,
        type: 'index',
        state: 'queued',
        stage: 'embedding',
        progress: 15,
        message: '重新切片完成，正在异步向量化入库…',
        retryCount: 0,
        startedAt: Date.now(),
        finishedAt: null,
      };
    }
    notice.value = `已从版面快照重新切片（共 ${res.chunks.length} 块 · ${DOCUMENT_STATUS_META[res.document.status].label}）。`;
    await loadData();
  } catch (err) {
    if (err instanceof ApiClientError && err.code === 'MANUAL_EDITS_PROTECTED') {
      rechunkError.value = `${err.message} 请勾选下方强制覆盖选项后重试。`;
    } else {
      rechunkError.value = err instanceof Error ? err.message : '重新切片失败';
    }
  } finally {
    mutating.value = false;
  }
}

async function handleRecheckQuality() {
  if (!docId.value) return;
  mutating.value = true;
  errorMsg.value = null;
  try {
    const { quality } = await recheckDocumentQuality(docId.value);
    qualityReport.value = quality;
    notice.value = `重新质检完成：${quality.summary ?? quality.overallStatus}`;
    await loadData();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '重新质检失败';
  } finally {
    mutating.value = false;
  }
}

async function handleAckIssue(issueId: string) {
  if (!docId.value) return;
  mutating.value = true;
  errorMsg.value = null;
  try {
    const { quality } = await acknowledgeQualityIssue(docId.value, issueId);
    qualityReport.value = quality;
    notice.value = '已确认该质量问题无误。';
    await loadData();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '确认质量问题失败';
  } finally {
    mutating.value = false;
  }
}

async function handleApproveAndIndex() {
  if (!docId.value) return;
  mutating.value = true;
  errorMsg.value = null;
  try {
    const res = await approveDocument(docId.value, true, {
      expectedVersion: doc.value?.version,
    });
    if (res.jobId) {
      activeJob.value = {
        jobId: res.jobId,
        docId: docId.value,
        type: 'index',
        state: 'queued',
        stage: 'embedding',
        progress: 15,
        message: '审核通过，正在执行批量向量化与双库写入…',
        retryCount: 0,
        startedAt: Date.now(),
        finishedAt: null,
      };
    }
    notice.value = '已提交审核通过，正在异步索引入库。';
    await loadData();
  } catch (err) {
    errorMsg.value =
      err instanceof ApiClientError
        ? `${err.code}: ${err.message}`
        : err instanceof Error
          ? err.message
          : '审核入库失败';
  } finally {
    mutating.value = false;
  }
}
</script>

<template>
  <div class="flex h-[calc(100vh-52px)] min-h-[560px] flex-col overflow-hidden bg-[var(--surface-canvas)]">
    <!-- Top action bar -->
    <div class="flex flex-wrap items-center justify-between gap-3 border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-4 py-2.5 lg:px-6">
      <div class="flex min-w-0 items-center gap-3">
        <RouterLink
          to="/docs"
          class="inline-flex shrink-0 items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[12px] font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]"
        >
          <AppIcon name="chevron-left" :size="13" />
          文档中台
        </RouterLink>
        <div class="min-w-0">
          <div class="flex flex-wrap items-center gap-1.5">
            <h1 class="font-editorial truncate text-[15.5px] font-semibold text-[var(--ink-primary)]">
              {{ doc ? doc.name : '文档分块审核台' }}
            </h1>
            <DocumentStatusBadge v-if="doc" :status="doc.status" />
            <ArchivalBadge v-if="doc" tone="info">
              {{ PIPELINE_META[doc.pipelineType].shortLabel }}
            </ArchivalBadge>
            <ArchivalBadge
              v-if="doc?.reviewMode"
              :tone="
                doc.reviewMode === 'manual'
                  ? 'warn'
                  : doc.reviewMode === 'auto'
                    ? 'info'
                    : 'neutral'
              "
            >
              {{ REVIEW_MODE_META[doc.reviewMode].label }}
            </ArchivalBadge>
            <ArchivalBadge
              v-if="doc?.qualityStatus && QUALITY_STATUS_META[doc.qualityStatus]"
              :tone="QUALITY_STATUS_META[doc.qualityStatus].tone"
            >
              {{ QUALITY_STATUS_META[doc.qualityStatus].label }}
            </ArchivalBadge>
          </div>
        </div>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <span
          v-if="doc"
          class="font-mono-data rounded-full border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[11.5px] text-[var(--ink-secondary)]"
        >
          v{{ doc.version }} · 共 {{ chunks.length }} 块 · 待审 {{ doc.needsReviewCount }}
        </span>
        <button
          v-if="doc?.layoutSnapshotKey"
          type="button"
          :disabled="mutating || shouldPollJob"
          class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)] disabled:opacity-45"
          @click="openRechunkModal"
        >
          <AppIcon name="refresh" :size="13" />
          重新切片
        </button>
        <button
          type="button"
          :disabled="mutating || shouldPollJob || !doc"
          class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-strong)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[12px] font-medium text-[var(--ink-primary)] transition-colors hover:bg-[var(--surface-hover)] disabled:opacity-45"
          @click="handleRecheckQuality"
        >
          <AppIcon name="refresh" :size="13" />
          重新质检
        </button>
        <button
          type="button"
          :disabled="mutating || shouldPollJob || !doc"
          class="inline-flex items-center gap-1.5 rounded-lg bg-[var(--status-verified)] px-3.5 py-1.5 text-[12px] font-medium text-white shadow-xs transition-opacity hover:opacity-90 disabled:opacity-45"
          @click="handleApproveAndIndex"
        >
          <AppIcon name="check" :size="14" />
          审核通过并索引入库
        </button>
      </div>
    </div>

    <!-- Narrow-screen pane switcher (< lg) -->
    <div class="flex items-center justify-between border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-4 py-1.5 lg:hidden">
      <div class="inline-flex rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-recessed)] p-0.5 text-[12px]">
        <button
          type="button"
          :class="[
            'rounded-md px-3 py-1 font-medium transition-colors',
            mobilePane === 'chunks'
              ? 'bg-[var(--surface-panel)] text-[var(--accent-primary)] shadow-2xs'
              : 'text-[var(--ink-secondary)]',
          ]"
          @click="mobilePane = 'chunks'"
        >
          切片清单（{{ filteredChunks.length }}）
        </button>
        <button
          type="button"
          :class="[
            'rounded-md px-3 py-1 font-medium transition-colors',
            mobilePane === 'pdf'
              ? 'bg-[var(--surface-panel)] text-[var(--accent-primary)] shadow-2xs'
              : 'text-[var(--ink-secondary)]',
          ]"
          @click="mobilePane = 'pdf'"
        >
          PDF 原文对照
        </button>
      </div>
      <span v-if="activeChunk" class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
        当前 #{{ activeChunk.ordinal }}
      </span>
    </div>

    <!-- Notices / job bar -->
    <div
      v-if="errorMsg"
      class="flex items-center justify-between border-b border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-4 py-2 text-[12px] text-[var(--status-danger)]"
    >
      <span class="flex items-center gap-1.5">
        <AppIcon name="alert" :size="14" />
        {{ errorMsg }}
      </span>
      <button type="button" class="underline" @click="errorMsg = null">关闭</button>
    </div>

    <div
      v-if="notice"
      class="flex items-center justify-between border-b border-[var(--status-verified-border)] bg-[var(--status-verified-bg)] px-4 py-1.5 text-[12px] text-[var(--status-verified)]"
    >
      <span>{{ notice }}</span>
      <button type="button" class="underline" @click="notice = null">关闭</button>
    </div>

    <!-- Quality report summary banner -->
    <div
      v-if="qualityReport && qualityReport.issues.length > 0"
      class="border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-4 py-2 text-[12px]"
    >
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex flex-wrap items-center gap-2">
          <span class="font-semibold text-[var(--ink-primary)]">质检摘要：</span>
          <span class="text-[var(--ink-secondary)]">{{ qualityReport.summary }}</span>
          <span class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
            ERROR {{ qualityReport.errorCount }} · REVIEW {{ qualityReport.reviewCount }}（待处理
            {{ qualityReport.openReviewCount }}）· WARNING {{ qualityReport.warningCount }}
          </span>
        </div>
        <button
          v-if="qualityReport.openReviewCount > 0"
          type="button"
          class="rounded-lg border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] px-2.5 py-0.5 text-[11px] font-medium text-[var(--accent-primary)] transition-colors hover:bg-[var(--accent-primary)] hover:text-white"
          @click="reviewFilter = reviewFilter === 'true' ? 'all' : 'true'"
        >
          {{ reviewFilter === 'true' ? '显示全部切片' : '仅定位异常切片' }}
        </button>
      </div>

      <div v-if="docLevelIssues.length > 0" class="mt-1.5 flex flex-wrap gap-1.5">
        <span
          v-for="iss in docLevelIssues"
          :key="iss.id"
          class="inline-flex items-center gap-1.5 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-0.5 text-[11px]"
        >
          <ArchivalBadge
            :tone="
              iss.severity === 'error'
                ? 'danger'
                : iss.severity === 'review'
                  ? 'warn'
                  : 'neutral'
            "
            mono
          >
            {{ iss.code }}
          </ArchivalBadge>
          <span class="text-[var(--ink-secondary)]">{{ iss.reason }}</span>
          <button
            v-if="iss.status === 'open' && iss.severity !== 'error'"
            type="button"
            :disabled="mutating"
            class="font-medium text-[var(--status-verified)] underline"
            @click="handleAckIssue(iss.id)"
          >
            确认无误
          </button>
        </span>
      </div>
    </div>

    <div
      v-if="activeJob"
      class="flex items-center justify-between gap-4 border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-4 py-2 text-[11px]"
    >
      <div class="flex items-center gap-2">
        <ArchivalBadge
          :tone="
            activeJob.state === 'done'
              ? 'success'
              : activeJob.state === 'failed'
                ? 'danger'
                : 'info'
          "
          mono
        >
          {{ JOB_STAGE_LABEL[activeJob.stage] }}
        </ArchivalBadge>
        <span class="text-[var(--ink-secondary)]">{{ activeJob.message }}</span>
      </div>
      <div class="flex items-center gap-2">
        <div class="h-1.5 w-32 overflow-hidden rounded-full bg-[var(--surface-recessed)]">
          <div
            class="h-full rounded-full bg-[var(--accent-primary)] transition-all"
            :style="{ width: `${activeJob.progress}%` }"
          />
        </div>
        <span class="font-mono-data font-semibold">{{ activeJob.progress }}%</span>
      </div>
    </div>

    <!-- Split 50/50 archival inspection desk -->
    <div class="grid min-h-0 flex-1 grid-cols-1 lg:grid-cols-2 lg:divide-x lg:divide-[var(--rule-hairline)]">
      <!-- Left: PDF Canvas Overlay -->
      <section
        :class="[
          'min-h-0 overflow-hidden',
          mobilePane === 'pdf' ? 'flex flex-col' : 'hidden lg:flex lg:flex-col',
        ]"
      >
        <PdfCanvasOverlay
          :doc-id="doc?.id ?? null"
          :doc-name="doc?.name"
          :is-pdf="doc ? doc.ext.toLowerCase() === 'pdf' : true"
          :positions="activeChunk?.positions ?? []"
          :focus-key="`${activeChunk?.id ?? 'none'}-${focusTick}`"
          :excerpt="activeChunk?.content"
          :heading-path="activeChunk?.headingPath"
          :image-url="activeChunk?.imageUrl"
          :highlight-label="activeChunk ? `#${activeChunk.ordinal}` : undefined"
        />
      </section>

      <!-- Right: Chunk Ledger & Micro-editing -->
      <section
        :class="[
          'min-h-0 flex-col bg-[var(--surface-panel)]',
          mobilePane === 'chunks' ? 'flex' : 'hidden lg:flex',
        ]"
      >
        <!-- Filter + Merge Toolbar -->
        <div class="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-2">
          <div class="flex flex-wrap items-center gap-1.5">
            <select
              v-model="kindFilter"
              aria-label="按类型筛选分块"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部类型</option>
              <option value="text">正文</option>
              <option value="table">表格</option>
              <option value="equation">公式</option>
              <option value="image">图像</option>
            </select>

            <select
              v-model="reviewFilter"
              aria-label="按审核状态筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="all">全部审核态</option>
              <option value="true">仅待审</option>
              <option value="false">已确认</option>
            </select>

            <select
              v-model="levelFilter"
              aria-label="按层级筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="all">全部层级</option>
              <option value="parent">仅父块</option>
              <option value="child">仅子块</option>
            </select>

            <select
              v-if="availablePages.length > 0"
              v-model="pageFilter"
              aria-label="按页码筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部页码</option>
              <option v-for="p in availablePages" :key="p" :value="String(p)">第 {{ p }} 页</option>
            </select>

            <select
              v-if="availableIssueCodes.length > 0"
              v-model="issueCodeFilter"
              aria-label="按异常类型筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部异常类型</option>
              <option v-for="code in availableIssueCodes" :key="code" :value="code">
                {{ code }}
              </option>
            </select>

            <label class="flex cursor-pointer items-center gap-1.5 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[11px] text-[var(--ink-secondary)]">
              <input v-model="riskFirst" type="checkbox" class="accent-[var(--accent-primary)]" />
              异常置顶
            </label>
          </div>

          <div class="flex items-center gap-2">
            <button
              v-if="checkedIds.size >= 2"
              type="button"
              :disabled="mutating"
              class="inline-flex items-center gap-1 rounded-lg bg-[var(--accent-primary)] px-2.5 py-1 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-50"
              @click="handleMerge"
            >
              <AppIcon name="merge" :size="13" />
              合并相邻块（{{ checkedIds.size }}）
            </button>
            <span v-else class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
              显示 {{ filteredChunks.length }} / {{ chunks.length }}
            </span>
          </div>
        </div>

        <!-- Chunk list -->
        <div class="archival-scroll min-h-0 flex-1 divide-y divide-[var(--rule-hairline)] overflow-y-auto">
          <div v-if="loading" class="p-10 text-center text-[13px] text-[var(--ink-secondary)]">
            正在加载切片清单…
          </div>

          <div
            v-else-if="filteredChunks.length === 0"
            class="p-10 text-center text-[13px] text-[var(--ink-secondary)]"
          >
            暂无符合条件的分块；若文档尚未解析，请先返回文档中台触发解析流水线。
          </div>

          <div
            v-for="chunk in filteredChunks"
            v-else
            :key="chunk.id"
            :class="[
              'cursor-pointer px-4 py-3.5 transition-colors',
              chunk.id === activeChunkId
                ? 'bg-[var(--accent-primary-soft)]/50 shadow-[inset_3px_0_0_0_var(--accent-primary)]'
                : 'hover:bg-[var(--surface-hover)]/70',
            ]"
            @click="selectChunk(chunk)"
          >
            <!-- Chunk metadata row -->
            <div class="flex flex-wrap items-center justify-between gap-2">
              <div class="flex flex-wrap items-center gap-1.5">
                <input
                  type="checkbox"
                  :checked="checkedIds.has(chunk.id)"
                  :aria-label="`勾选分块 #${chunk.ordinal}`"
                  class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
                  @click.stop
                  @change="toggleChecked(chunk.id)"
                />
                <span
                  :class="[
                    'font-mono-data rounded-md px-1.5 py-0.5 text-[11px] font-semibold',
                    chunk.id === activeChunkId
                      ? 'bg-[var(--accent-primary)] text-white'
                      : 'bg-[var(--surface-recessed)] text-[var(--ink-primary)]',
                  ]"
                >
                  #{{ chunk.ordinal }}
                </span>
                <ArchivalBadge tone="neutral">{{ CHUNK_KIND_LABEL[chunk.kind] }}</ArchivalBadge>
                <ArchivalBadge v-if="parentIdSet.has(chunk.id)" tone="info">L1 父块</ArchivalBadge>
                <ArchivalBadge v-else-if="chunk.parentId" tone="neutral">L2 子块</ArchivalBadge>
                <ArchivalBadge v-if="chunk.needsReview" tone="warn">待人工复核</ArchivalBadge>
                <ArchivalBadge
                  v-if="chunk.meta.ocrFixed"
                  tone="accent"
                  :title="chunk.meta.ocrDiffSummary"
                >
                  OCR 纠错
                </ArchivalBadge>
                <ArchivalBadge v-if="chunk.meta.tableHeaderDeduped" tone="info">
                  跨页表头去重
                </ArchivalBadge>
                <ArchivalBadge v-if="chunk.meta.clauseNo" tone="neutral" mono>
                  {{ chunk.meta.clauseNo }}
                </ArchivalBadge>
                <ArchivalBadge v-if="chunk.meta.sheetName" tone="neutral" mono>
                  {{ chunk.meta.sheetName
                  }}{{
                    chunk.meta.rowStart != null
                      ? ` R${chunk.meta.rowStart}-${chunk.meta.rowEnd ?? chunk.meta.rowStart}`
                      : ''
                  }}
                </ArchivalBadge>
              </div>

              <div class="font-mono-data flex items-center gap-2 text-[11px] text-[var(--ink-tertiary)]">
                <span>{{ chunk.tokens }} tok</span>
                <span>
                  {{
                    uniqueSortedPages(chunk.positions).length > 0
                      ? `第 ${uniqueSortedPages(chunk.positions).join('、')} 页`
                      : '无坐标'
                  }}
                </span>
              </div>
            </div>

            <!-- Heading path -->
            <p
              v-if="chunk.headingPath.length > 0"
              class="font-mono-data mt-1.5 text-[11px] text-[var(--ink-secondary)]"
            >
              § {{ chunk.headingPath.join(' / ') }}
            </p>

            <p
              v-if="chunk.meta.ocrDiffSummary"
              class="mt-1 text-[11px] text-[var(--accent-primary)]"
            >
              OCR 修订摘要：{{ chunk.meta.ocrDiffSummary }}
            </p>

            <!-- Quality issues attached to this chunk -->
            <div
              v-if="(issuesByChunk.get(chunk.id) ?? []).length > 0"
              class="mt-2 space-y-1.5 rounded-xl border border-[var(--status-warn-border)] bg-[var(--status-warn-bg)]/65 px-3 py-2 text-[11px]"
              @click.stop
            >
              <div
                v-for="iss in issuesByChunk.get(chunk.id) ?? []"
                :key="iss.id"
                class="flex flex-wrap items-center justify-between gap-2"
              >
                <div class="flex flex-wrap items-center gap-1.5">
                  <ArchivalBadge
                    :tone="
                      iss.severity === 'error'
                        ? 'danger'
                        : iss.severity === 'review'
                          ? 'warn'
                          : 'neutral'
                    "
                    mono
                  >
                    {{ iss.code }}
                  </ArchivalBadge>
                  <span class="text-[var(--ink-primary)]">{{ iss.reason }}</span>
                  <span
                    v-if="iss.actualValue"
                    class="font-mono-data text-[10px] text-[var(--ink-tertiary)]"
                  >
                    实测 {{ iss.actualValue }} / 阈值 {{ iss.threshold ?? '-' }}
                  </span>
                </div>
                <button
                  v-if="iss.status === 'open' && iss.severity !== 'error'"
                  type="button"
                  :disabled="mutating"
                  class="text-[11px] font-medium text-[var(--status-verified)] underline"
                  @click="handleAckIssue(iss.id)"
                >
                  确认无误
                </button>
                <span v-else class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">
                  {{ iss.status === 'acknowledged' ? '已人工确认' : iss.status === 'resolved' ? '已解决' : '待处理' }}
                </span>
              </div>
            </div>

            <!-- Content or inline edit form -->
            <div
              v-if="editingId === chunk.id"
              class="mt-2.5 space-y-2.5 rounded-xl border border-[var(--accent-primary-border)] bg-[var(--surface-panel)] p-3.5 shadow-[var(--shadow-card)]"
              @click.stop
            >
              <div>
                <label class="mb-1 block text-[11px] font-medium text-[var(--ink-secondary)]">
                  标题路径（以 / 分隔）
                </label>
                <input
                  v-model="editHeading"
                  type="text"
                  class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] focus:border-[var(--accent-primary)] focus:outline-none"
                />
              </div>
              <div>
                <label class="mb-1 block text-[11px] font-medium text-[var(--ink-secondary)]">
                  分块正文
                </label>
                <textarea
                  v-model="editContent"
                  rows="6"
                  class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-2.5 text-[12px] leading-relaxed focus:border-[var(--accent-primary)] focus:outline-none"
                />
              </div>
              <div class="flex flex-wrap items-center justify-between gap-2">
                <label class="flex cursor-pointer items-center gap-1.5 text-[12px]">
                  <input
                    v-model="editNeedsReview"
                    type="checkbox"
                    class="accent-[var(--accent-primary)]"
                  />
                  保持「待人工复核」标记
                </label>
                <input
                  v-model="editReason"
                  type="text"
                  placeholder="修订说明（可选，写入审痕）"
                  class="min-w-[180px] flex-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[11px] focus:border-[var(--accent-primary)] focus:outline-none"
                />
              </div>
              <div class="flex justify-end gap-2">
                <button
                  type="button"
                  class="rounded-lg border border-[var(--rule-hairline)] px-3 py-1 text-[12px] text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
                  @click="editingId = null"
                >
                  取消
                </button>
                <button
                  type="button"
                  :disabled="mutating || !editContent.trim()"
                  class="rounded-lg bg-[var(--accent-primary)] px-3.5 py-1 text-[12px] font-medium text-white shadow-xs hover:bg-[var(--accent-primary-hover)] disabled:opacity-45"
                  @click="handleSaveEdit"
                >
                  保存修订
                </button>
              </div>
            </div>

            <pre
              v-else
              class="archival-scroll mt-2 max-h-40 overflow-y-auto whitespace-pre-wrap break-words font-sans text-[12.5px] leading-relaxed text-[var(--ink-primary)]"
            >{{ chunk.content }}</pre>

            <!-- Split interactive panel -->
            <div
              v-if="splittingId === chunk.id"
              class="mt-3 space-y-2.5 rounded-xl border border-[var(--accent-primary-border)] bg-[var(--surface-panel)] p-3.5 shadow-[var(--shadow-card)]"
              @click.stop
            >
              <div class="flex items-center justify-between text-[12px]">
                <span class="font-semibold text-[var(--ink-primary)]">按字符偏移拆分</span>
                <span class="font-mono-data text-[11px] text-[var(--accent-primary)]">
                  offset = {{ splitOffset }} / {{ chunk.content.length }}
                </span>
              </div>
              <input
                v-model.number="splitOffset"
                type="range"
                :min="1"
                :max="Math.max(1, chunk.content.length - 1)"
                class="w-full accent-[var(--accent-primary)]"
              />
              <div class="grid grid-cols-2 gap-2 text-[11px]">
                <div class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-2.5">
                  <p class="mb-1 font-medium text-[var(--ink-secondary)]">
                    前段（{{ splitOffset }} 字）
                  </p>
                  <p class="line-clamp-3 text-[var(--ink-primary)]">
                    {{ chunk.content.slice(0, splitOffset) }}
                  </p>
                </div>
                <div class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-2.5">
                  <p class="mb-1 font-medium text-[var(--ink-secondary)]">
                    后段（{{ chunk.content.length - splitOffset }} 字）
                  </p>
                  <p class="line-clamp-3 text-[var(--ink-primary)]">
                    {{ chunk.content.slice(splitOffset) }}
                  </p>
                </div>
              </div>
              <div class="flex items-center justify-between gap-2">
                <input
                  v-model="splitReason"
                  type="text"
                  placeholder="拆分说明（可选）"
                  class="flex-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[11px] focus:border-[var(--accent-primary)] focus:outline-none"
                />
                <button
                  type="button"
                  class="rounded-lg border border-[var(--rule-hairline)] px-3 py-1 text-[12px] text-[var(--ink-secondary)]"
                  @click="splittingId = null"
                >
                  取消
                </button>
                <button
                  type="button"
                  :disabled="mutating || chunk.content.length < 2"
                  class="rounded-lg bg-[var(--accent-primary)] px-3.5 py-1 text-[12px] font-medium text-white hover:bg-[var(--accent-primary-hover)]"
                  @click="handleConfirmSplit"
                >
                  确认拆分
                </button>
              </div>
            </div>

            <!-- Single-chunk reparse panel -->
            <div
              v-if="reparsingId === chunk.id"
              class="mt-3 space-y-2.5 rounded-xl border border-[var(--accent-primary-border)] bg-[var(--surface-panel)] p-3.5 text-[12px] shadow-[var(--shadow-card)]"
              @click.stop
            >
              <p class="font-semibold text-[var(--ink-primary)]">单块换档重解析</p>
              <div class="grid grid-cols-2 gap-2">
                <select
                  v-model="reparseMode"
                  class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 focus:border-[var(--accent-primary)] focus:outline-none"
                >
                  <option value="vlm_ocr">{{ PARSER_MODE_LABEL.vlm_ocr }}</option>
                  <option value="mineru">{{ PARSER_MODE_LABEL.mineru }}</option>
                  <option value="pdfjs">{{ PARSER_MODE_LABEL.pdfjs }}</option>
                </select>
                <input
                  v-model.number="reparseDpi"
                  type="number"
                  min="72"
                  max="300"
                  step="10"
                  aria-label="重解析 DPI"
                  class="font-mono-data rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 focus:border-[var(--accent-primary)] focus:outline-none"
                />
              </div>
              <div class="flex justify-end gap-2">
                <button
                  type="button"
                  class="rounded-lg border border-[var(--rule-hairline)] px-3 py-1 text-[12px] text-[var(--ink-secondary)]"
                  @click="reparsingId = null"
                >
                  取消
                </button>
                <button
                  type="button"
                  :disabled="mutating"
                  class="rounded-lg bg-[var(--accent-primary)] px-3.5 py-1 text-[12px] font-medium text-white hover:bg-[var(--accent-primary-hover)]"
                  @click="handleConfirmReparse"
                >
                  触发重解析
                </button>
              </div>
            </div>

            <!-- Action strip -->
            <div
              v-if="editingId !== chunk.id"
              class="mt-2.5 flex flex-wrap items-center gap-1.5 text-[11px]"
              @click.stop
            >
              <button
                type="button"
                class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1 font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--accent-primary-border)] hover:bg-[var(--accent-primary-soft)]/50 hover:text-[var(--accent-primary)]"
                @click="startEdit(chunk)"
              >
                编辑正文 / 标题
              </button>
              <button
                type="button"
                :disabled="chunk.content.length < 2"
                class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1 font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)] disabled:opacity-40"
                @click="startSplit(chunk)"
              >
                <AppIcon name="split" :size="12" />
                拆分
              </button>
              <button
                type="button"
                class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1 font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]"
                @click="
                  editingId = null;
                  splittingId = null;
                  reparsingId = reparsingId === chunk.id ? null : chunk.id;
                "
              >
                <AppIcon name="refresh" :size="12" />
                换档重解析
              </button>
              <button
                type="button"
                class="inline-flex items-center gap-1 rounded-lg border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] px-2.5 py-1 font-medium text-[var(--accent-primary)] lg:hidden"
                @click="
                  selectChunk(chunk);
                  mobilePane = 'pdf';
                "
              >
                定位原文
              </button>
            </div>
          </div>
        </div>
      </section>
    </div>

    <!-- Rechunk modal inside Review workbench -->
    <div
      v-if="rechunkOpen && doc"
      class="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/35 p-4 backdrop-blur-[2px]"
      role="dialog"
      aria-modal="true"
      aria-labelledby="review-rechunk-title"
      @click.self="!mutating && (rechunkOpen = false)"
    >
      <div class="w-full max-w-md rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-5 shadow-[var(--shadow-modal)]">
        <div class="flex items-start justify-between gap-3">
          <div>
            <h2
              id="review-rechunk-title"
              class="font-editorial text-[16px] font-semibold text-[var(--ink-primary)]"
            >
              从版面快照重新切片
            </h2>
            <p class="mt-1 text-[12px] text-[var(--ink-secondary)]">{{ doc.name }}</p>
          </div>
          <button
            type="button"
            :disabled="mutating"
            aria-label="关闭重切片弹窗"
            class="rounded-lg p-1 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)]"
            @click="rechunkOpen = false"
          >
            <AppIcon name="close" :size="15" />
          </button>
        </div>

        <div
          v-if="rechunkError"
          class="mt-3 flex items-start gap-1.5 rounded-lg border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-3 py-2 text-[12px] text-[var(--status-danger)]"
        >
          <AppIcon name="alert" :size="14" class="mt-0.5 shrink-0" />
          <span>{{ rechunkError }}</span>
        </div>

        <div class="mt-4 space-y-3.5 text-[12px]">
          <div>
            <label class="mb-1 block font-medium text-[var(--ink-primary)]">切片流水线</label>
            <select
              v-model="rechunkPipeline"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-2"
            >
              <option v-for="p in PIPELINE_LIST" :key="p" :value="p">
                {{ PIPELINE_META[p].label }}
              </option>
            </select>
          </div>

          <label class="flex cursor-pointer items-start gap-2 rounded-xl border border-[var(--status-warn-border)] bg-[var(--status-warn-bg)]/60 px-3 py-2.5">
            <input
              v-model="rechunkForceOverwrite"
              type="checkbox"
              class="mt-0.5 h-4 w-4 accent-[var(--accent-primary)]"
            />
            <span>
              <strong class="block font-medium text-[var(--ink-primary)]">
                强制覆盖已有人工修订 / 已发布分块
              </strong>
              <span class="text-[11px] text-[var(--ink-secondary)]">
                勾选后将覆盖当前人工修订记录并重新生成质检报告。
              </span>
            </span>
          </label>
        </div>

        <div class="mt-5 flex justify-end gap-2 border-t border-[var(--rule-hairline)] pt-3.5">
          <button
            type="button"
            :disabled="mutating"
            class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)]"
            @click="rechunkOpen = false"
          >
            取消
          </button>
          <button
            type="button"
            :disabled="mutating"
            class="rounded-lg bg-[var(--accent-primary)] px-4 py-1.5 text-[12px] font-medium text-white hover:bg-[var(--accent-primary-hover)] disabled:opacity-45"
            @click="handleConfirmRechunk"
          >
            {{ mutating ? '执行中…' : '确认重新切片' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
